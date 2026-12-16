package com.example.screen

import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowInsets
import android.view.WindowManager
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class PixelBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + (width / 2)
    val centerY: Int get() = top + (height / 2)
}

data class DisplayGeometry(
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int = 420,
    val rotationDegrees: Int = 0,
    val densityScale: Float = densityDpi / 160f,
    val statusBarInsetTop: Int = 0,
    val navBarInsetBottom: Int = 0,
    val navBarInsetLeft: Int = 0,
    val navBarInsetRight: Int = 0,
) {
    val isLandscape: Boolean get() = widthPx > heightPx
}

data class ScaledPoint(
    val pixelX: Int,
    val pixelY: Int,
    val normX: Float,
    val normY: Float,
)

/**
 * Kavya-format normalized coordinates in [0.0..1.0]:
 * - Top-left: (0.0, 0.0)
 * - Top-right: (1.0, 0.0)
 * - Bottom-left: (0.0, 1.0)
 * - Bottom-right: (1.0, 1.0)
 */
data class NormalizedCoordinates(
    val x: Float,
    val y: Float,
) {
    fun isValid(): Boolean {
        return x.isFinite() && y.isFinite() && x in 0.0f..1.0f && y in 0.0f..1.0f
    }

    companion object {
        /**
         * Accepts normalized [0.0..1.0] coordinates, and also auto-normalizes Gemini's
         * occasional [0..1000] integer coordinate scale when both values lie in [0..1000]
         * and at least one exceeds 1.0. Rejects negative, NaN, or out-of-range values.
         */
        fun fromAutoScale(rawX: Float, rawY: Float): NormalizedCoordinates? {
            if (!rawX.isFinite() || !rawY.isFinite()) return null
            if (rawX < 0f || rawY < 0f) return null
            return when {
                rawX <= 1.0f && rawY <= 1.0f -> NormalizedCoordinates(rawX, rawY)
                rawX <= 1000.0f && rawY <= 1000.0f -> NormalizedCoordinates(
                    x = (rawX / 1000f).coerceIn(0f, 1f),
                    y = (rawY / 1000f).coerceIn(0f, 1f),
                )
                else -> null
            }
        }
    }
}

/**
 * Kavya-format normalized bounding box [ymin, xmin, ymax, xmax] in [0.0..1.0] space.
 */
data class NormalizedBoundingBox(
    val yMin: Float,
    val xMin: Float,
    val yMax: Float,
    val xMax: Float,
) {
    fun isValid(): Boolean {
        if (!yMin.isFinite() || !xMin.isFinite() || !yMax.isFinite() || !xMax.isFinite()) return false
        if (xMin < 0f || yMin < 0f || xMax > 1f || yMax > 1f) return false
        val width = xMax - xMin
        val height = yMax - yMin
        return width >= MIN_VALID_BOX_SPAN && height >= MIN_VALID_BOX_SPAN
    }

    fun center(): NormalizedCoordinates? {
        if (!isValid()) return null
        return NormalizedCoordinates(
            x = ((xMin + xMax) * 0.5f).coerceIn(0f, 1f),
            y = ((yMin + yMax) * 0.5f).coerceIn(0f, 1f),
        )
    }

    companion object {
        private const val MIN_VALID_BOX_SPAN = 0.002f

        /**
         * Parses a [ymin, xmin, ymax, xmax] 4-value box in Kavya [0.0..1.0] space.
         * Also auto-normalizes Gemini [0..1000] bounding boxes (e.g. [850, 760, 930, 880])
         * when all 4 coordinates are within [0..1000] and any value exceeds 1.0.
         * Rejects invalid, inverted, zero-sized, or out-of-range boxes.
         */
        fun fromList(values: List<Float>?): NormalizedBoundingBox? {
            if (values == null || values.size != 4) return null
            if (values.any { !it.isFinite() || it < 0f }) return null
            val maxVal = values.maxOrNull() ?: return null
            val scale = when {
                maxVal <= 1.0f -> 1.0f
                maxVal <= 1000.0f -> 1000.0f
                else -> return null
            }
            val box = NormalizedBoundingBox(
                yMin = values[0] / scale,
                xMin = values[1] / scale,
                yMax = values[2] / scale,
                xMax = values[3] / scale,
            )
            return box.takeIf { it.isValid() }
        }
    }
}

/**
 * Single centralized Precision Coordinate Mapper migrated from Kavya AI.
 *
 * Responsibilities:
 * 1. Uses Kavya's primary normalized coordinate space [0.0..1.0] exclusively.
 * 2. Maps normalized points, normalized bounding boxes [ymin, xmin, ymax, xmax],
 *    and resized MediaProjection screenshot coordinates to physical Android display pixels.
 * 3. Accounts for live display metrics, orientation/rotation, density, status/nav bar insets,
 *    and Accessibility screen bounds without hardcoding device resolutions.
 * 4. Strictly validates and rejects NaN, off-screen, inverted, or zero-sized coordinates/boxes.
 */
object PrecisionCoordinateMapper {

    fun currentDisplayGeometry(context: Context): DisplayGeometry {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val defaultDisplay = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        val dmRes = context.resources.displayMetrics
        val densityDpi = dmRes.densityDpi.coerceAtLeast(160)
        val densityScale = if (dmRes.density > 0f) dmRes.density else (densityDpi / 160f)

        val rotation = try {
            if (defaultDisplay != null) {
                defaultDisplay.rotation
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.display?.rotation ?: Surface.ROTATION_0
            } else {
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.rotation ?: Surface.ROTATION_0
            }
        } catch (_: Exception) {
            Surface.ROTATION_0
        }

        val rotationDegrees = when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

        var widthPx: Int
        var heightPx: Int
        var statusTop = 0
        var navBottom = 0
        var navLeft = 0
        var navRight = 0

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.maximumWindowMetrics
            val bounds = metrics.bounds
            widthPx = bounds.width().coerceAtLeast(1)
            heightPx = bounds.height().coerceAtLeast(1)
            try {
                val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() or
                        WindowInsets.Type.navigationBars() or
                        WindowInsets.Type.displayCutout()
                )
                statusTop = insets.top.coerceAtLeast(0)
                navBottom = insets.bottom.coerceAtLeast(0)
                navLeft = insets.left.coerceAtLeast(0)
                navRight = insets.right.coerceAtLeast(0)
            } catch (_: Exception) {
            }
        } else {
            val dm = DisplayMetrics()
            if (defaultDisplay != null) {
                @Suppress("DEPRECATION")
                defaultDisplay.getRealMetrics(dm)
            } else {
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.getRealMetrics(dm)
            }
            widthPx = dm.widthPixels.coerceAtLeast(1)
            heightPx = dm.heightPixels.coerceAtLeast(1)
        }

        // Cross-check display axes against physical display mode & active rotation so orientation
        // changes never produce swapped X/Y axes.
        if (defaultDisplay != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val mode = defaultDisplay.mode
            val modeW = mode.physicalWidth
            val modeH = mode.physicalHeight
            if (modeW > 0 && modeH > 0) {
                val isRotated90Or270 = rotationDegrees == 90 || rotationDegrees == 270
                val expectedW = if (isRotated90Or270) modeH else modeW
                val expectedH = if (isRotated90Or270) modeW else modeH
                if ((widthPx > heightPx) != (expectedW > expectedH)) {
                    val tmp = widthPx
                    widthPx = heightPx
                    heightPx = tmp
                }
            }
        }

        return DisplayGeometry(
            widthPx = widthPx,
            heightPx = heightPx,
            densityDpi = densityDpi,
            rotationDegrees = rotationDegrees,
            densityScale = densityScale,
            statusBarInsetTop = statusTop,
            navBarInsetBottom = navBottom,
            navBarInsetLeft = navLeft,
            navBarInsetRight = navRight,
        )
    }

    /**
     * Converts Kavya normalized coordinates [0.0..1.0] into physical Android display pixels.
     * Returns null when coordinates are non-finite or outside valid normalized bounds.
     */
    fun mapNormalizedPoint(
        normX: Float,
        normY: Float,
        geometry: DisplayGeometry,
    ): ScaledPoint? {
        if (geometry.widthPx <= 0 || geometry.heightPx <= 0) return null
        val coords = NormalizedCoordinates(normX, normY)
        if (!coords.isValid()) return null

        val maxX = (geometry.widthPx - 1).coerceAtLeast(0)
        val maxY = (geometry.heightPx - 1).coerceAtLeast(0)
        val pxX = (coords.x * maxX).roundToInt().coerceIn(0, maxX)
        val pxY = (coords.y * maxY).roundToInt().coerceIn(0, maxY)
        return ScaledPoint(
            pixelX = pxX,
            pixelY = pxY,
            normX = coords.x,
            normY = coords.y,
        )
    }

    /**
     * Converts a raw pixel coordinate pair into validated, clamped physical screen pixels.
     * Returns null if coordinates are non-finite or completely outside the physical display.
     */
    fun mapPixelPoint(
        pixelX: Float,
        pixelY: Float,
        geometry: DisplayGeometry,
    ): ScaledPoint? {
        if (!pixelX.isFinite() || !pixelY.isFinite()) return null
        if (geometry.widthPx <= 0 || geometry.heightPx <= 0) return null
        if (pixelX < 0f || pixelY < 0f || pixelX >= geometry.widthPx || pixelY >= geometry.heightPx) {
            return null
        }
        val maxX = (geometry.widthPx - 1).coerceAtLeast(0)
        val maxY = (geometry.heightPx - 1).coerceAtLeast(0)
        val pxX = pixelX.roundToInt().coerceIn(0, maxX)
        val pxY = pixelY.roundToInt().coerceIn(0, maxY)
        val normX = (pxX.toFloat() / maxX.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
        val normY = (pxY.toFloat() / maxY.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
        return ScaledPoint(pxX, pxY, normX, normY)
    }

    /**
     * Unified entry point for mapping either Kavya normalized [0.0..1.0] or pixel coordinates.
     * Never silently falls back to screen center or maps out-of-range coordinates.
     */
    fun scaleToDisplay(
        rawX: Float,
        rawY: Float,
        normalized: Boolean,
        geometry: DisplayGeometry,
    ): ScaledPoint? {
        return if (normalized) {
            mapNormalizedPoint(rawX, rawY, geometry)
        } else {
            mapPixelPoint(rawX, rawY, geometry)
        }
    }

    /**
     * Converts a validated Kavya normalized bounding box [ymin, xmin, ymax, xmax] in [0.0..1.0]
     * into an Android screen pixel [Rect], rejecting invalid, inverted, zero-sized, or off-screen boxes.
     */
    fun mapNormalizedBoxToScreen(
        box: NormalizedBoundingBox,
        geometry: DisplayGeometry,
    ): Rect? {
        if (!box.isValid() || geometry.widthPx <= 0 || geometry.heightPx <= 0) return null
        val maxX = (geometry.widthPx - 1).coerceAtLeast(0)
        val maxY = (geometry.heightPx - 1).coerceAtLeast(0)
        val left = (box.xMin * maxX).roundToInt().coerceIn(0, maxX)
        val top = (box.yMin * maxY).roundToInt().coerceIn(0, maxY)
        val right = (box.xMax * maxX).roundToInt().coerceIn(left, maxX)
        val bottom = (box.yMax * maxY).roundToInt().coerceIn(top, maxY)
        if (right <= left || bottom <= top) return null
        return Rect(left, top, right, bottom)
    }

    /**
     * Resolves a validated target point from either a normalized bounding box (preferred when valid)
     * or normalized/pixel point coordinates.
     */
    fun resolveTargetPoint(
        rawX: Float,
        rawY: Float,
        normalized: Boolean,
        box2d: List<Float>?,
        geometry: DisplayGeometry,
    ): Pair<ScaledPoint, Rect?>? {
        val parsedBox = NormalizedBoundingBox.fromList(box2d)
        if (parsedBox != null) {
            val rect = mapNormalizedBoxToScreen(parsedBox, geometry)
            val centerNorm = parsedBox.center()
            if (rect != null && centerNorm != null) {
                val pt = mapNormalizedPoint(centerNorm.x, centerNorm.y, geometry)
                if (pt != null) {
                    return pt to rect
                }
            }
        }
        val pt = scaleToDisplay(rawX, rawY, normalized, geometry) ?: return null
        return pt to null
    }

    /**
     * Maps a point from a resized MediaProjection screenshot frame into physical display pixels,
     * applying independent X and Y scaling without off-by-one overflow at right/bottom edges.
     */
    fun mapScreenshotPoint(
        screenshotX: Float,
        screenshotY: Float,
        screenshotWidth: Int,
        screenshotHeight: Int,
        geometry: DisplayGeometry,
    ): ScaledPoint? {
        if (!screenshotX.isFinite() || !screenshotY.isFinite()) return null
        if (screenshotWidth <= 0 || screenshotHeight <= 0 || geometry.widthPx <= 0 || geometry.heightPx <= 0) {
            return null
        }
        val srcMaxX = (screenshotWidth - 1).coerceAtLeast(1).toFloat()
        val srcMaxY = (screenshotHeight - 1).coerceAtLeast(1).toFloat()
        val dstMaxX = (geometry.widthPx - 1).coerceAtLeast(0)
        val dstMaxY = (geometry.heightPx - 1).coerceAtLeast(0)

        val normX = (screenshotX.coerceIn(0f, srcMaxX) / srcMaxX).coerceIn(0f, 1f)
        val normY = (screenshotY.coerceIn(0f, srcMaxY) / srcMaxY).coerceIn(0f, 1f)
        val pxX = (normX * dstMaxX).roundToInt().coerceIn(0, dstMaxX)
        val pxY = (normY * dstMaxY).roundToInt().coerceIn(0, dstMaxY)
        return ScaledPoint(pxX, pxY, normX, normY)
    }

    fun mapScreenshotRectToDevice(
        screenshotRect: Rect,
        screenshotWidth: Int,
        screenshotHeight: Int,
        geometry: DisplayGeometry,
    ): Rect? {
        val tl = mapScreenshotPoint(
            screenshotRect.left.toFloat(),
            screenshotRect.top.toFloat(),
            screenshotWidth,
            screenshotHeight,
            geometry,
        ) ?: return null
        val br = mapScreenshotPoint(
            screenshotRect.right.toFloat(),
            screenshotRect.bottom.toFloat(),
            screenshotWidth,
            screenshotHeight,
            geometry,
        ) ?: return null
        val maxX = (geometry.widthPx - 1).coerceAtLeast(0)
        val maxY = (geometry.heightPx - 1).coerceAtLeast(0)
        val left = min(tl.pixelX, br.pixelX).coerceIn(0, maxX)
        val top = min(tl.pixelY, br.pixelY).coerceIn(0, maxY)
        val right = max(tl.pixelX, br.pixelX).coerceIn(left, maxX)
        val bottom = max(tl.pixelY, br.pixelY).coerceIn(top, maxY)
        if (right <= left || bottom <= top) return null
        return Rect(left, top, right, bottom)
    }

    fun toNormalized(pixelX: Int, pixelY: Int, geometry: DisplayGeometry): NormalizedCoordinates {
        val maxX = (geometry.widthPx - 1).coerceAtLeast(1).toFloat()
        val maxY = (geometry.heightPx - 1).coerceAtLeast(1).toFloat()
        return NormalizedCoordinates(
            x = (pixelX / maxX).coerceIn(0f, 1f),
            y = (pixelY / maxY).coerceIn(0f, 1f),
        )
    }

    fun toNormalizedBounds(deviceRect: Rect, geometry: DisplayGeometry): NormalizedBoundingBox {
        val maxX = (geometry.widthPx - 1).coerceAtLeast(1).toFloat()
        val maxY = (geometry.heightPx - 1).coerceAtLeast(1).toFloat()
        return NormalizedBoundingBox(
            yMin = (deviceRect.top / maxY).coerceIn(0f, 1f),
            xMin = (deviceRect.left / maxX).coerceIn(0f, 1f),
            yMax = (deviceRect.bottom / maxY).coerceIn(0f, 1f),
            xMax = (deviceRect.right / maxX).coerceIn(0f, 1f),
        )
    }

    fun clampPointToDisplay(x: Int, y: Int, widthPx: Int, heightPx: Int): Pair<Int, Int> {
        val maxX = (widthPx - 1).coerceAtLeast(0)
        val maxY = (heightPx - 1).coerceAtLeast(0)
        return x.coerceIn(0, maxX) to y.coerceIn(0, maxY)
    }

    fun getSafeCenter(bounds: Rect, geometry: DisplayGeometry): ScaledPoint {
        val (cx, cy) = clampPointToDisplay(bounds.centerX(), bounds.centerY(), geometry.widthPx, geometry.heightPx)
        val norm = toNormalized(cx, cy, geometry)
        return ScaledPoint(cx, cy, norm.x, norm.y)
    }
}
