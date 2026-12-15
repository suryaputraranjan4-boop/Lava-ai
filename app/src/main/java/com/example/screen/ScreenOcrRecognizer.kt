package com.example.screen

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private const val OCR_TAG = "ScreenOcrRecognizer"

/**
 * Pure-Kotlin representation of an OCR-detected text element/line in screenshot pixel space.
 */
data class OcrTextCandidate(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isWordElement: Boolean = false,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Long get() = width.toLong() * height.toLong()
}

/**
 * Result of matching a target query against on-device OCR candidates,
 * mapped cleanly to physical Android display coordinates via [PrecisionCoordinateMapper].
 */
data class OcrMatchResult(
    val verified: Boolean,
    val isAmbiguous: Boolean = false,
    val pixelX: Int = -1,
    val pixelY: Int = -1,
    val bounds: PixelBounds? = null,
    val matchedText: String? = null,
    val confidence: Float = 0f,
    val reason: String = "",
)

/**
 * Pure-Kotlin Screen OCR target matcher & coordinate mapper.
 * Runs 100% deterministically on the JVM (unit-testable without Android dependencies)
 * and maps screenshot-space bounding boxes into physical display pixels without drift.
 */
object ScreenOcrMatcher {
    const val MIN_VERIFIED_OCR_CONFIDENCE = 0.72f
    private const val MIN_SCORE_TO_CONSIDER = 68
    private const val AMBIGUITY_SCORE_MARGIN = 10

    fun matchTarget(
        targetQuery: String,
        candidates: List<OcrTextCandidate>,
        screenshotWidth: Int,
        screenshotHeight: Int,
        geometry: DisplayGeometry,
    ): OcrMatchResult {
        val normalizedQuery = normalizeText(targetQuery)
        if (normalizedQuery.isEmpty() || candidates.isEmpty()) {
            return OcrMatchResult(
                verified = false,
                reason = "No readable OCR text found on screen.",
            )
        }
        if (screenshotWidth <= 0 || screenshotHeight <= 0 || geometry.widthPx <= 0 || geometry.heightPx <= 0) {
            return OcrMatchResult(
                verified = false,
                reason = "Invalid screenshot or display geometry for OCR mapping.",
            )
        }

        val queryTokens = normalizedQuery.split(' ').filter { it.isNotEmpty() }
        val scored = candidates.mapNotNull { cand ->
            if (cand.width < 4 || cand.height < 4) return@mapNotNull null
            // Reject giant full-screen text blocks (only tap tight lines/words).
            if (cand.width > screenshotWidth * 0.90f && cand.height > screenshotHeight * 0.25f) {
                return@mapNotNull null
            }
            val score = scoreCandidate(normalizedQuery, queryTokens, cand)
            if (score < MIN_SCORE_TO_CONSIDER) return@mapNotNull null
            cand to score
        }.sortedWith(
            compareByDescending<Pair<OcrTextCandidate, Int>> { it.second }
                .thenBy { it.first.area }
        )

        if (scored.isEmpty()) {
            return OcrMatchResult(
                verified = false,
                reason = "OCR did not find text matching \"$targetQuery\" on current screen.",
            )
        }

        val best = scored.first()
        val distinctSecond = scored.drop(1).firstOrNull { (other, _) ->
            !overlapsSignificantly(best.first, other)
        }
        if (distinctSecond != null && (best.second - distinctSecond.second) <= AMBIGUITY_SCORE_MARGIN) {
            return OcrMatchResult(
                verified = false,
                isAmbiguous = true,
                confidence = scoreToConfidence(best.second),
                reason = "OCR found multiple similar matches for \"$targetQuery\" (\"${best.first.text}\", \"${distinctSecond.first.text}\"); escalating to visual disambiguation.",
            )
        }

        val confidence = scoreToConfidence(best.second)
        if (confidence < MIN_VERIFIED_OCR_CONFIDENCE) {
            return OcrMatchResult(
                verified = false,
                confidence = confidence,
                matchedText = best.first.text,
                reason = "OCR match \"${best.first.text}\" had low confidence (${String.format(Locale.US, "%.2f", confidence)}).",
            )
        }

        // Map exact screenshot pixel box -> physical Android display pixels using PrecisionCoordinateMapper.
        val tl = PrecisionCoordinateMapper.mapScreenshotPoint(
            screenshotX = best.first.left.toFloat(),
            screenshotY = best.first.top.toFloat(),
            screenshotWidth = screenshotWidth,
            screenshotHeight = screenshotHeight,
            geometry = geometry,
        )
        val br = PrecisionCoordinateMapper.mapScreenshotPoint(
            screenshotX = best.first.right.toFloat(),
            screenshotY = best.first.bottom.toFloat(),
            screenshotWidth = screenshotWidth,
            screenshotHeight = screenshotHeight,
            geometry = geometry,
        )
        if (tl == null || br == null) {
            return OcrMatchResult(
                verified = false,
                reason = "Failed to map OCR bounds onto display geometry.",
            )
        }

        val maxX = (geometry.widthPx - 1).coerceAtLeast(0)
        val maxY = (geometry.heightPx - 1).coerceAtLeast(0)
        val left = min(tl.pixelX, br.pixelX).coerceIn(0, maxX)
        val top = min(tl.pixelY, br.pixelY).coerceIn(0, maxY)
        val right = max(tl.pixelX, br.pixelX).coerceIn(left, maxX)
        val bottom = max(tl.pixelY, br.pixelY).coerceIn(top, maxY)
        if (right <= left || bottom <= top) {
            return OcrMatchResult(
                verified = false,
                reason = "OCR target collapsed to zero-area display bounds.",
            )
        }

        val displayBounds = PixelBounds(left, top, right, bottom)
        return OcrMatchResult(
            verified = true,
            pixelX = displayBounds.centerX,
            pixelY = displayBounds.centerY,
            bounds = displayBounds,
            matchedText = best.first.text.trim(),
            confidence = confidence,
            reason = "On-device Screen OCR matched \"${best.first.text.trim()}\" (confidence=${String.format(Locale.US, "%.2f", confidence)}).",
        )
    }

    internal fun scoreCandidate(
        normalizedQuery: String,
        queryTokens: List<String>,
        cand: OcrTextCandidate,
    ): Int {
        val text = normalizeText(cand.text)
        if (text.isEmpty()) return 0

        var score = when {
            text == normalizedQuery -> 125
            Regex("\\b${Regex.escape(normalizedQuery)}\\b").containsMatchIn(text) -> {
                // Penalize very long sentences that happen to include a short query word.
                val extraLen = (text.length - normalizedQuery.length).coerceAtLeast(0)
                (108 - (extraLen / 2).coerceAtMost(30)).coerceAtLeast(75)
            }
            normalizedQuery.length >= 3 && text.startsWith(normalizedQuery) -> 88
            normalizedQuery.length >= 3 && text.contains(normalizedQuery) && text.length <= normalizedQuery.length + 18 -> 76
            else -> 0
        }

        // Multi-word token overlap & typo resilience (OCR often misreads 1 character like l/I or 0/O).
        if (score == 0 && queryTokens.size >= 2) {
            val candTokens = text.split(' ').filter { it.isNotEmpty() }
            if (candTokens.isNotEmpty()) {
                val matchedCount = queryTokens.count { qt ->
                    candTokens.any { ct -> ct == qt || (qt.length >= 4 && editDistanceAtMostOne(qt, ct)) }
                }
                val ratio = matchedCount.toFloat() / queryTokens.size.toFloat()
                if (ratio >= 0.85f && candTokens.size <= queryTokens.size + 3) {
                    score = 94
                } else if (ratio >= 0.65f && candTokens.size <= queryTokens.size + 2) {
                    score = 74
                }
            }
        } else if (score == 0 && normalizedQuery.length >= 4 && abs(text.length - normalizedQuery.length) <= 1) {
            if (editDistanceAtMostOne(normalizedQuery, text)) {
                score = 86
            }
        }

        if (score == 0) return 0

        // Prefer compact word/line matches over oversized text spans.
        if (cand.isWordElement && queryTokens.size == 1) {
            score += 6
        }
        return score
    }

    private fun scoreToConfidence(score: Int): Float {
        return when {
            score >= 120 -> 0.94f
            score >= 105 -> 0.88f
            score >= 92 -> 0.82f
            score >= 82 -> 0.76f
            score >= 72 -> 0.72f
            else -> 0.60f
        }
    }

    private fun normalizeText(raw: String): String {
        return raw.trim()
            .lowercase(Locale.US)
            .replace(Regex("[^\\p{L}\\p{N}\\s+._-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun editDistanceAtMostOne(a: String, b: String): Boolean {
        val lenDiff = abs(a.length - b.length)
        if (lenDiff > 1) return false
        var i = 0
        var j = 0
        var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) {
                i++
                j++
            } else {
                edits++
                if (edits > 1) return false
                when {
                    a.length > b.length -> i++
                    b.length > a.length -> j++
                    else -> {
                        i++
                        j++
                    }
                }
            }
        }
        if (i < a.length || j < b.length) edits++
        return edits <= 1
    }

    private fun overlapsSignificantly(a: OcrTextCandidate, b: OcrTextCandidate): Boolean {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        if (interRight <= interLeft || interBottom <= interTop) return false
        val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
        val smaller = min(a.area, b.area).coerceAtLeast(1L)
        return (interArea.toFloat() / smaller.toFloat()) >= 0.45f
    }
}

/**
 * Fast on-device Screen OCR reader backed by ML Kit Latin Text Recognition.
 * Runs completely locally on the live MediaProjection [Bitmap] (~100-250ms) so WebViews,
 * Flutter/React Native canvases, games, and unlabeled buttons can be tapped accurately
 * before ever spending latency or tokens on a Gemini Vision API call.
 */
object ScreenOcrRecognizer {
    private const val OCR_TIMEOUT_MS = 900L

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun findTargetOnScreen(
        bitmap: Bitmap,
        targetQuery: String,
        geometry: DisplayGeometry,
    ): OcrMatchResult = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return@withContext OcrMatchResult(
                verified = false,
                reason = "Screen bitmap unavailable for OCR.",
            )
        }
        val recognized: Text = withTimeoutOrNull(OCR_TIMEOUT_MS) {
            recognizeBitmap(bitmap)
        } ?: return@withContext OcrMatchResult(
            verified = false,
            reason = "On-device Screen OCR timed out.",
        )

        val candidates = ArrayList<OcrTextCandidate>(64)
        for (block in recognized.textBlocks) {
            for (line in block.lines) {
                val lineBox: Rect = line.boundingBox ?: continue
                if (line.text.isNotBlank()) {
                    candidates.add(
                        OcrTextCandidate(
                            text = line.text,
                            left = lineBox.left,
                            top = lineBox.top,
                            right = lineBox.right,
                            bottom = lineBox.bottom,
                            isWordElement = false,
                        )
                    )
                }
                for (elem in line.elements) {
                    val elemBox: Rect = elem.boundingBox ?: continue
                    if (elem.text.isNotBlank()) {
                        candidates.add(
                            OcrTextCandidate(
                                text = elem.text,
                                left = elemBox.left,
                                top = elemBox.top,
                                right = elemBox.right,
                                bottom = elemBox.bottom,
                                isWordElement = true,
                            )
                        )
                    }
                }
            }
        }

        ScreenOcrMatcher.matchTarget(
            targetQuery = targetQuery,
            candidates = candidates,
            screenshotWidth = bitmap.width,
            screenshotHeight = bitmap.height,
            geometry = geometry,
        )
    }

    /**
     * Runs ML Kit OCR once on the shared MediaProjection [bitmap] and publishes all readable
     * screen text bounding boxes mapped into display coordinates as a [SourceObservationBatch]
     * aligned to [frameVersion] for parallel [PerceptionFusionEngine] fusion.
     */
    suspend fun extractScreenObservations(
        bitmap: Bitmap,
        frameVersion: Long,
        geometry: DisplayGeometry,
    ): SourceObservationBatch = withContext(Dispatchers.Default) {
        val startNs = System.nanoTime()
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return@withContext SourceObservationBatch(
                source = PerceptionSource.OCR,
                status = ObservationStatus.DETECTION_FAILED,
                frameVersion = frameVersion,
                elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L),
                detail = "Shared bitmap unavailable for OCR.",
            )
        }
        val recognized: Text = withTimeoutOrNull(OCR_TIMEOUT_MS) {
            recognizeBitmap(bitmap)
        } ?: return@withContext SourceObservationBatch(
            source = PerceptionSource.OCR,
            status = ObservationStatus.DETECTION_FAILED,
            frameVersion = frameVersion,
            elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L),
            detail = "On-device OCR timed out.",
        )

        val observations = ArrayList<PerceivedElementObservation>(48)
        val maxX = (geometry.widthPx - 1).coerceAtLeast(0)
        val maxY = (geometry.heightPx - 1).coerceAtLeast(0)
        val nowMs = System.currentTimeMillis()

        fun mapBox(box: Rect): PixelBounds? {
            if (box.width() < 4 || box.height() < 4) return null
            if (box.width() > bitmap.width * 0.90f && box.height() > bitmap.height * 0.25f) return null
            val tl = PrecisionCoordinateMapper.mapScreenshotPoint(
                screenshotX = box.left.toFloat(),
                screenshotY = box.top.toFloat(),
                screenshotWidth = bitmap.width,
                screenshotHeight = bitmap.height,
                geometry = geometry,
            ) ?: return null
            val br = PrecisionCoordinateMapper.mapScreenshotPoint(
                screenshotX = box.right.toFloat(),
                screenshotY = box.bottom.toFloat(),
                screenshotWidth = bitmap.width,
                screenshotHeight = bitmap.height,
                geometry = geometry,
            ) ?: return null
            val left = min(tl.pixelX, br.pixelX).coerceIn(0, maxX)
            val top = min(tl.pixelY, br.pixelY).coerceIn(0, maxY)
            val right = max(tl.pixelX, br.pixelX).coerceIn(left, maxX)
            val bottom = max(tl.pixelY, br.pixelY).coerceIn(top, maxY)
            if (right <= left || bottom <= top) return null
            return PixelBounds(left, top, right, bottom)
        }

        for (block in recognized.textBlocks) {
            for (line in block.lines) {
                val lineText = line.text.trim()
                val lineBox = line.boundingBox?.let { mapBox(it) }
                if (lineText.isNotEmpty() && lineBox != null) {
                    observations.add(
                        PerceivedElementObservation(
                            source = PerceptionSource.OCR,
                            frameVersion = frameVersion,
                            capturedAtMs = nowMs,
                            bounds = lineBox,
                            text = lineText,
                            confidence = 0.86f,
                            evidence = "ocr_line",
                        )
                    )
                }
                if (line.elements.size > 1) {
                    for (elem in line.elements) {
                        val wordText = elem.text.trim()
                        val wordBox = elem.boundingBox?.let { mapBox(it) }
                        if (wordText.length >= 2 && wordBox != null) {
                            observations.add(
                                PerceivedElementObservation(
                                    source = PerceptionSource.OCR,
                                    frameVersion = frameVersion,
                                    capturedAtMs = nowMs,
                                    bounds = wordBox,
                                    text = wordText,
                                    confidence = 0.84f,
                                    evidence = "ocr_word",
                                )
                            )
                        }
                    }
                }
            }
        }

        val elapsed = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        SourceObservationBatch(
            source = PerceptionSource.OCR,
            status = if (observations.isNotEmpty()) ObservationStatus.VERIFIED else ObservationStatus.NOT_DETECTED,
            frameVersion = frameVersion,
            capturedAtMs = nowMs,
            elements = observations,
            elapsedMs = elapsed,
            detail = "OCR extracted ${observations.size} text regions in ${elapsed}ms.",
        )
    }

    private suspend fun recognizeBitmap(bitmap: Bitmap): Text? {
        return suspendCancellableCoroutine { cont ->
            try {
                val image = InputImage.fromBitmap(bitmap, 0)
                recognizer.process(image)
                    .addOnSuccessListener { result ->
                        if (cont.isActive) cont.resume(result)
                    }
                    .addOnFailureListener { e ->
                        Log.w(OCR_TAG, "ML Kit OCR failed: ${e.message}")
                        if (cont.isActive) cont.resume(null)
                    }
            } catch (e: Exception) {
                Log.w(OCR_TAG, "ML Kit OCR exception: ${e.message}")
                if (cont.isActive) cont.resume(null)
            }
        }
    }
}
