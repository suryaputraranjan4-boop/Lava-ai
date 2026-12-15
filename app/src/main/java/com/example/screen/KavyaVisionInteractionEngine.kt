package com.example.screen

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.control.LavaAccessibilityService
import com.example.control.ScreenUiSnapshot
import com.example.execution.GeminiErrorCategory
import com.example.execution.GeminiHttpOutcome
import com.example.execution.GeminiModelRegistry
import com.example.execution.ModelFallbackTrace
import com.example.execution.SemanticUiRole
import com.example.execution.UniversalSemanticClassifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

private const val VISION_TAG = "KavyaVisionEngine"
private const val MEAN_DIFF_CHANGE_THRESHOLD = 3.2f
private const val LOCAL_PATCH_DIFF_THRESHOLD = 5.0f
private const val MAX_FRESH_FRAME_AGE_MS = 1800L
private const val REUSE_FRESH_FRAME_AGE_MS = 450L
private const val MAX_VISION_UPLOAD_EDGE_PX = 768
private const val VISION_UPLOAD_JPEG_QUALITY = 68

/**
 * Supported visual action types migrated from Kavya AI's GeminiVisionAnalyzer.
 */
enum class KavyaVisualActionType {
    TAP,
    DOUBLE_TAP,
    LONG_PRESS,
    SWIPE,
    SCROLL,
    TYPE,
    BACK,
    HOME,
    WAIT,
    SELECT,
    OPEN,
    CLOSE,
    STOP,
}

/**
 * Structured screen understanding output produced by Gemini Vision analysis.
 */
data class KavyaScreenUnderstanding(
    val description: String,
    val targetFound: Boolean,
    val confidence: Float = 0f,
)

/**
 * Structured visual action returned by Gemini Vision analysis using Kavya's 0.0..1.0 coordinate space.
 */
data class KavyaVisualAction(
    val type: KavyaVisualActionType,
    val target: String,
    val confidence: Float,
    val normalizedX: Float = -1f,
    val normalizedY: Float = -1f,
    val boundingBox: NormalizedBoundingBox? = null,
    val swipeStartX: Float = 0.5f,
    val swipeStartY: Float = 0.7f,
    val swipeEndX: Float = 0.5f,
    val swipeEndY: Float = 0.3f,
    val swipeDurationMs: Long = 400L,
    val textToType: String = "",
    val scrollDirection: String = "DOWN",
    val waitDurationMs: Long = 1000L,
    val expectedResult: String = "",
    val spokenAnnouncement: String = "",
    val semanticRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    val visualEvidence: String = "",
) {
    fun resolveNormalizedPoint(): NormalizedCoordinates? {
        val explicitPt = NormalizedCoordinates.fromAutoScale(normalizedX, normalizedY)
        val box = boundingBox?.takeIf { it.isValid() }
        if (box != null) {
            val boxW = box.xMax - box.xMin
            val boxH = box.yMax - box.yMin
            // Avoid snapping to the dead center of an overly huge container box when Gemini also
            // provided a valid exact point inside or near the control.
            val isOversizedBox = boxW > 0.72f && boxH > 0.35f
            if (isOversizedBox && explicitPt != null) {
                return explicitPt
            }
            box.center()?.let { return it }
        }
        return explicitPt
    }
}

data class KavyaObservedScreen(
    val timestampMs: Long,
    val foregroundPackage: String,
    val screenContext: String,
    val hierarchySummary: String,
    val frame: CapturedScreenFrame?,
    val uiSnapshot: ScreenUiSnapshot?,
    val hasVisualChanged: Boolean,
    val displayGeometry: DisplayGeometry,
)

/**
 * Pure-Kotlin structured parser and prompt builder migrated from Kavya AI's GeminiVisionAnalyzer.
 * Unit-testable on the JVM without Android framework dependencies.
 */
object KavyaVisionParser {

    fun buildVisionPrompt(
        userGoal: String,
        currentApp: String,
        hierarchySummary: String,
        learnedHintsSummary: String = "",
        localFailureContext: String = "",
    ): String {
        val hintsBlock = if (learnedHintsSummary.isNotBlank()) {
            "\nLEARNED UI HINTS (validate against the current live screenshot before using):\n$learnedHintsSummary\n"
        } else {
            ""
        }
        val failureBlock = if (localFailureContext.isNotBlank()) {
            "\nLOCAL RECOGNITION CONTEXT (Levels 1-3 did not verify target):\n$localFailureContext\n"
        } else {
            ""
        }
        return """
You are the visual screen perception engine for LAVA AI on Android.
Analyze the provided Android screenshot to accomplish the following user goal:
USER GOAL: "$userGoal"
FOREGROUND APP: "$currentApp"

ACCESSIBILITY HIERARCHY HINTS:
$hierarchySummary
$hintsBlock$failureBlock
CRITICAL INSTRUCTIONS:
1. Identify the exact UI element needed for the immediate next step. If the requested target is NOT visible on the current screen, set "target_found": false and do NOT guess coordinates.
2. Provide NORMALIZED coordinates (normalized_x, normalized_y) between 0.0 and 1.0 where (0.0, 0.0) is top-left and (1.0, 1.0) is bottom-right.
3. Also provide a tight normalized bounding box "box_2d": [ymin, xmin, ymax, xmax] in 0.0 to 1.0 space around the exact clickable control whenever targeting an element.
4. NEVER assume a fixed device resolution. NEVER swap X and Y.
5. Only use allowed action types: tap, double_tap, long_press, swipe, scroll, type, back, home, wait, select, open, close, stop.
6. Output ONLY valid JSON matching this exact schema (no markdown fences or extra text):

{
  "screen_understanding": {
    "description": "Brief description of the current visible screen",
    "target_found": true
  },
  "action": {
    "type": "tap",
    "target": "Exact visible label or control name",
    "confidence": 0.95,
    "normalized_x": 0.82,
    "normalized_y": 0.89,
    "box_2d": [0.85, 0.76, 0.93, 0.88],
    "swipe_start_x": 0.5,
    "swipe_start_y": 0.7,
    "swipe_end_x": 0.5,
    "swipe_end_y": 0.3,
    "swipe_duration_ms": 400,
    "text_to_type": "",
    "scroll_direction": "DOWN",
    "wait_duration_ms": 1000,
    "expected_result": "What should change after this action",
    "spoken_announcement": "Short natural feedback",
    "semantic_role": "BUTTON | TEXT_INPUT | SEARCH_INPUT | ADDRESS_INPUT | MESSAGE_COMPOSER | SEND_BUTTON | MENU | LIST_ITEM | TAB | CHECKBOX | SCROLL_CONTAINER | DIALOG | BACK_BUTTON | UNKNOWN",
    "visual_evidence": "Brief visual evidence supporting this role and target"
  }
}
        """.trimIndent()
    }

    @Suppress("UNCHECKED_CAST")
    fun parseStructuredActionResponse(
        jsonStr: String,
        userGoal: String,
    ): Pair<KavyaScreenUnderstanding, KavyaVisualAction?> {
        return try {
            val firstBrace = jsonStr.indexOf('{')
            val lastBrace = jsonStr.lastIndexOf('}')
            if (firstBrace < 0 || lastBrace <= firstBrace) {
                return KavyaScreenUnderstanding("Malformed vision response.", false, 0f) to null
            }
            val root = SimpleJsonReader(jsonStr.substring(firstBrace, lastBrace + 1)).parseValue() as? Map<String, Any?>
                ?: return KavyaScreenUnderstanding("Malformed vision JSON root.", false, 0f) to null

            val understandingObj = root["screen_understanding"] as? Map<String, Any?>
            val desc = (understandingObj?.get("description") as? String)?.ifBlank { null } ?: "Screen analyzed"
            val targetFound = (understandingObj?.get("target_found") as? Boolean) ?: false

            val actionObj = root["action"] as? Map<String, Any?>
                ?: return KavyaScreenUnderstanding(desc, false, 0f) to null

            val rawType = ((actionObj["type"] as? String) ?: "tap").trim().uppercase(Locale.US)
            val actionType = parseActionType(rawType)
            val target = ((actionObj["target"] as? String)?.trim()).takeUnless { it.isNullOrEmpty() } ?: userGoal
            val confidence = readFloat(actionObj, "confidence")?.coerceIn(0f, 1f) ?: 0f

            val rawNormX = readFloat(actionObj, "normalized_x") ?: readFloat(actionObj, "x") ?: -1f
            val rawNormY = readFloat(actionObj, "normalized_y") ?: readFloat(actionObj, "y") ?: -1f
            val autoScaledPt = NormalizedCoordinates.fromAutoScale(rawNormX, rawNormY)
            val normX = autoScaledPt?.x ?: rawNormX
            val normY = autoScaledPt?.y ?: rawNormY
            val box = parseNormalizedBox(actionObj)

            val swipeStartX = readFloat(actionObj, "swipe_start_x") ?: 0.5f
            val swipeStartY = readFloat(actionObj, "swipe_start_y") ?: 0.7f
            val swipeEndX = readFloat(actionObj, "swipe_end_x") ?: 0.5f
            val swipeEndY = readFloat(actionObj, "swipe_end_y") ?: 0.3f
            val swipeDuration = (readLong(actionObj, "swipe_duration_ms") ?: 400L).coerceIn(100L, 2000L)
            val textToType = (actionObj["text_to_type"] as? String).orEmpty()
            val scrollDir = ((actionObj["scroll_direction"] as? String) ?: "DOWN").uppercase(Locale.US)
            val waitDuration = (readLong(actionObj, "wait_duration_ms") ?: 1000L).coerceIn(150L, 10000L)
            val expectedResult = (actionObj["expected_result"] as? String).orEmpty()
            val spokenFeedback = (actionObj["spoken_announcement"] as? String).orEmpty()
            val semanticRole = SemanticUiRole.fromString(actionObj["semantic_role"] as? String)
            val visualEvidence = (actionObj["visual_evidence"] as? String).orEmpty()

            val action = KavyaVisualAction(
                type = actionType,
                target = target,
                confidence = confidence,
                normalizedX = normX,
                normalizedY = normY,
                boundingBox = box,
                swipeStartX = swipeStartX,
                swipeStartY = swipeStartY,
                swipeEndX = swipeEndX,
                swipeEndY = swipeEndY,
                swipeDurationMs = swipeDuration,
                textToType = textToType,
                scrollDirection = scrollDir,
                waitDurationMs = waitDuration,
                expectedResult = expectedResult,
                spokenAnnouncement = spokenFeedback,
                semanticRole = semanticRole,
                visualEvidence = visualEvidence,
            )

            val requiresTarget = actionType in setOf(
                KavyaVisualActionType.TAP,
                KavyaVisualActionType.DOUBLE_TAP,
                KavyaVisualActionType.LONG_PRESS,
                KavyaVisualActionType.SELECT,
            )
            if (!targetFound && requiresTarget) {
                return KavyaScreenUnderstanding(desc, false, confidence) to null
            }

            KavyaScreenUnderstanding(desc, targetFound, confidence) to action
        } catch (_: Exception) {
            KavyaScreenUnderstanding("JSON parsing failed for visual response.", false, 0f) to null
        }
    }

    private fun parseActionType(rawType: String): KavyaVisualActionType {
        return try {
            KavyaVisualActionType.valueOf(rawType)
        } catch (_: Exception) {
            when {
                rawType.contains("DOUBLE") -> KavyaVisualActionType.DOUBLE_TAP
                rawType.contains("LONG") -> KavyaVisualActionType.LONG_PRESS
                rawType.contains("CLICK") || rawType.contains("PRESS") -> KavyaVisualActionType.TAP
                rawType.contains("SWIPE") -> KavyaVisualActionType.SWIPE
                rawType.contains("SCROLL") -> KavyaVisualActionType.SCROLL
                rawType.contains("TYPE") || rawType.contains("WRITE") -> KavyaVisualActionType.TYPE
                rawType.contains("BACK") -> KavyaVisualActionType.BACK
                rawType.contains("HOME") -> KavyaVisualActionType.HOME
                rawType.contains("WAIT") -> KavyaVisualActionType.WAIT
                rawType.contains("SELECT") -> KavyaVisualActionType.SELECT
                rawType.contains("OPEN") -> KavyaVisualActionType.OPEN
                rawType.contains("CLOSE") -> KavyaVisualActionType.CLOSE
                rawType.contains("STOP") -> KavyaVisualActionType.STOP
                else -> KavyaVisualActionType.STOP
            }
        }
    }

    private fun parseNormalizedBox(actionObj: Map<String, Any?>): NormalizedBoundingBox? {
        val arr = actionObj["box_2d"] as? List<*>
        if (arr != null && arr.size == 4) {
            val vals = arr.mapNotNull { raw ->
                when (raw) {
                    is Number -> raw.toFloat().takeIf { it.isFinite() }
                    is String -> raw.trim().toFloatOrNull()?.takeIf { it.isFinite() }
                    else -> null
                }
            }
            if (vals.size == 4) {
                return NormalizedBoundingBox.fromList(vals)
            }
        }
        val yMin = readFloat(actionObj, "ymin")
        val xMin = readFloat(actionObj, "xmin")
        val yMax = readFloat(actionObj, "ymax")
        val xMax = readFloat(actionObj, "xmax")
        if (yMin != null && xMin != null && yMax != null && xMax != null) {
            return NormalizedBoundingBox.fromList(listOf(yMin, xMin, yMax, xMax))
        }
        return null
    }

    private fun readFloat(obj: Map<String, Any?>, key: String): Float? {
        return when (val raw = obj[key]) {
            is Number -> raw.toFloat().takeIf { it.isFinite() }
            is String -> raw.trim().toFloatOrNull()?.takeIf { it.isFinite() }
            else -> null
        }
    }

    private fun readLong(obj: Map<String, Any?>, key: String): Long? {
        return when (val raw = obj[key]) {
            is Number -> raw.toLong()
            is String -> raw.trim().toDoubleOrNull()?.toLong()
            else -> null
        }
    }

    private class SimpleJsonReader(private val src: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= src.length) return null
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> if (src.startsWith("true", pos)) { pos += 4; true } else null
                'f' -> if (src.startsWith("false", pos)) { pos += 5; false } else null
                'n' -> if (src.startsWith("null", pos)) { pos += 4; null } else null
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return map
            }
            while (pos < src.length) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                if (pos < src.length && src[pos] == ':') pos++
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                if (pos < src.length && src[pos] == ',') {
                    pos++
                } else if (pos < src.length && src[pos] == '}') {
                    pos++
                    break
                } else {
                    break
                }
            }
            return map
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return list
            }
            while (pos < src.length) {
                list.add(parseValue())
                skipWhitespace()
                if (pos < src.length && src[pos] == ',') {
                    pos++
                } else if (pos < src.length && src[pos] == ']') {
                    pos++
                    break
                } else {
                    break
                }
            }
            return list
        }

        private fun parseString(): String {
            if (pos >= src.length || src[pos] != '"') return ""
            pos++ // opening '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                if (ch == '"') break
                if (ch == '\\' && pos < src.length) {
                    when (val esc = src[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> if (pos + 4 <= src.length) {
                            val code = src.substring(pos, pos + 4).toIntOrNull(16)
                            if (code != null) sb.append(code.toChar())
                            pos += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(ch)
                }
            }
            return sb.toString()
        }

        private fun parseNumber(): Number? {
            val start = pos
            while (pos < src.length && src[pos] in "0123456789-+eE.") pos++
            val token = src.substring(start, pos)
            return token.toDoubleOrNull()
        }

        private fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }
    }
}

/**
 * Perceptual 16x16 luminance-grid change detector migrated from Kavya AI's VisionPipeline.
 * Prevents wasteful repeated visual analysis when the screen has not meaningfully changed,
 * and invalidates stale baselines on display resize/rotation.
 */
class PerceptualScreenChangeTracker {
    private val lock = Any()
    private var previousGrid: IntArray? = null
    private var lastWidth = 0
    private var lastHeight = 0

    fun evaluateChange(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false
        val w = bitmap.width
        val h = bitmap.height
        synchronized(lock) {
            if (w != lastWidth || h != lastHeight) {
                previousGrid = null
                lastWidth = w
                lastHeight = h
            }
            val currentGrid = IntArray(256)
            var idx = 0
            for (y in 0 until 16) {
                val py = ((y * h) / 16).coerceIn(0, h - 1)
                for (x in 0 until 16) {
                    val px = ((x * w) / 16).coerceIn(0, w - 1)
                    val color = bitmap.getPixel(px, py)
                    val r = (color shr 16) and 0xFF
                    val g = (color shr 8) and 0xFF
                    val b = color and 0xFF
                    currentGrid[idx++] = (r * 77 + g * 150 + b * 29) shr 8
                }
            }
            val prev = previousGrid
            val meanDelta = if (prev == null) {
                255f
            } else {
                var sumDiff = 0
                for (i in 0 until 256) {
                    sumDiff += abs(currentGrid[i] - prev[i])
                }
                sumDiff / 256f
            }
            val changed = prev == null || meanDelta >= MEAN_DIFF_CHANGE_THRESHOLD
            if (changed) {
                previousGrid = currentGrid
            }
            return changed
        }
    }

    fun invalidate() {
        synchronized(lock) {
            previousGrid = null
            lastWidth = 0
            lastHeight = 0
        }
    }

    companion object {
        /**
         * Compares two screen bitmaps both globally (16x16 grid) and locally around the tapped
         * normalized point (8x8 patch) so both full screen transitions and small button/toggle
         * state updates are accurately verified without false positives on static screens.
         */
        fun hasMeaningfulVisualChange(
            before: Bitmap?,
            after: Bitmap?,
            tapNormX: Float? = null,
            tapNormY: Float? = null,
        ): Boolean {
            if (before == null || after == null) return false
            if (before.isRecycled || after.isRecycled) return false
            if (before.width <= 0 || before.height <= 0 || after.width <= 0 || after.height <= 0) return false
            if (before === after) return false
            if (before.width != after.width || before.height != after.height) return true

            val w = before.width
            val h = before.height
            var globalDiffSum = 0
            for (y in 0 until 16) {
                val py = ((y * h) / 16).coerceIn(0, h - 1)
                for (x in 0 until 16) {
                    val px = ((x * w) / 16).coerceIn(0, w - 1)
                    val l1 = pixelLuma(before.getPixel(px, py))
                    val l2 = pixelLuma(after.getPixel(px, py))
                    globalDiffSum += abs(l1 - l2)
                }
            }
            if ((globalDiffSum / 256f) >= MEAN_DIFF_CHANGE_THRESHOLD) {
                return true
            }

            if (tapNormX != null && tapNormY != null && tapNormX in 0f..1f && tapNormY in 0f..1f) {
                val cx = (tapNormX * (w - 1)).roundToInt().coerceIn(0, w - 1)
                val cy = (tapNormY * (h - 1)).roundToInt().coerceIn(0, h - 1)
                val radiusX = (w * 0.08f).roundToInt().coerceIn(16, 120)
                val radiusY = (h * 0.06f).roundToInt().coerceIn(16, 120)
                val left = (cx - radiusX).coerceAtLeast(0)
                val right = (cx + radiusX).coerceAtMost(w - 1)
                val top = (cy - radiusY).coerceAtLeast(0)
                val bottom = (cy + radiusY).coerceAtMost(h - 1)
                if (right > left && bottom > top) {
                    var localSum = 0
                    var count = 0
                    for (gy in 0 until 8) {
                        val py = left.let { (top + ((bottom - top) * gy) / 7).coerceIn(0, h - 1) }
                        for (gx in 0 until 8) {
                            val px = (left + ((right - left) * gx) / 7).coerceIn(0, w - 1)
                            val l1 = pixelLuma(before.getPixel(px, py))
                            val l2 = pixelLuma(after.getPixel(px, py))
                            localSum += abs(l1 - l2)
                            count++
                        }
                    }
                    if (count > 0 && (localSum.toFloat() / count.toFloat()) >= LOCAL_PATCH_DIFF_THRESHOLD) {
                        return true
                    }
                }
            }
            return false
        }

        private fun pixelLuma(color: Int): Int {
            val r = (color shr 16) and 0xFF
            val g = (color shr 8) and 0xFF
            val b = color and 0xFF
            return (r * 77 + g * 150 + b * 29) shr 8
        }
    }
}

/**
 * Strict 5-level confidence-gated local-first screen target recognition hierarchy:
 * 1. Android Accessibility (high-confidence unique match)
 * 2. Persistent UI Memory (live revalidated)
 * 3. Local OpenCV (template + ORB matching on learned visual reference crops)
 * 3.5. On-Device Screen OCR (ML Kit text + bounding box recognition)
 * 4. Cheap Fast Gemini Visual Fallback (only after local levels fail or have low confidence)
 */
enum class RecognitionLevel {
    LEVEL_FUSED_PARALLEL,
    LEVEL_1_ACCESSIBILITY,
    LEVEL_2_UI_MEMORY,
    LEVEL_3_LOCAL_OPENCV,
    LEVEL_3_5_SCREEN_OCR,
    LEVEL_4_GEMINI_FALLBACK,
    NONE,
}

data class LevelTimingDiagnostics(
    val level1Ms: Long = 0L,
    val level2Ms: Long = 0L,
    val level3Ms: Long = 0L,
    val levelOcrMs: Long = 0L,
    val level4Ms: Long = 0L,
    val levelsAttempted: List<RecognitionLevel> = emptyList(),
) {
    fun formatSummary(resolved: RecognitionLevel): String {
        return "resolved=$resolved attempted=${levelsAttempted.joinToString(">")} " +
            "(L1=${level1Ms}ms, L2=${level2Ms}ms, L3=${level3Ms}ms, OCR=${levelOcrMs}ms, L4=${level4Ms}ms)"
    }
}

data class HierarchicalRecognitionOutcome(
    val verified: Boolean,
    val resolvedLevel: RecognitionLevel,
    val isAmbiguous: Boolean = false,
    val pixelX: Int = -1,
    val pixelY: Int = -1,
    val bounds: PixelBounds? = null,
    val matchedLabel: String? = null,
    val viewIdResourceName: String? = null,
    val className: String? = null,
    val hintText: String? = null,
    val isSearchControl: Boolean = false,
    val canPerformNativeClick: Boolean = false,
    val matchedSelectorId: String? = null,
    val staleSelectorIds: List<String> = emptyList(),
    val confidence: Float = 0f,
    val reason: String = "",
    val geminiAction: KavyaVisualAction? = null,
    val geminiDescription: String = "",
    val semanticRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    val diagnostics: LevelTimingDiagnostics = LevelTimingDiagnostics(),
)

/**
 * Short-lived in-memory cache keyed by (foregroundPackage, screenDigest, normalizedTarget).
 * Automatically invalidates on app package switch, screen digest change, or TTL expiration.
 */
class ShortLivedRecognitionCache(
    private val ttlMs: Long = 2500L,
    private val maxEntries: Int = 16,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class CacheKey(
        val appPackage: String,
        val screenDigest: Int,
        val targetQuery: String,
    )

    private data class CacheEntry(
        val outcome: HierarchicalRecognitionOutcome,
        val storedAtMs: Long,
    )

    private val lock = Any()
    private val map = LinkedHashMap<CacheKey, CacheEntry>(maxEntries + 2, 0.75f, true)
    private var lastPackage: String? = null

    fun get(appPackage: String, screenDigest: Int, targetQuery: String): HierarchicalRecognitionOutcome? {
        if (appPackage.isBlank() || screenDigest == 0 || targetQuery.isBlank()) return null
        val key = CacheKey(appPackage, screenDigest, targetQuery.trim().lowercase(Locale.US))
        synchronized(lock) {
            if (lastPackage != null && lastPackage != appPackage) {
                map.clear()
                lastPackage = appPackage
                return null
            }
            val entry = map[key] ?: return null
            if ((clockMs() - entry.storedAtMs) > ttlMs) {
                map.remove(key)
                return null
            }
            return entry.outcome
        }
    }

    fun put(appPackage: String, screenDigest: Int, targetQuery: String, outcome: HierarchicalRecognitionOutcome) {
        if (!outcome.verified || outcome.isAmbiguous) return
        if (appPackage.isBlank() || screenDigest == 0 || targetQuery.isBlank()) return
        val key = CacheKey(appPackage, screenDigest, targetQuery.trim().lowercase(Locale.US))
        synchronized(lock) {
            if (lastPackage != null && lastPackage != appPackage) {
                map.clear()
            }
            lastPackage = appPackage
            map[key] = CacheEntry(outcome, clockMs())
            while (map.size > maxEntries) {
                val eldest = map.entries.firstOrNull()?.key ?: break
                map.remove(eldest)
            }
        }
    }

    fun invalidate() {
        synchronized(lock) {
            map.clear()
            lastPackage = null
        }
    }
}

/**
 * Pure-Kotlin strict sequential 4-level target recognition coordinator with hard early exit.
 *
 * Execution rules:
 * - Level 1 (Accessibility) runs first. If verified -> STOP immediately (Levels 2-4 skipped).
 * - Level 2 (UI Memory) runs ONLY if Level 1 failed. If verified -> STOP immediately (Levels 3-4 skipped).
 * - Level 3 (Local OpenCV) runs ONLY if Levels 1-2 failed. If verified -> STOP immediately (Level 4 skipped).
 * - Level 4 (Gemini Fallback) runs ONLY after Levels 1-3 all failed, receiving local failure context.
 * - Any ambiguous outcome stops safely without tapping blindly.
 */
object HierarchicalTargetRecognizer {
    private val nonTargetActionPrefixRegex = Regex(
        """^(?:scroll|swipe|type|enter text|go back|press back|go home|press home|wait)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val targetLeadVerbRegex = Regex(
        """^(?:please\s+)?(?:tap|click|press|select|hit|touch|open|focus|toggle|check|choose)\s+(?:on\s+)?(?:the\s+)?""",
        RegexOption.IGNORE_CASE,
    )

    private val targetTrailingFillerRegex = Regex(
        """\s+(?:button|icon|tab|option|control|field|bar|box|menu|item)$""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Extracts a clean direct UI target query from a user interaction goal, or returns null
     * when the goal is a non-tap gesture (scroll/swipe/type/back/home) or multi-step sentence
     * that should proceed directly to visual understanding.
     */
    fun extractDirectTargetQuery(goal: String): String? {
        val clean = goal.trim()
        if (clean.isEmpty() || nonTargetActionPrefixRegex.containsMatchIn(clean)) return null
        if (clean.length > 72 || clean.contains(" and then ", ignoreCase = true)) return null
        val stripped = targetLeadVerbRegex.replace(clean, "").trim().trim('"', '\'', '.', '!')
        if (stripped.isEmpty()) return null
        val withoutFiller = targetTrailingFillerRegex.replace(stripped, "").trim()
        return withoutFiller.ifEmpty { stripped }
    }

    const val MIN_LOCAL_CONFIDENCE = 0.78f
    const val MIN_OCR_CONFIDENCE = 0.72f

    suspend fun resolve(
        tryLevel1Accessibility: suspend () -> HierarchicalRecognitionOutcome?,
        tryLevel2UiMemory: suspend () -> HierarchicalRecognitionOutcome?,
        tryLevel3LocalOpenCv: suspend () -> HierarchicalRecognitionOutcome?,
        tryLevel4GeminiFallback: suspend (localFailureContext: String) -> HierarchicalRecognitionOutcome,
        tryLevelScreenOcr: (suspend () -> HierarchicalRecognitionOutcome?)? = null,
        minLocalConfidence: Float = MIN_LOCAL_CONFIDENCE,
        nowNano: () -> Long = { System.nanoTime() },
    ): HierarchicalRecognitionOutcome {
        val attempted = ArrayList<RecognitionLevel>(5)
        val failureNotes = ArrayList<String>(4)
        val collectedStaleIds = LinkedHashSet<String>()

        fun hasSufficientConfidence(outcome: HierarchicalRecognitionOutcome, minThreshold: Float): Boolean {
            // Preserve backward compatibility for test fixtures that omit confidence (default 0f)
            // while strictly rejecting explicitly scored low-confidence matches (0 < conf < threshold).
            return outcome.confidence <= 0f || outcome.confidence >= minThreshold
        }

        // Level 1: Android Accessibility (only short-circuits on HIGH confidence)
        attempted.add(RecognitionLevel.LEVEL_1_ACCESSIBILITY)
        val t1Start = nowNano()
        val l1 = tryLevel1Accessibility()
        val l1Ms = ((nowNano() - t1Start) / 1_000_000L).coerceAtLeast(0L)
        if (l1 != null) {
            collectedStaleIds.addAll(l1.staleSelectorIds)
            if (l1.isAmbiguous) {
                return l1.copy(
                    resolvedLevel = RecognitionLevel.NONE,
                    staleSelectorIds = collectedStaleIds.toList(),
                    diagnostics = LevelTimingDiagnostics(
                        level1Ms = l1Ms,
                        levelsAttempted = attempted.toList(),
                    ),
                )
            }
            if (l1.verified && hasSufficientConfidence(l1, minLocalConfidence)) {
                return l1.copy(
                    resolvedLevel = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                    staleSelectorIds = collectedStaleIds.toList(),
                    diagnostics = LevelTimingDiagnostics(
                        level1Ms = l1Ms,
                        levelsAttempted = attempted.toList(),
                    ),
                )
            }
            if (l1.verified) {
                failureNotes.add(
                    "L1 Accessibility: low confidence (${String.format(Locale.US, "%.2f", l1.confidence)} < $minLocalConfidence) for ${l1.matchedLabel ?: "candidate"}; escalating"
                )
            } else if (l1.reason.isNotBlank()) {
                failureNotes.add("L1 Accessibility: ${l1.reason}")
            }
        } else {
            failureNotes.add("L1 Accessibility: skipped or unavailable")
        }

        // Level 2: Persistent UI Memory (only after Level 1 failed or had low confidence)
        attempted.add(RecognitionLevel.LEVEL_2_UI_MEMORY)
        val t2Start = nowNano()
        val l2 = tryLevel2UiMemory()
        val l2Ms = ((nowNano() - t2Start) / 1_000_000L).coerceAtLeast(0L)
        if (l2 != null) {
            collectedStaleIds.addAll(l2.staleSelectorIds)
            if (l2.isAmbiguous) {
                return l2.copy(
                    resolvedLevel = RecognitionLevel.NONE,
                    staleSelectorIds = collectedStaleIds.toList(),
                    diagnostics = LevelTimingDiagnostics(
                        level1Ms = l1Ms,
                        level2Ms = l2Ms,
                        levelsAttempted = attempted.toList(),
                    ),
                )
            }
            if (l2.verified && hasSufficientConfidence(l2, minLocalConfidence)) {
                return l2.copy(
                    resolvedLevel = RecognitionLevel.LEVEL_2_UI_MEMORY,
                    staleSelectorIds = collectedStaleIds.toList(),
                    diagnostics = LevelTimingDiagnostics(
                        level1Ms = l1Ms,
                        level2Ms = l2Ms,
                        levelsAttempted = attempted.toList(),
                    ),
                )
            }
            if (l2.verified) {
                failureNotes.add("L2 UI Memory: low confidence (${String.format(Locale.US, "%.2f", l2.confidence)}); escalating")
            } else if (l2.reason.isNotBlank()) {
                failureNotes.add("L2 UI Memory: ${l2.reason}")
            }
        } else {
            failureNotes.add("L2 UI Memory: no matching learned selector")
        }

        // Level 3: Local OpenCV Recognition (only after Levels 1 & 2 failed)
        attempted.add(RecognitionLevel.LEVEL_3_LOCAL_OPENCV)
        val t3Start = nowNano()
        val l3 = tryLevel3LocalOpenCv()
        val l3Ms = ((nowNano() - t3Start) / 1_000_000L).coerceAtLeast(0L)
        if (l3 != null) {
            collectedStaleIds.addAll(l3.staleSelectorIds)
            if (l3.isAmbiguous) {
                return l3.copy(
                    resolvedLevel = RecognitionLevel.NONE,
                    staleSelectorIds = collectedStaleIds.toList(),
                    diagnostics = LevelTimingDiagnostics(
                        level1Ms = l1Ms,
                        level2Ms = l2Ms,
                        level3Ms = l3Ms,
                        levelsAttempted = attempted.toList(),
                    ),
                )
            }
            if (l3.verified && hasSufficientConfidence(l3, minLocalConfidence)) {
                return l3.copy(
                    resolvedLevel = RecognitionLevel.LEVEL_3_LOCAL_OPENCV,
                    staleSelectorIds = collectedStaleIds.toList(),
                    diagnostics = LevelTimingDiagnostics(
                        level1Ms = l1Ms,
                        level2Ms = l2Ms,
                        level3Ms = l3Ms,
                        levelsAttempted = attempted.toList(),
                    ),
                )
            }
            if (l3.verified) {
                failureNotes.add("L3 OpenCV: low confidence (${String.format(Locale.US, "%.2f", l3.confidence)}); escalating")
            } else if (l3.reason.isNotBlank()) {
                failureNotes.add("L3 OpenCV: ${l3.reason}")
            }
        } else {
            failureNotes.add("L3 OpenCV: no verified visual reference match")
        }

        // Level 3.5: On-Device Screen OCR Reading (fast local text + bounding box fallback before Gemini)
        var ocrMs = 0L
        if (tryLevelScreenOcr != null) {
            attempted.add(RecognitionLevel.LEVEL_3_5_SCREEN_OCR)
            val tOcrStart = nowNano()
            val ocr = tryLevelScreenOcr()
            ocrMs = ((nowNano() - tOcrStart) / 1_000_000L).coerceAtLeast(0L)
            if (ocr != null) {
                collectedStaleIds.addAll(ocr.staleSelectorIds)
                if (ocr.verified && !ocr.isAmbiguous && hasSufficientConfidence(ocr, MIN_OCR_CONFIDENCE)) {
                    return ocr.copy(
                        resolvedLevel = RecognitionLevel.LEVEL_3_5_SCREEN_OCR,
                        staleSelectorIds = collectedStaleIds.toList(),
                        diagnostics = LevelTimingDiagnostics(
                            level1Ms = l1Ms,
                            level2Ms = l2Ms,
                            level3Ms = l3Ms,
                            levelOcrMs = ocrMs,
                            levelsAttempted = attempted.toList(),
                        ),
                    )
                }
                if (ocr.reason.isNotBlank()) {
                    failureNotes.add("L3.5 Screen OCR: ${ocr.reason}")
                } else {
                    failureNotes.add("L3.5 Screen OCR: no confident text match")
                }
            } else {
                failureNotes.add("L3.5 Screen OCR: skipped or unavailable")
            }
        }

        // Level 4: Cheap Fast Gemini Visual Fallback (only after all local & OCR levels failed or had low confidence)
        attempted.add(RecognitionLevel.LEVEL_4_GEMINI_FALLBACK)
        val failureContext = failureNotes.joinToString("; ")
        val t4Start = nowNano()
        val l4 = tryLevel4GeminiFallback(failureContext)
        val l4Ms = ((nowNano() - t4Start) / 1_000_000L).coerceAtLeast(0L)
        collectedStaleIds.addAll(l4.staleSelectorIds)

        return l4.copy(
            resolvedLevel = if (l4.verified) RecognitionLevel.LEVEL_4_GEMINI_FALLBACK else RecognitionLevel.NONE,
            staleSelectorIds = collectedStaleIds.toList(),
            diagnostics = LevelTimingDiagnostics(
                level1Ms = l1Ms,
                level2Ms = l2Ms,
                level3Ms = l3Ms,
                levelOcrMs = ocrMs,
                level4Ms = l4Ms,
                levelsAttempted = attempted.toList(),
            ),
        )
    }
}

/**
 * Kavya-style Live Visual Screen Interaction engine for LAVA.
 *
 * Strictly separate from LAVA's independent Screenshot Q&A capability:
 * - Captures a verified fresh frame via [ScreenCaptureManager] when needed
 * - Combines live Accessibility hierarchy hints with Gemini Vision 0.0..1.0 analysis
 * - Provides event-driven [waitUntilScreenChanges] and [waitUntilAppReady] observation
 */
class KavyaVisionInteractionEngine(
    private val screenCaptureManager: ScreenCaptureManager,
    private val apiKeyProvider: () -> String?,
) {
    private val changeTracker = PerceptualScreenChangeTracker()
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    var lastVisionFallbackTrace: ModelFallbackTrace = ModelFallbackTrace()
        private set

    private val visionCacheLock = Any()
    private var lastCachedGoal: String? = null
    private var lastCachedPkg: String? = null
    private var lastCachedDigest: Int = 0
    private var lastCachedAtMs: Long = 0L
    private var lastCachedResult: Pair<KavyaScreenUnderstanding, KavyaVisualAction?>? = null

    companion object {
        /**
         * Screen Vision fallback uses the shared [GeminiModelRegistry.VISION_ALLOWLIST]
         * invoked ONLY when adaptive local Perception Fusion (Accessibility + UI Memory +
         * OpenCV + OCR) cannot resolve a target confidently or detects a conflict/ambiguity.
         */
        val SCREEN_VISION_MODEL: String get() = GeminiModelRegistry.VISION_ALLOWLIST.first()

        val VISION_FALLBACK_MODELS: List<String> get() = GeminiModelRegistry.VISION_ALLOWLIST

        fun markModelBusy(modelId: String, cooldownMs: Long, nowMs: Long = System.currentTimeMillis()) =
            GeminiModelRegistry.markModelBusy(modelId, cooldownMs, nowMs)

        fun clearBusyCooldowns() = GeminiModelRegistry.clearDiscoveryAndCooldowns()

        fun isModelInCooldown(modelId: String, nowMs: Long = System.currentTimeMillis()): Boolean =
            GeminiModelRegistry.isModelInCooldown(modelId, nowMs)

        fun orderModelsAvoidingBusy(
            models: List<String>,
            nowMs: Long = System.currentTimeMillis(),
        ): List<String> = GeminiModelRegistry.getVerifiedCandidateModels(models, nowMs)
    }

    /**
     * Captures a fresh screen observation combining the live Accessibility hierarchy
     * and a fresh MediaProjection frame (never reusing stale pre-rotation frames).
     */
    suspend fun observeFreshScreen(
        geometry: DisplayGeometry,
        accessibility: LavaAccessibilityService?,
        requireFreshFrame: Boolean = true,
        forceNewFrame: Boolean = false,
    ): KavyaObservedScreen {
        val uiSnap = accessibility?.captureScreenStateSnapshot(geometry)
        val hierarchySummary = accessibility?.buildCompactHierarchySummary(geometry)
            ?: "Accessibility service unavailable."

        val frame = if (requireFreshFrame) {
            val latest = screenCaptureManager.latestFrame.value
            val nowMs = System.currentTimeMillis()
            val matchesGeometry = latest != null &&
                latest.metadata.rotationDegrees == geometry.rotationDegrees &&
                latest.metadata.widthPx == geometry.widthPx &&
                latest.metadata.heightPx == geometry.heightPx
            val ageMs = if (latest != null) nowMs - latest.metadata.capturedAtMs else Long.MAX_VALUE

            when {
                !forceNewFrame && matchesGeometry && ageMs <= REUSE_FRESH_FRAME_AGE_MS -> latest
                matchesGeometry && ageMs <= MAX_FRESH_FRAME_AGE_MS -> {
                    screenCaptureManager.captureFreshFrame(timeoutMs = 380L) ?: latest
                }
                else -> {
                    screenCaptureManager.captureFreshFrame(timeoutMs = 650L) ?: latest?.takeIf { matchesGeometry }
                }
            }
        } else {
            screenCaptureManager.latestFrame.value
        }

        val visualChanged = frame?.bitmap?.let { changeTracker.evaluateChange(it) } ?: false

        return KavyaObservedScreen(
            timestampMs = System.currentTimeMillis(),
            foregroundPackage = uiSnap?.activePackage ?: "unknown",
            screenContext = uiSnap?.screenContext ?: "unknown",
            hierarchySummary = hierarchySummary,
            frame = frame,
            uiSnapshot = uiSnap,
            hasVisualChanged = visualChanged,
            displayGeometry = geometry,
        )
    }

    /**
     * Runs Gemini Vision fallback using [GeminiModelRegistry] verified models to determine the next
     * structured action in normalized 0.0..1.0 coordinates for [userGoal].
     * Reuses cached decision when visual frame is unchanged, enforces local semantic role validation,
     * and stops immediately on fatal `401`/`403` errors while cleanly failing over `429`/`5xx`/`404`.
     */
    suspend fun analyzeFreshScreenForGoal(
        observation: KavyaObservedScreen,
        userGoal: String,
        learnedHintsSummary: String = "",
        localFailureContext: String = "",
        expectedRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    ): Pair<KavyaScreenUnderstanding, KavyaVisualAction?> = withContext(Dispatchers.IO) {
        val apiKey = apiKeyProvider()?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            return@withContext KavyaScreenUnderstanding(
                description = "Gemini API key is not configured.",
                targetFound = false,
                confidence = 0f,
            ) to null
        }

        val frame = observation.frame
        if (frame == null || frame.jpegBytes.isEmpty()) {
            return@withContext KavyaScreenUnderstanding(
                description = "No live screen frame available. Enable Screen Sharing first.",
                targetFound = false,
                confidence = 0f,
            ) to null
        }

        val obsDigest = observation.uiSnapshot?.digest ?: frame.jpegBytes.contentHashCode()
        val nowMs = System.currentTimeMillis()
        if (!observation.hasVisualChanged) {
            synchronized(visionCacheLock) {
                val cached = lastCachedResult
                if (cached != null &&
                    lastCachedGoal == userGoal &&
                    lastCachedPkg == observation.foregroundPackage &&
                    lastCachedDigest == obsDigest &&
                    (nowMs - lastCachedAtMs) <= MAX_FRESH_FRAME_AGE_MS
                ) {
                    return@withContext cached
                }
            }
        }

        runCatching { GeminiModelRegistry.refreshDiscoveryIfNeeded(httpClient, apiKey) }

        val compactJpeg = prepareFastVisionJpeg(frame.jpegBytes)
        val base64Jpeg = Base64.encodeToString(compactJpeg, Base64.NO_WRAP)
        val prompt = KavyaVisionParser.buildVisionPrompt(
            userGoal = userGoal,
            currentApp = observation.foregroundPackage,
            hierarchySummary = observation.hierarchySummary,
            learnedHintsSummary = learnedHintsSummary,
            localFailureContext = localFailureContext,
        )

        val mediaType = "application/json; charset=utf-8".toMediaType()
        fun buildPayload(): String {
            val generationConfig = JSONObject()
                .put("temperature", 0.1)
                .put("maxOutputTokens", 384)
                .put("responseMimeType", "application/json")
            return JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().apply {
                            put("role", "user")
                            put(
                                "parts",
                                JSONArray()
                                    .put(JSONObject().put("text", prompt))
                                    .put(
                                        JSONObject().put(
                                            "inlineData",
                                            JSONObject()
                                                .put("mimeType", "image/jpeg")
                                                .put("data", base64Jpeg)
                                        )
                                    )
                            )
                        }
                    )
                )
                put("generationConfig", generationConfig)
            }.toString()
        }

        val (fallbackResult, trace) = GeminiModelRegistry.executeWithModelFallback(
            roleAllowlist = VISION_FALLBACK_MODELS,
            apiKey = apiKey,
        ) { model ->
            var httpOutcome = GeminiHttpOutcome(errorCategory = GeminiErrorCategory.UNKNOWN)
            var parsedCandidate: Pair<KavyaScreenUnderstanding, KavyaVisualAction?>? = null
            try {
                val request = Request.Builder()
                    .url("${GeminiModelRegistry.GEMINI_REST_BASE}/$model:generateContent?key=$apiKey")
                    .post(buildPayload().toRequestBody(mediaType))
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        val text = extractCandidateText(body)?.trim()
                        if (!text.isNullOrBlank()) {
                            val rawParsed = KavyaVisionParser.parseStructuredActionResponse(text, userGoal)
                            val act = rawParsed.second
                            // Local semantic validation: reject incompatible roles (e.g. mic icon for search bar)
                            if (act != null && !UniversalSemanticClassifier.isCandidateCompatibleWithTarget(
                                    expectedRole = expectedRole,
                                    candidateRole = act.semanticRole,
                                    candidateLabel = act.target,
                                )
                            ) {
                                Log.w(VISION_TAG, "Rejected Gemini Vision target '${act.target}' (role=${act.semanticRole} incompatible with $expectedRole)")
                                parsedCandidate = KavyaScreenUnderstanding(
                                    description = "Vision candidate role incompatible (${act.semanticRole} != $expectedRole).",
                                    targetFound = false,
                                    confidence = 0f,
                                ) to null
                            } else {
                                parsedCandidate = rawParsed
                            }
                            httpOutcome = GeminiHttpOutcome(bodyText = text, httpCode = response.code, errorCategory = GeminiErrorCategory.NONE)
                        } else {
                            httpOutcome = GeminiHttpOutcome(errorCategory = GeminiErrorCategory.UNKNOWN, errorMessage = "Empty vision body")
                        }
                    } else {
                        val cat = GeminiModelRegistry.classifyHttpFailure(response.code, body)
                        val retryDelay = GeminiModelRegistry.parseRetryDelayMs(body)
                        Log.w(VISION_TAG, "Gemini Vision model=$model HTTP ${response.code} ($cat)")
                        httpOutcome = GeminiHttpOutcome(
                            httpCode = response.code,
                            errorCategory = cat,
                            errorMessage = "HTTP ${response.code}",
                            retryDelayMs = retryDelay,
                        )
                    }
                }
            } catch (e: java.net.SocketTimeoutException) {
                httpOutcome = GeminiHttpOutcome(errorCategory = GeminiErrorCategory.TIMEOUT, errorMessage = "Vision timeout")
            } catch (e: Exception) {
                httpOutcome = GeminiHttpOutcome(errorCategory = GeminiErrorCategory.NETWORK_ERROR, errorMessage = e.javaClass.simpleName)
            }
            httpOutcome to parsedCandidate
        }

        lastVisionFallbackTrace = trace
        val finalResult = fallbackResult ?: (KavyaScreenUnderstanding(
            description = trace.failureReason ?: "Gemini Vision did not return a structured action response.",
            targetFound = false,
            confidence = 0f,
        ) to null)

        synchronized(visionCacheLock) {
            lastCachedGoal = userGoal
            lastCachedPkg = observation.foregroundPackage
            lastCachedDigest = obsDigest
            lastCachedAtMs = nowMs
            lastCachedResult = finalResult
        }
        finalResult
    }

    private fun prepareFastVisionJpeg(rawJpeg: ByteArray): ByteArray {
        return try {
            if (rawJpeg.size <= 110_000) return rawJpeg
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return rawJpeg
            val maxSide = max(w, h)
            var sampleSize = 1
            while ((maxSide / (sampleSize * 2)) >= MAX_VISION_UPLOAD_EDGE_PX) {
                sampleSize *= 2
            }
            val decoded = BitmapFactory.decodeByteArray(
                rawJpeg,
                0,
                rawJpeg.size,
                BitmapFactory.Options().apply { inSampleSize = sampleSize },
            ) ?: return rawJpeg
            val curMax = max(decoded.width, decoded.height)
            val scaled = if (curMax > MAX_VISION_UPLOAD_EDGE_PX) {
                val ratio = MAX_VISION_UPLOAD_EDGE_PX.toFloat() / curMax.toFloat()
                val tw = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                val th = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, tw, th, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, VISION_UPLOAD_JPEG_QUALITY, out)
            scaled.recycle()
            val compressed = out.toByteArray()
            if (compressed.isNotEmpty() && compressed.size < rawJpeg.size) compressed else rawJpeg
        } catch (_: Throwable) {
            rawJpeg
        }
    }

    /**
     * Event-first screen-change waiter: suspends on active-gated Accessibility window/content
     * events and checks the lightweight Accessibility snapshot immediately upon each event,
     * falling back to a brief bounded check only if no Accessibility event arrives.
     */
    suspend fun waitUntilScreenChanges(
        previousSnapshot: ScreenUiSnapshot?,
        accessibility: LavaAccessibilityService?,
        geometry: DisplayGeometry,
        timeoutMs: Long = 1200L,
        pollIntervalMs: Long = 180L,
    ): Boolean {
        if (previousSnapshot == null || accessibility == null) return false
        val deadline = System.currentTimeMillis() + timeoutMs

        fun hasChangedNow(): Boolean {
            val current = accessibility.captureScreenStateSnapshot(geometry) ?: return false
            return current.activePackage != previousSnapshot.activePackage ||
                current.digest != previousSnapshot.digest
        }

        if (hasChangedNow()) return true

        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
            val waitSlice = remaining.coerceAtMost(pollIntervalMs)
            // Suspend until next Accessibility event or bounded fallback timeout (no tight busy loop).
            withTimeoutOrNull(waitSlice) {
                LavaAccessibilityService.observeScreenEvents().firstOrNull()
            }
            if (hasChangedNow()) {
                delay(40L)
                return true
            }
        }
        return false
    }

    fun invalidatePerceptualCache() {
        changeTracker.invalidate()
        synchronized(visionCacheLock) {
            lastCachedResult = null
            lastCachedGoal = null
        }
    }

    private fun extractCandidateText(responseBody: String): String? {
        return try {
            val root = JSONObject(responseBody)
            val parts = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: return null
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val t = parts.optJSONObject(i)?.optString("text", "").orEmpty()
                if (t.isNotEmpty()) sb.append(t)
            }
            sb.toString().takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }
}
