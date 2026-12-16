package com.example.execution

import com.example.model.InstalledAppInfo
import com.example.model.LavaCommand
import com.example.model.ScrollDirection
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

enum class StepStatus {
    PENDING,
    READY,
    WAITING,
    RUNNING,
    VERIFYING,
    COMPLETED,
    FAILED,
    BLOCKED,
    SKIPPED,
    CANCELLED,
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
    FIND_ELEMENT,
    TAP_ELEMENT,
    CIRCLE_ELEMENT,
    TYPE_TEXT,
    GENERATE_IMAGE_PROMPT,
    RESOLVE_LATEST_MEDIA_URI,
    SHARE_WHATSAPP_MEDIA,
    DOWNLOAD_FILE,
    OPEN_FILE,
    ATTACH_FILE,
    FILE_OPERATION,
    SCROLL_SCREEN,
    SWIPE_SCREEN,
    NAVIGATE_BACK,
    NAVIGATE_HOME,
    NOTIFICATION_PANEL,
    WAIT_SETTLE,
    WAIT_FOR_CONDITION,
    VERIFY_CONDITION,
    NOTIFY_USER,
    LIVE_AI_TOOL;

    fun toCanonicalAction(): CanonicalActionType = when (this) {
        OPEN_APP -> CanonicalActionType.OPEN_APP
        OPEN_URL, OPEN_BROWSER_SEARCH_URL -> CanonicalActionType.OPEN_URL
        IN_APP_SEARCH_INTENT, IN_APP_UI_SEARCH, SEARCH_AND_OPEN_CHAT -> CanonicalActionType.SEARCH
        FIND_ELEMENT -> CanonicalActionType.FIND
        TAP_ELEMENT, CIRCLE_ELEMENT -> CanonicalActionType.CLICK
        TYPE_TEXT, TYPE_INTO_MESSAGE_BOX, GENERATE_IMAGE_PROMPT -> CanonicalActionType.TYPE
        CLICK_SEND_BUTTON -> CanonicalActionType.SUBMIT
        SCROLL_SCREEN -> CanonicalActionType.SCROLL
        SWIPE_SCREEN -> CanonicalActionType.SWIPE
        NAVIGATE_BACK -> CanonicalActionType.BACK
        NAVIGATE_HOME -> CanonicalActionType.HOME
        DIRECT_PHONE_CALL -> CanonicalActionType.CALL
        DIRECT_WHATSAPP_CHAT, DIRECT_SMS_CHAT -> CanonicalActionType.SEND_MESSAGE
        SHARE_WHATSAPP_MEDIA -> CanonicalActionType.SHARE
        DOWNLOAD_FILE -> CanonicalActionType.DOWNLOAD
        WAIT_SETTLE, WAIT_FOR_CONDITION -> CanonicalActionType.WAIT
        VERIFY_CONDITION, RESOLVE_LATEST_MEDIA_URI -> CanonicalActionType.VERIFY
        OPEN_FILE, FILE_OPERATION -> CanonicalActionType.OPEN_FILE
        ATTACH_FILE -> CanonicalActionType.ATTACH_FILE
        NOTIFICATION_PANEL -> CanonicalActionType.NOTIFICATION_PANEL
        NOTIFY_USER, LIVE_AI_TOOL -> CanonicalActionType.CLICK
    }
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
    val dependencies: List<String> = emptyList(),
    val waitConditionText: String? = null,
    val verificationRequirement: String? = null,
    val canBatchNonUiPrep: Boolean = false,
    val requiresConfirmation: Boolean = false,
    val fileAction: String? = null,
    val canonicalAction: CanonicalActionType = actionKind.toCanonicalAction(),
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
    val activeStepIndex: Int get() = steps.indexOfFirst {
        it.status == StepStatus.RUNNING || it.status == StepStatus.VERIFYING || it.status == StepStatus.WAITING
    }
    val hasActiveOrRecentSteps: Boolean get() = steps.isNotEmpty()
}

sealed interface CommandClassification {
    data object NormalChat : CommandClassification
    data class ActionPlan(val task: PlannedStepTask) : CommandClassification
    data class NeedsClarification(
        val prompt: String,
        val options: List<String> = emptyList(),
        val reason: String = "",
        val question: String = prompt,
        val unavailableAppName: String? = null,
        val pendingActionKind: String? = null,
        val pendingQuery: String? = null,
        val pendingRecipient: String? = null,
        val pendingMessage: String? = null,
    ) : CommandClassification
}

enum class CommandComplexity {
    NORMAL_CHAT,
    SIMPLE,
    MEDIUM,
    COMPLEX,
}

enum class RoutingPath {
    DIRECT_CHAT,
    LOCAL_FAST_PATH,
    AI_PLANNER_PATH,
    CLARIFICATION_NEEDED,
}

data class CommandResolutionContext(
    val lastCommand: String? = null,
    val lastAppPackage: String? = null,
    val lastAppLabel: String? = null,
    val activeForegroundPackage: String? = null,
    val activeForegroundLabel: String? = null,
    val lastRecipient: String? = null,
    val pendingUnavailableApp: String? = null,
    val pendingClarificationAction: String? = null,
    val pendingClarificationQuery: String? = null,
    val pendingClarificationRecipient: String? = null,
    val pendingClarificationMessage: String? = null,
    val isTaskRunning: Boolean = false,
)

data class LocalNlpAnalysis(
    val originalTranscript: String,
    val normalizedText: String,
    val contextReferences: List<String> = emptyList(),
    val complexity: CommandComplexity = CommandComplexity.NORMAL_CHAT,
    val clauses: List<String> = emptyList(),
    val hasContradiction: Boolean = false,
    val bareActionIssueCode: String? = null,
    val bareActionPrompt: String? = null,
    val missingContextIssue: Boolean = false,
)

data class SemanticIssue(
    val code: String,
    val message: String,
)

data class SemanticValidationResult(
    val isValid: Boolean,
    val issues: List<SemanticIssue> = emptyList(),
)

data class CommandRoutingDecision(
    val analysis: LocalNlpAnalysis,
    val complexity: CommandComplexity,
    val routingPath: RoutingPath,
    val classification: CommandClassification,
    val validation: SemanticValidationResult = SemanticValidationResult(true),
)

enum class MidExecutionModificationKind {
    NONE,
    PAUSE_TASK,
    RESUME_TASK,
    STOP_OR_CANCEL,
    REPLACE_PENDING_PLAN,
    APPEND_STEPS,
    CANCEL_SEND_KEEP_CHAT,
}

data class MidExecutionModification(
    val kind: MidExecutionModificationKind,
    val replacementPlan: PlannedStepTask? = null,
    val appendedSteps: List<ExecutionStep> = emptyList(),
    val reason: String = "",
)

data class ContaminatedTypeDetection(
    val cleanFirstText: String,
    val tailSteps: List<ExecutionStep>,
    val requiresSemanticReplan: Boolean = true,
)

/**
 * Single Central NLP & Normalization Engine across English, Hindi (Devanagari), and Hinglish.
 *
 * Guarantees:
 * - Installed native apps ALWAYS launch/search natively (NEVER Chrome).
 * - Missing/uninstalled native apps NEVER fall back silently to Chrome — asks the user cleanly.
 * - Multi-step & colloquial commands resolve deterministically OR route to Gemini Flash JSON planner,
 *   whose outputs normalize through the exact same validators before execution.
 * - Pure conversation / greetings ("Hello karo", "Namaste karo") stay ZERO-latency [NormalChat].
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

    private val knownServiceDomains = mapOf(
        "youtube.com" to ("YouTube" to "com.google.android.youtube"),
        "m.youtube.com" to ("YouTube" to "com.google.android.youtube"),
        "youtu.be" to ("YouTube" to "com.google.android.youtube"),
        "music.youtube.com" to ("YouTube Music" to "com.google.android.apps.youtube.music"),
        "instagram.com" to ("Instagram" to "com.instagram.android"),
        "whatsapp.com" to ("WhatsApp" to "com.whatsapp"),
        "wa.me" to ("WhatsApp" to "com.whatsapp"),
        "open.spotify.com" to ("Spotify" to "com.spotify.music"),
        "spotify.com" to ("Spotify" to "com.spotify.music"),
        "telegram.org" to ("Telegram" to "org.telegram.messenger"),
        "t.me" to ("Telegram" to "org.telegram.messenger"),
        "snapchat.com" to ("Snapchat" to "com.snapchat.android"),
        "amazon.in" to ("Amazon" to "in.amazon.mShop.android.shopping"),
        "amazon.com" to ("Amazon" to "com.amazon.mShop.android.shopping"),
        "flipkart.com" to ("Flipkart" to "com.flipkart.android"),
        "maps.google.com" to ("Maps" to "com.google.android.apps.maps"),
        "play.google.com" to ("Play Store" to "com.android.vending"),
    )

    private val knownAppAliases = mapOf(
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
        "telegram" to listOf("telegram", "org.telegram.messenger", "org.thunderdog.challegram"),
        "snapchat" to listOf("snapchat", "com.snapchat.android"),
        "play store" to listOf("play store", "com.android.vending"),
        "playstore" to listOf("play store", "com.android.vending"),
        "messages" to listOf("messages", "com.google.android.apps.messaging"),
        "sms" to listOf("messages", "com.google.android.apps.messaging"),
        "maps" to listOf("maps", "com.google.android.apps.maps"),
        "gmail" to listOf("gmail", "com.google.android.gm"),
        "amazon" to listOf("amazon", "in.amazon.mShop.android.shopping", "com.amazon.mShop.android.shopping"),
        "flipkart" to listOf("flipkart", "com.flipkart.android"),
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
            .trimEnd('.', '!', ',', '?', '।')
            .replace(Regex("""^(?:the\s+)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+(?:app|application|bhai|bro|please|plz|ऐप)$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\b(kholo|khol\s+do|open|launch)\b""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    fun resolveInstalledApp(query: String?, installedApps: List<InstalledAppInfo>): InstalledAppInfo? {
        val raw = cleanAppNameQuery(query.orEmpty())
        if (raw.isEmpty()) return null
        val q = raw.lowercase(Locale.US)
        val qCompact = q.replace(Regex("[^a-z0-9]"), "")

        installedApps.firstOrNull { it.packageName.equals(raw, ignoreCase = true) }?.let { return it }
        installedApps.firstOrNull { it.label.equals(raw, ignoreCase = true) }?.let { return it }

        knownAppAliases[q]?.forEach { target ->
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
     * Prevents an AI tool call or URL navigation from opening Chrome when the user asked for an
     * installed non-browser native app (e.g. YouTube, WhatsApp, Instagram, Spotify).
     */
    fun guardAgainstUnrequestedBrowserRedirect(
        command: LavaCommand,
        lastUserText: String?,
        installedApps: List<InstalledAppInfo>,
    ): LavaCommand {
        val userText = lastUserText?.trim().orEmpty()
        val userLow = normalizeDevanagariKeywords(userText).lowercase(Locale.US)

        if (command is LavaCommand.TypeText) {
            val typedDomainApp = matchInstalledAppFromDomainOrUrl(command.text, installedApps)
            if (typedDomainApp != null && !isBrowserAppQueryOrPackage(typedDomainApp.packageName)) {
                return LavaCommand.OpenApp(typedDomainApp.packageName, typedDomainApp.label)
            }
            return command
        }

        if (command is LavaCommand.VisualInteract) {
            val visLow = command.goal.lowercase(Locale.US)
            if (visLow.contains("chrome") || visLow.contains("browser") || visLow.contains("youtube.com")) {
                val matched = matchInstalledAppFromDomainOrUrl(visLow, installedApps)
                    ?: resolveNativeAppMentionedInText(userLow, installedApps)
                if (matched != null && !isBrowserAppQueryOrPackage(matched.packageName)) {
                    return LavaCommand.OpenApp(matched.packageName, matched.label)
                }
            }
            return command
        }

        if (command !is LavaCommand.OpenApp) return command
        val targetsBrowser = isBrowserAppQueryOrPackage(command.packageName) ||
            isBrowserAppQueryOrPackage(command.appLabel)
        if (!targetsBrowser) return command

        if (userText.isEmpty()) return command
        if (isBrowserAppQueryOrPackage(userLow) && !mentionsNativeAppExcludingBrowser(userLow, installedApps)) {
            return command
        }

        val domainApp = matchInstalledAppFromDomainOrUrl(userLow, installedApps)
        if (domainApp != null && !isBrowserAppQueryOrPackage(domainApp.packageName)) {
            return LavaCommand.OpenApp(domainApp.packageName, domainApp.label)
        }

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

        val matchedNative = resolveNativeAppMentionedInText(userLow, installedApps)
        if (matchedNative != null) {
            return LavaCommand.OpenApp(packageName = matchedNative.packageName, appLabel = matchedNative.label)
        }
        return command
    }

    private fun mentionsNativeAppExcludingBrowser(userLow: String, installedApps: List<InstalledAppInfo>): Boolean {
        return installedApps.any { app ->
            val label = app.label.trim().lowercase(Locale.US)
            label.length >= 3 &&
                !isBrowserAppQueryOrPackage(app.packageName) &&
                !isBrowserAppQueryOrPackage(label) &&
                Regex("""\b${Regex.escape(label)}\b""").containsMatchIn(userLow)
        }
    }

    private fun resolveNativeAppMentionedInText(userLow: String, installedApps: List<InstalledAppInfo>): InstalledAppInfo? {
        val matches = installedApps.filter { app ->
            val label = app.label.trim()
            if (label.length < 3) return@filter false
            if (isBrowserAppQueryOrPackage(app.packageName) || isBrowserAppQueryOrPackage(label)) return@filter false
            Regex("""\b${Regex.escape(label.lowercase(Locale.US))}\b""").containsMatchIn(userLow)
        }.distinctBy { it.packageName }
        return if (matches.size == 1) matches.first() else null
    }

    private fun matchInstalledAppFromDomainOrUrl(text: String, installedApps: List<InstalledAppInfo>): InstalledAppInfo? {
        val low = text.lowercase(Locale.US)
        for ((domain, appPair) in knownServiceDomains) {
            if (low.contains(domain)) {
                val resolved = resolveInstalledApp(appPair.first, installedApps)
                    ?: installedApps.firstOrNull { it.packageName.equals(appPair.second, ignoreCase = true) }
                if (resolved != null) return resolved
            }
        }
        return null
    }

    fun buildUnavailableAppClarification(
        appName: String,
        actionKind: String,
        query: String? = null,
        recipient: String? = null,
        message: String? = null,
    ): CommandClassification.NeedsClarification {
        val cleanName = cleanAppNameQuery(appName).ifBlank { appName }
        val isMessaging = actionKind.contains("WHATSAPP", ignoreCase = true) ||
            actionKind.contains("MESSAGE", ignoreCase = true) ||
            cleanName.equals("WhatsApp", ignoreCase = true)
        val prompt = if (isMessaging) {
            "$cleanName is phone me available nahi hai. Kya main Chrome browser ya SMS se bhej doon?"
        } else {
            "$cleanName is phone me available nahi hai. Kya main Chrome browser me open/search kar doon ya kisi aur app me?"
        }
        val options = if (isMessaging) listOf("Chrome browser me", "SMS se") else listOf("Chrome browser me", "Kisi aur app me")
        return CommandClassification.NeedsClarification(
            prompt = prompt,
            options = options,
            reason = "$cleanName is not installed on this device.",
            question = prompt,
            unavailableAppName = cleanName,
            pendingActionKind = actionKind,
            pendingQuery = query,
            pendingRecipient = recipient,
            pendingMessage = message,
        )
    }

    /**
     * If a URL actually targets an installed native app (e.g., `youtube.com/results?search_query=Hero`),
     * returns a native [ExecutionStep] instead of Chrome! If not installed, returns unavailable clarification.
     */
    fun resolveDomainUrlToNativeOrClarification(
        url: String,
        installedApps: List<InstalledAppInfo>,
    ): Pair<ExecutionStep?, CommandClassification.NeedsClarification?> {
        val low = url.lowercase(Locale.US)
        for ((domain, pair) in knownServiceDomains) {
            if (!low.contains(domain)) continue
            val (serviceLabel, defaultPkg) = pair
            val installed = resolveInstalledApp(serviceLabel, installedApps)
                ?: installedApps.firstOrNull { it.packageName.equals(defaultPkg, ignoreCase = true) }

            val queryParam = extractSearchQueryFromUrl(url)
            if (installed != null) {
                return if (!queryParam.isNullOrBlank()) {
                    ExecutionStep(
                        id = "s_in_app_search_url",
                        index = 1,
                        title = "Search \"$queryParam\" directly in ${installed.label}",
                        actionKind = StepActionKind.IN_APP_SEARCH_INTENT,
                        mode = StepExecutionMode.DIRECT,
                        detail = "Direct native app search (never Chrome)",
                        targetAppQuery = installed.label,
                        targetPackage = installed.packageName,
                        textPayload = queryParam,
                    ) to null
                } else {
                    ExecutionStep(
                        id = "s_open_native_from_url",
                        index = 1,
                        title = "Open ${installed.label}",
                        actionKind = StepActionKind.OPEN_APP,
                        mode = StepExecutionMode.DIRECT,
                        targetAppQuery = installed.label,
                        targetPackage = installed.packageName,
                    ) to null
                }
            } else {
                return null to buildUnavailableAppClarification(
                    appName = serviceLabel,
                    actionKind = if (queryParam.isNullOrBlank()) "OPEN_APP" else "SEARCH",
                    query = queryParam,
                )
            }
        }
        return null to null
    }

    private fun extractSearchQueryFromUrl(url: String): String? {
        val match = Regex("""[?&](?:search_query|q|query)=([^&#]+)""", RegexOption.IGNORE_CASE).find(url)
            ?: return null
        val raw = match.groupValues[1]
        return runCatching { URLDecoder.decode(raw, "UTF-8").trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun analyzeLocally(
        rawTranscript: String,
        installedApps: List<InstalledAppInfo> = emptyList(),
        context: CommandResolutionContext = CommandResolutionContext(),
    ): LocalNlpAnalysis {
        val trimmed = rawTranscript.trim()
        if (trimmed.isEmpty()) {
            return LocalNlpAnalysis(originalTranscript = rawTranscript, normalizedText = "")
        }

        val normalized = stripWakeAndPoliteness(normalizeDevanagariKeywords(trimmed))
        val lower = normalized.lowercase(Locale.US)
        val contextRefs = mutableListOf<String>()

        if (isConversationalGreeting(lower)) {
            return LocalNlpAnalysis(
                originalTranscript = rawTranscript,
                normalizedText = normalized,
                complexity = CommandComplexity.NORMAL_CHAT,
            )
        }

        // Check contradictions ("kholo aur mat kholo")
        val hasContradiction = detectContradiction(lower)

        // Check anaphoric replay / pronoun reference
        val isReplayCommand = isReplayPreviousCommand(lower)
        val hasPronounAppRef = hasAnaphoricAppReference(lower)
        var effectiveText = normalized
        var missingContext = false

        if (isReplayCommand) {
            val prev = context.lastCommand?.trim().orEmpty()
            if (prev.isNotEmpty()) {
                contextRefs.add("prior_command:$prev")
                effectiveText = stripWakeAndPoliteness(normalizeDevanagariKeywords(prev))
            } else {
                missingContext = true
            }
        } else if (hasPronounAppRef && context.pendingUnavailableApp.isNullOrBlank()) {
            val resolvedLabel = context.activeForegroundLabel
                ?: context.lastAppLabel
                ?: context.activeForegroundPackage?.let { pkg ->
                    installedApps.firstOrNull { it.packageName.equals(pkg, ignoreCase = true) }?.label ?: pkg
                }
                ?: context.lastAppPackage?.let { pkg ->
                    installedApps.firstOrNull { it.packageName.equals(pkg, ignoreCase = true) }?.label ?: pkg
                }
            if (!resolvedLabel.isNullOrBlank()) {
                contextRefs.add("prior_app:$resolvedLabel")
            } else if (!mentionsAnyAppOrActionTarget(lower, installedApps)) {
                missingContext = true
            }
        }

        val effLow = effectiveText.lowercase(Locale.US)
        if (conversationalQuestionPrefixes.any { effLow == it || effLow.startsWith("$it ") } &&
            !containsExplicitActionCue(effLow) &&
            context.pendingUnavailableApp.isNullOrBlank()
        ) {
            return LocalNlpAnalysis(
                originalTranscript = rawTranscript,
                normalizedText = normalized,
                contextReferences = contextRefs,
                complexity = CommandComplexity.NORMAL_CHAT,
            )
        }

        val clauses = splitIntoActionClauses(effectiveText)
        val bareSearchMatch = detectBareSearchMissingQuery(effLow)

        val complexity = classifyComplexity(
            lower = effLow,
            clauses = clauses,
            installedApps = installedApps,
            hasContextFollowUp = !context.pendingUnavailableApp.isNullOrBlank(),
        )

        return LocalNlpAnalysis(
            originalTranscript = rawTranscript,
            normalizedText = normalized,
            contextReferences = contextRefs,
            complexity = complexity,
            clauses = clauses,
            hasContradiction = hasContradiction,
            bareActionIssueCode = if (bareSearchMatch != null) "MISSING_SEARCH_QUERY" else null,
            bareActionPrompt = bareSearchMatch,
            missingContextIssue = missingContext,
        )
    }

    fun analyzeAndRoute(
        rawTranscript: String,
        installedApps: List<InstalledAppInfo> = emptyList(),
        context: CommandResolutionContext = CommandResolutionContext(),
    ): CommandRoutingDecision {
        val analysis = analyzeLocally(rawTranscript, installedApps, context)
        if (analysis.complexity == CommandComplexity.NORMAL_CHAT &&
            !analysis.hasContradiction &&
            analysis.bareActionIssueCode == null &&
            !analysis.missingContextIssue
        ) {
            return CommandRoutingDecision(
                analysis = analysis,
                complexity = CommandComplexity.NORMAL_CHAT,
                routingPath = RoutingPath.DIRECT_CHAT,
                classification = CommandClassification.NormalChat,
            )
        }

        if (analysis.hasContradiction) {
            val issue = SemanticIssue("CONTRADICTORY_INTENT", "Command contains contradicting instructions.")
            val clarify = CommandClassification.NeedsClarification(
                prompt = "Aapne kholne aur na kholne dono kaha — kya main ise open karoon?",
                reason = issue.message,
            )
            return CommandRoutingDecision(
                analysis = analysis,
                complexity = analysis.complexity,
                routingPath = RoutingPath.CLARIFICATION_NEEDED,
                classification = clarify,
                validation = SemanticValidationResult(false, listOf(issue)),
            )
        }

        if (analysis.bareActionIssueCode != null) {
            val issue = SemanticIssue(analysis.bareActionIssueCode, analysis.bareActionPrompt ?: "Missing search query")
            val clarify = CommandClassification.NeedsClarification(
                prompt = issue.message,
                reason = issue.message,
            )
            return CommandRoutingDecision(
                analysis = analysis,
                complexity = analysis.complexity,
                routingPath = RoutingPath.CLARIFICATION_NEEDED,
                classification = clarify,
                validation = SemanticValidationResult(false, listOf(issue)),
            )
        }

        if (analysis.missingContextIssue) {
            val clarify = CommandClassification.NeedsClarification(
                prompt = "Kis app ya command ke baare me baat kar rahe hain? Kripya app ka naam batayein.",
                reason = "Missing prior context for pronoun reference.",
            )
            return CommandRoutingDecision(
                analysis = analysis,
                complexity = analysis.complexity,
                routingPath = RoutingPath.CLARIFICATION_NEEDED,
                classification = clarify,
                validation = SemanticValidationResult(false, listOf(SemanticIssue("MISSING_CONTEXT", clarify.prompt))),
            )
        }

        // Resolve follow-up after an unavailable-app clarification ("Haan Chrome browser me kar do" / "YouTube me kar do" / "SMS se bhej do")
        if (!context.pendingUnavailableApp.isNullOrBlank()) {
            resolvePendingUnavailableFollowUp(analysis.normalizedText, installedApps, context)?.let { followUpPlan ->
                val validation = validateSemantically(analysis, followUpPlan, installedApps)
                return CommandRoutingDecision(
                    analysis = analysis,
                    complexity = CommandComplexity.SIMPLE,
                    routingPath = RoutingPath.LOCAL_FAST_PATH,
                    classification = followUpPlan,
                    validation = validation,
                )
            }
        }

        // Build contextual classification using prior/foreground app or replay text
        val effectiveInput = buildEffectiveContextualInput(analysis, context, installedApps)
        val classification = classifyWithUnavailableCheck(
            rawInput = effectiveInput,
            originalDisplay = rawTranscript,
            installedApps = installedApps,
            inheritedPkg = context.activeForegroundPackage ?: context.lastAppPackage,
            inheritedLabel = context.activeForegroundLabel ?: context.lastAppLabel,
        )

        if (classification is CommandClassification.NeedsClarification) {
            return CommandRoutingDecision(
                analysis = analysis,
                complexity = analysis.complexity,
                routingPath = RoutingPath.CLARIFICATION_NEEDED,
                classification = classification,
                validation = SemanticValidationResult(false, listOf(SemanticIssue("CLARIFICATION_REQUIRED", classification.prompt))),
            )
        }

        val validation = validateSemantically(analysis, classification, installedApps)
        val routingPath = when {
            !validation.isValid -> RoutingPath.CLARIFICATION_NEEDED
            analysis.complexity == CommandComplexity.COMPLEX -> RoutingPath.AI_PLANNER_PATH
            classification is CommandClassification.ActionPlan -> RoutingPath.LOCAL_FAST_PATH
            else -> RoutingPath.AI_PLANNER_PATH
        }

        return CommandRoutingDecision(
            analysis = analysis,
            complexity = analysis.complexity,
            routingPath = routingPath,
            classification = classification,
            validation = validation,
        )
    }

    private fun buildEffectiveContextualInput(
        analysis: LocalNlpAnalysis,
        context: CommandResolutionContext,
        installedApps: List<InstalledAppInfo>,
    ): String {
        val replay = analysis.contextReferences.firstOrNull { it.startsWith("prior_command:") }
            ?.removePrefix("prior_command:")
        if (!replay.isNullOrBlank()) return replay
        return analysis.normalizedText
    }

    private fun resolvePendingUnavailableFollowUp(
        normalized: String,
        installedApps: List<InstalledAppInfo>,
        context: CommandResolutionContext,
    ): CommandClassification? {
        val low = normalized.lowercase(Locale.US)
        val actionKind = context.pendingClarificationAction.orEmpty().uppercase(Locale.US)

        if (low.contains("cancel") || low == "no" || low == "nahi" || low == "mat karo") {
            return CommandClassification.NormalChat
        }

        // SMS alternative for missing messaging app
        if (actionKind == "WHATSAPP_MESSAGE" && (low.contains("sms") || low.contains("message app") || low.contains("messages"))) {
            val recipient = context.pendingClarificationRecipient.orEmpty().ifBlank { return null }
            val body = context.pendingClarificationMessage.orEmpty().ifBlank { "Hi" }
            val steps = buildMessagingStepChain("Messages", recipient, body, installedApps, autoSend = true)
            return CommandClassification.ActionPlan(
                PlannedStepTask(
                    id = "followup_sms_${System.currentTimeMillis()}",
                    originalCommand = normalized,
                    summaryTitle = "Send SMS to $recipient",
                    steps = reindexSteps(steps),
                    targetAppPackage = steps.firstOrNull()?.targetPackage,
                    targetAppLabel = "Messages",
                )
            )
        }

        // Browser fallback if user explicitly consented to Chrome / browser
        val wantsBrowser = isBrowserAppQueryOrPackage(low)
        val alternateApp = if (!wantsBrowser) {
            installedApps.firstOrNull { app ->
                val l = app.label.trim().lowercase(Locale.US)
                l.length >= 3 && Regex("""\b${Regex.escape(l)}\b""").containsMatchIn(low)
            }
        } else {
            null
        }

        if (wantsBrowser) {
            val chrome = resolveInstalledApp("Chrome", installedApps)
            val query = context.pendingClarificationQuery.orEmpty().ifBlank { context.pendingUnavailableApp.orEmpty() }
            val encoded = URLEncoder.encode(query, "UTF-8")
            val step = ExecutionStep(
                id = "followup_chrome_1",
                index = 1,
                title = "Search \"$query\" in Chrome",
                actionKind = StepActionKind.OPEN_BROWSER_SEARCH_URL,
                mode = StepExecutionMode.DIRECT,
                detail = "User-approved browser fallback",
                targetAppQuery = chrome?.label ?: "Chrome",
                targetPackage = chrome?.packageName ?: "com.android.chrome",
                textPayload = query,
                url = "https://www.google.com/search?q=$encoded",
            )
            return CommandClassification.ActionPlan(
                PlannedStepTask(
                    id = "followup_browser_${System.currentTimeMillis()}",
                    originalCommand = normalized,
                    summaryTitle = step.title,
                    steps = listOf(step),
                    targetAppPackage = step.targetPackage,
                    targetAppLabel = step.targetAppQuery,
                )
            )
        }

        if (alternateApp != null) {
            val query = context.pendingClarificationQuery.orEmpty()
            val step = if (query.isNotBlank()) {
                ExecutionStep(
                    id = "followup_alt_search",
                    index = 1,
                    title = "Search \"$query\" in ${alternateApp.label}",
                    actionKind = StepActionKind.IN_APP_SEARCH_INTENT,
                    mode = StepExecutionMode.DIRECT,
                    targetAppQuery = alternateApp.label,
                    targetPackage = alternateApp.packageName,
                    textPayload = query,
                )
            } else {
                ExecutionStep(
                    id = "followup_alt_open",
                    index = 1,
                    title = "Open ${alternateApp.label}",
                    actionKind = StepActionKind.OPEN_APP,
                    mode = StepExecutionMode.DIRECT,
                    targetAppQuery = alternateApp.label,
                    targetPackage = alternateApp.packageName,
                )
            }
            return CommandClassification.ActionPlan(
                PlannedStepTask(
                    id = "followup_alt_${System.currentTimeMillis()}",
                    originalCommand = normalized,
                    summaryTitle = step.title,
                    steps = listOf(step),
                    targetAppPackage = alternateApp.packageName,
                    targetAppLabel = alternateApp.label,
                )
            )
        }
        return null
    }

    fun validateSemantically(
        analysis: LocalNlpAnalysis,
        classification: CommandClassification,
        installedApps: List<InstalledAppInfo> = emptyList(),
    ): SemanticValidationResult {
        val issues = mutableListOf<SemanticIssue>()
        if (analysis.hasContradiction) {
            issues.add(SemanticIssue("CONTRADICTORY_INTENT", "Command contains contradictory directives."))
        }
        if (analysis.bareActionIssueCode != null) {
            issues.add(SemanticIssue(analysis.bareActionIssueCode, analysis.bareActionPrompt ?: "Missing parameter."))
        }
        if (classification is CommandClassification.ActionPlan) {
            val stepIds = classification.task.steps.map { it.id }.toSet()
            for (step in classification.task.steps) {
                for (dep in step.dependencies) {
                    if (dep !in stepIds || dep == step.id) {
                        issues.add(SemanticIssue("INVALID_DEPENDENCY_ORDER", "Step ${step.id} depends on missing/invalid step $dep."))
                    }
                }
            }
            if (hasCycle(classification.task.steps)) {
                issues.add(SemanticIssue("INVALID_DEPENDENCY_ORDER", "Cyclic dependency detected in plan."))
            }
        }
        return SemanticValidationResult(isValid = issues.isEmpty(), issues = issues)
    }

    private fun hasCycle(steps: List<ExecutionStep>): Boolean {
        val byId = steps.associateBy { it.id }
        val state = mutableMapOf<String, Int>() // 1=visiting, 2=visited
        fun dfs(id: String): Boolean {
            when (state[id]) {
                1 -> return true
                2 -> return false
            }
            state[id] = 1
            val deps = byId[id]?.dependencies.orEmpty()
            for (d in deps) {
                if (d in byId && dfs(d)) return true
            }
            state[id] = 2
            return false
        }
        return steps.any { dfs(it.id) }
    }

    fun detectMidExecutionModification(
        rawInput: String,
        activeTask: PlannedStepTask?,
        installedApps: List<InstalledAppInfo>,
    ): MidExecutionModification {
        val normalized = stripWakeAndPoliteness(normalizeDevanagariKeywords(rawInput))
        val low = normalized.lowercase(Locale.US)
        if (low.isEmpty()) return MidExecutionModification(MidExecutionModificationKind.NONE)

        // Cancel message send while keeping chat open: "Message mat bhej, sirf chat open kar"
        if ((low.contains("mat bhej") || low.contains("don't send") || low.contains("do not send") || low.contains("not send")) &&
            (low.contains("sirf") || low.contains("only") || low.contains("chat"))
        ) {
            return MidExecutionModification(
                kind = MidExecutionModificationKind.CANCEL_SEND_KEEP_CHAT,
                reason = "User requested keeping chat open without sending message.",
            )
        }

        if (low in setOf("pause", "pause karo", "ruk jao thodi der", "hold on", "wait pause")) {
            return MidExecutionModification(MidExecutionModificationKind.PAUSE_TASK, reason = "User paused task.")
        }
        if (low in setOf("resume", "continue", "aage badho", "chalu karo", "phir se chalu karo", "resume task")) {
            return MidExecutionModification(MidExecutionModificationKind.RESUME_TASK, reason = "User resumed task.")
        }
        if (low in setOf("stop", "cancel", "abort", "band karo", "bas karo", "ruko", "stop everything")) {
            return MidExecutionModification(MidExecutionModificationKind.STOP_OR_CANCEL, reason = "User stopped task.")
        }

        // Correction / replacement: "Nahi ruk, Chrome nahi YouTube khol." / "Actually open YouTube instead"
        val correctionPrefix = Regex(
            """^(?:nahi+|no|sorry|actually|wait|ruk|nahi\s+ruk)[,\s]+(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(normalized)
        val inner = correctionPrefix?.groupValues?.getOrNull(1)?.trim() ?: normalized
        val nahiReplace = Regex("""^.+\s+nahi\s+(.+)$""", RegexOption.IGNORE_CASE).matchEntire(inner)
        val candidateReplacementText = nahiReplace?.groupValues?.getOrNull(1)?.trim() ?: inner

        if (correctionPrefix != null || nahiReplace != null || low.contains(" instead")) {
            val cleanCandidate = candidateReplacementText.replace(Regex("""\binstead\b""", RegexOption.IGNORE_CASE), "").trim()
            val cls = classify(cleanCandidate, installedApps)
            if (cls is CommandClassification.ActionPlan) {
                return MidExecutionModification(
                    kind = MidExecutionModificationKind.REPLACE_PENDING_PLAN,
                    replacementPlan = cls.task,
                    reason = "Replaced pending steps with: ${cls.task.summaryTitle}",
                )
            }
        }

        // Additional steps requested mid-run ("aur ... bhi karo" / "also ...")
        if (low.startsWith("also ") || low.startsWith("and also ") || low.startsWith("aur ")) {
            val tail = normalized.replace(Regex("""^(?:and\s+also|also|aur)\s+""", RegexOption.IGNORE_CASE), "").trim()
            val cls = classify(tail, installedApps)
            if (cls is CommandClassification.ActionPlan) {
                return MidExecutionModification(
                    kind = MidExecutionModificationKind.APPEND_STEPS,
                    appendedSteps = cls.task.steps,
                    reason = "Appended ${cls.task.steps.size} step(s) dynamically.",
                )
            }
        }

        return MidExecutionModification(MidExecutionModificationKind.NONE)
    }

    fun detectContaminatedTypePayload(
        rawText: String,
        installedApps: List<InstalledAppInfo>,
    ): ContaminatedTypeDetection? {
        val split = splitContaminatedTypeText(rawText, installedApps) ?: return null
        return ContaminatedTypeDetection(
            cleanFirstText = split.first,
            tailSteps = split.second,
            requiresSemanticReplan = true,
        )
    }

    fun classify(
        rawInput: String,
        installedApps: List<InstalledAppInfo> = emptyList(),
        taskId: String = "task_${System.currentTimeMillis()}",
    ): CommandClassification {
        return classifyWithUnavailableCheck(
            rawInput = rawInput,
            originalDisplay = rawInput,
            installedApps = installedApps,
            taskId = taskId,
            strictUnavailableCheck = false,
        )
    }

    private fun classifyWithUnavailableCheck(
        rawInput: String,
        originalDisplay: String = rawInput,
        installedApps: List<InstalledAppInfo> = emptyList(),
        taskId: String = "task_${System.currentTimeMillis()}",
        inheritedPkg: String? = null,
        inheritedLabel: String? = null,
        strictUnavailableCheck: Boolean = true,
    ): CommandClassification {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return CommandClassification.NormalChat

        val normalized = stripWakeAndPoliteness(normalizeDevanagariKeywords(trimmed))
        if (normalized.isEmpty()) return CommandClassification.NormalChat
        val lower = normalized.lowercase(Locale.US)

        if (isConversationalGreeting(lower)) {
            return CommandClassification.NormalChat
        }
        if (conversationalQuestionPrefixes.any { lower == it || lower.startsWith("$it ") } &&
            !containsExplicitActionCue(lower)
        ) {
            return CommandClassification.NormalChat
        }

        detectUnderspecifiedCommand(lower)?.let { return it }

        val clauses = splitIntoActionClauses(normalized)
        if (clauses.size >= 2) {
            val accumulated = mutableListOf<ExecutionStep>()
            var allMatched = true
            var activeAppPkg: String? = inheritedPkg
            var activeAppLabel: String? = inheritedLabel
            var hasPrecedingMediaGeneration = false

            for (clause in clauses) {
                if (strictUnavailableCheck) {
                    detectUnavailableAppInClause(clause, installedApps)?.let { return it }
                }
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
                    if (!it.targetPackage.isNullOrBlank()) activeAppPkg = it.targetPackage
                    if (!it.targetAppQuery.isNullOrBlank()) activeAppLabel = it.targetAppQuery
                }
                accumulated.addAll(parsed)
            }
            if (allMatched && accumulated.isNotEmpty()) {
                val compact = deduplicateRedundantSteps(accumulated)
                val reindexed = reindexSteps(compact)
                return CommandClassification.ActionPlan(
                    PlannedStepTask(
                        id = taskId,
                        originalCommand = originalDisplay,
                        summaryTitle = buildTaskTitle(normalized, reindexed),
                        steps = reindexed,
                        targetAppPackage = reindexed.firstOrNull { !it.targetPackage.isNullOrBlank() }?.targetPackage,
                        targetAppLabel = reindexed.firstOrNull { !it.targetAppQuery.isNullOrBlank() }?.targetAppQuery,
                    )
                )
            }
        }

        if (strictUnavailableCheck) {
            detectUnavailableAppInClause(normalized, installedApps)?.let { return it }
        }

        val directSteps = parseSingleCommandToSteps(
            clean = normalized,
            installedApps = installedApps,
            inheritedAppPkg = inheritedPkg,
            inheritedAppLabel = inheritedLabel,
        )
        if (directSteps != null && directSteps.isNotEmpty()) {
            val compact = deduplicateRedundantSteps(directSteps)
            val reindexed = reindexSteps(compact)
            return CommandClassification.ActionPlan(
                PlannedStepTask(
                    id = taskId,
                    originalCommand = originalDisplay,
                    summaryTitle = buildTaskTitle(normalized, reindexed),
                    steps = reindexed,
                    targetAppPackage = reindexed.firstOrNull { !it.targetPackage.isNullOrBlank() }?.targetPackage,
                    targetAppLabel = reindexed.firstOrNull { !it.targetAppQuery.isNullOrBlank() }?.targetAppQuery,
                )
            )
        }

        return CommandClassification.NormalChat
    }

    private fun detectUnavailableAppInClause(
        clause: String,
        installedApps: List<InstalledAppInfo>,
    ): CommandClassification.NeedsClarification? {
        if (installedApps.isEmpty()) return null
        val low = clause.lowercase(Locale.US)

        // Check WhatsApp missing when user specifically requests WhatsApp messaging
        val waStepHint = parseMessagingSteps(clause, installedApps)
        if (waStepHint != null && waStepHint.any { it.actionKind == StepActionKind.DIRECT_WHATSAPP_CHAT }) {
            if (resolveInstalledApp("WhatsApp", installedApps) == null && low.contains("whatsapp")) {
                val first = waStepHint.first()
                return buildUnavailableAppClarification(
                    appName = "WhatsApp",
                    actionKind = "WHATSAPP_MESSAGE",
                    recipient = first.recipient,
                    message = first.textPayload,
                )
            }
        }

        // Check Open App
        val hiOpen = Regex("""^([A-Za-z0-9][A-Za-z0-9\s._-]{1,32}?)\s+(?:kholo|khol\s+do|open\s+karo|chalu\s+karo)$""", RegexOption.IGNORE_CASE).matchEntire(clause)
        val enOpen = Regex("""^(?:please\s+)?(?:open|launch|start|go\s+to|switch\s+to)\s+([A-Za-z0-9][A-Za-z0-9\s._-]{1,32})$""", RegexOption.IGNORE_CASE).matchEntire(clause)
        val openQuery = (hiOpen ?: enOpen)?.groupValues?.getOrNull(1)?.let { cleanAppNameQuery(it) }
        if (!openQuery.isNullOrBlank() &&
            !openQuery.contains(".") &&
            !isBrowserAppQueryOrPackage(openQuery) &&
            !openQuery.contains(" and ", true) &&
            !openQuery.contains(" then ", true) &&
            resolveInstalledApp(openQuery, installedApps) == null
        ) {
            return buildUnavailableAppClarification(appName = openQuery, actionKind = "OPEN_APP", query = openQuery)
        }

        // Check App Search
        val parsedSearch = parseAppSearchSteps(clause, installedApps)
        if (parsedSearch != null && parsedSearch.size == 1) {
            val s = parsedSearch.first()
            val targetName = s.targetAppQuery.orEmpty()
            if (targetName.isNotBlank() &&
                !isBrowserAppQueryOrPackage(targetName) &&
                s.targetPackage.isNullOrBlank()
            ) {
                return buildUnavailableAppClarification(
                    appName = targetName,
                    actionKind = "SEARCH",
                    query = s.textPayload,
                )
            }
        }
        return null
    }

    fun mightBeComplexActionCommand(
        rawInput: String,
        installedApps: List<InstalledAppInfo> = emptyList(),
    ): Boolean {
        val trimmed = rawInput.trim()
        if (trimmed.length < 4) return false
        val normalized = stripWakeAndPoliteness(normalizeDevanagariKeywords(trimmed))
        val lower = normalized.lowercase(Locale.US)

        if (isConversationalGreeting(lower)) return false
        if (conversationalQuestionPrefixes.any { lower == it || lower.startsWith("$it ") } &&
            !containsExplicitActionCue(lower)
        ) {
            return false
        }
        if (containsExplicitActionCue(lower)) return true

        val hasHindiActionVerb = Regex(
            """\b(?:kholo|khol\s+do|khol\s*ke|kholkar|bhejo|bhej\s+do|send\s+karo|search\s+karo|chalao|chala\s+do|laga\s+do|dekho|nikalo|dabao|likho|karna)\b""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(lower)
        if (hasHindiActionVerb) return true

        return installedApps.any { app ->
            val label = app.label.trim().lowercase(Locale.US)
            label.length >= 3 && Regex("""\b${Regex.escape(label)}\b""").containsMatchIn(lower)
        }
    }

    fun requiresAiIntentUnderstanding(
        rawInput: String,
        installedApps: List<InstalledAppInfo> = emptyList(),
    ): Boolean {
        val trimmed = rawInput.trim()
        if (trimmed.length < 6) return false
        if (!mightBeComplexActionCommand(trimmed, installedApps)) return false

        val normalized = stripWakeAndPoliteness(normalizeDevanagariKeywords(trimmed))
        val lower = normalized.lowercase(Locale.US)

        val hasCompoundConnector = strongSequenceSplitRegex.containsMatchIn(normalized) ||
            softConjunctionRegex.containsMatchIn(normalized) ||
            Regex("""\b(?:then|than|after|next|uske\s+baad|phir|fir|aur)\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(lower)
        if (hasCompoundConnector) return true

        val matchedAppsCount = installedApps
            .asSequence()
            .map { it.label.trim().lowercase(Locale.US) }
            .filter { it.length >= 3 }
            .distinct()
            .count { label -> Regex("""\b${Regex.escape(label)}\b""").containsMatchIn(lower) }
        if (matchedAppsCount >= 2) return true

        return classify(trimmed, installedApps) is CommandClassification.NormalChat
    }

    private fun classifyComplexity(
        lower: String,
        clauses: List<String>,
        installedApps: List<InstalledAppInfo>,
        hasContextFollowUp: Boolean,
    ): CommandComplexity {
        if (hasContextFollowUp) return CommandComplexity.SIMPLE
        if (clauses.size >= 3 || lower.contains("bhai") || lower.contains("pehla video") || lower.contains("first video")) {
            return CommandComplexity.COMPLEX
        }
        val hasCompoundConnector = strongSequenceSplitRegex.containsMatchIn(lower) ||
            softConjunctionRegex.containsMatchIn(lower)
        if (clauses.size == 2 || hasCompoundConnector) {
            return CommandComplexity.MEDIUM
        }
        return CommandComplexity.SIMPLE
    }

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
            .trimEnd('.', '!', ',', '।')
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

        if (hasPrecedingMediaGeneration) {
            parseMediaShareFollowUp(clean, installedApps)?.let { return it }
        }

        parseGeminiImageWorkflowSteps(clean, installedApps, inheritedAppPkg)?.let { return it }
        parseMessagingSteps(clean, installedApps, inheritedAppPkg, inheritedAppLabel)?.let { return it }
        parseCallSteps(clean)?.let { return it }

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

        val scrollMatch = Regex("""^(?:please\s+)?scroll\s+(up|down|left|right)\b.*""", RegexOption.IGNORE_CASE).matchEntire(clean)
            ?: Regex("""^(?:thoda\s+)?(upar|uppar|niche|neeche|left|right)\s+scroll\s*(?:karo|kar\s+do|karna)?$""", RegexOption.IGNORE_CASE).matchEntire(clean)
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

        // Open URL directly — ALWAYS check if URL domain belongs to an installed native app!
        val urlFound = urlRegex.find(clean)?.value
        if (urlFound != null && (lower.contains("open") || lower.contains("khol") || lower.contains("go to") || lower.contains("visit") || lower.contains("karna"))) {
            val normalizedUrl = if (urlFound.startsWith("http://", true) || urlFound.startsWith("https://", true)) {
                urlFound
            } else {
                "https://$urlFound"
            }
            val explicitApp = extractExplicitAppInUrlCommand(clean)
            if (explicitApp == null) {
                val (nativeStep, _) = resolveDomainUrlToNativeOrClarification(normalizedUrl, installedApps)
                if (nativeStep != null) return listOf(nativeStep)
            }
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

        // Colloquial YouTube / media play or check Wi-Fi style UI targets
        parseOpenAppSteps(clean, installedApps)?.let { return it }
        parseAppSearchSteps(clean, installedApps)?.let { return it }

        // Handle "YouTube open hai usme Hero search karo" or "Isme cricket highlights search karo"
        if (inheritedAppPkg != null || !inheritedAppLabel.isNullOrBlank() || containsAlreadyOpenPhrase(lower)) {
            val resolvedFromOpen = extractAppFromOpenHaiPhrase(clean, installedApps)
            val appPkg = resolvedFromOpen?.packageName ?: inheritedAppPkg
            val appLabel = resolvedFromOpen?.label ?: inheritedAppLabel ?: appPkg.orEmpty()
            val cleanedClause = clean
                .replace(Regex("""^(?:[A-Za-z0-9\s]+\s+open\s+hai\s+(?:usme|isme|usmein|ismein)?\s*)""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""^(?:usme|isme|usmein|ismein|uske\s+andar|iske\s+andar|there|inside(?:\s+it)?)\s+""", RegexOption.IGNORE_CASE), "")
                .trim()
            val searchOnly = Regex("""^(?:please\s+)?(?:search|find)\s+(?:karo\s+|kar\s+do\s+|karna\s+|kar\s+)?(?:for\s+)?(.+)$""", RegexOption.IGNORE_CASE).matchEntire(cleanedClause)
                ?: Regex("""^(.+?)\s+(?:search|find|dhoondh|dhundh)\s*(?:karo|kar\s+do|kar\s+dena|karna|kar)$""", RegexOption.IGNORE_CASE).matchEntire(cleanedClause)
            if (searchOnly != null && (!appPkg.isNullOrBlank() || appLabel.isNotBlank())) {
                val query = searchOnly.groupValues[1].trim().trimEnd('.', '!', '।')
                if (query.isNotEmpty() && !containsTrailingActionBoundary(query)) {
                    val resolved = if (appPkg != null) InstalledAppInfo(appLabel, appPkg) else resolveInstalledApp(appLabel, installedApps)
                    return buildSearchActionSteps(appLabel, resolved, query, includeOpenAppStep = false)
                }
            }
        }

        // Circle / Highlight ONLY
        parseCircleHighlightSteps(clean, inheritedAppPkg)?.let { return it }

        // Colloquial play/check UI item: "pehla video chala de", "Wi-Fi check karna", "Tap X"
        parseColloquialUiTapSteps(clean, inheritedAppPkg)?.let { return it }

        // Direct Type Text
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

    private fun parseColloquialUiTapSteps(
        clean: String,
        inheritedAppPkg: String?,
    ): List<ExecutionStep>? {
        val lower = clean.lowercase(Locale.US)
        if (containsCircleAnnotationCue(lower)) return null

        val directClick = Regex("""^(?:please\s+)?(?:tap|click|press|select)\s+(?:on\s+)?(?:the\s+)?(.+)$""", RegexOption.IGNORE_CASE).matchEntire(clean)
            ?: Regex("""^(.+?)\s+(?:ko\s+|par\s+)?(?:tap|click|dabao|daba\s+do|press)\s*(?:karo|kar\s+do)?$""", RegexOption.IGNORE_CASE).matchEntire(clean)
        if (directClick != null) {
            val target = directClick.groupValues[1]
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
                    )
                )
            }
        }

        val checkOrPlay = Regex(
            """^(.+?)\s+(?:check\s+(?:karo|karna|kar\s+do|kar\s+lena)|chala\s*(?:de|do|na)?|play\s+(?:karo|kar\s+do)?)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (checkOrPlay != null) {
            val rawTarget = checkOrPlay.groupValues[1].trim().trim('.', '!', '।')
            if (rawTarget.isNotEmpty() && rawTarget.length <= 48) {
                return listOf(
                    ExecutionStep(
                        id = "s_tap_colloquial",
                        index = 1,
                        title = "Tap \"$rawTarget\"",
                        actionKind = StepActionKind.TAP_ELEMENT,
                        mode = StepExecutionMode.ACCESSIBILITY_UI,
                        targetElementQuery = rawTarget,
                        targetPackage = inheritedAppPkg,
                    )
                )
            }
        }
        return null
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

        val waOpenAndSend = Regex(
            """^(?:open\s+)?(whatsapp|sms|messages?)\s+(?:khol\s*ke|kholkar|kholo\s+(?:aur|and|phir|then)?|open\s+kar\s*ke|open\s+karo\s+(?:aur|and)?|par|pe|mein|me)\s+(.+?)\s+ko\s+(.+?)\s+(?:(?:message|msg)\s+)?(bhejo|bhej\s+do|bhej\s+de|send\s+karo|send\s+kar\s+do|kar\s+do|likho|likh\s+do|type\s+karo)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (waOpenAndSend != null) {
            val app = waOpenAndSend.groupValues[1].trim()
            val recipient = cleanRecipient(waOpenAndSend.groupValues[2])
            val bodyRaw = waOpenAndSend.groupValues[3]
            val verb = waOpenAndSend.groupValues[4]
            val body = cleanMessageBody(bodyRaw.replace(Regex("""\s+(?:message|msg)$""", RegexOption.IGNORE_CASE), ""))
            if (recipient.isNotEmpty()) {
                return buildMessagingStepChain(app, recipient, body, installedApps, autoSend = isSendIntentVerb(verb))
            }
        }

        val waOpenColon = Regex(
            """^(?:open\s+)?(whatsapp|sms|messages?)\s+(?:khol\s*ke|kholkar|kholo\s+(?:aur|and)?|par|pe|mein|me|and)\s+(?:(?:send|write|type)\s+(?:a\s+)?(?:message|msg)\s+to\s+)?(.+?)(?:\s+ko\s+(?:message|msg)\s*(bhejo|bhej\s+do|bhej\s+de|kar\s+do|send\s+karo|likho|likh\s+do)?)?(?:\s*[:\-]\s*|\s+saying\s+|\s+that\s+|\s+ki\s+)(.+)$""",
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

        val hiSend = Regex(
            """^(.+?)\s+ko\s+(?:(whatsapp|sms|messages?)\s+(?:par|pe|mein|me)\s+)?(?:message|msg)\s+(bhejo|bhej\s+do|bhej\s+de|send\s+karo|send\s+kar\s+do|kar\s+do|likho|likh\s+do|type\s+karo)(?:\s*[:\-]\s*|\s+)(.+)$""",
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

        // Case where user says "WhatsApp pe Rahul ko bhej de" (generic message "Hi" when preceding step produced context)
        val waSendNoBody = Regex(
            """^(?:open\s+)?(whatsapp|sms|messages?)\s+(?:par|pe|mein|me)\s+(.+?)\s+ko\s+(?:bhej\s+de|bhej\s+do|bhejo|send\s+kar\s+do)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (waSendNoBody != null) {
            val app = waSendNoBody.groupValues[1].trim()
            val recipient = cleanRecipient(waSendNoBody.groupValues[2])
            if (recipient.isNotEmpty()) {
                return buildMessagingStepChain(app, recipient, "Hi", installedApps, autoSend = true)
            }
        }

        val hiBodyFirst = Regex(
            """^(.+?)\s+ko\s+(?:(whatsapp|sms|messages?)\s+(?:par|pe|mein|me)\s+)?(.+?)\s+(?:(message|msg)\s+)?(bhejo|bhej\s+do|bhej\s+de|send\s+karo|send\s+kar\s+do|likho|likh\s+do|type\s+karo|kar\s+do)$""",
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

        val enShort = Regex(
            """^(?:(?:open|launch)\s+(whatsapp|sms|messages?)\s+(?:and|then)\s+)?(?:message|msg|text)\s+(?:to\s+)?([A-Za-z][A-Za-z0-9._-]{1,24})\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (enShort != null) {
            val app = enShort.groupValues[1].ifBlank { defaultApp }
            val candidateRecipient = cleanRecipient(enShort.groupValues[2])
            val candidateBody = cleanMessageBody(enShort.groupValues[3])
            val stopRecipients = setOf(
                "a", "an", "the", "on", "in", "par", "pe", "mein", "me", "ko", "ki", "ka",
                "my", "this", "that", "him", "her", "them", "someone", "user",
            )
            if (candidateRecipient.lowercase(Locale.US) !in stopRecipients &&
                candidateRecipient.isNotEmpty() &&
                candidateBody.isNotEmpty()
            ) {
                return buildMessagingStepChain(app, candidateRecipient, candidateBody, installedApps, autoSend = !isWriteOnlyClause(clean))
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
        val hasSendCue = Regex("""\b(?:bhejo|bhej\s+do|bhej\s+de|send)\b""", RegexOption.IGNORE_CASE).containsMatchIn(low)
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
                detail = if (autoSend) "Direct contact lookup + pre-filled message" else "Direct contact lookup + draft only (do NOT click Send)",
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
        val hiOpenAndSearch = Regex(
            """^([A-Za-z0-9\s]{2,32}?)\s+(?:kholo|khol\s+do|khol\s*ke|kholkar|khol(?:\s+bhai)?|open\s+karo|open\s+karna|chalu\s+karo)\s+(?:(?:aur|and|phir|fir|then)\s+)?(.+?)\s+(?:search|find|dhoondh|dhundh)\s*(?:karo|kar\s+do|kar\s+dena|karna|kar)?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiOpenAndSearch != null) {
            val app = cleanAppNameQuery(hiOpenAndSearch.groupValues[1])
            val query = hiOpenAndSearch.groupValues[2].trim().trimEnd('.', '!')
            if (!containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolveInstalledApp(app, installedApps), query, includeOpenAppStep = true)
            }
        }

        val hiAppSearch = Regex(
            """^([A-Za-z0-9\s]{2,32}?)\s+(?:par|pe|mein|me)\s+(.+?)\s+(?:search|find|dhoondh|dhundh)\s*(?:karo|kar\s+do|kar\s+dena|karna|kar)?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiAppSearch != null) {
            val app = cleanAppNameQuery(hiAppSearch.groupValues[1])
            val query = hiAppSearch.groupValues[2].trim().trimEnd('.', '!')
            if (!containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolveInstalledApp(app, installedApps), query, includeOpenAppStep = true)
            }
        }

        val hiAppSearchAfter = Regex(
            """^([A-Za-z0-9\s]{2,32}?)\s+(?:par|pe|mein|me)\s+(?:search|find)\s+(?:karo|kar\s+do|karna)\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiAppSearchAfter != null) {
            val app = cleanAppNameQuery(hiAppSearchAfter.groupValues[1])
            val query = hiAppSearchAfter.groupValues[2].trim().trimEnd('.', '!')
            if (!containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolveInstalledApp(app, installedApps), query, includeOpenAppStep = true)
            }
        }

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
        val hi = Regex("""^([A-Za-z0-9][A-Za-z0-9\s._-]{1,32}?)\s+(?:kholo|khol\s+do|khol(?:\s+bhai|\s+bro)?|open\s+karo|open\s+karna|chalu\s+karo)$""", RegexOption.IGNORE_CASE)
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
            if (!app.contains(" and ", true) && !app.contains(" then ", true) && !app.contains(" than ", true)) {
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

    private fun containsAlreadyOpenPhrase(lower: String): Boolean {
        return lower.contains("open hai") || lower.contains("khula hai") ||
            lower.startsWith("isme ") || lower.startsWith("usme ") ||
            lower.startsWith("ismein ") || lower.startsWith("usmein ") ||
            lower.startsWith("uske andar") || lower.startsWith("iske andar")
    }

    private fun extractAppFromOpenHaiPhrase(clean: String, installedApps: List<InstalledAppInfo>): InstalledAppInfo? {
        val m = Regex("""^([A-Za-z0-9\s]{2,28}?)\s+(?:open\s+hai|khula\s+hai)\b""", RegexOption.IGNORE_CASE).find(clean)
            ?: return null
        return resolveInstalledApp(cleanAppNameQuery(m.groupValues[1]), installedApps)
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

    private fun detectBareSearchMissingQuery(lower: String): String? {
        val bare = Regex(
            """^(?:[a-z0-9\s]{2,24}\s+(?:par|pe|mein|me|on|in)\s+)?(?:search|find|dhoondh)\s*(?:karo|kar\s+do|karna)?$""",
            RegexOption.IGNORE_CASE,
        )
        return if (bare.matches(lower.trim().trimEnd('.', '!', '?', '।'))) {
            "Kya search karna hai? Kripya search query batayein."
        } else {
            null
        }
    }

    private fun detectContradiction(lower: String): Boolean {
        val openAndDontOpen = Regex("""\b(?:kholo|open)\b.+\b(?:mat\s+kholo|don'?t\s+open|do\s+not\s+open|not\s+open)\b""", RegexOption.IGNORE_CASE)
        val sendAndDontSend = Regex("""\b(?:bhejo|send)\b.+\b(?:mat\s+bhejo|don'?t\s+send|do\s+not\s+send)\b""", RegexOption.IGNORE_CASE)
        return openAndDontOpen.containsMatchIn(lower) || sendAndDontSend.containsMatchIn(lower)
    }

    private fun isConversationalGreeting(lower: String): Boolean {
        val compact = lower.trim().trimEnd('.', '!', '?', '।')
        val greetings = setOf(
            "hello", "hi", "hey", "namaste", "hello karo", "hi karo", "namaste karo",
            "hey lava", "hello lava", "good morning", "good night", "good evening", "how are you",
        )
        return compact in greetings
    }

    private fun isReplayPreviousCommand(lower: String): Boolean {
        return lower.contains("jo pehle bola tha") ||
            lower.contains("pehle wala") ||
            lower.contains("wahi karna") ||
            lower.contains("wahi karo") ||
            lower.contains("do the same") ||
            lower.contains("repeat last")
    }

    private fun hasAnaphoricAppReference(lower: String): Boolean {
        return Regex("""\b(?:uske\s+andar|iske\s+andar|usme|isme|usmein|ismein|there|inside\s+it)\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(lower)
    }

    private fun mentionsAnyAppOrActionTarget(lower: String, installedApps: List<InstalledAppInfo>): Boolean {
        return installedApps.any { app ->
            val label = app.label.trim().lowercase(Locale.US)
            label.length >= 3 && Regex("""\b${Regex.escape(label)}\b""").containsMatchIn(lower)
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
            enShare != null && (clean.contains("whatsapp", true) || clean.contains("send", true) || clean.contains("share", true)) -> enShare.groupValues[1]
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

    private val strongSequenceSplitRegex = Regex(
        """\s*(?:,|;|\band\s+(?:then|than)\b|\bthen\s+after\s+that\b|\bthen\b|\bthan(?=\s+(?:open|launch|start|go\s+to|switch\s+to|search|find|tap|click|press|select|type|enter|write|scroll|send|message|msg|text|call|dial|close|band|circle|highlight))\b|\bafter\s+that\b|\bafterwards?\b|\band\s+next\b|\bnext(?=\s+(?:open|launch|start|go\s+to|switch\s+to|search|find|tap|click|scroll|send|call))\b|\baur\s+uske\s+baad\b|\baur\s+phir\b|\baur\s+fir\b|\buske\s+baa?d\b|\bphir\b|\bfir\b)\s*""",
        RegexOption.IGNORE_CASE,
    )

    private val softConjunctionRegex = Regex("""\s+\b(?:and|aur)\b\s+""", RegexOption.IGNORE_CASE)

    private val leadingActionTriggerRegex = Regex(
        """^(?:(?:please|now|ab|pehle|first|next|then|than|afterwards?|usme|isme|usmein|ismein|there|use|usse|usko|isko)\s+)*(?:open|launch|start|go\s+to|switch\s+to|search|find|tap|click|press|select|type|enter|write|scroll|send|share|message|msg|text|call|dial|go\s+back|go\s+home|press\s+back|press\s+home|close|band|circle|highlight|generate|create|pehla|first)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val hindiPostVerbClauseRegex = Regex(
        """\b(?:kholo|khol\s+do|khol\s*ke|kholkar|khol\s+bhai|open\s+karo|open\s+karna|chalu\s+karo|search\s*karo|search\s+kar\s+do|search\s+kar\s+dena|search\s+kar|find\s+karo|dhoondh\s*karo|bhejo|bhej\s+do|bhej\s+de|send\s+karo|send\s+kar\s+do|share\s+karo|call\s+karo|call\s+kar\s+do|scroll\s+karo|tap\s+karo|click\s+karo|type\s+karo|likho|likh\s+do|dabao|daba\s+do|generate\s+karo|banao|bana\s+do|circle\s+karo|check\s+karna|chala\s+de)\b""",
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

    internal fun splitIntoActionClauses(clean: String): List<String> {
        val primarySegments = clean
            .split(strongSequenceSplitRegex)
            .map { it.trim().trimEnd('.', '!', '।') }
            .filter { it.isNotEmpty() }

        val result = mutableListOf<String>()
        for (segment in primarySegments) {
            // Also split "<App> khol[ bhai] <Query> search kar" inside comma-separated segments
            val subExpanded = expandOpenPlusActionClause(segment)
            for (sub in subExpanded) {
                var remaining = sub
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
        }
        return result
    }

    private fun expandOpenPlusActionClause(segment: String): List<String> {
        val m = Regex("""^([A-Za-z0-9\s]{2,28}?)\s+khol\s+bhai\s*,\s*(.+)$""", RegexOption.IGNORE_CASE).matchEntire(segment)
        if (m != null) {
            return listOf("${m.groupValues[1].trim()} kholo", m.groupValues[2].trim())
        }
        return listOf(segment)
    }

    private fun stripLeadingClauseFiller(clause: String): String {
        var s = clause.trim().trimEnd('.', '!', '।')
        repeat(3) {
            s = s.replace(leadingClauseFillerRegex, "").trim()
        }
        return s
    }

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
            "open ", "launch ", "khol", "search", "message", "msg",
            "whatsapp", "call ", "dial ", "tap ", "click ", "scroll ", "type ", "notification panel",
            "quick setting", "go back", "go home", "circle", "highlight", "gola", "dabao",
            "likho", "likh do", "bhejo", "bhej do", "bhej de", "generate", "banao", "check karna", "chala de",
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
