package com.example.screen

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.example.model.ScreenFrameMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.roundToInt

private const val TAG = "ScreenCaptureManager"
private const val MAX_FRAME_EDGE_PX = 900
private const val JPEG_QUALITY = 74

data class CapturedScreenFrame(
    val bitmap: Bitmap,
    val jpegBytes: ByteArray,
    val metadata: ScreenFrameMetadata,
    val frameVersion: Long = 0L,
)

/**
 * Manages real Android MediaProjection screen sharing, throttled observation frames,
 * and on-demand post-action verification screenshots.
 */
class ScreenCaptureManager(
    private val context: Context,
    private val onFrameCaptured: (CapturedScreenFrame) -> Unit,
    private val onProjectionStopped: () -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val projectionManager: MediaProjectionManager by lazy {
        context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    private val _isSharing = MutableStateFlow(false)
    val isSharing: StateFlow<Boolean> = _isSharing.asStateFlow()

    private val _latestFrame = MutableStateFlow<CapturedScreenFrame?>(null)
    val latestFrame: StateFlow<CapturedScreenFrame?> = _latestFrame.asStateFlow()

    // Bounded shared frame distributor (replay=1, drop-oldest) so OpenCV and OCR
    // consume the exact same MediaProjection frame in parallel with zero duplicate captures.
    private val frameVersionCounter = AtomicLong(0L)
    private val _sharedFrames = MutableSharedFlow<CapturedScreenFrame>(
        replay = 1,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val sharedFrames: SharedFlow<CapturedScreenFrame> = _sharedFrames.asSharedFlow()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var periodicJob: Job? = null

    private val captureRequested = AtomicBoolean(false)
    private val pendingCapture = AtomicReference<CompletableDeferred<CapturedScreenFrame?>?>(null)
    private var continuousEnabled = false
    private var continuousIntervalMs = 2000L
    private var lastCapturedTimestampMs = 0L
    private var captureWidth = 0
    private var captureHeight = 0
    private var lastDisplayWidthPx = 0
    private var lastDisplayHeightPx = 0
    private var lastDisplayRotation = -1
    private val surfaceLock = Any()

    fun createConsentIntent(): Intent = projectionManager.createScreenCaptureIntent()

    /**
     * Starts MediaProjection using the result returned by [createConsentIntent].
     * Must be called ONLY after the Foreground Service has been promoted with
     * `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION`.
     */
    fun startProjection(resultCode: Int, data: Intent): Boolean {
        stopProjection()

        val projection = try {
            projectionManager.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to obtain MediaProjection", e)
            return false
        } ?: return false

        val thread = HandlerThread("LavaScreenCapture").apply { start() }
        val handler = Handler(thread.looper)
        captureThread = thread
        captureHandler = handler
        mediaProjection = projection

        // Mandatory on Android 14+ (API 34+): register Callback before createVirtualDisplay.
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "MediaProjection stopped by system or user")
                stopProjection()
                onProjectionStopped()
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                if (width > 0 && height > 0) {
                    handler.post {
                        syncVirtualDisplayToCurrentGeometry(forceWidth = width, forceHeight = height)
                    }
                }
            }
        }, handler)

        val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
        val (targetW, targetH) = computeEvenCaptureSize(geometry.widthPx, geometry.heightPx)
        captureWidth = targetW
        captureHeight = targetH
        lastDisplayWidthPx = geometry.widthPx
        lastDisplayHeightPx = geometry.heightPx
        lastDisplayRotation = geometry.rotationDegrees

        val reader = ImageReader.newInstance(
            captureWidth,
            captureHeight,
            PixelFormat.RGBA_8888,
            2
        )
        reader.setOnImageAvailableListener({ r ->
            handleAvailableImage(r)
        }, handler)
        imageReader = reader

        return try {
            virtualDisplay = projection.createVirtualDisplay(
                "LavaScreenVirtualDisplay",
                captureWidth,
                captureHeight,
                geometry.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
            _isSharing.value = true
            captureRequested.set(true)
            updatePeriodicJob()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create VirtualDisplay", e)
            stopProjection()
            false
        }
    }

    private fun computeEvenCaptureSize(displayWidthPx: Int, displayHeightPx: Int): Pair<Int, Int> {
        val safeW = displayWidthPx.coerceAtLeast(240)
        val safeH = displayHeightPx.coerceAtLeast(240)
        val scale = (MAX_FRAME_EDGE_PX.toFloat() / max(safeW, safeH).toFloat()).coerceAtMost(1f)
        val rawW = (safeW * scale).roundToInt().coerceAtLeast(240)
        val rawH = (safeH * scale).roundToInt().coerceAtLeast(240)
        // Align to even pixel dimensions for clean hardware surface stride & JPEG subsampling.
        val evenW = (rawW and 1.inv()).coerceAtLeast(240)
        val evenH = (rawH and 1.inv()).coerceAtLeast(240)
        return evenW to evenH
    }

    private fun syncVirtualDisplayToCurrentGeometry(
        forceWidth: Int? = null,
        forceHeight: Int? = null,
    ) {
        synchronized(surfaceLock) {
            val vd = virtualDisplay ?: return
            val handler = captureHandler ?: return
            val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
            val srcW = forceWidth ?: geometry.widthPx
            val srcH = forceHeight ?: geometry.heightPx
            val (newW, newH) = computeEvenCaptureSize(srcW, srcH)

            if (newW == captureWidth &&
                newH == captureHeight &&
                geometry.rotationDegrees == lastDisplayRotation
            ) {
                return
            }

            try {
                val oldReader = imageReader
                val newReader = ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, 2)
                newReader.setOnImageAvailableListener({ r ->
                    handleAvailableImage(r)
                }, handler)
                vd.resize(newW, newH, geometry.densityDpi)
                vd.surface = newReader.surface
                imageReader = newReader
                captureWidth = newW
                captureHeight = newH
                lastDisplayWidthPx = geometry.widthPx
                lastDisplayHeightPx = geometry.heightPx
                lastDisplayRotation = geometry.rotationDegrees
                oldReader?.setOnImageAvailableListener(null, null)
                oldReader?.close()
                // Invalidate stale pre-rotation/pre-resize cached frame (Kavya FreshScreenRecognizer rule).
                _latestFrame.value = null
                captureRequested.set(true)
                Log.i(TAG, "Resized VirtualDisplay to ${newW}x${newH} for display ${geometry.widthPx}x${geometry.heightPx} (${geometry.rotationDegrees}°)")
            } catch (e: Exception) {
                Log.w(TAG, "Failed resizing VirtualDisplay after orientation change", e)
            }
        }
    }

    fun setContinuousObservation(enabled: Boolean, intervalMs: Long) {
        continuousEnabled = enabled
        continuousIntervalMs = intervalMs.coerceIn(1000L, 5000L)
        updatePeriodicJob()
    }

    private fun updatePeriodicJob() {
        periodicJob?.cancel()
        if (!_isSharing.value || !continuousEnabled) return
        periodicJob = scope.launch {
            while (isActive && _isSharing.value && continuousEnabled) {
                captureRequested.set(true)
                delay(continuousIntervalMs)
            }
        }
    }

    /**
     * Requests a fresh screenshot (e.g., before tool decision or after executing a command)
     * and awaits it up to [timeoutMs]. Falls back to the most recent cached frame if display is static.
     */
    suspend fun captureFreshFrame(timeoutMs: Long = 1200L): CapturedScreenFrame? {
        if (!_isSharing.value) return null
        captureHandler?.post { syncVirtualDisplayToCurrentGeometry() }
        val deferred = CompletableDeferred<CapturedScreenFrame?>()
        pendingCapture.getAndSet(deferred)?.complete(_latestFrame.value)
        captureRequested.set(true)

        val fresh = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (fresh != null) return fresh

        pendingCapture.compareAndSet(deferred, null)
        // If screen content did not redraw during the window, reuse cached frame.
        return _latestFrame.value
    }

    private fun handleAvailableImage(reader: ImageReader) {
        var image: Image? = null
        try {
            val currentGeometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
            if (currentGeometry.rotationDegrees != lastDisplayRotation ||
                currentGeometry.widthPx != lastDisplayWidthPx ||
                currentGeometry.heightPx != lastDisplayHeightPx
            ) {
                syncVirtualDisplayToCurrentGeometry()
                return
            }
            image = reader.acquireLatestImage() ?: return
            val nowMs = System.currentTimeMillis()
            val shouldProcess = captureRequested.compareAndSet(true, false) ||
                (continuousEnabled && nowMs - lastCapturedTimestampMs >= continuousIntervalMs)
            if (!shouldProcess) {
                return
            }

            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0 || image.width <= 0 || image.height <= 0) {
                return
            }
            val rowPadding = (rowStride - pixelStride * image.width).coerceAtLeast(0)
            val paddedWidth = image.width + rowPadding / pixelStride

            val paddedBitmap = Bitmap.createBitmap(
                paddedWidth,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            paddedBitmap.copyPixelsFromBuffer(buffer)

            val croppedBitmap = if (paddedBitmap.width != image.width || paddedBitmap.height != image.height) {
                val cropped = Bitmap.createBitmap(paddedBitmap, 0, 0, image.width, image.height)
                paddedBitmap.recycle()
                cropped
            } else {
                paddedBitmap
            }

            val jpegStream = ByteArrayOutputStream()
            croppedBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpegStream)
            val jpegBytes = jpegStream.toByteArray()

            val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
            val meta = ScreenFrameMetadata(
                widthPx = geometry.widthPx,
                heightPx = geometry.heightPx,
                densityDpi = geometry.densityDpi,
                rotationDegrees = geometry.rotationDegrees,
                capturedAtMs = nowMs,
                jpegByteSize = jpegBytes.size,
                capturedWidthPx = croppedBitmap.width,
                capturedHeightPx = croppedBitmap.height,
            )

            val version = frameVersionCounter.incrementAndGet()
            val frame = CapturedScreenFrame(
                bitmap = croppedBitmap,
                jpegBytes = jpegBytes,
                metadata = meta,
                frameVersion = version,
            )

            lastCapturedTimestampMs = nowMs
            _latestFrame.value = frame
            _sharedFrames.tryEmit(frame)
            pendingCapture.getAndSet(null)?.complete(frame)
            onFrameCaptured(frame)
        } catch (e: Exception) {
            Log.w(TAG, "Frame capture skipped due to error", e)
        } finally {
            try {
                image?.close()
            } catch (_: Exception) {
            }
        }
    }

    fun stopProjection() {
        periodicJob?.cancel()
        periodicJob = null
        _isSharing.value = false
        pendingCapture.getAndSet(null)?.complete(null)

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        try {
            captureThread?.quitSafely()
        } catch (_: Exception) {
        }
        captureThread = null
        captureHandler = null
    }

    fun release() {
        stopProjection()
        scope.cancel()
    }
}
