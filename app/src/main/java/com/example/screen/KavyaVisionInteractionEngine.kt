package com.example.screen

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.control.LavaAccessibilityService
import com.example.control.ScreenUiSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

private const val VISION_TAG = "KavyaVisionEngine"
private const val GEMINI_REST_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
private const val MEAN_DIFF_CHANGE_THRESHOLD = 4.5f
private const val MAX_FRESH_FRAME_AGE_MS = 2500L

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
) {
    fun resolveNormalizedPoint(): NormalizedCoordinates? {
        boundingBox?.center()?.let { return it }
        val pt = NormalizedCoordinates(normalizedX, normalizedY)
        return pt.takeIf { it.isValid() }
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
    ): String {
        val hintsBlock = if (learnedHintsSummary.isNotBlank()) {
            "\nLEARNED UI HINTS (validate against the current live screenshot before using):\n$learnedHintsSummary\n"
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
$hintsBlock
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
    "spoken_announcement": "Short natural feedback"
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

            val normX = readFloat(actionObj, "normalized_x") ?: readFloat(actionObj, "x") ?: -1f
            val normY = readFloat(actionObj, "normalized_y") ?: readFloat(actionObj, "y") ?: -1f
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
            return NormalizedBoundingBox(yMin, xMin, yMax, xMax).takeIf { it.isValid() }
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
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val visionModels = listOf(
        "gemini-2.5-flash",
        "gemini-2.0-flash",
    )

    /**
     * Captures a fresh screen observation combining the live Accessibility hierarchy
     * and a fresh MediaProjection frame (never reusing stale pre-rotation frames).
     */
    suspend fun observeFreshScreen(
        geometry: DisplayGeometry,
        accessibility: LavaAccessibilityService?,
        requireFreshFrame: Boolean = true,
    ): KavyaObservedScreen {
        val uiSnap = accessibility?.captureScreenStateSnapshot(geometry)
        val hierarchySummary = accessibility?.buildCompactHierarchySummary(geometry)
            ?: "Accessibility service unavailable."

        val frame = if (requireFreshFrame) {
            val latest = screenCaptureManager.latestFrame.value
            val isStale = latest == null ||
                (System.currentTimeMillis() - latest.metadata.capturedAtMs) > MAX_FRESH_FRAME_AGE_MS ||
                latest.metadata.rotationDegrees != geometry.rotationDegrees ||
                latest.metadata.widthPx != geometry.widthPx ||
                latest.metadata.heightPx != geometry.heightPx
            if (isStale) {
                screenCaptureManager.captureFreshFrame(timeoutMs = 1100L)
            } else {
                screenCaptureManager.captureFreshFrame(timeoutMs = 500L) ?: latest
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
     * Runs Kavya's screenshot-based Gemini Vision analysis to determine the next structured
     * action in normalized 0.0..1.0 coordinates for [userGoal].
     */
    suspend fun analyzeFreshScreenForGoal(
        observation: KavyaObservedScreen,
        userGoal: String,
        learnedHintsSummary: String = "",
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

        val base64Jpeg = Base64.encodeToString(frame.jpegBytes, Base64.NO_WRAP)
        val prompt = KavyaVisionParser.buildVisionPrompt(
            userGoal = userGoal,
            currentApp = observation.foregroundPackage,
            hierarchySummary = observation.hierarchySummary,
            learnedHintsSummary = learnedHintsSummary,
        )

        val requestPayload = JSONObject().apply {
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
            put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.15)
                    .put("maxOutputTokens", 512)
                    .put("responseMimeType", "application/json")
            )
        }

        val mediaType = "application/json; charset=utf-8".toMediaType()
        var rawText: String? = null

        for (model in visionModels) {
            try {
                val request = Request.Builder()
                    .url("$GEMINI_REST_BASE/$model:generateContent?key=$apiKey")
                    .post(requestPayload.toString().toRequestBody(mediaType))
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        val body = response.body?.string().orEmpty()
                        val parsed = extractCandidateText(body)
                        if (!parsed.isNullOrBlank()) {
                            rawText = parsed.trim()
                        }
                    } else {
                        Log.w(VISION_TAG, "Gemini vision call failed on $model: HTTP ${response.code}")
                    }
                }
                if (!rawText.isNullOrBlank()) break
            } catch (e: Exception) {
                Log.w(VISION_TAG, "Gemini vision exception on $model: ${e.javaClass.simpleName}")
            }
        }

        if (rawText.isNullOrBlank()) {
            return@withContext KavyaScreenUnderstanding(
                description = "Gemini Vision did not return a structured action response.",
                targetFound = false,
                confidence = 0f,
            ) to null
        }

        KavyaVisionParser.parseStructuredActionResponse(rawText, userGoal)
    }

    /**
     * Event-driven screen-change waiter migrated from Kavya's ScreenObserver.
     * Avoids long blind sleeps while verifying whether the UI changed after an action.
     */
    suspend fun waitUntilScreenChanges(
        previousSnapshot: ScreenUiSnapshot?,
        accessibility: LavaAccessibilityService?,
        geometry: DisplayGeometry,
        timeoutMs: Long = 1600L,
        pollIntervalMs: Long = 180L,
    ): Boolean {
        if (previousSnapshot == null || accessibility == null) return false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val current = accessibility.captureScreenStateSnapshot(geometry)
            if (current != null &&
                (current.activePackage != previousSnapshot.activePackage ||
                    current.digest != previousSnapshot.digest)
            ) {
                delay(120L)
                return true
            }
            delay(pollIntervalMs)
        }
        return false
    }

    fun invalidatePerceptualCache() {
        changeTracker.invalidate()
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
