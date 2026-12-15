package com.example.screen

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.util.Log
import com.example.data.LearnedUiSelector
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.ORB
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val TAG = "OpenCvUiMatcher"

enum class LocalMatchMethod {
    NONE,
    OPENCV_TEMPLATE,
    OPENCV_ORB,
}

/**
 * Pure-Kotlin bounds representation usable in both Android runtime and JVM unit tests
 * without depending on android.graphics.Rect stubs.
 */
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

    fun toAndroidRect(): Rect = Rect(left, top, right, bottom)
}

/**
 * Structured result from Level 3 local OpenCV recognition.
 */
data class LocalUiMatchResult(
    val found: Boolean,
    val verified: Boolean,
    val method: LocalMatchMethod,
    val confidence: Float,
    val bounds: PixelBounds?,
    val centerX: Int,
    val centerY: Int,
    val reason: String,
    val scale: Float = 1.0f,
    val secondBestScore: Float = 0f,
    val isAmbiguous: Boolean = false,
    val matchedSelectorId: String? = null,
    val elapsedMs: Long = 0L,
)

/**
 * Pure-Kotlin candidate validator for OpenCV matches (JVM-testable without native JNI).
 * Enforces foreground app scope, display clamping, scale/aspect sanity, confidence threshold,
 * and second-peak uniqueness so repeated icons are never ambiguously tapped.
 */
object OpenCvMatchValidator {
    const val TEMPLATE_MIN_CONFIDENCE = 0.80f
    const val TEMPLATE_MIN_UNIQUENESS_MARGIN = 0.08f
    const val TEMPLATE_AMBIGUOUS_SECOND_PEAK = 0.74f
    const val ORB_MIN_INLIERS = 8
    const val ORB_MIN_INLIER_RATIO = 0.45f
    const val MIN_MATCH_EDGE_PX = 14

    fun validateTemplateMatch(
        bestScore: Float,
        secondBestScore: Float,
        scale: Float,
        displayBounds: PixelBounds,
        geometry: DisplayGeometry,
        expectedPackage: String,
        selectorPackage: String,
        selectorId: String? = null,
        elapsedMs: Long = 0L,
    ): LocalUiMatchResult {
        if (expectedPackage.isNotBlank() && selectorPackage.isNotBlank() && expectedPackage != selectorPackage) {
            return unverified(
                method = LocalMatchMethod.OPENCV_TEMPLATE,
                confidence = bestScore,
                secondBestScore = secondBestScore,
                scale = scale,
                reason = "Package mismatch ($selectorPackage != $expectedPackage).",
                selectorId = selectorId,
                elapsedMs = elapsedMs,
            )
        }

        if (!bestScore.isFinite() || bestScore < TEMPLATE_MIN_CONFIDENCE) {
            return unverified(
                method = LocalMatchMethod.OPENCV_TEMPLATE,
                confidence = bestScore.takeIf { it.isFinite() } ?: 0f,
                secondBestScore = secondBestScore.takeIf { it.isFinite() } ?: 0f,
                scale = scale,
                reason = "Template confidence ${"%.3f".format(bestScore)} below threshold $TEMPLATE_MIN_CONFIDENCE.",
                selectorId = selectorId,
                elapsedMs = elapsedMs,
            )
        }

        val margin = bestScore - secondBestScore
        if (secondBestScore >= TEMPLATE_AMBIGUOUS_SECOND_PEAK && margin < TEMPLATE_MIN_UNIQUENESS_MARGIN) {
            return LocalUiMatchResult(
                found = true,
                verified = false,
                method = LocalMatchMethod.OPENCV_TEMPLATE,
                confidence = bestScore,
                bounds = clampBounds(displayBounds, geometry),
                centerX = displayBounds.centerX.coerceIn(0, (geometry.widthPx - 1).coerceAtLeast(0)),
                centerY = displayBounds.centerY.coerceIn(0, (geometry.heightPx - 1).coerceAtLeast(0)),
                reason = "Ambiguous local template match (best=${"%.3f".format(bestScore)}, second=${"%.3f".format(secondBestScore)}, margin=${"%.3f".format(margin)}).",
                scale = scale,
                secondBestScore = secondBestScore,
                isAmbiguous = true,
                matchedSelectorId = selectorId,
                elapsedMs = elapsedMs,
            )
        }

        if (scale !in 0.70f..1.35f) {
            return unverified(
                method = LocalMatchMethod.OPENCV_TEMPLATE,
                confidence = bestScore,
                secondBestScore = secondBestScore,
                scale = scale,
                reason = "Template match scale ${"%.2f".format(scale)} outside allowed range.",
                selectorId = selectorId,
                elapsedMs = elapsedMs,
            )
        }

        val clamped = clampBounds(displayBounds, geometry)
        if (!isValidVisibleBounds(clamped, geometry)) {
            return unverified(
                method = LocalMatchMethod.OPENCV_TEMPLATE,
                confidence = bestScore,
                secondBestScore = secondBestScore,
                scale = scale,
                reason = "Template bounds (${clamped.width}x${clamped.height}) invalid or off-screen.",
                selectorId = selectorId,
                elapsedMs = elapsedMs,
            )
        }

        return LocalUiMatchResult(
            found = true,
            verified = true,
            method = LocalMatchMethod.OPENCV_TEMPLATE,
            confidence = bestScore.coerceIn(0f, 1f),
            bounds = clamped,
            centerX = clamped.centerX,
            centerY = clamped.centerY,
            reason = "Verified local OpenCV template match (score=${"%.3f".format(bestScore)}, second=${"%.3f".format(secondBestScore)}, scale=${"%.2f".format(scale)}).",
            scale = scale,
            secondBestScore = secondBestScore,
            isAmbiguous = false,
            matchedSelectorId = selectorId,
            elapsedMs = elapsedMs,
        )
    }

    fun validateOrbMatch(
        inlierCount: Int,
        totalGoodMatches: Int,
        projectedBounds: PixelBounds,
        expectedTemplateWidthPx: Float,
        expectedTemplateHeightPx: Float,
        geometry: DisplayGeometry,
        expectedPackage: String,
        selectorPackage: String,
        selectorId: String? = null,
        elapsedMs: Long = 0L,
    ): LocalUiMatchResult {
        if (expectedPackage.isNotBlank() && selectorPackage.isNotBlank() && expectedPackage != selectorPackage) {
            return unverified(
                method = LocalMatchMethod.OPENCV_ORB,
                confidence = 0f,
                reason = "Package mismatch ($selectorPackage != $expectedPackage).",
                selectorId = selectorId,
                elapsedMs = elapsedMs,
            )
        }
        val ratio = if (totalGoodMatches > 0) inlierCount.toFloat() / totalGoodMatches.toFloat() else 0f
        val confidence = ((ratio * 0.65f) + ((inlierCount.coerceAtMost(25) / 25f) * 0.35f)).coerceIn(0f, 1f)

        if (inlierCount < ORB_MIN_INLIERS || ratio < ORB_MIN_INLIER_RATIO) {
            return unverified(
                method = LocalMatchMethod.OPENCV_ORB,
                confidence = confidence,
                reason = "ORB inliers insufficient ($inlierCount/$totalGoodMatches, ratio=${"%.2f".format(ratio)}).",
                selectorId = selectorId,
                elapsedMs = elapsedMs,
            )
        }

        val clamped = clampBounds(projectedBounds, geometry)
        if (!isValidVisibleBounds(clamped, geometry)) {
            return unverified(
                method = LocalMatchMethod.OPENCV_ORB,
                confidence = confidence,
                reason = "ORB projected bounds (${clamped.width}x${clamped.height}) invalid or off-screen.",
                selectorId = selectorId,
                elapsedMs = elapsedMs,
            )
        }

        if (expectedTemplateWidthPx > 0f && expectedTemplateHeightPx > 0f) {
            val scaleW = clamped.width.toFloat() / expectedTemplateWidthPx
            val scaleH = clamped.height.toFloat() / expectedTemplateHeightPx
            val aspectRatioDistortion = max(scaleW, scaleH) / min(scaleW, scaleH).coerceAtLeast(0.01f)
            if (scaleW !in 0.55f..1.85f || scaleH !in 0.55f..1.85f || aspectRatioDistortion > 1.65f) {
                return unverified(
                    method = LocalMatchMethod.OPENCV_ORB,
                    confidence = confidence,
                    scale = (scaleW + scaleH) / 2f,
                    reason = "ORB geometry distorted (scaleW=${"%.2f".format(scaleW)}, scaleH=${"%.2f".format(scaleH)}).",
                    selectorId = selectorId,
                    elapsedMs = elapsedMs,
                )
            }
        }

        val avgScale = if (expectedTemplateWidthPx > 0f && expectedTemplateHeightPx > 0f) {
            ((clamped.width / expectedTemplateWidthPx) + (clamped.height / expectedTemplateHeightPx)) / 2f
        } else {
            1.0f
        }

        return LocalUiMatchResult(
            found = true,
            verified = true,
            method = LocalMatchMethod.OPENCV_ORB,
            confidence = confidence,
            bounds = clamped,
            centerX = clamped.centerX,
            centerY = clamped.centerY,
            reason = "Verified local OpenCV ORB match ($inlierCount/$totalGoodMatches inliers, conf=${"%.3f".format(confidence)}).",
            scale = avgScale,
            isAmbiguous = false,
            matchedSelectorId = selectorId,
            elapsedMs = elapsedMs,
        )
    }

    fun clampBounds(bounds: PixelBounds, geometry: DisplayGeometry): PixelBounds {
        val maxX = (geometry.widthPx - 1).coerceAtLeast(1)
        val maxY = (geometry.heightPx - 1).coerceAtLeast(1)
        val left = bounds.left.coerceIn(0, maxX - 1)
        val top = bounds.top.coerceIn(0, maxY - 1)
        val right = bounds.right.coerceIn(left + 1, maxX)
        val bottom = bounds.bottom.coerceIn(top + 1, maxY)
        return PixelBounds(left, top, right, bottom)
    }

    fun isValidVisibleBounds(bounds: PixelBounds, geometry: DisplayGeometry): Boolean {
        if (bounds.width < MIN_MATCH_EDGE_PX || bounds.height < MIN_MATCH_EDGE_PX) return false
        if (bounds.width > (geometry.widthPx * 0.85f).roundToInt() &&
            bounds.height > (geometry.heightPx * 0.75f).roundToInt()
        ) {
            return false
        }
        return bounds.centerX in 0 until geometry.widthPx && bounds.centerY in 0 until geometry.heightPx
    }

    private fun unverified(
        method: LocalMatchMethod,
        confidence: Float,
        reason: String,
        secondBestScore: Float = 0f,
        scale: Float = 1.0f,
        selectorId: String? = null,
        elapsedMs: Long = 0L,
    ): LocalUiMatchResult {
        return LocalUiMatchResult(
            found = false,
            verified = false,
            method = method,
            confidence = confidence,
            bounds = null,
            centerX = -1,
            centerY = -1,
            reason = reason,
            scale = scale,
            secondBestScore = secondBestScore,
            isAmbiguous = false,
            matchedSelectorId = selectorId,
            elapsedMs = elapsedMs,
        )
    }
}

/**
 * Level 3 Local Visual UI Matcher powered by official Android OpenCV (`org.opencv:opencv`).
 *
 * - Runs strictly locally with zero network/Gemini calls.
 * - Uses efficient downscaling + grayscale + CLAHE preprocessing suitable for mid-range devices.
 * - Method A: Multi-scale normalized cross-correlation template matching (`TM_CCOEFF_NORMED`)
 *   with primary-peak suppression and second-peak uniqueness verification to reject duplicate icons.
 * - Method B: ORB keypoint + BFMatcher (Lowe ratio) + RANSAC Homography geometric verification
 *   for textured or rescaled buttons/cards when template matching is inconclusive.
 * - Releases every allocated OpenCV [Mat] cleanly in `finally` blocks.
 * - Never returns fake matches or fabricated scores if OpenCV fails to initialize or no match verifies.
 */
object OpenCvUiMatcher {
    private const val MAX_PROCESSING_EDGE_PX = 720
    private val TEMPLATE_SCALES = floatArrayOf(0.85f, 1.0f, 1.15f)
    private val initAttempted = AtomicBoolean(false)

    @Volatile
    private var initialized: Boolean = false

    fun ensureInitialized(): Boolean {
        if (initialized) return true
        if (initAttempted.compareAndSet(false, true)) {
            initialized = try {
                OpenCVLoader.initLocal()
            } catch (t: Throwable) {
                Log.w(TAG, "OpenCVLoader.initLocal() failed; Level 3 local OpenCV matching unavailable", t)
                false
            }
            if (initialized) {
                Log.i(TAG, "OpenCV native library initialized successfully.")
            } else {
                Log.w(TAG, "OpenCVLoader.initLocal() returned false.")
            }
        }
        return initialized
    }

    /**
     * Attempts to locate a previously learned UI target on [screenBitmap] using its saved
     * app-private visual reference crop [referenceFile].
     */
    fun matchLearnedVisualTarget(
        screenBitmap: Bitmap,
        referenceFile: File,
        selector: LearnedUiSelector,
        foregroundPackage: String,
        geometry: DisplayGeometry,
    ): LocalUiMatchResult {
        val startNs = System.nanoTime()
        if (!ensureInitialized()) {
            return LocalUiMatchResult(
                found = false,
                verified = false,
                method = LocalMatchMethod.NONE,
                confidence = 0f,
                bounds = null,
                centerX = -1,
                centerY = -1,
                reason = "OpenCV native library unavailable.",
                matchedSelectorId = selector.id,
                elapsedMs = elapsedMsSince(startNs),
            )
        }

        if (screenBitmap.isRecycled || screenBitmap.width < 32 || screenBitmap.height < 32) {
            return LocalUiMatchResult(
                found = false,
                verified = false,
                method = LocalMatchMethod.NONE,
                confidence = 0f,
                bounds = null,
                centerX = -1,
                centerY = -1,
                reason = "Screen bitmap unavailable or recycled.",
                matchedSelectorId = selector.id,
                elapsedMs = elapsedMsSince(startNs),
            )
        }

        if (!referenceFile.exists() || !referenceFile.isFile || referenceFile.length() <= 0L) {
            return LocalUiMatchResult(
                found = false,
                verified = false,
                method = LocalMatchMethod.NONE,
                confidence = 0f,
                bounds = null,
                centerX = -1,
                centerY = -1,
                reason = "Visual reference crop file missing.",
                matchedSelectorId = selector.id,
                elapsedMs = elapsedMsSince(startNs),
            )
        }

        val refBitmap = try {
            BitmapFactory.decodeFile(referenceFile.absolutePath)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decode reference crop ${referenceFile.name}", e)
            null
        } ?: return LocalUiMatchResult(
            found = false,
            verified = false,
            method = LocalMatchMethod.NONE,
            confidence = 0f,
            bounds = null,
            centerX = -1,
            centerY = -1,
            reason = "Visual reference crop could not be decoded.",
            matchedSelectorId = selector.id,
            elapsedMs = elapsedMsSince(startNs),
        )

        var screenRgba: Mat? = null
        var screenGrayRaw: Mat? = null
        var screenProc: Mat? = null
        var refRgba: Mat? = null
        var refGrayRaw: Mat? = null
        var refProc: Mat? = null

        try {
            screenRgba = Mat()
            Utils.bitmapToMat(screenBitmap, screenRgba)
            screenGrayRaw = Mat()
            Imgproc.cvtColor(screenRgba, screenGrayRaw, Imgproc.COLOR_RGBA2GRAY)

            val maxScreenEdge = max(screenGrayRaw.cols(), screenGrayRaw.rows())
            val downscale = (MAX_PROCESSING_EDGE_PX.toFloat() / maxScreenEdge.toFloat()).coerceAtMost(1.0f)
            val procW = (screenGrayRaw.cols() * downscale).roundToInt().coerceAtLeast(32)
            val procH = (screenGrayRaw.rows() * downscale).roundToInt().coerceAtLeast(32)

            screenProc = Mat()
            if (downscale < 0.999f) {
                Imgproc.resize(screenGrayRaw, screenProc, Size(procW.toDouble(), procH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            } else {
                screenGrayRaw.copyTo(screenProc)
            }
            applyClaheInPlace(screenProc)

            refRgba = Mat()
            Utils.bitmapToMat(refBitmap, refRgba)
            refGrayRaw = Mat()
            Imgproc.cvtColor(refRgba, refGrayRaw, Imgproc.COLOR_RGBA2GRAY)

            // Scale reference template into the same processing space as screenProc.
            // If selector saved normWidth/normHeight, align base template size to current screenProc geometry.
            val targetBaseRefW: Int
            val targetBaseRefH: Int
            if (selector.normWidth > 0.01f && selector.normHeight > 0.01f) {
                targetBaseRefW = (selector.normWidth * procW).roundToInt().coerceIn(14, procW - 2)
                targetBaseRefH = (selector.normHeight * procH).roundToInt().coerceIn(14, procH - 2)
            } else {
                targetBaseRefW = (refGrayRaw.cols() * downscale).roundToInt().coerceIn(14, procW - 2)
                targetBaseRefH = (refGrayRaw.rows() * downscale).roundToInt().coerceIn(14, procH - 2)
            }

            refProc = Mat()
            Imgproc.resize(
                refGrayRaw,
                refProc,
                Size(targetBaseRefW.toDouble(), targetBaseRefH.toDouble()),
                0.0,
                0.0,
                if (targetBaseRefW < refGrayRaw.cols()) Imgproc.INTER_AREA else Imgproc.INTER_LINEAR,
            )
            applyClaheInPlace(refProc)

            val scaleToDisplayX = geometry.widthPx.toFloat() / procW.toFloat()
            val scaleToDisplayY = geometry.heightPx.toFloat() / procH.toFloat()

            // Method A: Multi-scale template matching with second-peak uniqueness check.
            val templateResult = runMultiScaleTemplateMatch(
                screenGray = screenProc,
                templateGray = refProc,
                scaleToDisplayX = scaleToDisplayX,
                scaleToDisplayY = scaleToDisplayY,
                geometry = geometry,
                foregroundPackage = foregroundPackage,
                selector = selector,
                startNs = startNs,
            )
            if (templateResult.verified || templateResult.isAmbiguous) {
                return templateResult
            }

            // Method B: ORB keypoint + RANSAC homography matching for larger/textured elements.
            if (refProc.cols() >= 32 && refProc.rows() >= 32) {
                val orbResult = runOrbFeatureMatch(
                    screenGray = screenProc,
                    templateGray = refProc,
                    scaleToDisplayX = scaleToDisplayX,
                    scaleToDisplayY = scaleToDisplayY,
                    geometry = geometry,
                    foregroundPackage = foregroundPackage,
                    selector = selector,
                    startNs = startNs,
                )
                if (orbResult.verified) {
                    return orbResult
                }
                return orbResult.copy(
                    reason = "${templateResult.reason} | ${orbResult.reason}",
                    elapsedMs = elapsedMsSince(startNs),
                )
            }

            return templateResult.copy(elapsedMs = elapsedMsSince(startNs))
        } catch (t: Throwable) {
            Log.w(TAG, "OpenCV local match failed safely", t)
            return LocalUiMatchResult(
                found = false,
                verified = false,
                method = LocalMatchMethod.NONE,
                confidence = 0f,
                bounds = null,
                centerX = -1,
                centerY = -1,
                reason = "OpenCV match error: ${t.localizedMessage ?: t.javaClass.simpleName}",
                matchedSelectorId = selector.id,
                elapsedMs = elapsedMsSince(startNs),
            )
        } finally {
            screenRgba?.release()
            screenGrayRaw?.release()
            screenProc?.release()
            refRgba?.release()
            refGrayRaw?.release()
            refProc?.release()
            if (!refBitmap.isRecycled) refBitmap.recycle()
        }
    }

    private fun runMultiScaleTemplateMatch(
        screenGray: Mat,
        templateGray: Mat,
        scaleToDisplayX: Float,
        scaleToDisplayY: Float,
        geometry: DisplayGeometry,
        foregroundPackage: String,
        selector: LearnedUiSelector,
        startNs: Long,
    ): LocalUiMatchResult {
        var bestScore = -1f
        var bestSecondScore = -1f
        var bestScale = 1.0f
        var bestBounds: PixelBounds? = null

        for (scale in TEMPLATE_SCALES) {
            val scaledW = (templateGray.cols() * scale).roundToInt()
            val scaledH = (templateGray.rows() * scale).roundToInt()
            if (scaledW < OpenCvMatchValidator.MIN_MATCH_EDGE_PX ||
                scaledH < OpenCvMatchValidator.MIN_MATCH_EDGE_PX ||
                scaledW >= screenGray.cols() - 2 ||
                scaledH >= screenGray.rows() - 2
            ) {
                continue
            }

            var scaledTemplate: Mat? = null
            var resultMat: Mat? = null
            try {
                scaledTemplate = if (abs(scale - 1.0f) < 0.01f) {
                    templateGray.clone()
                } else {
                    Mat().also { dst ->
                        Imgproc.resize(
                            templateGray,
                            dst,
                            Size(scaledW.toDouble(), scaledH.toDouble()),
                            0.0,
                            0.0,
                            if (scale < 1f) Imgproc.INTER_AREA else Imgproc.INTER_LINEAR,
                        )
                    }
                }

                resultMat = Mat(
                    screenGray.rows() - scaledTemplate.rows() + 1,
                    screenGray.cols() - scaledTemplate.cols() + 1,
                    CvType.CV_32FC1,
                )
                Imgproc.matchTemplate(screenGray, scaledTemplate, resultMat, Imgproc.TM_CCOEFF_NORMED)
                val firstPeak = Core.minMaxLoc(resultMat)
                val score = firstPeak.maxVal.toFloat()
                if (!score.isFinite() || score <= bestScore) continue

                // Suppress primary peak neighborhood to measure second-best distinct match for uniqueness check.
                val px = firstPeak.maxLoc.x.roundToInt()
                val py = firstPeak.maxLoc.y.roundToInt()
                val suppressHalfW = (scaledTemplate.cols() * 0.65f).roundToInt().coerceAtLeast(8)
                val suppressHalfH = (scaledTemplate.rows() * 0.65f).roundToInt().coerceAtLeast(8)
                val sx0 = (px - suppressHalfW).coerceIn(0, resultMat.cols() - 1)
                val sy0 = (py - suppressHalfH).coerceIn(0, resultMat.rows() - 1)
                val sx1 = (px + suppressHalfW).coerceIn(sx0 + 1, resultMat.cols())
                val sy1 = (py + suppressHalfH).coerceIn(sy0 + 1, resultMat.rows())
                val suppressRoi = resultMat.submat(sy0, sy1, sx0, sx1)
                try {
                    suppressRoi.setTo(Scalar(-1.0))
                } finally {
                    suppressRoi.release()
                }
                val secondPeak = Core.minMaxLoc(resultMat)
                val secondScore = secondPeak.maxVal.toFloat().coerceAtLeast(0f)

                val dispLeft = (px * scaleToDisplayX).roundToInt()
                val dispTop = (py * scaleToDisplayY).roundToInt()
                val dispRight = ((px + scaledTemplate.cols()) * scaleToDisplayX).roundToInt()
                val dispBottom = ((py + scaledTemplate.rows()) * scaleToDisplayY).roundToInt()

                bestScore = score
                bestSecondScore = secondScore
                bestScale = scale
                bestBounds = PixelBounds(dispLeft, dispTop, dispRight, dispBottom)
            } finally {
                scaledTemplate?.release()
                resultMat?.release()
            }
        }

        val candidateBounds = bestBounds ?: PixelBounds(0, 0, 0, 0)
        return OpenCvMatchValidator.validateTemplateMatch(
            bestScore = bestScore.coerceAtLeast(0f),
            secondBestScore = bestSecondScore.coerceAtLeast(0f),
            scale = bestScale,
            displayBounds = candidateBounds,
            geometry = geometry,
            expectedPackage = foregroundPackage,
            selectorPackage = selector.appPackage,
            selectorId = selector.id,
            elapsedMs = elapsedMsSince(startNs),
        )
    }

    private fun runOrbFeatureMatch(
        screenGray: Mat,
        templateGray: Mat,
        scaleToDisplayX: Float,
        scaleToDisplayY: Float,
        geometry: DisplayGeometry,
        foregroundPackage: String,
        selector: LearnedUiSelector,
        startNs: Long,
    ): LocalUiMatchResult {
        val kpTemplate = MatOfKeyPoint()
        val kpScreen = MatOfKeyPoint()
        val descTemplate = Mat()
        val descScreen = Mat()
        val knnMatches = ArrayList<MatOfDMatch>()
        var srcPts: MatOfPoint2f? = null
        var dstPts: MatOfPoint2f? = null
        var inlierMask: Mat? = null
        var homography: Mat? = null
        var templateCorners: MatOfPoint2f? = null
        var projectedCorners: MatOfPoint2f? = null

        try {
            val orb = ORB.create(500)
            orb.detectAndCompute(templateGray, Mat(), kpTemplate, descTemplate)
            orb.detectAndCompute(screenGray, Mat(), kpScreen, descScreen)

            if (descTemplate.empty() || descScreen.empty() ||
                descTemplate.rows() < OpenCvMatchValidator.ORB_MIN_INLIERS ||
                descScreen.rows() < OpenCvMatchValidator.ORB_MIN_INLIERS
            ) {
                return OpenCvMatchValidator.validateOrbMatch(
                    inlierCount = 0,
                    totalGoodMatches = 0,
                    projectedBounds = PixelBounds(0, 0, 0, 0),
                    expectedTemplateWidthPx = templateGray.cols() * scaleToDisplayX,
                    expectedTemplateHeightPx = templateGray.rows() * scaleToDisplayY,
                    geometry = geometry,
                    expectedPackage = foregroundPackage,
                    selectorPackage = selector.appPackage,
                    selectorId = selector.id,
                    elapsedMs = elapsedMsSince(startNs),
                )
            }

            val matcher = BFMatcher.create(Core.NORM_HAMMING, false)
            matcher.knnMatch(descTemplate, descScreen, knnMatches, 2)

            val templateKeypoints = kpTemplate.toArray()
            val screenKeypoints = kpScreen.toArray()
            val goodSrc = ArrayList<Point>()
            val goodDst = ArrayList<Point>()

            for (pair in knnMatches) {
                val arr = pair.toArray()
                if (arr.size >= 2 && arr[0].distance < 0.75f * arr[1].distance) {
                    val m = arr[0]
                    if (m.queryIdx in templateKeypoints.indices && m.trainIdx in screenKeypoints.indices) {
                        goodSrc.add(templateKeypoints[m.queryIdx].pt)
                        goodDst.add(screenKeypoints[m.trainIdx].pt)
                    }
                }
            }

            if (goodSrc.size < OpenCvMatchValidator.ORB_MIN_INLIERS) {
                return OpenCvMatchValidator.validateOrbMatch(
                    inlierCount = 0,
                    totalGoodMatches = goodSrc.size,
                    projectedBounds = PixelBounds(0, 0, 0, 0),
                    expectedTemplateWidthPx = templateGray.cols() * scaleToDisplayX,
                    expectedTemplateHeightPx = templateGray.rows() * scaleToDisplayY,
                    geometry = geometry,
                    expectedPackage = foregroundPackage,
                    selectorPackage = selector.appPackage,
                    selectorId = selector.id,
                    elapsedMs = elapsedMsSince(startNs),
                )
            }

            srcPts = MatOfPoint2f(*goodSrc.toTypedArray())
            dstPts = MatOfPoint2f(*goodDst.toTypedArray())
            inlierMask = Mat()
            homography = Calib3d.findHomography(srcPts, dstPts, Calib3d.RANSAC, 4.0, inlierMask)
            if (homography == null || homography.empty()) {
                return OpenCvMatchValidator.validateOrbMatch(
                    inlierCount = 0,
                    totalGoodMatches = goodSrc.size,
                    projectedBounds = PixelBounds(0, 0, 0, 0),
                    expectedTemplateWidthPx = templateGray.cols() * scaleToDisplayX,
                    expectedTemplateHeightPx = templateGray.rows() * scaleToDisplayY,
                    geometry = geometry,
                    expectedPackage = foregroundPackage,
                    selectorPackage = selector.appPackage,
                    selectorId = selector.id,
                    elapsedMs = elapsedMsSince(startNs),
                )
            }

            var inliers = 0
            val maskBytes = ByteArray(inlierMask.rows())
            if (maskBytes.isNotEmpty()) {
                inlierMask.get(0, 0, maskBytes)
                for (b in maskBytes) {
                    if (b.toInt() != 0) inliers++
                }
            }

            val w = templateGray.cols().toDouble()
            val h = templateGray.rows().toDouble()
            templateCorners = MatOfPoint2f(
                Point(0.0, 0.0),
                Point(w, 0.0),
                Point(w, h),
                Point(0.0, h),
            )
            projectedCorners = MatOfPoint2f()
            Core.perspectiveTransform(templateCorners, projectedCorners, homography)
            val pts = projectedCorners.toArray()
            if (pts.size != 4) {
                return OpenCvMatchValidator.validateOrbMatch(
                    inlierCount = 0,
                    totalGoodMatches = goodSrc.size,
                    projectedBounds = PixelBounds(0, 0, 0, 0),
                    expectedTemplateWidthPx = templateGray.cols() * scaleToDisplayX,
                    expectedTemplateHeightPx = templateGray.rows() * scaleToDisplayY,
                    geometry = geometry,
                    expectedPackage = foregroundPackage,
                    selectorPackage = selector.appPackage,
                    selectorId = selector.id,
                    elapsedMs = elapsedMsSince(startNs),
                )
            }

            val minX = pts.minOf { it.x } * scaleToDisplayX
            val minY = pts.minOf { it.y } * scaleToDisplayY
            val maxX = pts.maxOf { it.x } * scaleToDisplayX
            val maxY = pts.maxOf { it.y } * scaleToDisplayY

            return OpenCvMatchValidator.validateOrbMatch(
                inlierCount = inliers,
                totalGoodMatches = goodSrc.size,
                projectedBounds = PixelBounds(
                    left = minX.roundToInt(),
                    top = minY.roundToInt(),
                    right = maxX.roundToInt(),
                    bottom = maxY.roundToInt(),
                ),
                expectedTemplateWidthPx = templateGray.cols() * scaleToDisplayX,
                expectedTemplateHeightPx = templateGray.rows() * scaleToDisplayY,
                geometry = geometry,
                expectedPackage = foregroundPackage,
                selectorPackage = selector.appPackage,
                selectorId = selector.id,
                elapsedMs = elapsedMsSince(startNs),
            )
        } finally {
            kpTemplate.release()
            kpScreen.release()
            descTemplate.release()
            descScreen.release()
            knnMatches.forEach { it.release() }
            srcPts?.release()
            dstPts?.release()
            inlierMask?.release()
            homography?.release()
            templateCorners?.release()
            projectedCorners?.release()
        }
    }

    private fun applyClaheInPlace(grayMat: Mat) {
        val clahe = Imgproc.createCLAHE(2.0, Size(8.0, 8.0))
        val out = Mat()
        try {
            clahe.apply(grayMat, out)
            out.copyTo(grayMat)
        } finally {
            out.release()
        }
    }

    /**
     * Evaluates learned visual selectors on the shared [screenBitmap] and emits a normalized
     * [SourceObservationBatch] aligned to [frameVersion] for parallel [PerceptionFusionEngine] fusion.
     */
    fun matchSelectorsToObservations(
        screenBitmap: Bitmap,
        frameVersion: Long,
        selectors: List<LearnedUiSelector>,
        referenceFileProvider: (String?) -> File?,
        foregroundPackage: String,
        geometry: DisplayGeometry,
    ): SourceObservationBatch {
        val startNs = System.nanoTime()
        if (selectors.isEmpty()) {
            return SourceObservationBatch(
                source = PerceptionSource.OPENCV,
                status = ObservationStatus.NOT_DETECTED,
                frameVersion = frameVersion,
                elapsedMs = elapsedMsSince(startNs),
                detail = "No learned visual references to match.",
            )
        }
        if (!ensureInitialized()) {
            return SourceObservationBatch(
                source = PerceptionSource.OPENCV,
                status = ObservationStatus.UNSUPPORTED,
                frameVersion = frameVersion,
                elapsedMs = elapsedMsSince(startNs),
                detail = "OpenCV native library unavailable.",
            )
        }

        val observations = mutableListOf<PerceivedElementObservation>()
        val staleIds = mutableListOf<String>()
        val nowMs = System.currentTimeMillis()

        for (sel in selectors.take(3)) {
            val refFile = referenceFileProvider(sel.visualRefFileId)
            if (refFile == null) {
                staleIds.add(sel.id)
                continue
            }
            val match = matchLearnedVisualTarget(
                screenBitmap = screenBitmap,
                referenceFile = refFile,
                selector = sel,
                foregroundPackage = foregroundPackage,
                geometry = geometry,
            )
            if (match.verified && match.bounds != null && !match.isAmbiguous) {
                observations.add(
                    PerceivedElementObservation(
                        source = PerceptionSource.OPENCV,
                        frameVersion = frameVersion,
                        capturedAtMs = nowMs,
                        bounds = match.bounds,
                        text = sel.label ?: sel.targetQuery,
                        hintText = sel.hintText,
                        resourceId = sel.viewIdResourceName,
                        className = sel.className,
                        packageName = foregroundPackage,
                        clickable = true,
                        confidence = match.confidence,
                        matchedSelectorId = sel.id,
                        evidence = "opencv_${match.method.name.lowercase()}",
                    )
                )
            } else if (!match.isAmbiguous) {
                staleIds.add(sel.id)
            }
        }

        val elapsed = elapsedMsSince(startNs)
        return SourceObservationBatch(
            source = PerceptionSource.OPENCV,
            status = if (observations.isNotEmpty()) ObservationStatus.VERIFIED else ObservationStatus.NOT_DETECTED,
            frameVersion = frameVersion,
            capturedAtMs = nowMs,
            elements = observations,
            staleSelectorIds = staleIds,
            elapsedMs = elapsed,
            detail = "OpenCV matched ${observations.size}/${selectors.take(3).size} learned crops in ${elapsed}ms.",
        )
    }

    private fun elapsedMsSince(startNs: Long): Long {
        return ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
    }
}
