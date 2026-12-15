package com.example.execution

import android.util.Log
import com.example.model.InstalledAppInfo
import com.example.model.ScrollDirection
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

enum class GeminiErrorCategory {
    NONE,
    RATE_LIMITED_429,
    OVERLOAD_503,
    SERVER_500,
    GATEWAY_504,
    TIMEOUT,
    RETIRED_OR_UNSUPPORTED_MODEL,
    INVALID_REQUEST_400,
    INVALID_API_KEY_401,
    PERMISSION_OR_BILLING_403,
    NETWORK_ERROR,
    UNKNOWN;

    val isFatalAuthOrBilling: Boolean
        get() = this == INVALID_API_KEY_401 || this == PERMISSION_OR_BILLING_403
}

data class GeminiHttpOutcome(
    val bodyText: String? = null,
    val httpCode: Int = 0,
    val errorCategory: GeminiErrorCategory = GeminiErrorCategory.NONE,
    val errorMessage: String = "",
    val retryDelayMs: Long? = null,
) {
    val isSuccess: Boolean get() = bodyText != null && errorCategory == GeminiErrorCategory.NONE
}

data class ModelFallbackTrace(
    val modelUsed: String? = null,
    val attemptedModels: List<String> = emptyList(),
    val failureReason: String? = null,
    val errorCategory: GeminiErrorCategory = GeminiErrorCategory.NONE,
    val stoppedOnFatalError: Boolean = false,
)

/**
 * Shared verified Gemini model registry & bounded fallback policy used by BOTH [FastAiCommandPlanner]
 * and [com.example.screen.KavyaVisionInteractionEngine].
 *
 * Design notes:
 * - Only non-retired active Gemini models are listed in the curated allowlists.
 * - Optional `/v1beta/models` discovery filters for models advertising `"generateContent"` intersected
 *   with the curated allowlist. Discovery alone does NOT prove free-tier quota eligibility; runtime
 *   `429` (`retryDelay`), `5xx`, `404` retired-model skipping, and immediate `401`/`403` termination
 *   provide authoritative quota and auth protection.
 */
object GeminiModelRegistry {
    const val GEMINI_REST_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
    private const val DISCOVERY_TTL_MS = 10 * 60_000L

    val PLANNER_ALLOWLIST = listOf(
        "gemini-3.5-flash-lite",
        "gemini-4-hydrogen",
        "gemini-3.8-flash",
        "gemini-3.6-flash",
        "gemini-3.1-flash-lite",
    )

    val VISION_ALLOWLIST = listOf(
        "gemini-3.8-flash",
        "gemini-4-hydrogen",
        "gemini-3.5-flash-lite",
        "gemini-3.6-flash",
    )

    private val busyUntilMs = ConcurrentHashMap<String, Long>()
    private val retiredModels = ConcurrentHashMap<String, Boolean>()

    @Volatile
    private var discoveredGenerateContentModels: Set<String>? = null

    @Volatile
    private var discoveredAtMs: Long = 0L

    fun markModelBusy(modelId: String, cooldownMs: Long, nowMs: Long = System.currentTimeMillis()) {
        busyUntilMs[modelId] = nowMs + cooldownMs.coerceIn(2_000L, 180_000L)
    }

    fun markModelRetired(modelId: String) {
        retiredModels[modelId] = true
    }

    fun isModelInCooldown(modelId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        return (busyUntilMs[modelId] ?: 0L) > nowMs
    }

    fun isModelRetired(modelId: String): Boolean = retiredModels[modelId] == true

    fun clearDiscoveryAndCooldowns() {
        busyUntilMs.clear()
        retiredModels.clear()
        discoveredGenerateContentModels = null
        discoveredAtMs = 0L
    }

    fun setDiscoveredModelsForTest(models: Set<String>?, nowMs: Long = System.currentTimeMillis()) {
        discoveredGenerateContentModels = models
        discoveredAtMs = nowMs
    }

    fun parseDiscoveredGenerateContentModels(modelsListJson: String): Set<String> {
        if (modelsListJson.isBlank()) return emptySet()
        val found = LinkedHashSet<String>()
        val objRegex = Regex("""\{[^{}]*"name"\s*:\s*"models/([^"]+)"[^{}]*"supportedGenerationMethods"\s*:\s*\[([^\]]*)\]""")
        for (m in objRegex.findAll(modelsListJson)) {
            val id = m.groupValues[1].trim()
            val methods = m.groupValues[2]
            if (id.isNotEmpty() && methods.contains("generateContent", ignoreCase = true)) {
                found.add(id)
            }
        }
        return found
    }

    fun refreshDiscoveryIfNeeded(
        httpClient: OkHttpClient,
        apiKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (apiKey.isBlank()) return
        val cached = discoveredGenerateContentModels
        if (cached != null && (nowMs - discoveredAtMs) < DISCOVERY_TTL_MS) return

        val req = Request.Builder()
            .url("$GEMINI_REST_BASE?key=$apiKey")
            .get()
            .build()
        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    val parsed = parseDiscoveredGenerateContentModels(body)
                    if (parsed.isNotEmpty()) {
                        discoveredGenerateContentModels = parsed
                        discoveredAtMs = nowMs
                    }
                }
            }
        }
    }

    fun getVerifiedCandidateModels(
        roleAllowlist: List<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<String> {
        val discovered = discoveredGenerateContentModels
            ?.takeIf { (nowMs - discoveredAtMs) < DISCOVERY_TTL_MS }
        val nonRetired = roleAllowlist.filterNot { isModelRetired(it) }
        val pool = if (!discovered.isNullOrEmpty()) {
            val intersected = nonRetired.filter { it in discovered }
            if (intersected.isNotEmpty()) intersected else nonRetired
        } else {
            nonRetired
        }
        val healthy = ArrayList<String>(pool.size)
        val busy = ArrayList<Pair<String, Long>>()
        for (model in pool) {
            val until = busyUntilMs[model] ?: 0L
            if (until <= nowMs) healthy.add(model) else busy.add(model to until)
        }
        return healthy + busy.sortedBy { it.second }.map { it.first }
    }

    fun parseRetryDelayMs(responseBody: String): Long? {
        if (responseBody.isBlank()) return null
        val secMatch = Regex(""""retryDelay"\s*:\s*"(\d+(?:\.\d+)?)s"""").find(responseBody)
        if (secMatch != null) {
            val secs = secMatch.groupValues[1].toDoubleOrNull()
            if (secs != null && secs > 0.0) return (secs * 1000.0).toLong().coerceIn(1_000L, 180_000L)
        }
        val msMatch = Regex(""""retryDelay"\s*:\s*"(\d+)ms"""").find(responseBody)
        if (msMatch != null) {
            return msMatch.groupValues[1].toLongOrNull()?.coerceIn(1_000L, 180_000L)
        }
        return null
    }

    fun classifyHttpFailure(httpCode: Int, responseBody: String = ""): GeminiErrorCategory {
        val low = responseBody.lowercase(Locale.US)
        return when (httpCode) {
            400 -> if (low.contains("retired") || low.contains("deprecated") || low.contains("no longer supported")) {
                GeminiErrorCategory.RETIRED_OR_UNSUPPORTED_MODEL
            } else {
                GeminiErrorCategory.INVALID_REQUEST_400
            }
            401 -> GeminiErrorCategory.INVALID_API_KEY_401
            403 -> GeminiErrorCategory.PERMISSION_OR_BILLING_403
            404 -> GeminiErrorCategory.RETIRED_OR_UNSUPPORTED_MODEL
            429 -> GeminiErrorCategory.RATE_LIMITED_429
            500 -> GeminiErrorCategory.SERVER_500
            502, 503 -> GeminiErrorCategory.OVERLOAD_503
            504 -> GeminiErrorCategory.GATEWAY_504
            else -> GeminiErrorCategory.UNKNOWN
        }
    }

    inline fun <T> executeWithModelFallback(
        roleAllowlist: List<String>,
        apiKey: String,
        maxAttempts: Int = roleAllowlist.size,
        nowMs: () -> Long = { System.currentTimeMillis() },
        invokeModel: (modelId: String) -> Pair<GeminiHttpOutcome, T?>,
    ): Pair<T?, ModelFallbackTrace> {
        if (apiKey.isBlank()) {
            return null to ModelFallbackTrace(
                failureReason = "API key is missing.",
                errorCategory = GeminiErrorCategory.INVALID_API_KEY_401,
                stoppedOnFatalError = true,
            )
        }
        val candidates = getVerifiedCandidateModels(roleAllowlist, nowMs()).take(maxAttempts.coerceAtLeast(1))
        if (candidates.isEmpty()) {
            return null to ModelFallbackTrace(
                failureReason = "No verified non-retired models remaining.",
                errorCategory = GeminiErrorCategory.RETIRED_OR_UNSUPPORTED_MODEL,
            )
        }
        val attempted = ArrayList<String>(candidates.size)
        var lastCategory = GeminiErrorCategory.NONE
        var lastReason: String? = null

        for (model in candidates) {
            attempted.add(model)
            val (httpOutcome, parsed) = invokeModel(model)
            if (httpOutcome.isSuccess && parsed != null) {
                return parsed to ModelFallbackTrace(
                    modelUsed = model,
                    attemptedModels = attempted,
                    errorCategory = GeminiErrorCategory.NONE,
                )
            }
            lastCategory = httpOutcome.errorCategory
            lastReason = httpOutcome.errorMessage.ifBlank { "HTTP ${httpOutcome.httpCode}" }

            when (httpOutcome.errorCategory) {
                GeminiErrorCategory.INVALID_API_KEY_401,
                GeminiErrorCategory.PERMISSION_OR_BILLING_403 -> {
                    // Fatal auth/billing errors must terminate immediately — zero wasted failover loops!
                    return null to ModelFallbackTrace(
                        modelUsed = null,
                        attemptedModels = attempted,
                        failureReason = lastReason,
                        errorCategory = httpOutcome.errorCategory,
                        stoppedOnFatalError = true,
                    )
                }
                GeminiErrorCategory.RETIRED_OR_UNSUPPORTED_MODEL -> markModelRetired(model)
                GeminiErrorCategory.RATE_LIMITED_429 -> {
                    val cooldown = httpOutcome.retryDelayMs ?: 60_000L
                    markModelBusy(model, cooldown, nowMs())
                }
                GeminiErrorCategory.OVERLOAD_503,
                GeminiErrorCategory.SERVER_500,
                GeminiErrorCategory.GATEWAY_504 -> markModelBusy(model, 45_000L, nowMs())
                GeminiErrorCategory.TIMEOUT,
                GeminiErrorCategory.NETWORK_ERROR -> markModelBusy(model, 25_000L, nowMs())
                else -> Unit
            }
        }

        return null to ModelFallbackTrace(
            modelUsed = null,
            attemptedModels = attempted,
            failureReason = lastReason ?: "All fallback models exhausted.",
            errorCategory = lastCategory,
        )
    }
}

data class ProvisionalTranscriptPrep(
    val partialTranscript: String = "",
    val prefetchedPackages: List<String> = emptyList(),
    val likelyActionable: Boolean = false,
    val reversibleOnly: Boolean = true,
)

enum class PlanRevisionMode {
    NEW_TASK,
    APPEND_STEPS,
    REPLACE_PENDING,
    CANCEL_PENDING_SEND,
}

data class DynamicPlanRevision(
    val mode: PlanRevisionMode,
    val steps: List<ExecutionStep> = emptyList(),
    val reason: String = "",
)

data class ValidatedPlanResult(
    val isValid: Boolean,
    val sanitizedSteps: List<ExecutionStep> = emptyList(),
    val errors: List<String> = emptyList(),
)

/**
 * Ultra-fast (<2s) AI hybrid command planner for complex freeform English / Hindi / Hinglish
 * natural-language commands and dynamic mid-execution plan revisions.
 *
 * Uses [GeminiModelRegistry] verified non-retired models with low-latency thinking config,
 * `temperature = 0.0`, `401`/`403` immediate termination, `429`/`5xx`/`404` bounded failover,
 * and strict JSON output so complex multi-step commands are understood accurately within ~0.6–1.8s.
 */
class FastAiCommandPlanner(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(1200L, TimeUnit.MILLISECONDS)
        .readTimeout(1900L, TimeUnit.MILLISECONDS)
        .callTimeout(2100L, TimeUnit.MILLISECONDS)
        .build(),
) {

    @Volatile
    var lastFallbackTrace: ModelFallbackTrace = ModelFallbackTrace()
        private set

    /**
     * Understands the user's intent first (receiving BOTH [rawCommand] intact and compact
     * [localAnalysis] / [context]), then decomposes actionable requests into clean steps.
     */
    suspend fun classifyWithTimeout(
        rawCommand: String,
        installedApps: List<InstalledAppInfo>,
        apiKey: String?,
        timeoutMs: Long = 2200L,
        taskId: String = "ai_task_${System.currentTimeMillis()}",
        localAnalysis: LocalNlpAnalysis? = null,
        context: CommandResolutionContext? = null,
    ): CommandClassification? {
        val key = apiKey?.trim().orEmpty()
        if (key.isEmpty() || rawCommand.isBlank()) return null

        return withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) {
                runCatching { GeminiModelRegistry.refreshDiscoveryIfNeeded(httpClient, key) }
                val appHints = installedApps
                    .asSequence()
                    .map { it.label.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .take(45)
                    .joinToString(", ")

                val (result, trace) = GeminiModelRegistry.executeWithModelFallback(
                    roleAllowlist = GeminiModelRegistry.PLANNER_ALLOWLIST,
                    apiKey = key,
                ) { model ->
                    val payloadJson = buildRequestJson(rawCommand, appHints, model, localAnalysis, context)
                    val httpOutcome = callGeminiJsonOutcome(model, key, payloadJson)
                    val parsed = if (httpOutcome.isSuccess) {
                        parseJsonPlan(
                            jsonText = httpOutcome.bodyText.orEmpty(),
                            rawCommand = rawCommand,
                            installedApps = installedApps,
                            taskId = taskId,
                        )
                    } else {
                        null
                    }
                    httpOutcome to parsed
                }
                lastFallbackTrace = trace
                result
            }
        }
    }

    /**
     * Dynamically plans a mid-execution revision (append, replace pending, or cancel incompatible
     * pending steps) when the user speaks or types a follow-up while a task is already running.
     * Completed steps are passed as read-only context so Gemini NEVER repeats completed actions.
     */
    suspend fun planRevisionWithTimeout(
        followUpCommand: String,
        activeTask: PlannedStepTask,
        completedStepIds: Set<String>,
        installedApps: List<InstalledAppInfo>,
        apiKey: String?,
        timeoutMs: Long = 2200L,
    ): DynamicPlanRevision? {
        val key = apiKey?.trim().orEmpty()
        if (key.isEmpty() || followUpCommand.isBlank()) return null

        return withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) {
                val appHints = installedApps.asSequence()
                    .map { it.label.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .take(45)
                    .joinToString(", ")

                val (result, trace) = GeminiModelRegistry.executeWithModelFallback(
                    roleAllowlist = GeminiModelRegistry.PLANNER_ALLOWLIST,
                    apiKey = key,
                ) { model ->
                    val payloadJson = buildRevisionRequestJson(
                        followUpCommand = followUpCommand,
                        activeTask = activeTask,
                        completedStepIds = completedStepIds,
                        appHints = appHints,
                        modelId = model,
                    )
                    val httpOutcome = callGeminiJsonOutcome(model, key, payloadJson)
                    val revision = if (httpOutcome.isSuccess) {
                        parseRevisionJson(
                            jsonText = httpOutcome.bodyText.orEmpty(),
                            followUpCommand = followUpCommand,
                            installedApps = installedApps,
                        )
                    } else {
                        null
                    }
                    httpOutcome to revision
                }
                lastFallbackTrace = trace
                result
            }
        }
    }

    private fun callGeminiJsonOutcome(modelId: String, apiKey: String, payloadJson: String): GeminiHttpOutcome {
        val url = "${GeminiModelRegistry.GEMINI_REST_BASE}/$modelId:generateContent?key=$apiKey"
        val body = payloadJson.toRequestBody(JSON_MEDIA_TYPE)
        val req = Request.Builder()
            .url(url)
            .post(body)
            .build()

        return try {
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val cat = GeminiModelRegistry.classifyHttpFailure(resp.code, raw)
                    val retryDelay = GeminiModelRegistry.parseRetryDelayMs(raw)
                    Log.w(TAG, "FastAiCommandPlanner model=$modelId HTTP ${resp.code} ($cat)")
                    return GeminiHttpOutcome(
                        httpCode = resp.code,
                        errorCategory = cat,
                        errorMessage = "HTTP ${resp.code}",
                        retryDelayMs = retryDelay,
                    )
                }
                if (raw.isBlank()) {
                    return GeminiHttpOutcome(
                        errorCategory = GeminiErrorCategory.UNKNOWN,
                        errorMessage = "Empty Gemini response",
                    )
                }
                val root = parseJsonObject(raw)
                    ?: return GeminiHttpOutcome(errorCategory = GeminiErrorCategory.UNKNOWN, errorMessage = "Invalid JSON envelope")
                val candidates = root["candidates"] as? List<*>
                val first = candidates?.firstOrNull() as? Map<*, *>
                val content = first?.get("content") as? Map<*, *>
                val parts = content?.get("parts") as? List<*>
                val sb = StringBuilder()
                parts?.forEach { part ->
                    val text = (part as? Map<*, *>)?.get("text")?.toString().orEmpty()
                    if (text.isNotBlank()) sb.append(text)
                }
                val extracted = sb.toString().trim()
                if (extracted.isEmpty()) {
                    GeminiHttpOutcome(errorCategory = GeminiErrorCategory.UNKNOWN, errorMessage = "No text candidate")
                } else {
                    GeminiHttpOutcome(bodyText = extracted, httpCode = resp.code, errorCategory = GeminiErrorCategory.NONE)
                }
            }
        } catch (e: java.net.SocketTimeoutException) {
            Log.w(TAG, "FastAiCommandPlanner model=$modelId timeout")
            GeminiHttpOutcome(errorCategory = GeminiErrorCategory.TIMEOUT, errorMessage = "Timeout: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "FastAiCommandPlanner model=$modelId error=${e.javaClass.simpleName}")
            GeminiHttpOutcome(errorCategory = GeminiErrorCategory.NETWORK_ERROR, errorMessage = e.javaClass.simpleName)
        }
    }

    private fun buildRequestJson(
        rawCommand: String,
        appHints: String,
        modelId: String,
        localAnalysis: LocalNlpAnalysis? = null,
        context: CommandResolutionContext? = null,
    ): String {
        val systemPrompt = """
            You are LAVA's Hybrid Natural Language Understanding & Autonomous Step Planning Engine for English, Hindi (Devanagari), and Hinglish (including colloquial/jumbled phrasing like "YouTube khol bhai, lo-fi beats search kar aur pehla video chala de", "Nahi ruk, Chrome nahi YouTube khol", or spoken typos like "than" for "then").
            ALWAYS DO TWO STAGES BEFORE RESPONDING:
            STAGE 1 — UNDERSTAND USER INTENT:
            Read the ENTIRE original utterance carefully and determine what the user truly wants to achieve.
            If it is normal chat/greeting/question (not a device/app task — including "Hello karo", "How are you?"), return {"is_action":false,"understood_goal":"Normal conversation","steps":[]}.
            If critical information is genuinely missing or contradictory and guessing is unsafe, ask ONE clear clarification question: {"is_action":true,"clarification_question":"<One clear question>","steps":[]}.
            If it is an actionable task, write a concise "understood_goal" summarizing ALL distinct tasks the user asked for.
            STAGE 2 — BREAK INTO SHORTEST DIRECT ATOMIC STEPS:
            Decompose the understood goal into the SHORTEST POSSIBLE direct steps with explicit dependencies when needed.
            CRITICAL RULES:
            - NEVER emit a separate "open_app" step before "search", "open_url", "whatsapp_message", "sms_message", or "call" for the same app! Those actions launch directly into the target screen/results in ONE step.
            - NEVER dump later steps or connectors ("and then", "and than", "then open Chrome", "aur phir ...") inside an earlier search query or type text!
            - Example input: "open youtube and search for anything and than open chrome and search anything"
              CORRECT (2 direct steps): {"is_action":true,"understood_goal":"Search 'anything' on YouTube, then search 'anything' on Chrome","steps":[{"action":"search","app":"YouTube","query":"anything"},{"action":"search","app":"Chrome","query":"anything"}]}
            - Example input: "YouTube khol bhai, lo-fi beats search kar aur pehla video chala de."
              CORRECT: {"is_action":true,"understood_goal":"Search lo-fi beats on YouTube and play first video","steps":[{"id":"s1","action":"search","app":"YouTube","query":"lo-fi beats"},{"id":"s2","action":"tap","target":"first video","depends_on":["s1"]}]}
            - Example input: "Pehle Settings open karna, Wi-Fi check karna, phir YouTube par cricket highlights search kar dena."
              CORRECT: {"is_action":true,"understood_goal":"Open Settings, check Wi-Fi, then search cricket highlights on YouTube","steps":[{"id":"s1","action":"open_app","app":"Settings"},{"id":"s2","action":"tap","target":"Wi-Fi","depends_on":["s1"]},{"id":"s3","action":"search","app":"YouTube","query":"cricket highlights"}]}
            - Preserve genuine multi-word search queries like "Tom and Jerry" intact.
            - Keep native apps native (NEVER emit open_url like youtube.com/api.whatsapp.com/instagram.com or route via Chrome when the native app is in Installed apps or open on screen).
            - If the user asks for an app NOT present in Installed apps (and not being installed earlier in the plan), NEVER silently open Chrome! Return {"is_action":true,"clarification_question":"<App> aapke mobile me available nahi hai. Kya main isse Chrome browser me kar du, ya kisi aur installed app me?","understood_goal":"<Goal>","steps":[]}.
            - For genuinely irreversible/consequential actions (deleting files/accounts, payments, final public post publish, form submission), include a "confirm_user" step or set "requires_confirmation":true.
            Allowed step actions (NO step limit — generate as many sequential steps as the complete multi-app task requires):
            - {"id":"<OptionalId>","action":"open_app","app":"<AppName>","depends_on":[...],"verification":"<OptionalCheck>","max_retries":2}
            - {"id":"<OptionalId>","action":"search","app":"<AppName>","query":"<PureSearchQueryOnly>","depends_on":[...]}
            - {"id":"<OptionalId>","action":"whatsapp_message","recipient":"<NameOrNumber>","message":"<Body>","send":true}
            - {"id":"<OptionalId>","action":"sms_message","recipient":"<NameOrNumber>","message":"<Body>","send":true}
            - {"id":"<OptionalId>","action":"call","recipient":"<NameOrNumber>"}
            - {"id":"<OptionalId>","action":"open_url","url":"<https://...>","app":"<OptionalBrowser>"}
            - {"id":"<OptionalId>","action":"tap","target":"<VisibleLabel>","depends_on":[...]}
            - {"id":"<OptionalId>","action":"type","text":"<ExactText>","depends_on":[...]}
            - {"id":"<OptionalId>","action":"scroll","direction":"up|down|left|right"}
            - {"id":"<OptionalId>","action":"back"}
            - {"id":"<OptionalId>","action":"home"}
            - {"id":"<OptionalId>","action":"notification_panel","panel_action":"open|close|open_quick_settings|expand_full"}
            - {"id":"<OptionalId>","action":"wait_operation","operation":"ai_image_generation|ai_video_generation|file_download|apk_download|app_installation|file_upload|cloud_processing|video_rendering|document_generation|data_processing|large_file_transfer","hint":"<OptionalFileOrPkgHint>","output_key":"<ContextKey>"}
            - {"id":"<OptionalId>","action":"wait_condition","appear":"<OptionalButtonOrText>","disappear":"<OptionalLoadingText>","percentage":100,"app":"<OptionalApp>"}
            - {"id":"<OptionalId>","action":"wait_time","mode":"relative|absolute","duration_ms":60000,"clock_time":"<Optional e.g. 3:15 PM>","message":"<ReminderText>"}
            - {"id":"<OptionalId>","action":"notify_user","message":"<NotificationText>"}
            - {"id":"<OptionalId>","action":"file_op","file_action":"create_folder|move|copy|create|save|zip|verify","source":"<PathOrKey>","target":"<TargetPath>","content":"<OptionalText>","output_key":"<ContextKey>"}
            - {"id":"<OptionalId>","action":"install_apk","source_key":"downloaded_apk","package":"<OptionalPkg>"}
            - {"id":"<OptionalId>","action":"share_attach","app":"<WhatsApp|Gmail|Google Drive|Instagram>","recipient":"<OptionalRecipient>","input_key":"<ContextKey>","text":"<OptionalCaptionOrBody>"}
            - {"id":"<OptionalId>","action":"confirm_user","prompt":"<Consequential action requiring user approval>"}
            Return ONLY valid JSON: {"is_action":boolean,"understood_goal":string,"clarification_question":string|null,"summary":string,"steps":[...]}.
        """.trimIndent()

        val userPrompt = buildString {
            append("Original utterance: ")
            append(rawCommand)
            if (localAnalysis != null && localAnalysis.resolvedTranscript != rawCommand.trim()) {
                append("\nResolved references: ").append(localAnalysis.resolvedTranscript)
            }
            if (localAnalysis != null && localAnalysis.clauses.size >= 2) {
                append("\nLocal clauses: ").append(localAnalysis.clauses.joinToString(" | "))
            }
            if (context != null) {
                val ctxParts = listOfNotNull(
                    context.activeForegroundLabel?.let { "activeForegroundApp=$it" },
                    context.lastAppLabel?.let { "lastApp=$it" },
                    context.lastRecipient?.let { "lastRecipient=$it" },
                    context.lastQuery?.let { "lastQuery=$it" },
                    context.pendingUnavailableApp?.let { "pendingUnavailableApp=$it" },
                    context.activeTaskSummary?.let { "activeTask=$it" },
                )
                if (ctxParts.isNotEmpty()) {
                    append("\nPrior context: ").append(ctxParts.joinToString(", "))
                }
            }
            if (appHints.isNotBlank()) {
                append("\nInstalled apps: ")
                append(appHints)
            }
        }

        val thinkingJson = if (modelId.contains("flash-lite")) {
            """"thinkingConfig":{"thinkingBudget":0}"""
        } else {
            """"thinkingConfig":{"thinkingLevel":"minimal"}"""
        }

        return """{"systemInstruction":{"parts":[{"text":${quoteJson(systemPrompt)}}]},"contents":[{"role":"user","parts":[{"text":${quoteJson(userPrompt)}}]}],"generationConfig":{"temperature":0.0,"maxOutputTokens":2048,"responseMimeType":"application/json",$thinkingJson}}"""
    }

    private fun buildRevisionRequestJson(
        followUpCommand: String,
        activeTask: PlannedStepTask,
        completedStepIds: Set<String>,
        appHints: String,
        modelId: String,
    ): String {
        val systemPrompt = """
            You are LAVA's Dynamic Mid-Execution Plan Revision Engine.
            An autonomous task is currently running. The user just gave a follow-up instruction, correction, or addition (English, Hindi, or Hinglish).
            NEVER repeat steps already listed as COMPLETED.
            Choose one mode:
            - "append_steps": keep pending steps and append new steps after them.
            - "replace_pending": cancel incompatible pending steps and replace them with new steps (completed steps remain untouched).
            - "cancel_pending_send": cancel any pending send/submit steps while keeping chat/draft open (e.g. "Message mat bhej, sirf chat open kar").
            - "new_task": completely unrelated new task.
            Return ONLY valid JSON: {"mode":"append_steps|replace_pending|cancel_pending_send|new_task","reason":string,"steps":[...]}.
        """.trimIndent()

        val completedSummary = activeTask.steps
            .filter { it.id in completedStepIds || it.status == StepStatus.COMPLETED }
            .joinToString("; ") { "${it.id}:${it.title}" }
        val pendingSummary = activeTask.steps
            .filter { it.id !in completedStepIds && it.status == StepStatus.PENDING }
            .joinToString("; ") { "${it.id}:${it.title}" }

        val userPrompt = buildString {
            append("Active objective: ").append(activeTask.originalCommand)
            append("\nCompleted steps (DO NOT REPEAT): ").append(completedSummary.ifBlank { "none" })
            append("\nPending steps: ").append(pendingSummary.ifBlank { "none" })
            append("\nUser follow-up: ").append(followUpCommand)
            if (appHints.isNotBlank()) {
                append("\nInstalled apps: ").append(appHints)
            }
        }
        val thinkingJson = if (modelId.contains("flash-lite")) {
            """"thinkingConfig":{"thinkingBudget":0}"""
        } else {
            """"thinkingConfig":{"thinkingLevel":"minimal"}"""
        }
        return """{"systemInstruction":{"parts":[{"text":${quoteJson(systemPrompt)}}]},"contents":[{"role":"user","parts":[{"text":${quoteJson(userPrompt)}}]}],"generationConfig":{"temperature":0.0,"maxOutputTokens":1024,"responseMimeType":"application/json",$thinkingJson}}"""
    }

    companion object {
        private const val TAG = "FastAiCommandPlanner"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val FAST_PLANNER_MODELS: List<String> get() = GeminiModelRegistry.PLANNER_ALLOWLIST

        fun orderPlannerModelsAvoidingBusy(nowMs: Long = System.currentTimeMillis()): List<String> =
            GeminiModelRegistry.getVerifiedCandidateModels(GeminiModelRegistry.PLANNER_ALLOWLIST, nowMs)

        private fun quoteJson(value: String): String {
            val sb = StringBuilder(value.length + 16)
            sb.append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (ch.code < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
            sb.append('"')
            return sb.toString()
        }

        private fun Map<*, *>.str(key: String): String =
            (this[key] as? String)?.trim().orEmpty()

        /**
         * Parses JSON returned by Gemini into a validated [CommandClassification].
         * Zero-dependency pure-Kotlin parser — runs identically on Android and JVM unit tests.
         */
        fun parseJsonPlan(
            jsonText: String,
            rawCommand: String,
            installedApps: List<InstalledAppInfo>,
            taskId: String = "ai_task_${System.currentTimeMillis()}",
        ): CommandClassification? {
            val cleanJson = jsonText.trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val obj = parseJsonObject(cleanJson) ?: return null
            val clarification = obj.str("clarification_question")
            if (clarification.isNotEmpty() && !clarification.equals("null", ignoreCase = true)) {
                return CommandClassification.NeedsClarification(
                    question = clarification,
                    understoodGoal = obj.str("understood_goal"),
                )
            }
            val isAction = (obj["is_action"] as? Boolean) ?: false
            if (!isAction) return CommandClassification.NormalChat

            val stepsArr = obj["steps"] as? List<*> ?: return CommandClassification.NormalChat
            if (stepsArr.isEmpty()) return CommandClassification.NormalChat

            val built = mutableListOf<ExecutionStep>()
            var activePkg: String? = null
            var activeLabel: String? = null
            val rawIdToFinalId = linkedMapOf<String, String>()
            var missingAppName: String? = null
            var missingActionKind: String? = null
            var missingQuery: String? = null
            var missingRecipient: String? = null
            var missingMessage: String? = null
            var missingUrl: String? = null

            fun hasPriorInstall(): Boolean = built.any {
                it.actionKind == StepActionKind.INSTALL_APK ||
                    it.waitOperationKind == WaitOperationKind.APP_INSTALLATION ||
                    it.targetPackage == "com.android.vending" ||
                    it.targetAppQuery?.contains("Play Store", ignoreCase = true) == true
            }

            stepsArr.forEachIndexed { i, elem ->
                val item = elem as? Map<*, *> ?: return@forEachIndexed
                val action = item.str("action").lowercase(Locale.US)
                val rawStepId = item.str("id").ifBlank { "ai_raw_$i" }
                val rawDeps = (item["depends_on"] as? List<*>)
                    ?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                    .orEmpty()
                val verificationReq = item.str("verification")
                val maxRetries = (item["max_retries"] as? Number)?.toInt()?.coerceIn(0, 4) ?: 2
                val requiresConfirmFlag = (item["requires_confirmation"] as? Boolean) ?: false
                val startIndexBefore = built.size
                when (action) {
                    "open_app" -> {
                        val appRaw = StepExecutionPlanner.cleanAppNameQuery(item.str("app"))
                        if (appRaw.isEmpty()) return@forEachIndexed
                        val resolved = StepExecutionPlanner.resolveInstalledApp(appRaw, installedApps)
                        if (installedApps.isNotEmpty() &&
                            resolved == null &&
                            !StepExecutionPlanner.isBuiltInAlwaysPresentTarget(appRaw) &&
                            !hasPriorInstall() &&
                            missingAppName == null
                        ) {
                            missingAppName = appRaw
                            missingActionKind = "OPEN_APP"
                        }
                        val label = resolved?.label ?: appRaw
                        val pkg = resolved?.packageName
                        activePkg = pkg
                        activeLabel = label
                        built.add(
                            ExecutionStep(
                                id = "ai_open_$i",
                                index = built.size + 1,
                                title = "Open $label",
                                actionKind = StepActionKind.OPEN_APP,
                                mode = StepExecutionMode.DIRECT,
                                detail = "Launch native app directly",
                                targetAppQuery = label,
                                targetPackage = pkg,
                            )
                        )
                    }

                    "search" -> {
                        val rawQuery = item.str("query")
                        if (rawQuery.isEmpty()) return@forEachIndexed
                        val contaminatedSplit = StepExecutionPlanner.splitContaminatedTypeText(rawQuery, installedApps)
                        val query = contaminatedSplit?.first ?: rawQuery
                        val appRaw = StepExecutionPlanner.cleanAppNameQuery(item.str("app"))
                        val resolved = if (appRaw.isNotEmpty()) {
                            StepExecutionPlanner.resolveInstalledApp(appRaw, installedApps)
                        } else {
                            activePkg?.let { pkg -> InstalledAppInfo(activeLabel ?: pkg, pkg) }
                        }
                        var label = resolved?.label ?: appRaw.ifBlank { activeLabel ?: "App" }
                        var pkg = resolved?.packageName ?: activePkg
                        var isBrowser = StepExecutionPlanner.isBrowserAppQueryOrPackage(pkg ?: label)

                        if (isBrowser) {
                            val domainInQuery = StepExecutionPlanner.matchUrlToNativeApp(query)
                            val explicitBrowser = StepExecutionPlanner.isBrowserExplicitlyConfirmed(rawCommand)
                            if (domainInQuery != null && !explicitBrowser) {
                                val nativeResolved = StepExecutionPlanner.resolveInstalledApp(domainInQuery.appName, installedApps)
                                    ?: domainInQuery.candidatePackages.firstNotNullOfOrNull {
                                        StepExecutionPlanner.resolveInstalledApp(it, installedApps)
                                    }
                                if (nativeResolved != null) {
                                    label = nativeResolved.label
                                    pkg = nativeResolved.packageName
                                    isBrowser = false
                                    activePkg = pkg
                                    activeLabel = label
                                    if (!domainInQuery.extractedSearchQuery.isNullOrBlank()) {
                                        built.add(
                                            ExecutionStep(
                                                id = "ai_in_app_search_$i",
                                                index = built.size + 1,
                                                title = "Search \"${domainInQuery.extractedSearchQuery}\" directly in $label",
                                                actionKind = StepActionKind.IN_APP_SEARCH_INTENT,
                                                mode = StepExecutionMode.DIRECT,
                                                detail = "Redirected native app search",
                                                targetAppQuery = label,
                                                targetPackage = pkg,
                                                textPayload = domainInQuery.extractedSearchQuery,
                                            )
                                        )
                                    } else {
                                        built.add(
                                            ExecutionStep(
                                                id = "ai_open_$i",
                                                index = built.size + 1,
                                                title = "Open $label",
                                                actionKind = StepActionKind.OPEN_APP,
                                                mode = StepExecutionMode.DIRECT,
                                                detail = "Redirected native app launch",
                                                targetAppQuery = label,
                                                targetPackage = pkg,
                                            )
                                        )
                                    }
                                } else {
                                    if (installedApps.isNotEmpty() && !hasPriorInstall() && missingAppName == null) {
                                        missingAppName = domainInQuery.appName
                                        missingActionKind = if (!domainInQuery.extractedSearchQuery.isNullOrBlank()) "SEARCH" else "OPEN_APP"
                                        missingQuery = domainInQuery.extractedSearchQuery
                                        missingUrl = query
                                    }
                                    val encoded = URLEncoder.encode(query, "UTF-8")
                                    built.add(
                                        ExecutionStep(
                                            id = "ai_browser_search_$i",
                                            index = built.size + 1,
                                            title = "Search \"$query\" directly in $label",
                                            actionKind = StepActionKind.OPEN_BROWSER_SEARCH_URL,
                                            mode = StepExecutionMode.DIRECT,
                                            detail = "Open search results directly (no blank tab)",
                                            targetAppQuery = label,
                                            targetPackage = pkg,
                                            textPayload = query,
                                            url = "https://www.google.com/search?q=$encoded",
                                        )
                                    )
                                }
                            } else {
                                activePkg = pkg
                                activeLabel = label
                                val encoded = URLEncoder.encode(query, "UTF-8")
                                built.add(
                                    ExecutionStep(
                                        id = "ai_browser_search_$i",
                                        index = built.size + 1,
                                        title = "Search \"$query\" directly in $label",
                                        actionKind = StepActionKind.OPEN_BROWSER_SEARCH_URL,
                                        mode = StepExecutionMode.DIRECT,
                                        detail = "Open search results directly (no blank tab)",
                                        targetAppQuery = label,
                                        targetPackage = pkg,
                                        textPayload = query,
                                        url = "https://www.google.com/search?q=$encoded",
                                    )
                                )
                            }
                        } else {
                            if (installedApps.isNotEmpty() &&
                                appRaw.isNotEmpty() &&
                                resolved == null &&
                                !StepExecutionPlanner.isBuiltInAlwaysPresentTarget(appRaw) &&
                                !hasPriorInstall() &&
                                missingAppName == null
                            ) {
                                missingAppName = appRaw
                                missingActionKind = "SEARCH"
                                missingQuery = query
                            }
                            activePkg = pkg
                            activeLabel = label
                            built.add(
                                ExecutionStep(
                                    id = "ai_in_app_search_$i",
                                    index = built.size + 1,
                                    title = "Search \"$query\" directly in $label",
                                    actionKind = StepActionKind.IN_APP_SEARCH_INTENT,
                                    mode = StepExecutionMode.DIRECT,
                                    detail = "Direct native app search",
                                    targetAppQuery = label,
                                    targetPackage = pkg,
                                    textPayload = query,
                                )
                            )
                        }
                        if (contaminatedSplit != null) {
                            contaminatedSplit.second.forEach { tailStep ->
                                built.add(tailStep)
                                if (!tailStep.targetPackage.isNullOrBlank()) {
                                    activePkg = tailStep.targetPackage
                                    activeLabel = tailStep.targetAppQuery ?: activeLabel
                                }
                            }
                        }
                    }

                    "whatsapp_message", "sms_message" -> {
                        val recipient = item.str("recipient")
                        val body = item.str("message").ifBlank { "Hi" }
                        val shouldSend = (item["send"] as? Boolean) ?: true
                        if (recipient.isEmpty()) return@forEachIndexed
                        val isSms = action == "sms_message"
                        val appLabel = if (isSms) "Messages" else "WhatsApp"
                        val waResolved = if (!isSms) {
                            StepExecutionPlanner.resolveInstalledApp("WhatsApp", installedApps)
                        } else {
                            null
                        }
                        if (!isSms &&
                            installedApps.isNotEmpty() &&
                            waResolved == null &&
                            !hasPriorInstall() &&
                            !StepExecutionPlanner.isBrowserExplicitlyConfirmed(rawCommand) &&
                            missingAppName == null
                        ) {
                            missingAppName = "WhatsApp"
                            missingActionKind = "WHATSAPP_MESSAGE"
                            missingRecipient = recipient
                            missingMessage = body
                        }
                        val pkg = if (isSms) {
                            StepExecutionPlanner.resolveInstalledApp("Messages", installedApps)?.packageName
                                ?: "com.google.android.apps.messaging"
                        } else {
                            waResolved?.packageName ?: "com.whatsapp"
                        }
                        activePkg = pkg
                        activeLabel = appLabel
                        built.add(
                            ExecutionStep(
                                id = "ai_chat_$i",
                                index = built.size + 1,
                                title = "Open $appLabel chat with $recipient",
                                actionKind = if (isSms) StepActionKind.DIRECT_SMS_CHAT else StepActionKind.DIRECT_WHATSAPP_CHAT,
                                mode = StepExecutionMode.DIRECT,
                                detail = "Direct contact lookup + pre-filled message",
                                targetAppQuery = appLabel,
                                targetPackage = pkg,
                                recipient = recipient,
                                textPayload = body,
                            )
                        )
                        if (shouldSend) {
                            built.add(
                                ExecutionStep(
                                    id = "ai_send_$i",
                                    index = built.size + 1,
                                    title = "Send message to $recipient",
                                    actionKind = StepActionKind.CLICK_SEND_BUTTON,
                                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                                    detail = "Auto-tap Send button via Accessibility",
                                    targetAppQuery = appLabel,
                                    targetPackage = pkg,
                                    recipient = recipient,
                                    textPayload = body,
                                )
                            )
                        }
                    }

                    "call" -> {
                        val recipient = item.str("recipient")
                        if (recipient.isEmpty()) return@forEachIndexed
                        built.add(
                            ExecutionStep(
                                id = "ai_call_$i",
                                index = built.size + 1,
                                title = "Dial $recipient directly",
                                actionKind = StepActionKind.DIRECT_PHONE_CALL,
                                mode = StepExecutionMode.DIRECT,
                                recipient = recipient,
                            )
                        )
                    }

                    "open_url" -> {
                        val rawUrl = item.str("url")
                        if (rawUrl.isEmpty()) return@forEachIndexed
                        val normalizedUrl = if (rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true)) {
                            rawUrl
                        } else {
                            "https://$rawUrl"
                        }
                        val appRaw = StepExecutionPlanner.cleanAppNameQuery(item.str("app"))
                        val resolved = StepExecutionPlanner.resolveInstalledApp(appRaw, installedApps)
                        val domainMatch = StepExecutionPlanner.matchUrlToNativeApp(normalizedUrl)
                        val explicitBrowser = StepExecutionPlanner.isBrowserExplicitlyConfirmed(rawCommand) &&
                            (appRaw.isEmpty() || StepExecutionPlanner.isBrowserAppQueryOrPackage(resolved?.packageName ?: appRaw))

                        if (domainMatch != null && !explicitBrowser) {
                            val nativeResolved = StepExecutionPlanner.resolveInstalledApp(domainMatch.appName, installedApps)
                                ?: domainMatch.candidatePackages.firstNotNullOfOrNull {
                                    StepExecutionPlanner.resolveInstalledApp(it, installedApps)
                                }
                            if (nativeResolved != null) {
                                activePkg = nativeResolved.packageName
                                activeLabel = nativeResolved.label
                                if (!domainMatch.extractedSearchQuery.isNullOrBlank()) {
                                    built.add(
                                        ExecutionStep(
                                            id = "ai_native_search_$i",
                                            index = built.size + 1,
                                            title = "Search \"${domainMatch.extractedSearchQuery}\" directly in ${nativeResolved.label}",
                                            actionKind = StepActionKind.IN_APP_SEARCH_INTENT,
                                            mode = StepExecutionMode.DIRECT,
                                            detail = "Native app prioritized over browser URL",
                                            targetAppQuery = nativeResolved.label,
                                            targetPackage = nativeResolved.packageName,
                                            textPayload = domainMatch.extractedSearchQuery,
                                        )
                                    )
                                } else if (domainMatch.isHomeOrGenericUrl) {
                                    built.add(
                                        ExecutionStep(
                                            id = "ai_native_open_$i",
                                            index = built.size + 1,
                                            title = "Open ${nativeResolved.label}",
                                            actionKind = StepActionKind.OPEN_APP,
                                            mode = StepExecutionMode.DIRECT,
                                            detail = "Native app prioritized over browser URL",
                                            targetAppQuery = nativeResolved.label,
                                            targetPackage = nativeResolved.packageName,
                                        )
                                    )
                                } else {
                                    built.add(
                                        ExecutionStep(
                                            id = "ai_url_$i",
                                            index = built.size + 1,
                                            title = "Open in ${nativeResolved.label}",
                                            actionKind = StepActionKind.OPEN_URL,
                                            mode = StepExecutionMode.DIRECT,
                                            targetAppQuery = nativeResolved.label,
                                            targetPackage = nativeResolved.packageName,
                                            url = normalizedUrl,
                                        )
                                    )
                                }
                            } else {
                                if (installedApps.isNotEmpty() && !hasPriorInstall() && missingAppName == null) {
                                    missingAppName = domainMatch.appName
                                    missingActionKind = if (!domainMatch.extractedSearchQuery.isNullOrBlank()) "SEARCH" else "OPEN_URL"
                                    missingQuery = domainMatch.extractedSearchQuery
                                    missingUrl = normalizedUrl
                                }
                                built.add(
                                    ExecutionStep(
                                        id = "ai_url_$i",
                                        index = built.size + 1,
                                        title = "Open $normalizedUrl",
                                        actionKind = StepActionKind.OPEN_URL,
                                        mode = StepExecutionMode.DIRECT,
                                        targetAppQuery = resolved?.label ?: appRaw.takeIf { it.isNotEmpty() },
                                        targetPackage = resolved?.packageName,
                                        url = normalizedUrl,
                                    )
                                )
                            }
                        } else {
                            built.add(
                                ExecutionStep(
                                    id = "ai_url_$i",
                                    index = built.size + 1,
                                    title = "Open $normalizedUrl",
                                    actionKind = StepActionKind.OPEN_URL,
                                    mode = StepExecutionMode.DIRECT,
                                    targetAppQuery = resolved?.label ?: appRaw.takeIf { it.isNotEmpty() },
                                    targetPackage = resolved?.packageName,
                                    url = normalizedUrl,
                                )
                            )
                        }
                    }

                    "tap" -> {
                        val target = item.str("target")
                        if (target.isEmpty()) return@forEachIndexed
                        built.add(
                            ExecutionStep(
                                id = "ai_tap_$i",
                                index = built.size + 1,
                                title = "Tap \"$target\"",
                                actionKind = StepActionKind.TAP_ELEMENT,
                                mode = StepExecutionMode.ACCESSIBILITY_UI,
                                targetElementQuery = target,
                                targetPackage = activePkg,
                            )
                        )
                    }

                    "type" -> {
                        val rawText = item.str("text")
                        if (rawText.isEmpty()) return@forEachIndexed
                        val contaminatedSplit = StepExecutionPlanner.splitContaminatedTypeText(rawText, installedApps)
                        val text = contaminatedSplit?.first ?: rawText
                        built.add(
                            ExecutionStep(
                                id = "ai_type_$i",
                                index = built.size + 1,
                                title = "Type \"${text.take(28)}\"",
                                actionKind = StepActionKind.TYPE_TEXT,
                                mode = StepExecutionMode.ACCESSIBILITY_UI,
                                textPayload = text,
                                targetPackage = activePkg,
                            )
                        )
                        if (contaminatedSplit != null) {
                            contaminatedSplit.second.forEach { tailStep ->
                                built.add(tailStep)
                                if (!tailStep.targetPackage.isNullOrBlank()) {
                                    activePkg = tailStep.targetPackage
                                    activeLabel = tailStep.targetAppQuery ?: activeLabel
                                }
                            }
                        }
                    }

                    "scroll" -> {
                        val dir = when (item.str("direction").lowercase(Locale.US)) {
                            "up" -> ScrollDirection.UP
                            "left" -> ScrollDirection.LEFT
                            "right" -> ScrollDirection.RIGHT
                            else -> ScrollDirection.DOWN
                        }
                        built.add(
                            ExecutionStep(
                                id = "ai_scroll_$i",
                                index = built.size + 1,
                                title = "Scroll ${dir.apiValue}",
                                actionKind = StepActionKind.SCROLL_SCREEN,
                                mode = StepExecutionMode.ACCESSIBILITY_UI,
                                scrollDirection = dir,
                            )
                        )
                    }

                    "back" -> built.add(
                        ExecutionStep(
                            id = "ai_back_$i",
                            index = built.size + 1,
                            title = "Navigate Back",
                            actionKind = StepActionKind.NAVIGATE_BACK,
                            mode = StepExecutionMode.DIRECT,
                        )
                    )

                    "home" -> built.add(
                        ExecutionStep(
                            id = "ai_home_$i",
                            index = built.size + 1,
                            title = "Go to Home Screen",
                            actionKind = StepActionKind.NAVIGATE_HOME,
                            mode = StepExecutionMode.DIRECT,
                        )
                    )

                    "notification_panel" -> {
                        val panelAction = item.str("panel_action").ifBlank { "open" }
                        built.add(
                            ExecutionStep(
                                id = "ai_panel_$i",
                                index = built.size + 1,
                                title = "Notification Panel ($panelAction)",
                                actionKind = StepActionKind.NOTIFICATION_PANEL,
                                mode = StepExecutionMode.DIRECT,
                                panelAction = panelAction,
                            )
                        )
                    }

                    "wait_operation" -> {
                        val opName = item.str("operation").uppercase(Locale.US)
                        val opKind = runCatching { WaitOperationKind.valueOf(opName) }
                            .getOrDefault(WaitOperationKind.CLOUD_PROCESSING)
                        val hint = item.str("hint").ifBlank { null }
                        val outKey = item.str("output_key").ifBlank { null }
                        built.add(
                            ExecutionStep(
                                id = "ai_wait_op_$i",
                                index = built.size + 1,
                                title = "Wait for ${opKind.name.lowercase(Locale.US).replace('_', ' ')}",
                                actionKind = StepActionKind.WAIT_FOR_OPERATION,
                                mode = StepExecutionMode.ACCESSIBILITY_UI,
                                detail = "Monitor using Waiting Operation Interval & verify completion",
                                waitOperationKind = opKind,
                                textPayload = hint,
                                targetPackage = activePkg,
                                contextOutputKey = outKey,
                            )
                        )
                    }

                    "wait_condition" -> {
                        val appear = item.str("appear").ifBlank { null }
                        val disappear = item.str("disappear").ifBlank { null }
                        val pct = (item["percentage"] as? Number)?.toInt()?.takeIf { it in 1..100 }
                        val appRaw = item.str("app").ifBlank { null }
                        val resolved = appRaw?.let { StepExecutionPlanner.resolveInstalledApp(it, installedApps) }
                        built.add(
                            ExecutionStep(
                                id = "ai_wait_cond_$i",
                                index = built.size + 1,
                                title = when {
                                    appear != null -> "Wait until \"$appear\" appears"
                                    disappear != null -> "Wait until \"$disappear\" disappears"
                                    pct != null -> "Wait until $pct% reached"
                                    else -> "Wait for screen condition"
                                },
                                actionKind = StepActionKind.WAIT_FOR_CONDITION,
                                mode = StepExecutionMode.ACCESSIBILITY_UI,
                                waitOperationKind = WaitOperationKind.UI_CONDITION,
                                waitConditionText = appear,
                                waitDisappearText = disappear,
                                waitTargetPercentage = pct,
                                targetElementQuery = appear,
                                targetAppQuery = resolved?.label ?: appRaw,
                                targetPackage = resolved?.packageName ?: activePkg,
                            )
                        )
                    }

                    "wait_time" -> {
                        val modeStr = item.str("mode").lowercase(Locale.US)
                        val clockStr = item.str("clock_time")
                        val durMs = (item["duration_ms"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
                        val msg = item.str("message").ifBlank { "Scheduled time reached." }
                        val absParsed = if (modeStr == "absolute" || clockStr.isNotBlank()) {
                            NaturalTimeParser.parseAbsoluteTime("at $clockStr")
                        } else {
                            null
                        }
                        val effectiveMode = if (absParsed != null) TimeWaitMode.ABSOLUTE_CLOCK_TIME else TimeWaitMode.RELATIVE_DURATION
                        built.add(
                            ExecutionStep(
                                id = "ai_wait_time_$i",
                                index = built.size + 1,
                                title = if (absParsed != null) "Wait until ${absParsed.displayTimeLabel}" else "Wait ${NaturalTimeParser.formatDuration(durMs)}",
                                actionKind = StepActionKind.WAIT_FOR_TIME,
                                mode = StepExecutionMode.DIRECT,
                                waitMs = if (absParsed != null) absParsed.durationMs else durMs,
                                timeWaitMode = effectiveMode,
                                targetEpochMs = absParsed?.targetEpochMs ?: 0L,
                                textPayload = msg,
                            )
                        )
                    }

                    "notify_user" -> {
                        val msg = item.str("message").ifBlank { "Task update ready." }
                        built.add(
                            ExecutionStep(
                                id = "ai_notify_$i",
                                index = built.size + 1,
                                title = "Notify user",
                                actionKind = StepActionKind.NOTIFY_USER,
                                mode = StepExecutionMode.DIRECT,
                                textPayload = msg,
                            )
                        )
                    }

                    "file_op" -> {
                        val fa = item.str("file_action").ifBlank { "verify" }
                        val src = item.str("source").ifBlank { null }
                        val tgt = item.str("target").ifBlank { null }
                        val content = item.str("content").ifBlank { null }
                        val outKey = item.str("output_key").ifBlank { null }
                        built.add(
                            ExecutionStep(
                                id = "ai_file_$i",
                                index = built.size + 1,
                                title = "File: $fa ${src.orEmpty()}".trim(),
                                actionKind = StepActionKind.FILE_OPERATION,
                                mode = StepExecutionMode.DIRECT,
                                fileAction = fa,
                                fileSourcePath = src,
                                fileTargetPath = tgt,
                                textPayload = content,
                                contextOutputKey = outKey,
                            )
                        )
                    }

                    "install_apk" -> {
                        val srcKey = item.str("source_key").ifBlank { "downloaded_apk" }
                        val pkg = item.str("package").ifBlank { null }
                        built.add(
                            ExecutionStep(
                                id = "ai_install_$i",
                                index = built.size + 1,
                                title = "Install application",
                                actionKind = StepActionKind.INSTALL_APK,
                                mode = StepExecutionMode.ACCESSIBILITY_UI,
                                targetPackage = pkg,
                                waitOperationKind = WaitOperationKind.APP_INSTALLATION,
                                contextInputKey = srcKey,
                                contextOutputKey = "installed_package",
                            )
                        )
                    }

                    "share_attach" -> {
                        val appRaw = StepExecutionPlanner.cleanAppNameQuery(item.str("app"))
                        val resolved = StepExecutionPlanner.resolveInstalledApp(appRaw, installedApps)
                        val recipient = item.str("recipient").ifBlank { null }
                        val inputKey = item.str("input_key").ifBlank { "latest_download" }
                        val text = item.str("text").ifBlank { null }
                        activePkg = resolved?.packageName ?: activePkg
                        activeLabel = resolved?.label ?: appRaw.ifBlank { activeLabel }
                        built.add(
                            ExecutionStep(
                                id = "ai_share_$i",
                                index = built.size + 1,
                                title = "Share/attach via ${activeLabel ?: "app"}",
                                actionKind = StepActionKind.SHARE_OR_ATTACH_CONTENT,
                                mode = StepExecutionMode.ACCESSIBILITY_UI,
                                targetAppQuery = activeLabel,
                                targetPackage = activePkg,
                                recipient = recipient,
                                textPayload = text,
                                contextInputKey = inputKey,
                            )
                        )
                    }

                    "confirm_user" -> {
                        val prompt = item.str("prompt").ifBlank { "Confirm consequential action" }
                        built.add(
                            ExecutionStep(
                                id = "ai_confirm_$i",
                                index = built.size + 1,
                                title = "Confirm: ${prompt.take(40)}",
                                actionKind = StepActionKind.USER_CONFIRMATION_GATE,
                                mode = StepExecutionMode.DIRECT,
                                textPayload = prompt,
                                requiresConfirmation = true,
                            )
                        )
                    }
                }
                if (built.size > startIndexBefore) {
                    val firstAdded = built[startIndexBefore]
                    built[startIndexBefore] = firstAdded.copy(
                        dependencies = rawDeps,
                        verificationRequirement = verificationReq.ifBlank { firstAdded.verificationRequirement },
                        maxRetries = maxRetries,
                        requiresConfirmation = firstAdded.requiresConfirmation || requiresConfirmFlag,
                    )
                    rawIdToFinalId[rawStepId] = firstAdded.id
                }
            }

            if (missingAppName != null) {
                return CommandClassification.NeedsClarification(
                    question = StepExecutionPlanner.buildUnavailableAppClarificationQuestion(
                        appName = missingAppName!!,
                        actionKind = missingActionKind ?: "OPEN_APP",
                        query = missingQuery,
                    ),
                    understoodGoal = obj.str("understood_goal").ifBlank { rawCommand },
                    unavailableAppName = missingAppName,
                    pendingActionKind = missingActionKind,
                    pendingQuery = missingQuery,
                    pendingRecipient = missingRecipient,
                    pendingMessage = missingMessage,
                    pendingUrl = missingUrl,
                )
            }

            if (built.isEmpty()) return CommandClassification.NormalChat
            val compact = StepExecutionPlanner.deduplicateRedundantSteps(built)
            val preReindexToFinalId = linkedMapOf<String, String>()
            val provisionalReindexed = compact.mapIndexed { idx, s ->
                val newId = "step_${idx + 1}_${s.actionKind.name.lowercase(Locale.US)}"
                preReindexToFinalId[s.id] = newId
                s.copy(id = newId, index = idx + 1)
            }
            val remapped = provisionalReindexed.map { step ->
                val mappedDeps = step.dependencies.mapNotNull { depRaw ->
                    val preId = rawIdToFinalId[depRaw] ?: depRaw
                    preReindexToFinalId[preId]?.takeIf { it != step.id }
                }.distinct()
                step.copy(dependencies = mappedDeps)
            }
            val validated = validatePlannedSteps(remapped, installedApps)
            if (!validated.isValid || validated.sanitizedSteps.isEmpty()) return null
            val reindexed = validated.sanitizedSteps
            val summary = obj.str("understood_goal")
                .ifBlank { obj.str("summary") }
                .ifBlank {
                    if (reindexed.size == 1) reindexed.first().title else rawCommand.take(42)
                }
            return CommandClassification.ActionPlan(
                PlannedStepTask(
                    id = taskId,
                    originalCommand = rawCommand,
                    summaryTitle = summary,
                    steps = reindexed,
                    targetAppPackage = reindexed.firstOrNull { !it.targetPackage.isNullOrBlank() }?.targetPackage,
                    targetAppLabel = reindexed.firstOrNull { !it.targetAppQuery.isNullOrBlank() }?.targetAppQuery,
                )
            )
        }

        /**
         * Parses a dynamic mid-execution revision JSON produced by [planRevisionWithTimeout].
         */
        fun parseRevisionJson(
            jsonText: String,
            followUpCommand: String,
            installedApps: List<InstalledAppInfo>,
        ): DynamicPlanRevision? {
            val cleanJson = jsonText.trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val obj = parseJsonObject(cleanJson) ?: return null
            val modeRaw = obj.str("mode").lowercase(Locale.US)
            val mode = when (modeRaw) {
                "append_steps" -> PlanRevisionMode.APPEND_STEPS
                "replace_pending" -> PlanRevisionMode.REPLACE_PENDING
                "cancel_pending_send" -> PlanRevisionMode.CANCEL_PENDING_SEND
                "new_task" -> PlanRevisionMode.NEW_TASK
                else -> return null
            }
            val reason = obj.str("reason")
            if (mode == PlanRevisionMode.CANCEL_PENDING_SEND) {
                return DynamicPlanRevision(mode = mode, steps = emptyList(), reason = reason)
            }
            val wrappedJson = """{"is_action":true,"understood_goal":${quoteJson(reason.ifBlank { followUpCommand })},"steps":${
                extractRawArraySubstring(cleanJson, "steps") ?: "[]"
            }}"""
            val parsed = parseJsonPlan(wrappedJson, followUpCommand, installedApps)
            val steps = (parsed as? CommandClassification.ActionPlan)?.task?.steps.orEmpty()
            return DynamicPlanRevision(mode = mode, steps = steps, reason = reason)
        }

        private fun extractRawArraySubstring(json: String, key: String): String? {
            val keyIdx = json.indexOf("\"$key\"")
            if (keyIdx < 0) return null
            val arrStart = json.indexOf('[', keyIdx)
            if (arrStart < 0) return null
            var depth = 0
            var inStr = false
            var escaped = false
            for (i in arrStart until json.length) {
                val c = json[i]
                if (inStr) {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == '"') inStr = false
                } else {
                    when (c) {
                        '"' -> inStr = true
                        '[' -> depth++
                        ']' -> {
                            depth--
                            if (depth == 0) return json.substring(arrStart, i + 1)
                        }
                    }
                }
            }
            return null
        }

        /**
         * Strict schema & safety validator for AI-generated execution plans:
         * - Rejects empty/malformed payloads.
         * - Detects circular or self dependencies in the step graph.
         * - Enforces confirmation on destructive/irreversible file delete/payment actions.
         */
        fun validatePlannedSteps(
            steps: List<ExecutionStep>,
            installedApps: List<InstalledAppInfo> = emptyList(),
        ): ValidatedPlanResult {
            if (steps.isEmpty()) {
                return ValidatedPlanResult(isValid = false, errors = listOf("Empty step list"))
            }
            val errors = mutableListOf<String>()
            val knownIds = steps.map { it.id }.toSet()
            val depMap = steps.associate { it.id to it.dependencies }

            // Cycle detection (DFS 3-color)
            val state = hashMapOf<String, Int>() // 0=unvisited, 1=visiting, 2=done
            fun hasCycle(id: String): Boolean {
                val cur = state[id] ?: 0
                if (cur == 1) return true
                if (cur == 2) return false
                state[id] = 1
                for (dep in depMap[id].orEmpty()) {
                    if (dep in knownIds && hasCycle(dep)) return true
                }
                state[id] = 2
                return false
            }
            for (s in steps) {
                if (hasCycle(s.id)) {
                    errors.add("Circular dependency detected at ${s.id}")
                    break
                }
            }

            val sanitized = steps.mapIndexed { idx, step ->
                when (step.actionKind) {
                    StepActionKind.OPEN_APP -> {
                        if (step.targetAppQuery.isNullOrBlank() && step.targetPackage.isNullOrBlank()) {
                            errors.add("Step ${step.id} OPEN_APP missing target app")
                        }
                    }
                    StepActionKind.TYPE_TEXT, StepActionKind.IN_APP_SEARCH_INTENT -> {
                        if (step.textPayload.isNullOrBlank()) {
                            errors.add("Step ${step.id} ${step.actionKind} missing textPayload")
                        }
                    }
                    StepActionKind.TAP_ELEMENT -> {
                        if (step.targetElementQuery.isNullOrBlank()) {
                            errors.add("Step ${step.id} TAP_ELEMENT missing targetElementQuery")
                        }
                    }
                    else -> Unit
                }

                // Auto-enforce confirmation on genuinely irreversible delete/payment operations
                val isDestructive = (step.actionKind == StepActionKind.FILE_OPERATION &&
                    step.fileAction?.lowercase(Locale.US) in setOf("delete", "remove", "wipe")) ||
                    Regex("""\b(?:pay\s+now|confirm\s+payment|delete\s+account|permanently\s+delete)\b""", RegexOption.IGNORE_CASE)
                        .containsMatchIn("${step.title} ${step.targetElementQuery.orEmpty()}")
                val validDeps = step.dependencies.filter { it in knownIds && it != step.id }
                step.copy(
                    index = idx + 1,
                    dependencies = validDeps,
                    requiresConfirmation = step.requiresConfirmation || isDestructive,
                )
            }

            return ValidatedPlanResult(
                isValid = errors.isEmpty(),
                sanitizedSteps = sanitized,
                errors = errors,
            )
        }

        /**
         * Streaming voice-compatible provisional preparation (100% safe & reversible):
         * Parses partial user speech transcripts to pre-resolve target app packages and
         * UI Memory prefetch keys so execution starts immediately once the final intent settles.
         * NEVER executes UI clicks, typing, messages, calls, or any irreversible action!
         */
        fun extractProvisionalPrep(
            partialTranscript: String,
            installedApps: List<InstalledAppInfo>,
        ): ProvisionalTranscriptPrep {
            val trimmed = partialTranscript.trim()
            if (trimmed.length < 4) return ProvisionalTranscriptPrep()
            val lower = trimmed.lowercase(Locale.US)

            val matchedApps = installedApps.filter { app ->
                val label = app.label.trim().lowercase(Locale.US)
                label.length >= 3 && Regex("""\b${Regex.escape(label)}\b""").containsMatchIn(lower)
            }.distinctBy { it.packageName }

            val aliasHints = listOf("youtube", "chrome", "whatsapp", "settings", "instagram", "spotify", "gmail", "maps")
                .filter { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(lower) }
                .mapNotNull { StepExecutionPlanner.resolveInstalledApp(it, installedApps) }

            val resolvedPackages = (matchedApps + aliasHints)
                .map { it.packageName }
                .distinct()

            val mightBeAction = StepExecutionPlanner.mightBeComplexActionCommand(trimmed, installedApps)
            return ProvisionalTranscriptPrep(
                partialTranscript = trimmed,
                prefetchedPackages = resolvedPackages,
                likelyActionable = mightBeAction || resolvedPackages.isNotEmpty(),
                reversibleOnly = true,
            )
        }

        private fun parseJsonObject(raw: String): Map<String, Any?>? {
            val start = raw.indexOf('{')
            val end = raw.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            return runCatching {
                @Suppress("UNCHECKED_CAST")
                TinyJsonReader(raw.substring(start, end + 1)).parseValue() as? Map<String, Any?>
            }.getOrNull()
        }
    }

    private class TinyJsonReader(private val s: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            if (pos >= s.length) return null
            return when (s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> { pos += 4; true }
                'f' -> { pos += 5; false }
                'n' -> { pos += 4; null }
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') { pos++; return map }
            while (pos < s.length) {
                skipWs()
                val key = parseString()
                skipWs()
                if (pos < s.length && s[pos] == ':') pos++
                map[key] = parseValue()
                skipWs()
                if (pos < s.length && s[pos] == ',') { pos++; continue }
                if (pos < s.length && s[pos] == '}') { pos++; break }
                break
            }
            return map
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') { pos++; return list }
            while (pos < s.length) {
                list.add(parseValue())
                skipWs()
                if (pos < s.length && s[pos] == ',') { pos++; continue }
                if (pos < s.length && s[pos] == ']') { pos++; break }
                break
            }
            return list
        }

        private fun parseString(): String {
            if (pos < s.length && s[pos] == '"') pos++
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' && pos < s.length -> when (val esc = s[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> if (pos + 4 <= s.length) {
                            sb.append(s.substring(pos, pos + 4).toInt(16).toChar())
                            pos += 4
                        }
                        else -> sb.append(esc)
                    }
                    else -> sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun parseNumber(): Number {
            val start = pos
            while (pos < s.length && s[pos] in "-0123456789.eE+") pos++
            val token = s.substring(start, pos)
            return token.toLongOrNull() ?: token.toDoubleOrNull() ?: 0.0
        }

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }
    }
}
