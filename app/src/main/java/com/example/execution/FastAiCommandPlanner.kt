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

/**
 * Ultra-fast (<2s) AI fallback command planner for complex freeform Hindi / Hinglish / English
 * natural-language commands that local deterministic parsing did not match.
 *
 * Uses Gemini Flash with `thinkingBudget = 0`, `temperature = 0.0`, and strict JSON output
 * so complex multi-step commands are understood accurately within ~0.6–1.8s, while normal
 * conversation cleanly returns [CommandClassification.NormalChat].
 */
class FastAiCommandPlanner(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(1200L, TimeUnit.MILLISECONDS)
        .readTimeout(1900L, TimeUnit.MILLISECONDS)
        .callTimeout(2100L, TimeUnit.MILLISECONDS)
        .build(),
) {

    /**
     * Understands the user's intent first, then decomposes actionable requests into clean steps.
     *
     * Returns:
     * - [CommandClassification.ActionPlan] when Gemini understood an actionable command.
     * - [CommandClassification.NormalChat] when Gemini explicitly classified it as normal chat.
     * - `null` if offline, no API key, HTTP error, or timeout (so caller can fall back locally).
     */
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

                val payloadJson = buildRequestJson(rawCommand, appHints)
                for (model in FAST_PLANNER_MODELS) {
                    val responseText = runCatching {
                        callGeminiJson(model, key, payloadJson)
                    }.getOrNull() ?: continue

                    val parsed = parseJsonPlan(
                        jsonText = responseText,
                        rawCommand = rawCommand,
                        installedApps = installedApps,
                        taskId = taskId,
                    )
                    if (parsed != null) return@withContext parsed
                }
                null
            }
        }
    }

    private fun callGeminiJson(modelId: String, apiKey: String, payloadJson: String): String? {
        val url = "$GEMINI_REST_BASE/$modelId:generateContent?key=$apiKey"
        val body = payloadJson.toRequestBody(JSON_MEDIA_TYPE)
        val req = Request.Builder()
            .url(url)
            .post(body)
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "FastAiCommandPlanner model=$modelId HTTP ${resp.code}")
                return null
            }
            val raw = resp.body?.string().orEmpty()
            if (raw.isBlank()) return null
            val root = parseJsonObject(raw) ?: return null
            val candidates = root["candidates"] as? List<*> ?: return null
            val first = candidates.firstOrNull() as? Map<*, *> ?: return null
            val content = first["content"] as? Map<*, *> ?: return null
            val parts = content["parts"] as? List<*> ?: return null
            val sb = StringBuilder()
            for (part in parts) {
                val pMap = part as? Map<*, *> ?: continue
                val text = pMap["text"]?.toString().orEmpty()
                if (text.isNotBlank()) sb.append(text)
            }
            return sb.toString().trim().takeIf { it.isNotEmpty() }
        }
    }

    private fun buildRequestJson(rawCommand: String, appHints: String): String {
        val systemPrompt = """
            You are LAVA's Command Understanding & Step Decomposition Engine for English, Hindi, and Hinglish (including spoken typos like "than" for "then").
            ALWAYS DO TWO STAGES BEFORE RESPONDING:
            STAGE 1 — UNDERSTAND USER INTENT:
            Read the ENTIRE sentence carefully and determine what the user truly wants to achieve.
            If it is normal chat/question (not a device/app task), return {"is_action":false,"understood_goal":"Normal conversation","steps":[]}.
            If it is an actionable task, write a concise "understood_goal" summarizing ALL distinct tasks the user asked for.
            STAGE 2 — BREAK INTO SHORTEST DIRECT ATOMIC STEPS:
            Decompose the understood goal into the SHORTEST POSSIBLE direct steps.
            CRITICAL RULES:
            - NEVER emit a separate "open_app" step before "search", "open_url", "whatsapp_message", "sms_message", or "call" for the same app! Those actions launch directly into the target screen/results in ONE step.
            - NEVER dump later steps or connectors ("and then", "and than", "then open Chrome", "aur phir ...") inside an earlier search query!
            - Example input: "open youtube and search for anything and than open chrome and search anything"
              WRONG: [{"action":"open_app","app":"YouTube"},{"action":"search","app":"YouTube","query":"anything and than open chrome and search anything"}]
              CORRECT (2 direct steps): {"is_action":true,"understood_goal":"Search 'anything' on YouTube, then search 'anything' on Chrome","steps":[{"action":"search","app":"YouTube","query":"anything"},{"action":"search","app":"Chrome","query":"anything"}]}
            - Preserve genuine multi-word search queries like "Tom and Jerry" intact.
            - Keep native apps native (never substitute Chrome for YouTube/Spotify/WhatsApp/Instagram).
            Allowed step actions:
            - {"action":"open_app","app":"<AppName>"} (ONLY when user just wants to open an app with no direct search/chat/call)
            - {"action":"search","app":"<AppName>","query":"<PureSearchQueryOnly>"} (directly opens app to search results in 1 step)
            - {"action":"whatsapp_message","recipient":"<NameOrNumber>","message":"<Body>"} (directly opens contact chat & auto-sends)
            - {"action":"sms_message","recipient":"<NameOrNumber>","message":"<Body>"}
            - {"action":"call","recipient":"<NameOrNumber>"} (directly places phone call)
            - {"action":"open_url","url":"<https://...>","app":"<OptionalBrowser>"}
            - {"action":"tap","target":"<VisibleLabel>"}
            - {"action":"type","text":"<ExactText>"}
            - {"action":"scroll","direction":"up|down|left|right"}
            - {"action":"back"}
            - {"action":"home"}
            - {"action":"notification_panel","panel_action":"open|close|open_quick_settings|expand_full"}
            Return ONLY valid JSON: {"is_action":boolean,"understood_goal":string,"summary":string,"steps":[...]}.
        """.trimIndent()

        val userPrompt = buildString {
            append("Command: ")
            append(rawCommand)
            if (appHints.isNotBlank()) {
                append("\nInstalled apps: ")
                append(appHints)
            }
        }

        return """{"systemInstruction":{"parts":[{"text":${quoteJson(systemPrompt)}}]},"contents":[{"role":"user","parts":[{"text":${quoteJson(userPrompt)}}]}],"generationConfig":{"temperature":0.0,"maxOutputTokens":512,"responseMimeType":"application/json","thinkingConfig":{"thinkingBudget":0}}}"""
    }

    companion object {
        private const val TAG = "FastAiCommandPlanner"
        private const val GEMINI_REST_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val FAST_PLANNER_MODELS = listOf(
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash",
            "gemini-3.8-flash",
        )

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

                    "whatsapp_message", "sms_message" -> {
                        val recipient = item.str("recipient")
                        val body = item.str("message").ifBlank { "Hi" }
                        if (recipient.isEmpty()) return@forEachIndexed
                        val isSms = action == "sms_message"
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
