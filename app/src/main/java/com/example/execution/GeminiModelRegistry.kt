package com.example.execution

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class GeminiErrorCategory {
    NONE,
    RATE_LIMITED_429,
    SERVER_BUSY_5XX,
    INVALID_API_KEY_401,
    PERMISSION_OR_BILLING_403,
    RETIRED_OR_UNSUPPORTED_MODEL,
    NETWORK_OR_TIMEOUT,
    UNKNOWN,
}

data class GeminiHttpOutcome(
    val bodyText: String? = null,
    val httpCode: Int = 0,
    val errorCategory: GeminiErrorCategory = GeminiErrorCategory.NONE,
    val errorMessage: String = "",
    val retryDelayMs: Long? = null,
)

data class ModelFallbackTrace(
    val modelUsed: String? = null,
    val attemptedModels: List<String> = emptyList(),
    val stoppedOnFatalError: Boolean = false,
    val errorCategory: GeminiErrorCategory = GeminiErrorCategory.NONE,
    val errorMessage: String = "",
)

/**
 * Central verified Gemini model registry & fast-fail execution dispatcher.
 *
 * Design rules:
 * - Strictly 1 verified Vision fallback model: `"gemini-3.1-pro-preview"` (never substituted silently).
 * - Fast Flash planner allowlist for non-vision JSON intent parsing & prompt generation.
 * - Zero blocking HTTP `/models` discovery on the execution hot path.
 * - HTTP 401/403 aborts immediately on attempt #1 (never loops across fallback models).
 * - HTTP 429 enters bounded cooldown per `retryDelay` so busy models are rotated automatically.
 * - HTTP 404 / deprecated responses mark a model retired for the session.
 */
object GeminiModelRegistry {
    private const val TAG = "GeminiModelRegistry"
    const val GEMINI_REST_BASE = "https://generativelanguage.googleapis.com/v1beta/models"

    /** Strictly Gemini 3.1 Pro Preview — never silently downgraded or replaced. */
    val VISION_ALLOWLIST: List<String> = listOf("gemini-3.1-pro-preview")

    /** Non-retired fast Flash planner models (no blocking discovery on hot path). */
    val PLANNER_FLASH_MODELS: List<String> = listOf(
        "gemini-3.5-flash-lite",
        "gemini-4-hydrogen",
        "gemini-3.8-flash",
    )

    private val busyUntilMs = ConcurrentHashMap<String, Long>()
    private val retiredModels = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var discoveredModels: Set<String>? = null

    @Volatile
    private var lastDiscoveryAtMs: Long = 0L

    private val modelNameRegex = Regex(""""name"\s*:\s*"([^"]+)"""")
    private val supportedMethodsRegex = Regex(""""supportedGenerationMethods"\s*:\s*\[([^\]]*)]""")

    fun parseDiscoveredGenerateContentModels(jsonText: String): Set<String> {
        if (jsonText.isBlank()) return emptySet()
        val modelsKeyIdx = jsonText.indexOf("\"models\"")
        if (modelsKeyIdx < 0) return emptySet()
        val arrayStart = jsonText.indexOf('[', startIndex = modelsKeyIdx)
        if (arrayStart < 0) return emptySet()

        val out = LinkedHashSet<String>()
        var inString = false
        var escaped = false
        var arrayDepth = 0
        var objDepth = 0
        var objStart = -1

        for (i in arrayStart until jsonText.length) {
            val ch = jsonText[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (inString) {
                if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '[' -> if (objDepth == 0) arrayDepth++
                ']' -> if (objDepth == 0) {
                    arrayDepth--
                    if (arrayDepth <= 0) break
                }
                '{' -> {
                    if (arrayDepth == 1 && objDepth == 0) {
                        objStart = i
                    }
                    objDepth++
                }
                '}' -> {
                    objDepth--
                    if (arrayDepth == 1 && objDepth == 0 && objStart >= 0) {
                        val objSlice = jsonText.substring(objStart, i + 1)
                        val methodsBlock = supportedMethodsRegex.find(objSlice)?.groupValues?.getOrNull(1).orEmpty()
                        val supportsGenerate = Regex(""""generateContent"""").containsMatchIn(methodsBlock)
                        if (supportsGenerate) {
                            val rawName = modelNameRegex.find(objSlice)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                            val shortName = rawName.removePrefix("models/").trim()
                            if (shortName.isNotEmpty()) {
                                out.add(shortName)
                            }
                        }
                        objStart = -1
                    }
                }
            }
        }
        return out
    }

    fun setDiscoveredModelsForTest(models: Set<String>?, nowMs: Long = System.currentTimeMillis()) {
        discoveredModels = models
        lastDiscoveryAtMs = if (models != null) nowMs else 0L
    }

    /** Optional background refresh; NEVER called synchronously on hot UI/touch/command path. */
    fun refreshDiscoveryInBackgroundIfNeeded(
        httpClient: OkHttpClient,
        apiKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (apiKey.isBlank()) return
        if (discoveredModels != null && nowMs - lastDiscoveryAtMs < 15 * 60_000L) return
        runCatching {
            val req = Request.Builder()
                .url("$GEMINI_REST_BASE?key=$apiKey")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    val parsed = parseDiscoveredGenerateContentModels(body)
                    if (parsed.isNotEmpty()) {
                        discoveredModels = parsed
                        lastDiscoveryAtMs = nowMs
                    }
                }
            }
        }
    }

    fun parseRetryDelayMs(errorBody: String?): Long? {
        if (errorBody.isNullOrBlank()) return null
        val match = Regex(""""retryDelay"\s*:\s*"(\d+(?:\.\d+)?)s"""", RegexOption.IGNORE_CASE)
            .find(errorBody)
            ?: Regex("""retry\s+in\s+(\d+(?:\.\d+)?)s""", RegexOption.IGNORE_CASE).find(errorBody)
        val seconds = match?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: return null
        return (seconds * 1000.0).toLong().coerceIn(1_000L, 120_000L)
    }

    fun classifyHttpFailure(httpCode: Int, errorBody: String?): GeminiErrorCategory {
        val low = errorBody.orEmpty().lowercase(Locale.US)
        return when (httpCode) {
            401 -> GeminiErrorCategory.INVALID_API_KEY_401
            403 -> GeminiErrorCategory.PERMISSION_OR_BILLING_403
            404 -> GeminiErrorCategory.RETIRED_OR_UNSUPPORTED_MODEL
            429 -> GeminiErrorCategory.RATE_LIMITED_429
            400 -> if (low.contains("api key") || low.contains("api_key_invalid")) {
                GeminiErrorCategory.INVALID_API_KEY_401
            } else if (low.contains("not found") || low.contains("deprecated") || low.contains("unsupported")) {
                GeminiErrorCategory.RETIRED_OR_UNSUPPORTED_MODEL
            } else {
                GeminiErrorCategory.UNKNOWN
            }
            in 500..599 -> GeminiErrorCategory.SERVER_BUSY_5XX
            else -> GeminiErrorCategory.UNKNOWN
        }
    }

    fun isModelRetired(modelId: String): Boolean = modelId in retiredModels

    fun isModelInCooldown(modelId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val until = busyUntilMs[modelId] ?: return false
        return until > nowMs
    }

    fun markModelBusy(modelId: String, cooldownMs: Long, nowMs: Long = System.currentTimeMillis()) {
        if (modelId.isBlank()) return
        busyUntilMs[modelId] = nowMs + cooldownMs.coerceAtLeast(1_000L)
    }

    fun getVerifiedCandidateModels(
        roleAllowlist: List<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<String> {
        val disc = discoveredModels
        val activePool = roleAllowlist.filter { model ->
            model !in retiredModels && (disc == null || model in disc)
        }
        val effectivePool = activePool.ifEmpty {
            roleAllowlist.filter { it !in retiredModels }.ifEmpty { roleAllowlist }
        }
        val healthy = ArrayList<String>(effectivePool.size)
        val cooledDown = ArrayList<Pair<String, Long>>()
        for (model in effectivePool) {
            val until = busyUntilMs[model] ?: 0L
            if (until <= nowMs) {
                healthy.add(model)
            } else {
                cooledDown.add(model to until)
            }
        }
        return healthy + cooledDown.sortedBy { it.second }.map { it.first }
    }

    fun <T> executeWithModelFallback(
        roleAllowlist: List<String>,
        apiKey: String,
        nowMs: () -> Long = { System.currentTimeMillis() },
        block: (modelId: String) -> Pair<GeminiHttpOutcome, T?>,
    ): Pair<T?, ModelFallbackTrace> {
        if (apiKey.isBlank()) {
            return null to ModelFallbackTrace(
                stoppedOnFatalError = true,
                errorCategory = GeminiErrorCategory.INVALID_API_KEY_401,
                errorMessage = "Gemini API key is missing.",
            )
        }
        val candidates = getVerifiedCandidateModels(roleAllowlist, nowMs())
        val attempted = mutableListOf<String>()
        var lastCategory = GeminiErrorCategory.NONE
        var lastMessage = ""

        for (model in candidates) {
            attempted.add(model)
            val (outcome, parsed) = block(model)
            if (outcome.httpCode in 200..299 && parsed != null) {
                return parsed to ModelFallbackTrace(
                    modelUsed = model,
                    attemptedModels = attempted.toList(),
                )
            }

            val category = if (outcome.errorCategory != GeminiErrorCategory.NONE) {
                outcome.errorCategory
            } else {
                classifyHttpFailure(outcome.httpCode, outcome.errorMessage)
            }
            lastCategory = category
            lastMessage = outcome.errorMessage.ifBlank { "HTTP ${outcome.httpCode}" }

            when (category) {
                GeminiErrorCategory.INVALID_API_KEY_401,
                GeminiErrorCategory.PERMISSION_OR_BILLING_403 -> {
                    runCatching { Log.w(TAG, "Fatal Gemini API error ($category) on $model; stopping fallback immediately.") }
                    return null to ModelFallbackTrace(
                        attemptedModels = attempted.toList(),
                        stoppedOnFatalError = true,
                        errorCategory = category,
                        errorMessage = lastMessage,
                    )
                }
                GeminiErrorCategory.RETIRED_OR_UNSUPPORTED_MODEL -> {
                    markModelRetired(model)
                }
                GeminiErrorCategory.RATE_LIMITED_429 -> {
                    val cooldown = outcome.retryDelayMs ?: parseRetryDelayMs(outcome.errorMessage) ?: 60_000L
                    markModelBusy(model, cooldown, nowMs())
                }
                GeminiErrorCategory.SERVER_BUSY_5XX,
                GeminiErrorCategory.NETWORK_OR_TIMEOUT -> {
                    markModelBusy(model, 25_000L, nowMs())
                }
                else -> Unit
            }
        }

        return null to ModelFallbackTrace(
            attemptedModels = attempted.toList(),
            stoppedOnFatalError = false,
            errorCategory = lastCategory,
            errorMessage = lastMessage,
        )
    }

    fun markModelRetired(modelId: String) {
        if (modelId.isNotBlank()) retiredModels.add(modelId)
    }

    fun clearDiscoveryAndCooldowns() {
        busyUntilMs.clear()
        retiredModels.clear()
        discoveredModels = null
        lastDiscoveryAtMs = 0L
    }
}
