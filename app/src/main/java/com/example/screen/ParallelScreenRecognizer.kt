package com.example.screen

import android.graphics.Bitmap
import com.example.control.UiElementSnapshot
import java.util.Locale
import kotlin.math.abs

data class OcrTextElement(
    val text: String,
    val bounds: PixelBounds,
    val confidence: Float,
)

interface OcrTextExtractor {
    suspend fun extractElements(bitmap: Bitmap, displayGeometry: DisplayGeometry): List<OcrTextElement>
}

data class OcrCandidateMatch(
    val found: Boolean,
    val confidence: Float = 0f,
    val pixelX: Int = -1,
    val pixelY: Int = -1,
    val bounds: PixelBounds? = null,
    val matchedText: String? = null,
    val fromCache: Boolean = false,
)

data class AccessibilityCandidateMatch(
    val found: Boolean,
    val confidence: Float = 0f,
    val pixelX: Int = -1,
    val pixelY: Int = -1,
    val bounds: PixelBounds? = null,
    val matchedLabel: String? = null,
    val viewIdResourceName: String? = null,
    val className: String? = null,
    val canNativeClick: Boolean = false,
)

enum class WinnerSelectionReason {
    BOTH_BELOW_THRESHOLD_ESCALATE_GEMINI,
    ACCESSIBILITY_WINS_ABOVE_THRESHOLD,
    OCR_WINS_ABOVE_THRESHOLD,
    ACCESSIBILITY_ONLY_VALID,
    OCR_ONLY_VALID,
    NONE,
}

data class ParallelSelectionResult(
    val verified: Boolean,
    val requiresGeminiFallback: Boolean,
    val resolvedLevel: RecognitionLevel,
    val confidence: Float,
    val pixelX: Int,
    val pixelY: Int,
    val matchedLabel: String?,
    val selectionReason: WinnerSelectionReason,
    val ocrCandidate: OcrCandidateMatch? = null,
    val accessibilityCandidate: AccessibilityCandidateMatch? = null,
)

object ParallelConfidenceSelector {
    const val MIN_CONFIDENCE_THRESHOLD = 0.30f

    fun selectWinner(
        acc: AccessibilityCandidateMatch,
        ocr: OcrCandidateMatch,
        threshold: Float = MIN_CONFIDENCE_THRESHOLD,
    ): ParallelSelectionResult {
        val accValid = acc.found && acc.confidence >= threshold
        val ocrValid = ocr.found && ocr.confidence >= threshold

        if (!accValid && !ocrValid) {
            return ParallelSelectionResult(
                verified = false,
                requiresGeminiFallback = true,
                resolvedLevel = RecognitionLevel.NONE,
                confidence = maxOf(acc.confidence, ocr.confidence),
                pixelX = -1,
                pixelY = -1,
                matchedLabel = null,
                selectionReason = WinnerSelectionReason.BOTH_BELOW_THRESHOLD_ESCALATE_GEMINI,
                ocrCandidate = ocr,
                accessibilityCandidate = acc,
            )
        }

        if (accValid && ocrValid) {
            // No score fusion: compare independent confidences and pick the higher one
            if (ocr.confidence >= acc.confidence) {
                return ParallelSelectionResult(
                    verified = true,
                    requiresGeminiFallback = false,
                    resolvedLevel = RecognitionLevel.LEVEL_1_OCR,
                    confidence = ocr.confidence,
                    pixelX = ocr.pixelX,
                    pixelY = ocr.pixelY,
                    matchedLabel = ocr.matchedText,
                    selectionReason = WinnerSelectionReason.OCR_WINS_ABOVE_THRESHOLD,
                    ocrCandidate = ocr,
                    accessibilityCandidate = acc,
                )
            } else {
                return ParallelSelectionResult(
                    verified = true,
                    requiresGeminiFallback = false,
                    resolvedLevel = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                    confidence = acc.confidence,
                    pixelX = acc.pixelX,
                    pixelY = acc.pixelY,
                    matchedLabel = acc.matchedLabel,
                    selectionReason = WinnerSelectionReason.ACCESSIBILITY_WINS_ABOVE_THRESHOLD,
                    ocrCandidate = ocr,
                    accessibilityCandidate = acc,
                )
            }
        }

        if (accValid) {
            return ParallelSelectionResult(
                verified = true,
                requiresGeminiFallback = false,
                resolvedLevel = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                confidence = acc.confidence,
                pixelX = acc.pixelX,
                pixelY = acc.pixelY,
                matchedLabel = acc.matchedLabel,
                selectionReason = WinnerSelectionReason.ACCESSIBILITY_ONLY_VALID,
                ocrCandidate = ocr,
                accessibilityCandidate = acc,
            )
        }

        return ParallelSelectionResult(
            verified = true,
            requiresGeminiFallback = false,
            resolvedLevel = RecognitionLevel.LEVEL_1_OCR,
            confidence = ocr.confidence,
            pixelX = ocr.pixelX,
            pixelY = ocr.pixelY,
            matchedLabel = ocr.matchedText,
            selectionReason = WinnerSelectionReason.OCR_ONLY_VALID,
            ocrCandidate = ocr,
            accessibilityCandidate = acc,
        )
    }
}

class ScreenVersionTracker {
    private var version: Long = 1L

    @Synchronized
    fun currentVersion(): Long = version

    @Synchronized
    fun onScrollOccurred(): Long {
        version++
        return version
    }

    @Synchronized
    fun onScreenNavigation(): Long {
        version++
        return version
    }
}

class ParallelScreenRecognizer(
    private val ocrExtractor: OcrTextExtractor? = null,
) {
    val versionTracker = ScreenVersionTracker()
    private val ocrCache = mutableMapOf<String, List<OcrTextElement>>()
    private var lastOcrVersion = -1L

    suspend fun recognizeTargetParallel(
        targetQuery: String,
        packageName: String,
        geometry: DisplayGeometry,
        layoutDigest: Int,
        fetchAccessibilityElements: () -> List<UiElementSnapshot>,
        fetchScreenBitmap: () -> Bitmap?,
        geminiVisionFallback: suspend (localFailureContext: String) -> HierarchicalRecognitionOutcome = {
            HierarchicalRecognitionOutcome(false, RecognitionLevel.NONE, reason = "Gemini fallback unavailable")
        },
    ): HierarchicalRecognitionOutcome {
        val currentVer = versionTracker.currentVersion()
        val queryLower = targetQuery.trim().lowercase(Locale.US)

        // 1. Independent Accessibility scan
        val a11yElements = fetchAccessibilityElements()
        val bestA11y = matchAccessibilityElement(queryLower, a11yElements)

        // 2. Independent OCR scan (cached per screen version)
        val isCached = (lastOcrVersion == currentVer && ocrCache.containsKey(packageName))
        val ocrElements = if (ocrExtractor != null) {
            if (isCached) {
                ocrCache[packageName] ?: emptyList()
            } else {
                val bmp = fetchScreenBitmap()
                val extracted = if (bmp != null) ocrExtractor.extractElements(bmp, geometry) else emptyList()
                ocrCache[packageName] = extracted
                lastOcrVersion = currentVer
                extracted
            }
        } else {
            emptyList()
        }
        val bestOcr = matchOcrElement(queryLower, ocrElements)
        val ocrCandidateForCache = bestOcr.copy(fromCache = isCached)

        val selection = ParallelConfidenceSelector.selectWinner(bestA11y, ocrCandidateForCache)

        if (selection.verified) {
            val bounds = selection.accessibilityCandidate?.let {
                if (it.bounds != null) it.bounds else PixelBounds(it.pixelX - 40, it.pixelY - 20, it.pixelX + 40, it.pixelY + 20)
            } ?: selection.ocrCandidate?.bounds

            return HierarchicalRecognitionOutcome(
                verified = true,
                resolvedLevel = selection.resolvedLevel,
                pixelX = selection.pixelX,
                pixelY = selection.pixelY,
                bounds = bounds,
                matchedLabel = selection.matchedLabel,
                confidence = selection.confidence,
                reason = "Parallel selection reasoned: ${selection.selectionReason}",
                ocrCandidate = selection.ocrCandidate,
            )
        }

        // 3. Fallback to Gemini Vision if neither met threshold
        return geminiVisionFallback("Parallel local recognition failed (confidence < 0.30f in both Accessibility and OCR)")
    }

    private fun matchAccessibilityElement(query: String, elements: List<UiElementSnapshot>): AccessibilityCandidateMatch {
        var best: UiElementSnapshot? = null
        var bestScore = 0f

        for (el in elements) {
            val label = (el.text ?: el.contentDescription ?: el.viewIdResourceName ?: "").lowercase(Locale.US)
            val score = when {
                label == query -> 0.95f
                label.contains(query) -> 0.85f
                else -> 0f
            }
            if (score > bestScore) {
                bestScore = score
                best = el
            }
        }

        if (best != null && bestScore > 0f) {
            val cx = (best.left + best.right) / 2
            val cy = (best.top + best.bottom) / 2
            return AccessibilityCandidateMatch(
                found = true,
                confidence = bestScore,
                pixelX = cx,
                pixelY = cy,
                bounds = PixelBounds(best.left, best.top, best.right, best.bottom),
                matchedLabel = best.text ?: best.contentDescription ?: best.viewIdResourceName,
                viewIdResourceName = best.viewIdResourceName,
                className = best.className,
                canNativeClick = best.canNativeClick,
            )
        }
        return AccessibilityCandidateMatch(found = false)
    }

    private fun matchOcrElement(query: String, elements: List<OcrTextElement>): OcrCandidateMatch {
        var best: OcrTextElement? = null
        var bestScore = 0f

        for (el in elements) {
            val textLower = el.text.lowercase(Locale.US)
            val score = when {
                textLower == query -> maxOf(el.confidence, 0.90f)
                textLower.contains(query) -> maxOf(el.confidence * 0.9f, 0.75f)
                else -> 0f
            }
            if (score > bestScore) {
                bestScore = score
                best = el
            }
        }

        if (best != null && bestScore > 0f) {
            val cx = (best.bounds.left + best.bounds.right) / 2
            val cy = (best.bounds.top + best.bounds.bottom) / 2
            return OcrCandidateMatch(
                found = true,
                confidence = bestScore,
                pixelX = cx,
                pixelY = cy,
                bounds = best.bounds,
                matchedText = best.text,
            )
        }
        return OcrCandidateMatch(found = false)
    }
}
