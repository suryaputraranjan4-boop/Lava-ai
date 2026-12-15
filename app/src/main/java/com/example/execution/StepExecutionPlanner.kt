package com.example.execution

import com.example.model.InstalledAppInfo
import com.example.model.LavaCommand
import com.example.model.ScrollDirection
import java.net.URLEncoder
import java.util.Locale

enum class StepStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    SKIPPED,
}

enum class StepExecutionMode {
    DIRECT,
    ACCESSIBILITY_UI,
    LIVE_TOOL,
}

enum class StepActionKind {
    OPEN_APP,
    DIRECT_WHATSAPP_CHAT,
    DIRECT_SMS_CHAT,
    DIRECT_PHONE_CALL,
    IN_APP_SEARCH_INTENT,
    OPEN_BROWSER_SEARCH_URL,
    OPEN_URL,
    SEARCH_AND_OPEN_CHAT,
    TYPE_INTO_MESSAGE_BOX,
    CLICK_SEND_BUTTON,
    IN_APP_UI_SEARCH,
    TAP_ELEMENT,
    CIRCLE_ELEMENT,
    TYPE_TEXT,
    GENERATE_IMAGE_PROMPT,
    RESOLVE_LATEST_MEDIA_URI,
    SHARE_WHATSAPP_MEDIA,
    SCROLL_SCREEN,
    NAVIGATE_BACK,
    NAVIGATE_HOME,
    NOTIFICATION_PANEL,
    WAIT_SETTLE,
    LIVE_AI_TOOL,
}

data class ExecutionStep(
    val id: String,
    val index: Int,
    val title: String,
    val actionKind: StepActionKind,
    val mode: StepExecutionMode = StepExecutionMode.DIRECT,
    val status: StepStatus = StepStatus.PENDING,
    val detail: String = "",
    val targetAppQuery: String? = null,
    val targetPackage: String? = null,
    val recipient: String? = null,
    val textPayload: String? = null,
    val targetElementQuery: String? = null,
    val url: String? = null,
    val scrollDirection: ScrollDirection? = null,
    val panelAction: String? = null,
    val waitMs: Long = 0L,
    val autoSend: Boolean = true,
    val annotateOnly: Boolean = false,
    val mediaUri: String? = null,
    val mimeType: String? = null,
    val skipIfAlreadyOpen: Boolean = false,
)

data class PlannedStepTask(
    val id: String,
    val originalCommand: String,
    val summaryTitle: String,
    val steps: List<ExecutionStep>,
    val targetAppPackage: String? = null,
    val targetAppLabel: String? = null,
)

data class StepExecutionOverlayState(
    val taskId: String = "",
    val commandText: String = "",
    val title: String = "Steps",
    val steps: List<ExecutionStep> = emptyList(),
    val isRunning: Boolean = false,
    val isCompleted: Boolean = false,
    val hasFailure: Boolean = false,
    val statusHeadline: String = "",
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    val totalCount: Int get() = steps.size
    val completedCount: Int get() = steps.count { it.status == StepStatus.COMPLETED || it.status == StepStatus.SKIPPED }
    val activeStepIndex: Int get() = steps.indexOfFirst { it.status == StepStatus.RUNNING }
    val hasActiveOrRecentSteps: Boolean get() = steps.isNotEmpty()
}

sealed interface CommandClassification {
    data object NormalChat : CommandClassification
    data class ActionPlan(val task: PlannedStepTask) : CommandClassification
    data class NeedsClarification(
        val prompt: String,
        val options: List<String> = emptyList(),
        val reason: String = "",
    ) : CommandClassification
}

/**
 * Distinguishes normal conversational chat from actionable device commands across English,
 * Hindi (Devanagari), and Hinglish, and decomposes any actionable command into an unlimited,
 * direct-first step-by-step execution plan.
 *
 * - Normal conversation ALWAYS returns [CommandClassification.NormalChat] so Gemini Live handles it naturally.
 * - Direct capabilities (app launch intents, WhatsApp/SMS contact deep links, package-scoped
 *   ACTION_SEARCH, dialer, notification shade) are prioritized as minimal direct steps, followed
 *   by automatic Accessibility UI steps (e.g. auto-tapping Send without confirmation popups).
 * - Multi-clause commands chained with "and / then / aur / phir / uske baad / ," produce as many
 *   steps as needed with zero hardcoded step cap.
 */
object StepExecutionPlanner {

    private val urlRegex = Regex(
        """https?://[^\s]+|\b(?:www\.)?[a-z0-9-]+\.(?:com|org|net|in|io|dev|edu|gov|ai|co)(?:/[^\s]*)?""",
        RegexOption.IGNORE_CASE,
    )

    private val conversationalQuestionPrefixes = listOf(
        "what is", "what are", "what's", "who is", "who was", "why is", "why do", "how does",
        "how do", "how is", "how are", "when is", "when was", "where is", "tell me about",
        "explain ", "describe ", "kya hai", "kaun hai", "kaise hota", "batao ", "samjhao ",
        "hi", "hello", "hey", "namaste", "good morning", "good night", "good evening",
        "thank you", "thanks", "shukriya", "ok", "okay", "hmm", "acha", "theek hai",
    )

    fun isBrowserAppQueryOrPackage(appQueryOrPackage: String?): Boolean {
        val low = appQueryOrPackage?.trim()?.lowercase(Locale.US).orEmpty()
        if (low.isEmpty()) return false
        return low.contains("chrome") ||
            low.contains("browser") ||
            low.contains("firefox") ||
            low.contains("edge") ||
            low.contains("emmx") ||
            low.contains("brave") ||
            low.contains("opera") ||
            low.contains("sbrowser") ||
            low.contains("duckduckgo")
    }

    fun cleanAppNameQuery(raw: String): String {
        return raw.trim()
            .trimEnd('.', '!', ',', '?')
            .replace(Regex("""^(?:the\s+)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+(?:app|application|ऐप)$""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    fun resolveInstalledApp(query: String?, installedApps: List<InstalledAppInfo>): InstalledAppInfo? {
        val raw = cleanAppNameQuery(query.orEmpty())
        if (raw.isEmpty()) return null
        val q = raw.lowercase(Locale.US)
        val qCompact = q.replace(Regex("[^a-z0-9]"), "")

        installedApps.firstOrNull { it.packageName.equals(raw, ignoreCase = true) }?.let { return it }
        installedApps.firstOrNull { it.label.equals(raw, ignoreCase = true) }?.let { return it }

        val aliasMap = mapOf(
            "whatsapp" to listOf("whatsapp", "com.whatsapp", "com.whatsapp.w4b"),
            "wa" to listOf("whatsapp", "com.whatsapp"),
            "youtube" to listOf("youtube", "com.google.android.youtube"),
            "yt" to listOf("youtube", "com.google.android.youtube"),
            "chrome" to listOf("chrome", "com.android.chrome"),
            "google" to listOf("google", "com.google.android.googlequicksearchbox"),
            "gemini" to listOf("gemini", "com.google.android.apps.bard"),
            "settings" to listOf("settings", "com.android.settings"),
            "spotify" to listOf("spotify", "com.spotify.music"),
            "instagram" to listOf("instagram", "com.instagram.android"),
            "insta" to listOf("instagram", "com.instagram.android"),
            "play store" to listOf("play store", "com.android.vending"),
            "playstore" to listOf("play store", "com.android.vending"),
            "messages" to listOf("messages", "com.google.android.apps.messaging"),
            "sms" to listOf("messages", "com.google.android.apps.messaging"),
        )
        aliasMap[q]?.forEach { target ->
            installedApps.firstOrNull {
                it.packageName.equals(target, ignoreCase = true) || it.label.equals(target, ignoreCase = true)
            }?.let { return it }
        }

        val compactExact = installedApps.filter {
            it.label.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "") == qCompact
        }
        if (compactExact.size == 1) return compactExact.first()

        val starts = installedApps.filter { it.label.lowercase(Locale.US).startsWith(q) }
        if (starts.size == 1) return starts.first()

        val contains = installedApps.filter {
            it.label.lowercase(Locale.US).contains(q) || it.packageName.lowercase(Locale.US).contains(q)
        }
        if (contains.size == 1) return contains.first()
        return null
    }

    /**
     * Prevents an AI tool call from opening Chrome/any browser when the user's latest command
     * explicitly asked for an installed non-browser native app (e.g. YouTube, Spotify, Amazon).
     */
    fun guardAgainstUnrequestedBrowserRedirect(
        command: LavaCommand,
        lastUserText: String?,
        installedApps: List<InstalledAppInfo>,
    ): LavaCommand {
        if (command !is LavaCommand.OpenApp) return command
        val targetsBrowser = isBrowserAppQueryOrPackage(command.packageName) ||
            isBrowserAppQueryOrPackage(command.appLabel)
        if (!targetsBrowser) return command

        val userText = lastUserText?.trim().orEmpty()
        if (userText.isEmpty()) return command
        val userLow = normalizeDevanagariKeywords(userText).lowercase(Locale.US)
        if (isBrowserAppQueryOrPackage(userLow)) return command

        val classified = classify(userText, installedApps)
        if (classified is CommandClassification.ActionPlan) {
            val nativeStep = classified.task.steps.firstOrNull { step ->
                !step.targetPackage.isNullOrBlank() && !isBrowserAppQueryOrPackage(step.targetPackage)
            }
            if (nativeStep != null && !nativeStep.targetPackage.isNullOrBlank()) {
                return LavaCommand.OpenApp(
                    packageName = nativeStep.targetPackage,
                    appLabel = nativeStep.targetAppQuery,
                )
            }
        }

        val matchedNativeApps = installedApps.filter { app ->
            val label = app.label.trim()
            if (label.length < 3) return@filter false
            if (isBrowserAppQueryOrPackage(app.packageName) || isBrowserAppQueryOrPackage(label)) return@filter false
            Regex("""\b${Regex.escape(label.lowercase(Locale.US))}\b""").containsMatchIn(userLow)
        }.distinctBy { it.packageName }

        if (matchedNativeApps.size == 1) {
            val app = matchedNativeApps.first()
            return LavaCommand.OpenApp(packageName = app.packageName, appLabel = app.label)
        }
        return command
    }

    /**
     * Classifies a user utterance as [CommandClassification.NormalChat] or an actionable
     * [CommandClassification.ActionPlan] with dynamically constructed steps.
     *
     * Key guarantee: multi-action compound commands (e.g. "Open YouTube and search Hero and then
     * open Chrome and search Hello") are segmented on explicit action boundaries FIRST so later
     * steps are NEVER swallowed into an earlier search query.
     */
    fun classify(
        rawInput: String,
        installedApps: List<InstalledAppInfo> = emptyList(),
        taskId: String = "task_${System.currentTimeMillis()}",
    ): CommandClassification {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return CommandClassification.NormalChat

        val normalized = stripWakeAndPoliteness(normalizeDevanagariKeywords(trimmed))
        if (normalized.isEmpty()) return CommandClassification.NormalChat
        val lower = normalized.lowercase(Locale.US)

        // Quick guard: pure greetings / open-ended questions without action verbs stay NormalChat.
        if (conversationalQuestionPrefixes.any { lower == it || lower.startsWith("$it ") } &&
            !containsExplicitActionCue(lower)
        ) {
            return CommandClassification.NormalChat
        }

        // Quick guard: underspecified/ambiguous direct commands should request clarification cleanly.
        detectUnderspecifiedCommand(lower)?.let { clarification ->
            return clarification
        }

        // 1. Smart Action-Boundary Segmentation FIRST whenever the utterance contains multiple
        //    distinct actions ("Open YouTube and search Hero and then open Chrome and search Hello").
        //    Never splits phrases like "Tom and Jerry" because "Jerry" is not an action boundary.
        val clauses = splitIntoActionClauses(normalized)
        if (clauses.size >= 2) {
            val accumulated = mutableListOf<ExecutionStep>()
            var allMatched = true
            var activeAppPkg: String? = null
            var activeAppLabel: String? = null
            var hasPrecedingMediaGeneration = false

            for (clause in clauses) {
                val parsed = parseSingleCommandToSteps(
                    clean = clause,
                    installedApps = installedApps,
                    inheritedAppPkg = activeAppPkg,
                    inheritedAppLabel = activeAppLabel,
                    hasPrecedingMediaGeneration = hasPrecedingMediaGeneration,
                )
                if (parsed == null || parsed.isEmpty()) {
                    allMatched = false
                    break
                }
                if (parsed.any {
                        it.actionKind == StepActionKind.RESOLVE_LATEST_MEDIA_URI ||
                            it.actionKind == StepActionKind.GENERATE_IMAGE_PROMPT
                    }
                ) {
                    hasPrecedingMediaGeneration = true
                }
                parsed.lastOrNull { !it.targetPackage.isNullOrBlank() || !it.targetAppQuery.isNullOrBlank() }?.let {
                    if (!it.targetPackage.isNullOrBlank()) {
                        activeAppPkg = it.targetPackage
                    }
                    if (!it.targetAppQuery.isNullOrBlank()) {
                        activeAppLabel = it.targetAppQuery
                    }
                }
                accumulated.addAll(parsed)
            }
            if (allMatched && accumulated.isNotEmpty()) {
                val compact = deduplicateRedundantSteps(accumulated)
                val reindexed = reindexSteps(compact)
                return CommandClassification.ActionPlan(
                    PlannedStepTask(
                        id = taskId,
                        originalCommand = trimmed,
                        summaryTitle = buildTaskTitle(normalized, reindexed),
                        steps = reindexed,
                        targetAppPackage = reindexed.firstOrNull { !it.targetPackage.isNullOrBlank() }?.targetPackage,
                        targetAppLabel = reindexed.firstOrNull { !it.targetAppQuery.isNullOrBlank() }?.targetAppQuery,
                    )
                )
            }
        }

        // 2. Single-intent rich command (Gemini image gen, WhatsApp/SMS write/send, Circle vs Tap, App+Search, Call, URL, Settings, Scroll)
        val directSteps = parseSingleCommandToSteps(normalized, installedApps)
        if (directSteps != null && directSteps.isNotEmpty()) {
            val compact = deduplicateRedundantSteps(directSteps)
            val reindexed = reindexSteps(compact)
            return CommandClassification.ActionPlan(
                PlannedStepTask(
                    id = taskId,
                    originalCommand = trimmed,
                    summaryTitle = buildTaskTitle(normalized, reindexed),
                    steps = reindexed,
                    targetAppPackage = reindexed.firstOrNull { !it.targetPackage.isNullOrBlank() }?.targetPackage,
                    targetAppLabel = reindexed.firstOrNull { !it.targetAppQuery.isNullOrBlank() }?.targetAppQuery,
                )
            )
        }

        return CommandClassification.NormalChat
    }

    /**
     * Fast heuristic (<1ms) indicating whether an unmatched utterance looks like a freeform
     * device/app action command that should be sent to [FastAiCommandPlanner] (<2s timeout)
     * rather than treated immediately as pure chat.
     */
    fun mightBeComplexActionCommand(
        rawInput: String,
        installedApps: List<InstalledAppInfo> = emptyList(),
    ): Boolean {
        val trimmed = rawInput.trim()
        if (trimmed.length < 4) return false
        val normalized = stripWakeAndPoliteness(normalizeDevanagariKeywords(trimmed))
        val lower = normalized.lowercase(Locale.US)

        if (conversationalQuestionPrefixes.any { lower == it || lower.startsWith("$it ") } &&
            !containsExplicitActionCue(lower)
        ) {
            return false
        }
        if (containsExplicitActionCue(lower)) return true

        val hasHindiActionVerb = Regex(
            """\b(?:kholo|khol\s+do|khol\s*ke|kholkar|bhejo|bhej\s+do|send\s+karo|search\s+karo|chalao|chala\s+do|laga\s+do|dekho|nikalo|dabao|likho)\b""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(lower)
        if (hasHindiActionVerb) return true

        return installedApps.any { app ->
            val label = app.label.trim().lowercase(Locale.US)
            label.length >= 3 && Regex("""\b${Regex.escape(label)}\b""").containsMatchIn(lower)
        }
    }

    /**
     * Returns true when a user utterance is a compound / multi-action / natural-language command
     * that should go through AI semantic intent understanding FIRST (to truly understand what
     * the user wants before breaking into steps), while keeping:
     * - pure casual conversation at 0ms overhead (returns false), and
     * - simple single-step commands ("Open YouTube", "Go back", "Scroll down") instant (<5ms local).
     */
    fun requiresAiIntentUnderstanding(
        rawInput: String,
        installedApps: List<InstalledAppInfo> = emptyList(),
    ): Boolean {
        val trimmed = rawInput.trim()
        if (trimmed.length < 6) return false
        if (!mightBeComplexActionCommand(trimmed, installedApps)) return false

        val normalized = stripWakeAndPoliteness(normalizeDevanagariKeywords(trimmed))
        val lower = normalized.lowercase(Locale.US)

        // Single clean action with no compound markers stays instant local (<5ms).
        val hasCompoundConnector = strongSequenceSplitRegex.containsMatchIn(normalized) ||
            softConjunctionRegex.containsMatchIn(normalized) ||
            Regex("""\b(?:then|than|after|next|uske\s+baad|phir|fir|aur)\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(lower)
        if (hasCompoundConnector) return true

        // Multiple distinct installed app names mentioned in one utterance -> understand semantically first!
        val matchedAppsCount = installedApps
            .asSequence()
            .map { it.label.trim().lowercase(Locale.US) }
            .filter { it.length >= 3 }
            .distinct()
            .count { label -> Regex("""\b${Regex.escape(label)}\b""").containsMatchIn(lower) }
        if (matchedAppsCount >= 2) return true

        // Unmatched actionable freeform phrasing -> understand semantically first!
        return classify(trimmed, installedApps) is CommandClassification.NormalChat
    }

    /**
     * Last-line safety guard for live voice tool calls: if a live model accidentally passes a
     * multi-step tail inside a `TypeText` payload (e.g. "anything and than open chrome and search anything"),
     * cleanly extracts the pure first text ("anything") and the follow-up [ExecutionStep]s so the
     * app NEVER types the next steps into a search box!
     */
    fun splitContaminatedTypeText(
        rawText: String,
        installedApps: List<InstalledAppInfo>,
    ): Pair<String, List<ExecutionStep>>? {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return null
        val normalized = normalizeDevanagariKeywords(trimmed)
        if (!containsTrailingActionBoundary(normalized)) return null

        val clauses = splitIntoActionClauses(normalized)
        if (clauses.size < 2) return null

        val firstText = clauses.first()
            .replace(Regex("""^(?:search\s+(?:for\s+)?|for\s+)""", RegexOption.IGNORE_CASE), "")
            .trim()
            .trimEnd('.', '!', ',')
        if (firstText.isEmpty()) return null

        val tailCommand = clauses.drop(1).joinToString(" and then ")
        val tailClassified = classify(tailCommand, installedApps)
        val tailSteps = (tailClassified as? CommandClassification.ActionPlan)?.task?.steps.orEmpty()
        if (tailSteps.isEmpty()) return null

        return firstText to tailSteps
    }

    private fun parseSingleCommandToSteps(
        clean: String,
        installedApps: List<InstalledAppInfo>,
        inheritedAppPkg: String? = null,
        inheritedAppLabel: String? = null,
        hasPrecedingMediaGeneration: Boolean = false,
    ): List<ExecutionStep>? {
        val lower = clean.lowercase(Locale.US)

        // 0. Media-share follow-up after generating/downloading an image (Test F):
        //    "Rahul ko WhatsApp par bhej do" / "send it to Rahul on WhatsApp"
        if (hasPrecedingMediaGeneration) {
            parseMediaShareFollowUp(clean, installedApps)?.let { return it }
        }

        // A. Gemini Image Generation workflow ("Gemini kholo, ek futuristic car ki image generate karo")
        parseGeminiImageWorkflowSteps(clean, installedApps, inheritedAppPkg)?.let { return it }

        // B. Direct WhatsApp / SMS messaging (write/type/likho ONLY vs send/bhejo)
        parseMessagingSteps(clean, installedApps, inheritedAppPkg, inheritedAppLabel)?.let { return it }

        // C. Direct Phone Call ("Call Rahul", "Rahul ko call karo")
        parseCallSteps(clean)?.let { return it }

        // D. Notification Panel / Quick Settings
        if (lower.contains("quick setting") || lower.contains("quick panel")) {
            val action = if (lower.contains("close") || lower.contains("band")) "close" else "open_quick_settings"
            return listOf(
                ExecutionStep(
                    id = "s_quick_settings",
                    index = 1,
                    title = if (action == "close") "Close Quick Settings" else "Open Quick Settings",
                    actionKind = StepActionKind.NOTIFICATION_PANEL,
                    mode = StepExecutionMode.DIRECT,
                    panelAction = action,
                )
            )
        }
        if (lower.contains("notification panel") || lower.contains("notification shade")) {
            val action = when {
                lower.contains("close") || lower.contains("band") -> "close"
                lower.contains("expand") || lower.contains("full") -> "expand_full"
                else -> "open"
            }
            return listOf(
                ExecutionStep(
                    id = "s_notif_panel",
                    index = 1,
                    title = when (action) {
                        "close" -> "Close Notification Panel"
                        "expand_full" -> "Expand Notification Panel"
                        else -> "Open Notification Panel"
                    },
                    actionKind = StepActionKind.NOTIFICATION_PANEL,
                    mode = StepExecutionMode.DIRECT,
                    panelAction = action,
                )
            )
        }

        // E. Navigation Back / Home
        if (lower in setOf("go back", "press back", "back", "peeche jao", "piche jao", "wapas jao")) {
            return listOf(
                ExecutionStep(
                    id = "s_back",
                    index = 1,
                    title = "Navigate Back",
                    actionKind = StepActionKind.NAVIGATE_BACK,
                    mode = StepExecutionMode.DIRECT,
                )
            )
        }
        if (lower in setOf("go home", "home screen", "press home", "home jao", "home par jao")) {
            return listOf(
                ExecutionStep(
                    id = "s_home",
                    index = 1,
                    title = "Go to Home Screen",
                    actionKind = StepActionKind.NAVIGATE_HOME,
                    mode = StepExecutionMode.DIRECT,
                )
            )
        }

        // F. Scroll
        val scrollMatch = Regex("""^(?:please\s+)?scroll\s+(up|down|left|right)\b.*""", RegexOption.IGNORE_CASE).matchEntire(clean)
            ?: Regex("""^(?:thoda\s+)?(upar|uppar|niche|neeche|left|right)\s+scroll\s*(?:karo|kar\s+do)?$""", RegexOption.IGNORE_CASE).matchEntire(clean)
        if (scrollMatch != null) {
            val token = scrollMatch.groupValues[1].lowercase(Locale.US)
            val dir = when (token) {
                "up", "upar", "uppar" -> ScrollDirection.UP
                "left" -> ScrollDirection.LEFT
                "right" -> ScrollDirection.RIGHT
                else -> ScrollDirection.DOWN
            }
            return listOf(
                ExecutionStep(
                    id = "s_scroll",
                    index = 1,
                    title = "Scroll ${dir.apiValue}",
                    actionKind = StepActionKind.SCROLL_SCREEN,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    scrollDirection = dir,
                )
            )
        }

        // G. Open URL directly
        val urlFound = urlRegex.find(clean)?.value
        if (urlFound != null && (lower.contains("open") || lower.contains("kholo") || lower.contains("go to") || lower.contains("visit"))) {
            val normalizedUrl = if (urlFound.startsWith("http://", ignoreCase = true) || urlFound.startsWith("https://", ignoreCase = true)) {
                urlFound
            } else {
                "https://$urlFound"
            }
            val explicitApp = extractExplicitAppInUrlCommand(clean)
            val resolved = resolveInstalledApp(explicitApp, installedApps)
            return listOf(
                ExecutionStep(
                    id = "s_open_url",
                    index = 1,
                    title = "Open $normalizedUrl",
                    actionKind = StepActionKind.OPEN_URL,
                    mode = StepExecutionMode.DIRECT,
                    targetAppQuery = resolved?.label ?: explicitApp,
                    targetPackage = resolved?.packageName,
                    url = normalizedUrl,
                )
            )
        }

        // H. Open App + Search / Search inside App (Native app ALWAYS uses native app, NEVER Chrome!)
        parseAppSearchSteps(clean, installedApps)?.let { return it }

        // I. Open App directly ("WhatsApp kholo", "Open YouTube", "Launch Settings")
        parseOpenAppSteps(clean, installedApps)?.let { return it }

        // J. Explicit in-app Search when an app was already opened OR user asks to search on current screen
        if (inheritedAppPkg != null || !inheritedAppLabel.isNullOrBlank()) {
            val cleanedClause = clean.replace(Regex("""^(?:usme|isme|usmein|ismein|there|inside(?:\s+it)?)\s+""", RegexOption.IGNORE_CASE), "").trim()
            val searchOnly = Regex("""^(?:please\s+)?(?:search|find)\s+(?:karo\s+|kar\s+do\s+)?(?:for\s+)?(.+)$""", RegexOption.IGNORE_CASE).matchEntire(cleanedClause)
                ?: Regex("""^(.+?)\s+(?:search|find|dhoondh|dhundh)\s+(?:karo|kar\s+do)$""", RegexOption.IGNORE_CASE).matchEntire(cleanedClause)
            if (searchOnly != null) {
                val query = searchOnly.groupValues[1].trim().trimEnd('.', '!', '।')
                if (query.isNotEmpty() && !containsTrailingActionBoundary(query)) {
                    val label = inheritedAppLabel ?: inheritedAppPkg.orEmpty()
                    val resolved = if (inheritedAppPkg != null) {
                        InstalledAppInfo(label, inheritedAppPkg)
                    } else {
                        resolveInstalledApp(label, installedApps)
                    }
                    return buildSearchActionSteps(
                        appQuery = label,
                        resolvedApp = resolved,
                        query = query,
                        includeOpenAppStep = false,
                    )
                }
            }
        }

        // K. Circle / Annotate / Highlight ONLY (MUST come BEFORE Tap! Never clicks target!)
        parseCircleHighlightSteps(clean, inheritedAppPkg)?.let { return it }

        // L. Direct UI Tap / Click (strictly blocked from matching annotate/circle phrases)
        if (!containsCircleAnnotationCue(lower)) {
            val clickMatch = Regex("""^(?:please\s+)?(?:tap|click|press|select)\s+(?:on\s+)?(?:the\s+)?(.+)$""", RegexOption.IGNORE_CASE).matchEntire(clean)
                ?: Regex("""^(.+?)\s+(?:ko\s+|par\s+)?(?:tap|click|dabao|daba\s+do|press)\s*(?:karo|kar\s+do)?$""", RegexOption.IGNORE_CASE).matchEntire(clean)
            if (clickMatch != null) {
                val target = clickMatch.groupValues[1]
                    .trim()
                    .replace(Regex("""^(?:us|is|that|the)\s+""", RegexOption.IGNORE_CASE), "")
                    .trim('.', '!', '"', '\'', '।')
                if (target.isNotEmpty() && target.length <= 60) {
                    return listOf(
                        ExecutionStep(
                            id = "s_tap",
                            index = 1,
                            title = "Tap \"$target\"",
                            actionKind = StepActionKind.TAP_ELEMENT,
                            mode = StepExecutionMode.ACCESSIBILITY_UI,
                            targetElementQuery = target,
                            targetPackage = inheritedAppPkg,
                            annotateOnly = false,
                        )
                    )
                }
            }
        }

        // M. Direct Type Text
        val typeMatch = Regex("""^(?:please\s+)?(?:type|enter|write)\s+(.+)$""", RegexOption.IGNORE_CASE).matchEntire(clean)
            ?: Regex("""^(.+?)\s+(?:type|likho|likh\s+do)\s*(?:karo|kar\s+do)?$""", RegexOption.IGNORE_CASE).matchEntire(clean)
        if (typeMatch != null) {
            val text = typeMatch.groupValues[1].trim().trim('"', '\'')
            if (text.isNotEmpty()) {
                return listOf(
                    ExecutionStep(
                        id = "s_type",
                        index = 1,
                        title = "Type \"${text.take(28)}\"",
                        actionKind = StepActionKind.TYPE_TEXT,
                        mode = StepExecutionMode.ACCESSIBILITY_UI,
                        textPayload = text,
                        targetPackage = inheritedAppPkg,
                    )
                )
            }
        }

        return null
    }

    private fun detectUnderspecifiedCommand(lower: String): CommandClassification.NeedsClarification? {
        val compact = lower.trim().trimEnd('.', '!', '?', '।')
        return when (compact) {
            "send", "send message", "message bhejo", "message bhej do", "whatsapp bhejo", "whatsapp message" ->
                CommandClassification.NeedsClarification(
                    prompt = "Who should I message and what text would you like me to send?",
                    reason = "Missing both recipient and message text.",
                )
            "call", "call karo", "phone karo", "dial" ->
                CommandClassification.NeedsClarification(
                    prompt = "Who would you like me to call?",
                    reason = "Missing contact name or phone number.",
                )
            "open", "kholo", "open karo" ->
                CommandClassification.NeedsClarification(
                    prompt = "Which app would you like me to open?",
                    reason = "Missing target app name.",
                )
            "share image", "send image", "photo bhejo", "image bhejo" ->
                CommandClassification.NeedsClarification(
                    prompt = "Who should I share the image with on WhatsApp?",
                    reason = "Missing recipient for image sharing.",
                )
            else -> null
        }
    }

    private fun containsCircleAnnotationCue(lower: String): Boolean {
        return Regex("""\b(?:circle|highlight|gola)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)
    }

    private fun parseCircleHighlightSteps(
        clean: String,
        inheritedAppPkg: String?,
    ): List<ExecutionStep>? {
        val lower = clean.lowercase(Locale.US)
        if (!containsCircleAnnotationCue(lower)) return null

        val patterns = listOf(
            Regex("""^(?:please\s+)?(?:draw\s+(?:a\s+)?circle\s+(?:around|on)\s+|circle\s+(?:around\s+)?|highlight\s+)(?:the\s+)?(.+)$""", RegexOption.IGNORE_CASE),
            Regex("""^(.+?)\s+(?:ko|par|pe)\s+(?:circle|highlight)\s*(?:karo|kar\s+do|banao|laga\s+do)?$""", RegexOption.IGNORE_CASE),
            Regex("""^(.+?)\s+(?:par|pe|ko)\s+gola\s*(?:banao|bana\s+do|lagao|laga\s+do|karo)?$""", RegexOption.IGNORE_CASE),
        )
        for (regex in patterns) {
            val match = regex.matchEntire(clean) ?: continue
            val rawTarget = match.groupValues[1].trim()
            val cleanedTarget = rawTarget
                .replace(Regex("""^(?:us|is|that|the)\s+""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s+(?:ko|par|pe)$""", RegexOption.IGNORE_CASE), "")
                .trim('.', '!', '"', '\'', '।')
            if (cleanedTarget.isNotEmpty() && cleanedTarget.length <= 64) {
                return listOf(
                    ExecutionStep(
                        id = "s_circle",
                        index = 1,
                        title = "Highlight \"$cleanedTarget\" (no tap)",
                        actionKind = StepActionKind.CIRCLE_ELEMENT,
                        mode = StepExecutionMode.ACCESSIBILITY_UI,
                        detail = "Draw visual ring only — do not click",
                        targetElementQuery = cleanedTarget,
                        targetPackage = inheritedAppPkg,
                        annotateOnly = true,
                    )
                )
            }
        }
        return null
    }

    private fun parseGeminiImageWorkflowSteps(
        clean: String,
        installedApps: List<InstalledAppInfo>,
        inheritedAppPkg: String?,
    ): List<ExecutionStep>? {
        val lower = clean.lowercase(Locale.US)
        val hasImageGenCue = (lower.contains("image") || lower.contains("photo") || lower.contains("picture") || lower.contains("tasveer")) &&
            (lower.contains("generate") || lower.contains("create") || lower.contains("banao") || lower.contains("bana"))
        if (!hasImageGenCue) return null

        val explicitlyMentionsGemini = lower.contains("gemini") || inheritedAppPkg == GEMINI_APP_PACKAGE
        if (!explicitlyMentionsGemini && !lower.contains("image generate")) return null

        val geminiApp = resolveInstalledApp("Gemini", installedApps)
        val geminiPkg = geminiApp?.packageName ?: GEMINI_APP_PACKAGE
        val geminiLabel = geminiApp?.label ?: "Gemini"

        val extractedIdea = clean
            .replace(Regex("""^(?:open\s+)?gemini\s+(?:mein|me|par|pe|khol\s*ke|kholkar|kholo\s+(?:aur|and)?)?\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\b(?:please|ek|a|an|the)\b""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""\b(?:ki|ke|ka|of|in|on|using|gemini)\b""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""\b(?:image|photo|picture|tasveer|generate|create|banao|bana\s+do|bana|karo|kar\s+do)\b""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '.', ',', '!', '।')

        val finalIdea = extractedIdea.ifBlank { "visually striking futuristic artistic scene" }

        return listOf(
            ExecutionStep(
                id = "s_gen_prompt",
                index = 1,
                title = "Generate detailed prompt ($finalIdea)",
                actionKind = StepActionKind.GENERATE_IMAGE_PROMPT,
                mode = StepExecutionMode.DIRECT,
                detail = "Build rich image generation prompt via Gemini API",
                targetAppQuery = geminiLabel,
                targetPackage = geminiPkg,
                textPayload = finalIdea,
            ),
            ExecutionStep(
                id = "s_open_gemini",
                index = 2,
                title = "Open $geminiLabel",
                actionKind = StepActionKind.OPEN_APP,
                mode = StepExecutionMode.DIRECT,
                targetAppQuery = geminiLabel,
                targetPackage = geminiPkg,
            ),
            ExecutionStep(
                id = "s_type_prompt",
                index = 3,
                title = "Enter image prompt in $geminiLabel",
                actionKind = StepActionKind.TYPE_TEXT,
                mode = StepExecutionMode.ACCESSIBILITY_UI,
                detail = "Type generated prompt into Gemini prompt box and submit",
                targetAppQuery = geminiLabel,
                targetPackage = geminiPkg,
                textPayload = PROMPT_TEMPLATE_TOKEN,
            ),
            ExecutionStep(
                id = "s_download_img",
                index = 4,
                title = "Download generated image",
                actionKind = StepActionKind.TAP_ELEMENT,
                mode = StepExecutionMode.ACCESSIBILITY_UI,
                detail = "Locate and tap Download button on generated image",
                targetAppQuery = geminiLabel,
                targetPackage = geminiPkg,
                targetElementQuery = "Download",
            ),
            ExecutionStep(
                id = "s_resolve_media",
                index = 5,
                title = "Resolve saved image URI",
                actionKind = StepActionKind.RESOLVE_LATEST_MEDIA_URI,
                mode = StepExecutionMode.DIRECT,
                detail = "Resolve newest downloaded image content:// URI",
                targetAppQuery = geminiLabel,
                targetPackage = geminiPkg,
            ),
        )
    }

    private fun parseMediaShareFollowUp(
        clean: String,
        installedApps: List<InstalledAppInfo>,
    ): List<ExecutionStep>? {
        val hiShare = Regex(
            """^(?:use|usse|usko|isko|it|image|photo)?\s*(.+?)\s+ko\s+(?:(whatsapp)\s+(?:par|pe|mein|me)\s+)?(?:(whatsapp)\s+)?(?:bhejo|bhej\s+do|send\s+karo|send\s+kar\s+do|share\s+karo|share\s+kar\s+do)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        val enShare = Regex(
            """^(?:please\s+)?(?:send|share)\s+(?:it|this|that|image|photo)?\s*(?:to\s+)?(.+?)(?:\s+on\s+whatsapp)?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)

        val recipientRaw = when {
            hiShare != null -> hiShare.groupValues[1]
            enShare != null && (clean.contains("whatsapp", ignoreCase = true) || clean.contains("send", ignoreCase = true) || clean.contains("share", ignoreCase = true)) -> enShare.groupValues[1]
            else -> return null
        }
        val recipient = cleanRecipient(recipientRaw)
            .replace(Regex("""\b(?:it|this|that|image|photo)\b""", RegexOption.IGNORE_CASE), "")
            .trim()
        if (recipient.isEmpty()) return null

        val waPkg = resolveInstalledApp("WhatsApp", installedApps)?.packageName ?: "com.whatsapp"
        return listOf(
            ExecutionStep(
                id = "s_share_wa_media",
                index = 1,
                title = "Share image to $recipient on WhatsApp",
                actionKind = StepActionKind.SHARE_WHATSAPP_MEDIA,
                mode = StepExecutionMode.DIRECT,
                detail = "Share downloaded content:// image URI to WhatsApp",
                targetAppQuery = "WhatsApp",
                targetPackage = waPkg,
                recipient = recipient,
                mediaUri = LATEST_MEDIA_URI_TOKEN,
                mimeType = "image/*",
                autoSend = true,
            ),
            ExecutionStep(
                id = "s_send_wa_media",
                index = 2,
                title = "Send shared image to $recipient",
                actionKind = StepActionKind.CLICK_SEND_BUTTON,
                mode = StepExecutionMode.ACCESSIBILITY_UI,
                detail = "Auto-tap Send on WhatsApp media preview",
                targetAppQuery = "WhatsApp",
                targetPackage = waPkg,
                recipient = recipient,
                autoSend = true,
            ),
        )
    }

    private fun parseMessagingSteps(
        clean: String,
        installedApps: List<InstalledAppInfo>,
        inheritedAppPkg: String? = null,
        inheritedAppLabel: String? = null,
    ): List<ExecutionStep>? {
        val defaultApp = when {
            inheritedAppPkg == "com.google.android.apps.messaging" ||
                inheritedAppLabel.equals("Messages", ignoreCase = true) -> "Messages"
            else -> "WhatsApp"
        }

        // Pattern 1: "WhatsApp khol ke/kholo aur/par <Recipient> ko <Message> message bhej do / likho"
        val waOpenAndSend = Regex(
            """^(?:open\s+)?(whatsapp|sms|messages?)\s+(?:khol\s*ke|kholkar|kholo\s+(?:aur|and|phir|then)?|open\s+kar\s*ke|open\s+karo\s+(?:aur|and)?|par|pe|mein|me)\s+(.+?)\s+ko\s+(.+?)\s+(?:(?:message|msg)\s+)?(bhejo|bhej\s+do|send\s+karo|send\s+kar\s+do|kar\s+do|likho|likh\s+do|type\s+karo)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (waOpenAndSend != null) {
            val app = waOpenAndSend.groupValues[1].trim()
            val recipient = cleanRecipient(waOpenAndSend.groupValues[2])
            val bodyRaw = waOpenAndSend.groupValues[3]
            val verb = waOpenAndSend.groupValues[4]
            val body = cleanMessageBody(
                bodyRaw.replace(Regex("""\s+(?:message|msg)$""", RegexOption.IGNORE_CASE), "")
            )
            if (recipient.isNotEmpty()) {
                val autoSend = isSendIntentVerb(verb)
                return buildMessagingStepChain(app, recipient, body, installedApps, autoSend = autoSend)
            }
        }

        // Pattern 2: "WhatsApp khol ke <Recipient> ko message bhej do: <Message>"
        val waOpenColon = Regex(
            """^(?:open\s+)?(whatsapp|sms|messages?)\s+(?:khol\s*ke|kholkar|kholo\s+(?:aur|and)?|par|pe|mein|me|and)\s+(?:(?:send|write|type)\s+(?:a\s+)?(?:message|msg)\s+to\s+)?(.+?)(?:\s+ko\s+(?:message|msg)\s*(bhejo|bhej\s+do|kar\s+do|send\s+karo|likho|likh\s+do)?)?(?:\s*[:\-]\s*|\s+saying\s+|\s+that\s+|\s+ki\s+)(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (waOpenColon != null) {
            val app = waOpenColon.groupValues[1].trim()
            val recipient = cleanRecipient(waOpenColon.groupValues[2])
            val verb = waOpenColon.groupValues[3]
            val body = cleanMessageBody(waOpenColon.groupValues[4])
            if (recipient.isNotEmpty() && body.isNotEmpty()) {
                val autoSend = if (verb.isNotBlank()) isSendIntentVerb(verb) else !isWriteOnlyClause(clean)
                return buildMessagingStepChain(app, recipient, body, installedApps, autoSend = autoSend)
            }
        }

        // Pattern 3: Hinglish "<Recipient> ko [WhatsApp/SMS par] message bhejo/likho [: / space] <Body>"
        val hiSend = Regex(
            """^(.+?)\s+ko\s+(?:(whatsapp|sms|messages?)\s+(?:par|pe|mein|me)\s+)?(?:message|msg)\s+(bhejo|bhej\s+do|send\s+karo|send\s+kar\s+do|kar\s+do|likho|likh\s+do|type\s+karo)(?:\s*[:\-]\s*|\s+)(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiSend != null) {
            val recipient = cleanRecipient(hiSend.groupValues[1])
            val app = hiSend.groupValues[2].trim().ifBlank { defaultApp }
            val verb = hiSend.groupValues[3]
            val body = cleanMessageBody(hiSend.groupValues[4])
            if (recipient.isNotEmpty() && body.isNotEmpty()) {
                return buildMessagingStepChain(app, recipient, body, installedApps, autoSend = isSendIntentVerb(verb))
            }
        }

        // Pattern 4: Hinglish direct "<Recipient> ko [WhatsApp par] <Body> [message] bhejo / likho / likh do"
        // Covers BOTH "Rahul ko Hi likho" (write-only -> NO Send!) AND "Rahul ko Hi bhejo" (Send!)
        val hiBodyFirst = Regex(
            """^(.+?)\s+ko\s+(?:(whatsapp|sms|messages?)\s+(?:par|pe|mein|me)\s+)?(.+?)\s+(?:(message|msg)\s+)?(bhejo|bhej\s+do|send\s+karo|send\s+kar\s+do|likho|likh\s+do|type\s+karo|kar\s+do)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiBodyFirst != null) {
            val recipient = cleanRecipient(hiBodyFirst.groupValues[1])
            val explicitApp = hiBodyFirst.groupValues[2].trim()
            val bodyCandidate = hiBodyFirst.groupValues[3].trim()
            val hasMessageNoun = hiBodyFirst.groupValues[4].isNotBlank()
            val verb = hiBodyFirst.groupValues[5].trim()
            val bodyLow = bodyCandidate.lowercase(Locale.US)

            val isOtherDomainAction = bodyLow in setOf("call", "phone", "fone", "circle", "highlight", "gola", "tap", "click", "press", "dabao") ||
                bodyLow.startsWith("call ") || bodyLow.startsWith("phone ")
            val allowedGenericKarDo = !verb.equals("kar do", ignoreCase = true) || hasMessageNoun || explicitApp.isNotEmpty()

            if (!isOtherDomainAction && allowedGenericKarDo && recipient.isNotEmpty() && bodyCandidate.isNotEmpty()) {
                val app = explicitApp.ifBlank { defaultApp }
                val cleanBody = cleanMessageBody(bodyCandidate)
                val autoSend = isSendIntentVerb(verb)
                return buildMessagingStepChain(app, recipient, cleanBody, installedApps, autoSend = autoSend)
            }
        }

        // Pattern 5: English Write-only ("Write Hello to Rahul on WhatsApp", "Type Hi for Rahul on WhatsApp")
        val enWrite = Regex(
            """^(?:(?:open|launch)\s+(whatsapp|sms|messages?)\s+(?:and|then)\s+)?(?:write|type|draft|prepare)\s+["']?(.+?)["']?\s+(?:to|for)\s+(.+?)(?:\s+on\s+(whatsapp|sms))?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (enWrite != null) {
            val app = enWrite.groupValues[1].ifBlank { enWrite.groupValues[4] }.ifBlank { defaultApp }
            val body = cleanMessageBody(enWrite.groupValues[2])
            val recipient = cleanRecipient(enWrite.groupValues[3])
            if (recipient.isNotEmpty() && body.isNotEmpty()) {
                return buildMessagingStepChain(app, recipient, body, installedApps, autoSend = false)
            }
        }

        // Pattern 6: English Send ("Open WhatsApp and send/message <Recipient>: <Body>" or "Send WhatsApp message to <Recipient> saying <Body>")
        val en1 = Regex(
            """^(?:(?:open|launch)\s+(whatsapp|sms|messages?)\s+(?:and|then)\s+)?(?:send|message|msg|text)\s+(?:a\s+)?(?:(whatsapp|sms)\s+)?(?:message\s+)?(?:to\s+)?(.+?)(?:\s+on\s+(whatsapp|sms))?(?:\s*[:\-]\s*|\s+saying\s+|\s+that\s+)(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (en1 != null) {
            val app = en1.groupValues[1].ifBlank { en1.groupValues[2] }.ifBlank { en1.groupValues[4] }.ifBlank { defaultApp }
            val recipient = cleanRecipient(en1.groupValues[3])
            val body = cleanMessageBody(en1.groupValues[5])
            if (recipient.isNotEmpty() && body.isNotEmpty()) {
                return buildMessagingStepChain(app, recipient, body, installedApps, autoSend = !isWriteOnlyClause(clean))
            }
        }

        return null
    }

    private fun isSendIntentVerb(verbRaw: String): Boolean {
        val low = verbRaw.trim().lowercase(Locale.US)
        if (low.contains("likh") || low.contains("write") || low.contains("type") || low.contains("draft") || low.contains("prepare")) {
            return false
        }
        return true
    }

    private fun isWriteOnlyClause(clause: String): Boolean {
        val low = clause.lowercase(Locale.US)
        val hasWriteCue = Regex("""\b(?:likho|likh\s+do|write|type|draft|prepare)\b""", RegexOption.IGNORE_CASE).containsMatchIn(low)
        val hasSendCue = Regex("""\b(?:bhejo|bhej\s+do|send)\b""", RegexOption.IGNORE_CASE).containsMatchIn(low)
        return hasWriteCue && !hasSendCue
    }

    private fun buildMessagingStepChain(
        appRaw: String,
        recipient: String,
        body: String,
        installedApps: List<InstalledAppInfo>,
        autoSend: Boolean = true,
    ): List<ExecutionStep> {
        val isSms = appRaw.equals("sms", ignoreCase = true) || appRaw.startsWith("message", ignoreCase = true)
        val appLabel = if (isSms) "Messages" else "WhatsApp"
        val resolvedPkg = if (isSms) {
            resolveInstalledApp("Messages", installedApps)?.packageName ?: "com.google.android.apps.messaging"
        } else {
            resolveInstalledApp("WhatsApp", installedApps)?.packageName ?: "com.whatsapp"
        }
        val cleanBody = body.ifBlank { "Hi" }

        val steps = mutableListOf(
            ExecutionStep(
                id = "s_direct_chat",
                index = 1,
                title = if (autoSend) {
                    "Open $appLabel chat with $recipient"
                } else {
                    "Write \"$cleanBody\" in $appLabel chat for $recipient (draft only)"
                },
                actionKind = if (isSms) StepActionKind.DIRECT_SMS_CHAT else StepActionKind.DIRECT_WHATSAPP_CHAT,
                mode = StepExecutionMode.DIRECT,
                detail = if (autoSend) {
                    "Direct contact lookup + pre-filled message"
                } else {
                    "Direct contact lookup + type draft only (do NOT click Send)"
                },
                targetAppQuery = appLabel,
                targetPackage = resolvedPkg,
                recipient = recipient,
                textPayload = cleanBody,
                autoSend = autoSend,
            )
        )
        if (autoSend) {
            steps.add(
                ExecutionStep(
                    id = "s_auto_send",
                    index = 2,
                    title = "Send message to $recipient",
                    actionKind = StepActionKind.CLICK_SEND_BUTTON,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    detail = "Auto-tap Send button via Accessibility",
                    targetAppQuery = appLabel,
                    targetPackage = resolvedPkg,
                    recipient = recipient,
                    textPayload = cleanBody,
                    autoSend = true,
                )
            )
        }
        return steps
    }

    private fun parseCallSteps(clean: String): List<ExecutionStep>? {
        val hiCall = Regex("""^(.+?)\s+ko\s+(?:phone\s+)?(?:call|fone|phone)\s+(?:karo|kar\s+do|lagao|laga\s+do)$""", RegexOption.IGNORE_CASE)
            .matchEntire(clean)
        if (hiCall != null) {
            val recipient = cleanRecipient(hiCall.groupValues[1])
            if (recipient.isNotEmpty()) {
                return listOf(
                    ExecutionStep(
                        id = "s_call",
                        index = 1,
                        title = "Call $recipient directly",
                        actionKind = StepActionKind.DIRECT_PHONE_CALL,
                        mode = StepExecutionMode.DIRECT,
                        recipient = recipient,
                    )
                )
            }
        }
        val enCall = Regex("""^(?:please\s+)?(?:call|dial)\s+(.+)$""", RegexOption.IGNORE_CASE).matchEntire(clean)
        if (enCall != null) {
            val recipient = cleanRecipient(enCall.groupValues[1])
            if (recipient.isNotEmpty() && recipient.length <= 45) {
                return listOf(
                    ExecutionStep(
                        id = "s_call",
                        index = 1,
                        title = "Dial $recipient directly",
                        actionKind = StepActionKind.DIRECT_PHONE_CALL,
                        mode = StepExecutionMode.DIRECT,
                        recipient = recipient,
                    )
                )
            }
        }
        return null
    }

    private fun parseAppSearchSteps(clean: String, installedApps: List<InstalledAppInfo>): List<ExecutionStep>? {
        // Hinglish multi-clause: "<App> kholo/khol ke/open karo aur <Query> search karo"
        val hiOpenAndSearch = Regex(
            """^([A-Za-z0-9\s]{2,32}?)\s+(?:kholo|khol\s+do|khol\s*ke|kholkar|open\s+karo|chalu\s+karo)\s+(?:(?:aur|and|phir|fir|then)\s+)?(.+?)\s+(?:search|find|dhoondh|dhundh)\s*(?:karo|kar\s+do)?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiOpenAndSearch != null) {
            val app = cleanAppNameQuery(hiOpenAndSearch.groupValues[1])
            val query = hiOpenAndSearch.groupValues[2].trim().trimEnd('.', '!')
            if (!containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolveInstalledApp(app, installedApps), query, includeOpenAppStep = true)
            }
        }

        // Hinglish: "<App> par/pe/mein <Query> search karo"
        val hiAppSearch = Regex(
            """^([A-Za-z0-9\s]{2,32}?)\s+(?:par|pe|mein|me)\s+(.+?)\s+(?:search|find|dhoondh|dhundh)\s*(?:karo|kar\s+do)?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiAppSearch != null) {
            val app = cleanAppNameQuery(hiAppSearch.groupValues[1])
            val query = hiAppSearch.groupValues[2].trim().trimEnd('.', '!')
            if (!containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolveInstalledApp(app, installedApps), query, includeOpenAppStep = true)
            }
        }

        // Hinglish reversed: "<App> par/pe/mein search karo <Query>"
        val hiAppSearchAfter = Regex(
            """^([A-Za-z0-9\s]{2,32}?)\s+(?:par|pe|mein|me)\s+(?:search|find)\s+(?:karo|kar\s+do)\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiAppSearchAfter != null) {
            val app = cleanAppNameQuery(hiAppSearchAfter.groupValues[1])
            val query = hiAppSearchAfter.groupValues[2].trim().trimEnd('.', '!')
            if (!containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolveInstalledApp(app, installedApps), query, includeOpenAppStep = true)
            }
        }

        // English: "Open <App> and/then/, search <Query>"
        val enOpenAndSearch = Regex(
            """^(?:please\s+)?(?:open|launch)\s+([A-Za-z0-9\s]{2,32}?)(?:\s+(?:and|then)\s+|\s*,\s*)(?:search|find)\s+(?:for\s+)?(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (enOpenAndSearch != null) {
            val app = cleanAppNameQuery(enOpenAndSearch.groupValues[1])
            val query = enOpenAndSearch.groupValues[2].trim().trimEnd('.', '!')
            if (!containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolveInstalledApp(app, installedApps), query, includeOpenAppStep = true)
            }
        }

        // English: "Search <Query> on/in <App>"
        val enAppSearch = Regex(
            """^(?:please\s+)?(?:search|find)\s+(?:for\s+)?(.+?)\s+(?:on|in)\s+([A-Za-z0-9\s]{2,32})$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (enAppSearch != null) {
            val query = enAppSearch.groupValues[1].trim()
            val app = cleanAppNameQuery(enAppSearch.groupValues[2])
            if (!containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolveInstalledApp(app, installedApps), query, includeOpenAppStep = true)
            }
        }

        return null
    }

    private fun buildSearchActionSteps(
        appQuery: String,
        resolvedApp: InstalledAppInfo?,
        query: String,
        includeOpenAppStep: Boolean,
    ): List<ExecutionStep> {
        val label = resolvedApp?.label ?: appQuery
        val pkg = resolvedApp?.packageName
        val isBrowser = isBrowserAppQueryOrPackage(pkg ?: appQuery)
        val steps = mutableListOf<ExecutionStep>()

        // Shortest possible direct step: NEVER prepend a redundant OPEN_APP step before direct search!
        // Native apps launch straight into search results via package-scoped deep link/search intent
        // (falling back to opening + in-app search automatically inside the same step if needed);
        // browsers launch directly to the search results URL without opening an empty tab first.
        if (isBrowser) {
            val encoded = URLEncoder.encode(query, "UTF-8")
            steps.add(
                ExecutionStep(
                    id = "s_browser_search",
                    index = steps.size + 1,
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
            // Non-browser native apps NEVER launch Chrome:
            // Launches native app straight to search results via package-scoped deep link / ACTION_SEARCH
            // (with automatic in-app Accessibility search fallback inside the same step if needed).
            steps.add(
                ExecutionStep(
                    id = "s_in_app_search",
                    index = steps.size + 1,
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
        return steps
    }

    private fun parseOpenAppSteps(clean: String, installedApps: List<InstalledAppInfo>): List<ExecutionStep>? {
        val hi = Regex("""^([A-Za-z0-9][A-Za-z0-9\s._-]{1,32}?)\s+(?:kholo|khol\s+do|open\s+karo|chalu\s+karo)$""", RegexOption.IGNORE_CASE)
            .matchEntire(clean)
        if (hi != null) {
            val app = cleanAppNameQuery(hi.groupValues[1])
            val resolved = resolveInstalledApp(app, installedApps)
            return listOf(
                ExecutionStep(
                    id = "s_open_app",
                    index = 1,
                    title = "Open ${resolved?.label ?: app}",
                    actionKind = StepActionKind.OPEN_APP,
                    mode = StepExecutionMode.DIRECT,
                    targetAppQuery = resolved?.label ?: app,
                    targetPackage = resolved?.packageName,
                )
            )
        }
        val en = Regex("""^(?:please\s+)?(?:open|launch|start|go\s+to|switch\s+to)\s+([A-Za-z0-9][A-Za-z0-9\s._-]{1,32})$""", RegexOption.IGNORE_CASE)
            .matchEntire(clean)
        if (en != null) {
            val app = cleanAppNameQuery(en.groupValues[1])
            if (!app.contains(" and ", ignoreCase = true) &&
                !app.contains(" then ", ignoreCase = true) &&
                !app.contains(" than ", ignoreCase = true)
            ) {
                val resolved = resolveInstalledApp(app, installedApps)
                return listOf(
                    ExecutionStep(
                        id = "s_open_app",
                        index = 1,
                        title = "Open ${resolved?.label ?: app}",
                        actionKind = StepActionKind.OPEN_APP,
                        mode = StepExecutionMode.DIRECT,
                        targetAppQuery = resolved?.label ?: app,
                        targetPackage = resolved?.packageName,
                    )
                )
            }
        }
        return null
    }

    private val strongSequenceSplitRegex = Regex(
        """\s*(?:,|;|\band\s+(?:then|than)\b|\bthen\s+after\s+that\b|\bthen\b|\bthan(?=\s+(?:open|launch|start|go\s+to|switch\s+to|search|find|tap|click|press|select|type|enter|write|scroll|send|message|msg|text|call|dial|close|band|circle|highlight))\b|\bafter\s+that\b|\bafterwards?\b|\band\s+next\b|\bnext(?=\s+(?:open|launch|start|go\s+to|switch\s+to|search|find|tap|click|scroll|send|call))\b|\baur\s+uske\s+baad\b|\baur\s+phir\b|\baur\s+fir\b|\buske\s+baa?d\b|\bphir\b|\bfir\b)\s*""",
        RegexOption.IGNORE_CASE,
    )

    private val softConjunctionRegex = Regex("""\s+\b(?:and|aur)\b\s+""", RegexOption.IGNORE_CASE)

    private val leadingActionTriggerRegex = Regex(
        """^(?:(?:please|now|ab|pehle|first|next|then|than|afterwards?|usme|isme|usmein|ismein|there|use|usse|usko|isko)\s+)*(?:open|launch|start|go\s+to|switch\s+to|search|find|tap|click|press|select|type|enter|write|scroll|send|share|message|msg|text|call|dial|go\s+back|go\s+home|press\s+back|press\s+home|close|band|circle|highlight|generate|create)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val hindiPostVerbClauseRegex = Regex(
        """\b(?:kholo|khol\s+do|khol\s*ke|kholkar|open\s+karo|chalu\s+karo|search\s*karo|search\s+kar\s+do|find\s+karo|dhoondh\s*karo|bhejo|bhej\s+do|send\s+karo|send\s+kar\s+do|share\s+karo|call\s+karo|call\s+kar\s+do|scroll\s+karo|tap\s+karo|click\s+karo|type\s+karo|likho|likh\s+do|dabao|daba\s+do|generate\s+karo|banao|bana\s+do|circle\s+karo)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val leadingClauseFillerRegex = Regex(
        """^(?:pehle|first|next|now|ab|then|than|afterwards?|please|plz)\s+""",
        RegexOption.IGNORE_CASE,
    )

    private fun containsTrailingActionBoundary(query: String): Boolean {
        if (strongSequenceSplitRegex.containsMatchIn(query)) return true
        for (match in softConjunctionRegex.findAll(query)) {
            val after = query.substring(match.range.last + 1).trim()
            if (leadingActionTriggerRegex.containsMatchIn(after) || hindiPostVerbClauseRegex.containsMatchIn(after)) {
                return true
            }
        }
        return false
    }

    /**
     * Splits compound multi-step commands on genuine action boundaries ONLY:
     * - Always splits on explicit sequence markers ("and then", "and than", "then", "after that", "aur phir", "uske baad", "phir", ",", ";").
     * - Splits on "and" / "aur" ONLY when the right-hand side begins a new action verb or ends with a Hindi action verb,
     *   keeping natural search queries like "Tom and Jerry" completely intact!
     */
    internal fun splitIntoActionClauses(clean: String): List<String> {
        val primarySegments = clean
            .split(strongSequenceSplitRegex)
            .map { it.trim().trimEnd('.', '!', '।') }
            .filter { it.isNotEmpty() }

        val result = mutableListOf<String>()
        for (segment in primarySegments) {
            var remaining = segment
            while (remaining.isNotEmpty()) {
                var splitIndex = -1
                var splitEnd = -1
                for (match in softConjunctionRegex.findAll(remaining)) {
                    val before = remaining.substring(0, match.range.first).trim()
                    val after = remaining.substring(match.range.last + 1).trim()
                    if (before.length < 3 || after.length < 2) continue
                    val afterStartsAction = leadingActionTriggerRegex.containsMatchIn(after) ||
                        hindiPostVerbClauseRegex.containsMatchIn(after)
                    if (afterStartsAction) {
                        splitIndex = match.range.first
                        splitEnd = match.range.last + 1
                        break
                    }
                }
                if (splitIndex >= 0) {
                    val left = stripLeadingClauseFiller(remaining.substring(0, splitIndex))
                    if (left.isNotEmpty()) result.add(left)
                    remaining = remaining.substring(splitEnd).trim()
                } else {
                    val tail = stripLeadingClauseFiller(remaining)
                    if (tail.isNotEmpty()) result.add(tail)
                    break
                }
            }
        }
        return result
    }

    private fun stripLeadingClauseFiller(clause: String): String {
        var s = clause.trim().trimEnd('.', '!', '।')
        repeat(3) {
            s = s.replace(leadingClauseFillerRegex, "").trim()
        }
        return s
    }

    /**
     * Collapses any redundant preceding OPEN_APP step when the immediately following step
     * directly launches the exact same app into its target state (search results, URL, or chat),
     * OR collapses duplicate back-to-back OPEN_APP for the same app (e.g. "Open Gemini" before Gemini workflow).
     * Never removes intentional repeated launches separated by other apps (e.g. Google -> YouTube -> Google).
     */
    fun deduplicateRedundantSteps(steps: List<ExecutionStep>): List<ExecutionStep> {
        if (steps.size < 2) return steps
        val directLauncherKinds = setOf(
            StepActionKind.DIRECT_WHATSAPP_CHAT,
            StepActionKind.DIRECT_SMS_CHAT,
            StepActionKind.IN_APP_SEARCH_INTENT,
            StepActionKind.OPEN_BROWSER_SEARCH_URL,
            StepActionKind.OPEN_URL,
            StepActionKind.OPEN_APP,
            StepActionKind.GENERATE_IMAGE_PROMPT,
        )
        val out = ArrayList<ExecutionStep>(steps.size)
        for (i in steps.indices) {
            val curr = steps[i]
            val next = steps.getOrNull(i + 1)
            val sameTargetApp = next != null && (
                (!curr.targetPackage.isNullOrBlank() && curr.targetPackage.equals(next.targetPackage, ignoreCase = true)) ||
                    (!curr.targetAppQuery.isNullOrBlank() && curr.targetAppQuery.equals(next.targetAppQuery, ignoreCase = true))
                )
            val redundantOpenBeforeDirectAction = curr.actionKind == StepActionKind.OPEN_APP &&
                next != null &&
                next.actionKind in directLauncherKinds &&
                sameTargetApp
            if (!redundantOpenBeforeDirectAction) {
                out.add(curr)
            }
        }
        return out
    }

    internal fun normalizeDevanagariKeywords(input: String): String {
        return input
            .replace("व्हाट्सएप", "WhatsApp")
            .replace("व्हाट्सऐप", "WhatsApp")
            .replace("वाट्सएप", "WhatsApp")
            .replace("यूट्यूब", "YouTube")
            .replace("क्रोम", "Chrome")
            .replace("सेटिंग्स", "Settings")
            .replace("इंस्टाग्राम", "Instagram")
            .replace("स्पॉटिफाई", "Spotify")
            .replace("गूगल", "Google")
            .replace("जेमिनी", "Gemini")
            .replace("जेमीनाई", "Gemini")
            .replace("जेमिनाई", "Gemini")
            .replace("टेलीग्राम", "Telegram")
            .replace("अमेज़न", "Amazon")
            .replace("फ्लिपकार्ट", "Flipkart")
            .replace("उसके बाद", "uske baad")
            .replace("एंड देन", "and then")
            .replace("और फिर", "aur phir")
            .replace("खोल के", "khol ke")
            .replace("खोलकर", "kholkar")
            .replace("खोल दो", "khol do")
            .replace("खोलो", "kholo")
            .replace("ओपन कर दो", "open karo")
            .replace("ओपन करो", "open karo")
            .replace("ओपन", "open")
            .replace("लॉन्च", "launch")
            .replace("मैसेज", "message")
            .replace("सेंड कर दो", "send kar do")
            .replace("सेंड करो", "send karo")
            .replace("सेंड", "send")
            .replace("भेज दो", "bhej do")
            .replace("भेजो", "bhejo")
            .replace("लिख दो", "likh do")
            .replace("लिखो", "likho")
            .replace("दबा दो", "daba do")
            .replace("दबाओ", "dabao")
            .replace("सर्कल", "circle")
            .replace("हाइलाइट", "highlight")
            .replace("गोला", "gola")
            .replace("बनाओ", "banao")
            .replace("बना दो", "bana do")
            .replace("जेनरेट", "generate")
            .replace("इमेज", "image")
            .replace("फ़ोटो", "photo")
            .replace("फोटो", "photo")
            .replace("तस्वीर", "tasveer")
            .replace("एक", "ek")
            .replace("की", "ki")
            .replace("उस", "us")
            .replace("नहीं", "nahi")
            .replace("सर्च कर दो", "search kar do")
            .replace("सर्च करो", "search karo")
            .replace("सर्च", "search")
            .replace("कॉल कर दो", "call kar do")
            .replace("कॉल करो", "call karo")
            .replace("कॉल", "call")
            .replace("फ़ोन", "phone")
            .replace("फोन", "phone")
            .replace("टैप", "tap")
            .replace("क्लिक", "click")
            .replace("टाइप", "type")
            .replace("स्क्रॉल", "scroll")
            .replace("बैक", "back")
            .replace("होम", "home")
            .replace("बंद", "band")
            .replace("पहले", "pehle")
            .replace("एंड", "and")
            .replace("देन", "then")
            .replace("और", "aur")
            .replace("फिर", "phir")
            .replace("कर दो", "kar do")
            .replace("करो", "karo")
            .replace(Regex("""(?<=^|\s)को(?=$|\s|[,।.!])"""), "ko")
            .replace(Regex("""(?<=^|\s)पर(?=$|\s|[,।.!])"""), "par")
            .replace(Regex("""(?<=^|\s)में(?=$|\s|[,।.!])"""), "mein")
            .replace("।", ".")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    internal fun stripWakeAndPoliteness(input: String): String {
        return input.trim()
            .replace(Regex("""^(?:(?:hey|ok|okay|hi)\s+lava|lava)\s*[,:\-]?\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(?:can\s+you|could\s+you|would\s+you|will\s+you)\s+(?:please\s+)?""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(?:please|plz|zara|jara)\s+""", RegexOption.IGNORE_CASE), "")
            .trimEnd('?', '.', '।')
            .trim()
    }

    private fun containsExplicitActionCue(lower: String): Boolean {
        val cues = listOf(
            "open ", "launch ", "kholo", "khol ke", "kholkar", "search", "message", "msg",
            "whatsapp", "call ", "dial ", "tap ", "click ", "scroll ", "type ", "notification panel",
            "quick setting", "go back", "go home", "circle", "highlight", "gola", "dabao",
            "likho", "likh do", "bhejo", "bhej do", "generate", "banao",
        )
        return cues.any { lower.contains(it) }
    }

    private fun cleanRecipient(raw: String): String {
        return raw.trim()
            .replace(Regex("""^(?:to\s+|my\s+)""", RegexOption.IGNORE_CASE), "")
            .trim('"', '\'', ',', '.', '।')
    }

    private fun cleanMessageBody(raw: String): String {
        return raw.trim()
            .replace(Regex("""^(?:ki\s+|that\s+)""", RegexOption.IGNORE_CASE), "")
            .trim('"', '\'')
            .trim()
    }

    private fun extractExplicitAppInUrlCommand(clean: String): String? {
        val m = Regex("""\b(?:in|on|using)\s+(chrome|firefox|brave|edge|samsung internet|browser)\b""", RegexOption.IGNORE_CASE)
            .find(clean)
        return m?.groupValues?.getOrNull(1)?.trim()
    }

    private fun reindexSteps(steps: List<ExecutionStep>): List<ExecutionStep> {
        return steps.mapIndexed { idx, step ->
            step.copy(
                id = "step_${idx + 1}_${step.actionKind.name.lowercase(Locale.US)}",
                index = idx + 1,
            )
        }
    }

    private fun buildTaskTitle(normalized: String, steps: List<ExecutionStep>): String {
        val first = steps.firstOrNull()?.title ?: "Task"
        return if (steps.size == 1) first else normalized.take(42)
    }

    const val GEMINI_APP_PACKAGE = "com.google.android.apps.bard"
    const val PROMPT_TEMPLATE_TOKEN = "{{GENERATED_IMAGE_PROMPT}}"
    const val LATEST_MEDIA_URI_TOKEN = "{{LATEST_MEDIA_URI}}"
}
