package com.example.execution

import android.util.Log
import com.example.model.InstalledAppInfo
import com.example.model.ScrollDirection
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class PlanValidationResult(
    val isValid: Boolean,
    val sanitizedSteps: List<ExecutionStep>,
    val issues: List<String> = emptyList(),
)

data class ProvisionalPrepHint(
    val reversibleOnly: Boolean,
    val prefetchedPackages: List<String> = emptyList(),
)

/**
 * Ultra-fast (<2s) Gemini Flash JSON intent planner for complex natural-language commands.
 *
 * - Uses [GeminiModelRegistry] non-retired Flash models with `401`/`403` immediate stop and `429` cooldown.
 * - Normalizes EVERY AI JSON step through [StepExecutionPlanner] validators so missing native apps
 *   prompt the user, native domains stay native (never Chrome), and destructive actions keep confirmation gates.
 */
class FastAiCommandPlanner(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(1200L, TimeUnit.MILLISECONDS)
        .readTimeout(1900L, TimeUnit.MILLISECONDS)
        .callTimeout(2100L, TimeUnit.MILLISECONDS)
        .build(),
) {

    suspend fun classifyWithTimeout(
        rawCommand: String,
        installedApps: List<InstalledAppInfo>,
        apiKey: String?,
        timeoutMs: Long = 2200L,
        taskId: String = "ai_task_${System.currentTimeMillis()}",
    ): CommandClassification? {
        val key = apiKey?.trim().orEmpty()
        if (key.isEmpty() || rawCommand.isBlank()) return null

        return withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) {
                val appHints = installedApps
                    .asSequence()
                    .map { it.label.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .take(45)
                    .joinToString(", ")

                val (parsed, trace) = GeminiModelRegistry.executeWithModelFallback(
                    roleAllowlist = GeminiModelRegistry.PLANNER_FLASH_MODELS,
                    apiKey = key,
                ) { model ->
                    val payloadJson = buildRequestJson(rawCommand, appHints, model)
                    val (outcome, rawText) = callGeminiJsonWithOutcome(model, key, payloadJson)
                    if (rawText == null) {
                        outcome to null
                    } else {
                        val cls = parseJsonPlan(
                            jsonText = rawText,
                            rawCommand = rawCommand,
                            installedApps = installedApps,
                            taskId = taskId,
                        )
                        outcome to cls
                    }
                }
                if (trace.stoppedOnFatalError) {
                    Log.w(TAG, "FastAiCommandPlanner aborted immediately: ${trace.errorCategory} ${trace.errorMessage}")
                }
                parsed
            }
        }
    }

    suspend fun generateDetailedImagePrompt(
        idea: String,
        apiKey: String?,
        timeoutMs: Long = 3500L,
    ): String {
        val cleanIdea = idea.trim().ifBlank { "futuristic artistic scene" }
        val key = apiKey?.trim().orEmpty()
        if (key.isEmpty()) {
            return buildFallbackImagePrompt(cleanIdea)
        }

        val generated = withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) {
                val (promptResult, _) = GeminiModelRegistry.executeWithModelFallback(
                    roleAllowlist = GeminiModelRegistry.PLANNER_FLASH_MODELS,
                    apiKey = key,
                ) { model ->
                    val payload = buildImagePromptRequestJson(cleanIdea, model)
                    val (outcome, responseText) = callGeminiJsonWithOutcome(model, key, payload)
                    val sanitized = responseText?.let { sanitizeGeneratedImagePrompt(it) }?.takeIf { it.length >= 24 }
                    outcome to sanitized
                }
                promptResult
            }
        }
        return generated ?: buildFallbackImagePrompt(cleanIdea)
    }

    private fun callGeminiJsonWithOutcome(
        modelId: String,
        apiKey: String,
        payloadJson: String,
    ): Pair<GeminiHttpOutcome, String?> {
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
                    val retryMs = GeminiModelRegistry.parseRetryDelayMs(raw)
                    Log.w(TAG, "FastAiCommandPlanner model=$modelId HTTP ${resp.code} ($cat)")
                    return GeminiHttpOutcome(
                        httpCode = resp.code,
                        errorCategory = cat,
                        errorMessage = raw,
                        retryDelayMs = retryMs,
                    ) to null
                }
                if (raw.isBlank()) {
                    return GeminiHttpOutcome(httpCode = resp.code, errorCategory = GeminiErrorCategory.UNKNOWN) to null
                }
                val root = parseJsonObject(raw)
                    ?: return GeminiHttpOutcome(httpCode = resp.code, errorCategory = GeminiErrorCategory.UNKNOWN) to null
                val candidates = root["candidates"] as? List<*>
                    ?: return GeminiHttpOutcome(httpCode = resp.code, errorCategory = GeminiErrorCategory.UNKNOWN) to null
                val first = candidates.firstOrNull() as? Map<*, *>
                    ?: return GeminiHttpOutcome(httpCode = resp.code, errorCategory = GeminiErrorCategory.UNKNOWN) to null
                val content = first["content"] as? Map<*, *>
                    ?: return GeminiHttpOutcome(httpCode = resp.code, errorCategory = GeminiErrorCategory.UNKNOWN) to null
                val parts = content["parts"] as? List<*>
                    ?: return GeminiHttpOutcome(httpCode = resp.code, errorCategory = GeminiErrorCategory.UNKNOWN) to null
                val sb = StringBuilder()
                for (part in parts) {
                    val pMap = part as? Map<*, *> ?: continue
                    val text = pMap["text"]?.toString().orEmpty()
                    if (text.isNotBlank()) sb.append(text)
                }
                val outText = sb.toString().trim().takeIf { it.isNotEmpty() }
                GeminiHttpOutcome(bodyText = outText, httpCode = resp.code) to outText
            }
        } catch (e: Exception) {
            Log.w(TAG, "FastAiCommandPlanner model=$modelId error=${e.javaClass.simpleName}")
            GeminiHttpOutcome(
                errorCategory = GeminiErrorCategory.NETWORK_OR_TIMEOUT,
                errorMessage = e.localizedMessage ?: e.javaClass.simpleName,
            ) to null
        }
    }

    private fun buildImagePromptRequestJson(idea: String, modelId: String): String {
        val systemPrompt = """
            You are an expert visual prompt engineer.
            Convert the user's short image idea into ONE vivid, detailed, ready-to-paste image generation prompt.
            Include: subject details, setting/environment, lighting mood, camera angle/lens, color palette, texture/surface quality, and composition.
            CRITICAL OUTPUT RULES:
            - Output ONLY valid JSON: {"prompt":"<detailed prompt>"}.
            - Inside "prompt", put ONLY the image prompt text itself.
            - NEVER include greetings, explanations, labels like "Prompt:", markdown formatting, or follow-up questions.
        """.trimIndent()
        val thinkingJson = if (modelId.contains("3.5-flash-lite")) {
            """"thinkingConfig":{"thinkingBudget":0}"""
        } else {
            """"thinkingConfig":{"thinkingLevel":"minimal"}"""
        }
        return """{"systemInstruction":{"parts":[{"text":${quoteJson(systemPrompt)}}]},"contents":[{"role":"user","parts":[{"text":${quoteJson("Idea: $idea")}}]}],"generationConfig":{"temperature":0.4,"maxOutputTokens":256,"responseMimeType":"application/json",$thinkingJson}}"""
    }

    private fun buildRequestJson(rawCommand: String, appHints: String, modelId: String): String {
        val systemPrompt = """
            You are LAVA's Command Understanding & Step Decomposition Engine for English, Hindi, and Hinglish (including spoken typos like "than" for "then").
            ALWAYS DO TWO STAGES BEFORE RESPONDING:
            STAGE 1 — UNDERSTAND USER INTENT:
            Read the ENTIRE sentence carefully and determine what the user truly wants to achieve.
            If it is normal chat/question (not a device/app task), return {"is_action":false,"understood_goal":"Normal conversation","steps":[]}.
            If an actionable command is underspecified or missing a critical parameter (e.g. "send message" without recipient/text, "call" without name), return {"is_action":false,"needs_clarification":true,"clarification_prompt":"<short clear question>","options":[],"reason":"<why>","steps":[]}.
            If it is an actionable task, write a concise "understood_goal" summarizing ALL distinct tasks the user asked for.
            STAGE 2 — BREAK INTO SHORTEST DIRECT ATOMIC STEPS:
            Decompose the understood goal into clean atomic steps, preserving exact sequence.
            CRITICAL RULES:
            - NEVER emit a separate "open_app" step before "search", "open_url", "whatsapp_message", "sms_message", or "call" for the same app.
            - Keep installed native apps NATIVE (never substitute Chrome for YouTube/Spotify/WhatsApp/Instagram/Gemini).
            - WRITE vs SEND: If user says write/type/draft/"लिखो"/"likho" WITHOUT send/"भेजो"/"bhejo", set "auto_send":false.
            - CIRCLE vs TAP: If user says circle/highlight/"सर्कल"/"गोला", use {"action":"circle","target":"<VisibleLabel>"}.
            - Preserve genuine multi-word search queries like "Tom and Jerry" intact.
            Allowed actions: open_app, open_url, search, find, click, tap, circle, type, submit, scroll, swipe, back, home, call, whatsapp_message, sms_message, share_whatsapp_media, download, wait, verify, open_file, attach_file, generate_image_prompt, resolve_latest_media_uri, notification_panel.
            Return ONLY valid JSON: {"is_action":boolean,"needs_clarification":boolean,"clarification_prompt":string,"options":[string],"understood_goal":string,"summary":string,"steps":[...]}.
        """.trimIndent()

        val userPrompt = buildString {
            append("Command: ")
            append(rawCommand)
            if (appHints.isNotBlank()) {
                append("\nInstalled apps: ")
                append(appHints)
            }
        }

        val thinkingJson = if (modelId.contains("3.5-flash-lite")) {
            """"thinkingConfig":{"thinkingBudget":0}"""
        } else {
            """"thinkingConfig":{"thinkingLevel":"minimal"}"""
        }

        return """{"systemInstruction":{"parts":[{"text":${quoteJson(systemPrompt)}}]},"contents":[{"role":"user","parts":[{"text":${quoteJson(userPrompt)}}]}],"generationConfig":{"temperature":0.0,"maxOutputTokens":640,"responseMimeType":"application/json",$thinkingJson}}"""
    }

    companion object {
        private const val TAG = "FastAiCommandPlanner"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val FAST_PLANNER_MODELS = GeminiModelRegistry.PLANNER_FLASH_MODELS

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

        fun sanitizeGeneratedImagePrompt(rawText: String): String {
            val trimmed = rawText.trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val extracted = parseJsonObject(trimmed)?.str("prompt").orEmpty()
                .ifBlank { trimmed }
            return extracted
                .replace(Regex("""^(?:here(?:'s| is)\s+(?:your\s+)?(?:detailed\s+)?(?:image\s+)?prompt\s*[:\-]\s*)""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""^(?:prompt\s*[:\-]\s*)""", RegexOption.IGNORE_CASE), "")
                .trim('"', '\'', '`', ' ', '\n')
        }

        fun buildFallbackImagePrompt(idea: String): String {
            val clean = idea.trim().ifBlank { "a futuristic scene" }
            return "Ultra-detailed cinematic wide-angle photograph of $clean, dramatic volumetric lighting, crisp reflections, rich surface textures, balanced rule-of-thirds composition, shot on 35mm full-frame lens, 8k photographic clarity"
        }

        fun extractProvisionalPrep(
            partialTranscript: String,
            installedApps: List<InstalledAppInfo>,
        ): ProvisionalPrepHint {
            val normalized = StepExecutionPlanner.normalizeDevanagariKeywords(partialTranscript).lowercase(Locale.US)
            val packages = installedApps
                .filter { app ->
                    val label = app.label.trim().lowercase(Locale.US)
                    label.length >= 3 && Regex("""\b${Regex.escape(label)}\b""").containsMatchIn(normalized)
                }
                .map { it.packageName }
                .distinct()
            return ProvisionalPrepHint(
                reversibleOnly = true,
                prefetchedPackages = packages,
            )
        }

        fun validatePlannedSteps(steps: List<ExecutionStep>): PlanValidationResult {
            val issues = mutableListOf<String>()
            val byId = steps.associateBy { it.id }
            val state = mutableMapOf<String, Int>()
            var cyclic = false
            fun dfs(id: String) {
                when (state[id]) {
                    1 -> { cyclic = true; return }
                    2 -> return
                }
                state[id] = 1
                for (d in byId[id]?.dependencies.orEmpty()) {
                    if (d in byId) dfs(d)
                }
                state[id] = 2
            }
            for (s in steps) dfs(s.id)
            if (cyclic) {
                issues.add("Cyclic step dependency detected.")
            }

            val sanitized = steps.map { step ->
                val isDestructiveDelete = step.actionKind == StepActionKind.FILE_OPERATION &&
                    (step.fileAction.equals("delete", true) || step.fileAction.equals("remove", true))
                if (isDestructiveDelete && !step.requiresConfirmation) {
                    step.copy(requiresConfirmation = true)
                } else {
                    step
                }
            }
            return PlanValidationResult(
                isValid = issues.isEmpty(),
                sanitizedSteps = sanitized,
                issues = issues,
            )
        }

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

            val explicitClarifyQuestion = obj.str("clarification_question")
            val explicitClarifyPrompt = obj.str("clarification_prompt")
            val clarifyText = explicitClarifyPrompt.ifBlank { explicitClarifyQuestion }
            val needsClarification = (obj["needs_clarification"] as? Boolean) ?: clarifyText.isNotEmpty()
            if (needsClarification && clarifyText.isNotEmpty()) {
                val options = (obj["options"] as? List<*>)
                    ?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                    .orEmpty()
                return CommandClassification.NeedsClarification(
                    prompt = clarifyText,
                    options = options,
                    reason = obj.str("reason"),
                    question = clarifyText,
                )
            }

            val isAction = (obj["is_action"] as? Boolean) ?: false
            if (!isAction) return CommandClassification.NormalChat

            val stepsArr = obj["steps"] as? List<*> ?: return CommandClassification.NormalChat
            if (stepsArr.isEmpty()) return CommandClassification.NormalChat

            val built = mutableListOf<ExecutionStep>()
            var activePkg: String? = null
            var activeLabel: String? = null

            stepsArr.forEachIndexed { i, elem ->
                val item = elem as? Map<*, *> ?: return@forEachIndexed
                val action = item.str("action").lowercase(Locale.US)
                when (action) {
                    "open_app" -> {
                        val appRaw = StepExecutionPlanner.cleanAppNameQuery(item.str("app"))
                        if (appRaw.isEmpty()) return@forEachIndexed
                        val resolved = StepExecutionPlanner.resolveInstalledApp(appRaw, installedApps)
                        if (resolved == null && installedApps.isNotEmpty() && !StepExecutionPlanner.isBrowserAppQueryOrPackage(appRaw)) {
                            return StepExecutionPlanner.buildUnavailableAppClarification(
                                appName = appRaw,
                                actionKind = "OPEN_APP",
                                query = appRaw,
                            )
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
                        if (appRaw.isNotEmpty() &&
                            resolved == null &&
                            installedApps.isNotEmpty() &&
                            !StepExecutionPlanner.isBrowserAppQueryOrPackage(appRaw)
                        ) {
                            return StepExecutionPlanner.buildUnavailableAppClarification(
                                appName = appRaw,
                                actionKind = "SEARCH",
                                query = query,
                            )
                        }
                        val label = resolved?.label ?: appRaw.ifBlank { activeLabel ?: "App" }
                        val pkg = resolved?.packageName ?: activePkg
                        val isBrowser = StepExecutionPlanner.isBrowserAppQueryOrPackage(pkg ?: label)
                        activePkg = pkg
                        activeLabel = label

                        if (isBrowser) {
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
                        } else {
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

                    "open_url" -> {
                        val rawUrl = item.str("url")
                        if (rawUrl.isEmpty()) return@forEachIndexed
                        val normalizedUrl = if (rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true)) {
                            rawUrl
                        } else {
                            "https://$rawUrl"
                        }
                        // Native-first guardrail: if Gemini emits Chrome for youtube.com/etc., re-route to installed native app!
                        val (nativeStep, unavailableClarify) = StepExecutionPlanner.resolveDomainUrlToNativeOrClarification(
                            url = normalizedUrl,
                            installedApps = installedApps,
                        )
                        if (unavailableClarify != null) return unavailableClarify
                        if (nativeStep != null) {
                            activePkg = nativeStep.targetPackage
                            activeLabel = nativeStep.targetAppQuery
                            built.add(nativeStep.copy(id = "ai_native_url_$i", index = built.size + 1))
                        } else {
                            val appRaw = StepExecutionPlanner.cleanAppNameQuery(item.str("app"))
                            val resolved = StepExecutionPlanner.resolveInstalledApp(appRaw, installedApps)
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

                    "whatsapp_message", "sms_message", "send_message" -> {
                        val recipient = item.str("recipient")
                        val body = item.str("message").ifBlank { "Hi" }
                        if (recipient.isEmpty()) return@forEachIndexed
                        val autoSend = (item["auto_send"] as? Boolean) ?: true
                        val isSms = action == "sms_message"
                        if (!isSms && installedApps.isNotEmpty() && StepExecutionPlanner.resolveInstalledApp("WhatsApp", installedApps) == null) {
                            return StepExecutionPlanner.buildUnavailableAppClarification(
                                appName = "WhatsApp",
                                actionKind = "WHATSAPP_MESSAGE",
                                recipient = recipient,
                                message = body,
                            )
                        }
                        val appLabel = if (isSms) "Messages" else "WhatsApp"
                        val pkg = if (isSms) {
                            StepExecutionPlanner.resolveInstalledApp("Messages", installedApps)?.packageName
                                ?: "com.google.android.apps.messaging"
                        } else {
                            StepExecutionPlanner.resolveInstalledApp("WhatsApp", installedApps)?.packageName
                                ?: "com.whatsapp"
                        }
                        activePkg = pkg
                        activeLabel = appLabel
                        built.add(
                            ExecutionStep(
                                id = "ai_chat_$i",
                                index = built.size + 1,
                                title = if (autoSend) "Open $appLabel chat with $recipient" else "Write \"$body\" in $appLabel chat for $recipient",
                                actionKind = if (isSms) StepActionKind.DIRECT_SMS_CHAT else StepActionKind.DIRECT_WHATSAPP_CHAT,
                                mode = StepExecutionMode.DIRECT,
                                detail = if (autoSend) "Direct contact lookup + pre-filled message" else "Direct contact lookup + draft only (do NOT click Send)",
                                targetAppQuery = appLabel,
                                targetPackage = pkg,
                                recipient = recipient,
                                textPayload = body,
                                autoSend = autoSend,
                            )
                        )
                        if (autoSend) {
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
                                    autoSend = true,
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

                    "tap", "click" -> {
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

                    "find" -> {
                        val target = item.str("target")
                        if (target.isEmpty()) return@forEachIndexed
                        built.add(
                            ExecutionStep(
                                id = "ai_find_$i",
                                index = built.size + 1,
                                title = "Find \"$target\"",
                                actionKind = StepActionKind.FIND_ELEMENT,
                                mode = StepExecutionMode.ACCESSIBILITY_UI,
                                targetElementQuery = target,
                                targetPackage = activePkg,
                            )
                        )
                    }

                    "circle" -> {
                        val target = item.str("target")
                        if (target.isEmpty()) return@forEachIndexed
                        built.add(
                            ExecutionStep(
                                id = "ai_circle_$i",
                                index = built.size + 1,
                                title = "Highlight \"$target\" (no tap)",
                                actionKind = StepActionKind.CIRCLE_ELEMENT,
                                mode = StepExecutionMode.ACCESSIBILITY_UI,
                                detail = "Draw visual ring only — do not click",
                                targetElementQuery = target,
                                targetPackage = activePkg,
                                annotateOnly = true,
                            )
                        )
                    }

                    "generate_image_prompt" -> {
                        val idea = item.str("idea").ifBlank { item.str("text") }.ifBlank { rawCommand }
                        val geminiPkg = StepExecutionPlanner.resolveInstalledApp("Gemini", installedApps)?.packageName
                            ?: StepExecutionPlanner.GEMINI_APP_PACKAGE
                        activePkg = geminiPkg
                        activeLabel = "Gemini"
                        built.add(
                            ExecutionStep(
                                id = "ai_gen_prompt_$i",
                                index = built.size + 1,
                                title = "Generate detailed prompt",
                                actionKind = StepActionKind.GENERATE_IMAGE_PROMPT,
                                mode = StepExecutionMode.DIRECT,
                                detail = "Build detailed image generation prompt via Gemini API",
                                targetAppQuery = "Gemini",
                                targetPackage = geminiPkg,
                                textPayload = idea,
                            )
                        )
                    }

                    "resolve_latest_media_uri" -> {
                        built.add(
                            ExecutionStep(
                                id = "ai_resolve_media_$i",
                                index = built.size + 1,
                                title = "Resolve saved image URI",
                                actionKind = StepActionKind.RESOLVE_LATEST_MEDIA_URI,
                                mode = StepExecutionMode.DIRECT,
                                targetAppQuery = activeLabel,
                                targetPackage = activePkg,
                            )
                        )
                    }

                    "share_whatsapp_media", "share" -> {
                        val recipient = item.str("recipient")
                        if (recipient.isEmpty()) return@forEachIndexed
                        val autoSend = (item["auto_send"] as? Boolean) ?: true
                        val waPkg = StepExecutionPlanner.resolveInstalledApp("WhatsApp", installedApps)?.packageName
                            ?: "com.whatsapp"
                        activePkg = waPkg
                        activeLabel = "WhatsApp"
                        built.add(
                            ExecutionStep(
                                id = "ai_share_wa_$i",
                                index = built.size + 1,
                                title = "Share image to $recipient on WhatsApp",
                                actionKind = StepActionKind.SHARE_WHATSAPP_MEDIA,
                                mode = StepExecutionMode.DIRECT,
                                targetAppQuery = "WhatsApp",
                                targetPackage = waPkg,
                                recipient = recipient,
                                mediaUri = StepExecutionPlanner.LATEST_MEDIA_URI_TOKEN,
                                mimeType = "image/*",
                                autoSend = autoSend,
                            )
                        )
                        if (autoSend) {
                            built.add(
                                ExecutionStep(
                                    id = "ai_send_media_$i",
                                    index = built.size + 1,
                                    title = "Send shared image to $recipient",
                                    actionKind = StepActionKind.CLICK_SEND_BUTTON,
                                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                                    targetAppQuery = "WhatsApp",
                                    targetPackage = waPkg,
                                    recipient = recipient,
                                    autoSend = true,
                                )
                            )
                        }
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

                    "submit" -> built.add(
                        ExecutionStep(
                            id = "ai_submit_$i",
                            index = built.size + 1,
                            title = "Submit / Send",
                            actionKind = StepActionKind.CLICK_SEND_BUTTON,
                            mode = StepExecutionMode.ACCESSIBILITY_UI,
                            targetPackage = activePkg,
                            autoSend = true,
                        )
                    )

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

                    "swipe" -> {
                        val dir = when (item.str("direction").lowercase(Locale.US)) {
                            "up" -> ScrollDirection.UP
                            "left" -> ScrollDirection.LEFT
                            "right" -> ScrollDirection.RIGHT
                            else -> ScrollDirection.DOWN
                        }
                        built.add(
                            ExecutionStep(
                                id = "ai_swipe_$i",
                                index = built.size + 1,
                                title = "Swipe ${dir.apiValue}",
                                actionKind = StepActionKind.SWIPE_SCREEN,
                                mode = StepExecutionMode.ACCESSIBILITY_UI,
                                scrollDirection = dir,
                            )
                        )
                    }

                    "download" -> built.add(
                        ExecutionStep(
                            id = "ai_download_$i",
                            index = built.size + 1,
                            title = "Download ${item.str("target").ifBlank { "file" }}",
                            actionKind = StepActionKind.DOWNLOAD_FILE,
                            mode = StepExecutionMode.ACCESSIBILITY_UI,
                            targetElementQuery = item.str("target").ifBlank { "Download" },
                            url = item.str("url").takeIf { it.isNotBlank() },
                        )
                    )

                    "wait" -> built.add(
                        ExecutionStep(
                            id = "ai_wait_$i",
                            index = built.size + 1,
                            title = item.str("condition").ifBlank { "Wait for condition" },
                            actionKind = StepActionKind.WAIT_FOR_CONDITION,
                            mode = StepExecutionMode.DIRECT,
                            waitConditionText = item.str("condition").ifBlank { "Condition ready" },
                            waitMs = ((item["wait_ms"] as? Number)?.toLong() ?: 2000L).coerceIn(250L, 60_000L),
                        )
                    )

                    "verify" -> built.add(
                        ExecutionStep(
                            id = "ai_verify_$i",
                            index = built.size + 1,
                            title = "Verify ${item.str("condition").ifBlank { "state" }}",
                            actionKind = StepActionKind.VERIFY_CONDITION,
                            mode = StepExecutionMode.DIRECT,
                            verificationRequirement = item.str("condition").ifBlank { "Verify state" },
                        )
                    )

                    "open_file" -> built.add(
                        ExecutionStep(
                            id = "ai_open_file_$i",
                            index = built.size + 1,
                            title = "Open file ${item.str("target")}",
                            actionKind = StepActionKind.OPEN_FILE,
                            mode = StepExecutionMode.DIRECT,
                            textPayload = item.str("target"),
                        )
                    )

                    "attach_file" -> built.add(
                        ExecutionStep(
                            id = "ai_attach_file_$i",
                            index = built.size + 1,
                            title = "Attach file ${item.str("target")}",
                            actionKind = StepActionKind.ATTACH_FILE,
                            mode = StepExecutionMode.ACCESSIBILITY_UI,
                            textPayload = item.str("target"),
                        )
                    )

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
                }
            }

            if (built.isEmpty()) return CommandClassification.NormalChat
            val compact = StepExecutionPlanner.deduplicateRedundantSteps(built)
            val reindexed = compact.mapIndexed { idx, s ->
                s.copy(
                    id = "step_${idx + 1}_${s.actionKind.name.lowercase(Locale.US)}",
                    index = idx + 1,
                )
            }
            val validated = validatePlannedSteps(reindexed)
            val finalSteps = validated.sanitizedSteps
            val summary = obj.str("understood_goal")
                .ifBlank { obj.str("summary") }
                .ifBlank {
                    if (finalSteps.size == 1) finalSteps.first().title else rawCommand.take(42)
                }
            return CommandClassification.ActionPlan(
                PlannedStepTask(
                    id = taskId,
                    originalCommand = rawCommand,
                    summaryTitle = summary,
                    steps = finalSteps,
                    targetAppPackage = finalSteps.firstOrNull { !it.targetPackage.isNullOrBlank() }?.targetPackage,
                    targetAppLabel = finalSteps.firstOrNull { !it.targetAppQuery.isNullOrBlank() }?.targetAppQuery,
                )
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
            pos++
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
            pos++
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
