package com.example.execution

import com.example.model.InstalledAppInfo
import com.example.model.LavaCommand
import com.example.model.ScrollDirection
import java.net.URLEncoder
import java.util.Locale

enum class StepStatus {
    PENDING,
    READY,
    RUNNING,
    WAITING,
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
    TAP_ELEMENT,
    TYPE_TEXT,
    SCROLL_SCREEN,
    NAVIGATE_BACK,
    NAVIGATE_HOME,
    NOTIFICATION_PANEL,
    WAIT_SETTLE,
    WAIT_FOR_OPERATION,
    WAIT_FOR_CONDITION,
    WAIT_FOR_TIME,
    NOTIFY_USER,
    FILE_OPERATION,
    INSTALL_APK,
    SHARE_OR_ATTACH_CONTENT,
    USER_CONFIRMATION_GATE,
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
    val waitOperationKind: WaitOperationKind? = null,
    val waitConditionText: String? = null,
    val waitDisappearText: String? = null,
    val waitTargetPercentage: Int? = null,
    val timeWaitMode: TimeWaitMode? = null,
    val targetEpochMs: Long = 0L,
    val fileAction: String? = null,
    val fileSourcePath: String? = null,
    val fileTargetPath: String? = null,
    val requiresConfirmation: Boolean = false,
    val contextOutputKey: String? = null,
    val contextInputKey: String? = null,
    val dependencies: List<String> = emptyList(),
    val verificationRequirement: String = "",
    val maxRetries: Int = 2,
    val canBatchNonUiPrep: Boolean = false,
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
    val activeStepIndex: Int
        get() = steps.indexOfFirst {
            it.status == StepStatus.RUNNING || it.status == StepStatus.VERIFYING || it.status == StepStatus.WAITING
        }
    val hasActiveOrRecentSteps: Boolean get() = steps.isNotEmpty()
}

sealed interface CommandClassification {
    data object NormalChat : CommandClassification
    data class ActionPlan(val task: PlannedStepTask) : CommandClassification
    data class NeedsClarification(
        val question: String,
        val understoodGoal: String = "",
        val unavailableAppName: String? = null,
        val pendingActionKind: String? = null,
        val pendingQuery: String? = null,
        val pendingRecipient: String? = null,
        val pendingMessage: String? = null,
        val pendingUrl: String? = null,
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
    val lastQuery: String? = null,
    val lastRecipient: String? = null,
    val lastArtifactKey: String? = null,
    val lastArtifactValue: String? = null,
    val activeTaskSummary: String? = null,
    val activeForegroundPackage: String? = null,
    val activeForegroundLabel: String? = null,
    val pendingUnavailableApp: String? = null,
    val pendingClarificationAction: String? = null,
    val pendingClarificationQuery: String? = null,
    val pendingClarificationRecipient: String? = null,
    val pendingClarificationMessage: String? = null,
    val pendingClarificationUrl: String? = null,
)

data class NativeAppWebDomainMatch(
    val appName: String,
    val candidatePackages: List<String>,
    val extractedSearchQuery: String? = null,
    val isHomeOrGenericUrl: Boolean = false,
)

data class LocalNlpAnalysis(
    val originalTranscript: String,
    val normalizedText: String,
    val resolvedTranscript: String,
    val clauses: List<String>,
    val primaryIntent: String,
    val targetAppLabels: List<String> = emptyList(),
    val recipient: String? = null,
    val query: String? = null,
    val textPayload: String? = null,
    val contextReferences: List<String> = emptyList(),
    val unresolvedReferences: List<String> = emptyList(),
    val hasDependencies: Boolean = false,
    val needsScreenInteraction: Boolean = false,
    val hasConsequentialAction: Boolean = false,
    val hasVerificationRequirement: Boolean = false,
    val complexityScore: Int = 0,
    val complexity: CommandComplexity = CommandComplexity.NORMAL_CHAT,
    val ambiguities: List<String> = emptyList(),
    val contradictions: List<String> = emptyList(),
    val missingParameters: List<String> = emptyList(),
)

data class SemanticValidationIssue(
    val code: String,
    val message: String,
    val isBlocking: Boolean = true,
)

data class SemanticValidationResult(
    val isValid: Boolean,
    val issues: List<SemanticValidationIssue> = emptyList(),
    val clarificationQuestion: String? = null,
    val unavailableAppName: String? = null,
    val pendingActionKind: String? = null,
    val pendingQuery: String? = null,
    val pendingRecipient: String? = null,
    val pendingMessage: String? = null,
    val pendingUrl: String? = null,
)

data class CommandRoutingDecision(
    val complexity: CommandComplexity,
    val routingPath: RoutingPath,
    val analysis: LocalNlpAnalysis,
    val classification: CommandClassification,
    val validation: SemanticValidationResult,
)

data class ContaminatedPayloadDetection(
    val rawPayload: String,
    val cleanFirstText: String,
    val trailingCommand: String,
    val fallbackTailSteps: List<ExecutionStep>,
    val requiresSemanticReplan: Boolean = true,
)

enum class MidExecutionModificationKind {
    NONE,
    REPLACE_PENDING_PLAN,
    CANCEL_SEND_KEEP_CHAT,
    APPEND_STEPS,
}

data class MidExecutionModificationIntent(
    val kind: MidExecutionModificationKind,
    val replacementSteps: List<ExecutionStep> = emptyList(),
    val reason: String = "",
)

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
        "hi", "hello", "hey", "namaste", "good morning", "good night", "good evening", "good afternoon",
        "thank you", "thanks", "shukriya", "ok", "okay", "hmm", "acha", "theek hai",
    )

    private val pureGreetingPhraseRegex = Regex(
        """^(?:(?:hey|hi|hello|namaste|hlo|helo|good\s+morning|good\s+afternoon|good\s+evening|good\s+night|how\s+are\s+you|kaise\s+ho|kya\s+haal\s+hai|thank\s+you|thanks|shukriya|bye|goodbye)(?:\s+(?:karo|kijiye|bolo|bol|ji|bhai|yaar|dost|lava))?)+$""",
        RegexOption.IGNORE_CASE,
    )

    fun isGreetingOrPureChat(rawInput: String): Boolean {
        val stripped = stripWakeAndPoliteness(normalizeDevanagariKeywords(rawInput))
            .trim()
            .trimEnd('.', '!', ',', '?')
            .lowercase(Locale.US)
        if (stripped.isEmpty()) return true
        if (pureGreetingPhraseRegex.matches(stripped)) return true
        return conversationalQuestionPrefixes.any { stripped == it || stripped.startsWith("$it ") } &&
            !containsExplicitActionCue(stripped)
    }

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

    private val alwaysPresentSystemOrBrowserTokens = setOf(
        "chrome", "browser", "firefox", "edge", "brave", "opera", "duckduckgo", "samsung internet",
        "settings", "messages", "sms", "phone", "dialer",
    )

    private val genericNonAppTargets = setOf(
        "it", "this", "that", "installed app", "downloaded file", "file", "folder",
        "link", "page", "website", "site", "chat", "notification", "drawer", "menu",
        "tab", "video", "photo", "image", "document", "details", "results", "url",
    )

    fun isBuiltInAlwaysPresentTarget(appQueryOrPackage: String?): Boolean {
        val low = appQueryOrPackage?.trim()?.lowercase(Locale.US).orEmpty()
        if (low.isEmpty()) return false
        return isBrowserAppQueryOrPackage(low) || low in alwaysPresentSystemOrBrowserTokens
    }

    fun isBrowserExplicitlyConfirmed(rawText: String): Boolean {
        val low = normalizeDevanagariKeywords(rawText).lowercase(Locale.US)
        return isBrowserAppQueryOrPackage(low) &&
            Regex("""\b(?:chrome|browser|web)\b""").containsMatchIn(low)
    }

    /**
     * Maps common web URLs/domains (e.g. youtube.com, api.whatsapp.com, instagram.com)
     * to their native Android app name, candidate packages, and optional extracted search query.
     */
    fun matchUrlToNativeApp(rawUrlOrDomain: String?): NativeAppWebDomainMatch? {
        val trimmed = rawUrlOrDomain?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val normalized = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else if (trimmed.contains('.') && !trimmed.contains(' ')) {
            "https://$trimmed"
        } else {
            return null
        }

        val parsed = runCatching { java.net.URI(normalized) }.getOrNull() ?: return null
        val rawHost = parsed.host?.lowercase(Locale.US)?.trim().orEmpty()
        if (rawHost.isEmpty()) return null
        val host = rawHost.removePrefix("www.").removePrefix("m.").removePrefix("mobile.")
        val path = parsed.path?.lowercase(Locale.US).orEmpty()
        val rawQuery = parsed.rawQuery.orEmpty()

        fun queryParam(vararg names: String): String? {
            if (rawQuery.isBlank()) return null
            for (pair in rawQuery.split('&')) {
                val eqIdx = pair.indexOf('=')
                if (eqIdx <= 0) continue
                val key = pair.substring(0, eqIdx).lowercase(Locale.US)
                if (key in names) {
                    val decoded = runCatching {
                        java.net.URLDecoder.decode(pair.substring(eqIdx + 1), "UTF-8")
                    }.getOrDefault(pair.substring(eqIdx + 1)).trim()
                    if (decoded.isNotEmpty()) return decoded
                }
            }
            return null
        }

        val isHome = path.isBlank() || path == "/"
        return when {
            host == "music.youtube.com" -> NativeAppWebDomainMatch(
                appName = "YouTube Music",
                candidatePackages = listOf("com.google.android.apps.youtube.music"),
                extractedSearchQuery = queryParam("q", "search_query"),
                isHomeOrGenericUrl = isHome,
            )
            host == "youtube.com" || host == "youtu.be" -> NativeAppWebDomainMatch(
                appName = "YouTube",
                candidatePackages = listOf("com.google.android.youtube"),
                extractedSearchQuery = if (path.contains("results") || path.contains("search")) {
                    queryParam("search_query", "q")
                } else {
                    queryParam("search_query")
                },
                isHomeOrGenericUrl = isHome || path == "/results",
            )
            host == "whatsapp.com" || host == "web.whatsapp.com" ||
                host == "api.whatsapp.com" || host == "wa.me" -> NativeAppWebDomainMatch(
                appName = "WhatsApp",
                candidatePackages = listOf("com.whatsapp", "com.whatsapp.w4b"),
                isHomeOrGenericUrl = true,
            )
            host == "instagram.com" -> NativeAppWebDomainMatch(
                appName = "Instagram",
                candidatePackages = listOf("com.instagram.android"),
                isHomeOrGenericUrl = isHome,
            )
            host == "spotify.com" || host == "open.spotify.com" -> {
                val spotifyQuery = if (path.startsWith("/search/")) {
                    runCatching {
                        java.net.URLDecoder.decode(path.removePrefix("/search/").trim('/'), "UTF-8")
                    }.getOrNull()?.takeIf { it.isNotBlank() }
                } else {
                    queryParam("q")
                }
                NativeAppWebDomainMatch(
                    appName = "Spotify",
                    candidatePackages = listOf("com.spotify.music"),
                    extractedSearchQuery = spotifyQuery,
                    isHomeOrGenericUrl = isHome || path.startsWith("/search"),
                )
            }
            host == "maps.google.com" || (host.startsWith("google.") && path.startsWith("/maps")) -> NativeAppWebDomainMatch(
                appName = "Google Maps",
                candidatePackages = listOf("com.google.android.apps.maps"),
                extractedSearchQuery = queryParam("q", "query"),
                isHomeOrGenericUrl = isHome || path.startsWith("/maps/search"),
            )
            host == "play.google.com" -> NativeAppWebDomainMatch(
                appName = "Play Store",
                candidatePackages = listOf("com.android.vending"),
                extractedSearchQuery = queryParam("q"),
                isHomeOrGenericUrl = isHome || path.contains("/search"),
            )
            host == "mail.google.com" -> NativeAppWebDomainMatch(
                appName = "Gmail",
                candidatePackages = listOf("com.google.android.gm"),
                isHomeOrGenericUrl = isHome,
            )
            host == "drive.google.com" -> NativeAppWebDomainMatch(
                appName = "Google Drive",
                candidatePackages = listOf("com.google.android.apps.docs"),
                isHomeOrGenericUrl = isHome,
            )
            host == "t.me" || host == "telegram.org" || host == "web.telegram.org" -> NativeAppWebDomainMatch(
                appName = "Telegram",
                candidatePackages = listOf("org.telegram.messenger", "org.thunderdog.challegram"),
                isHomeOrGenericUrl = isHome,
            )
            host == "facebook.com" -> NativeAppWebDomainMatch(
                appName = "Facebook",
                candidatePackages = listOf("com.facebook.katana", "com.facebook.lite"),
                isHomeOrGenericUrl = isHome,
            )
            host == "twitter.com" || host == "x.com" -> NativeAppWebDomainMatch(
                appName = "X",
                candidatePackages = listOf("com.twitter.android"),
                extractedSearchQuery = queryParam("q"),
                isHomeOrGenericUrl = isHome,
            )
            host == "snapchat.com" -> NativeAppWebDomainMatch(
                appName = "Snapchat",
                candidatePackages = listOf("com.snapchat.android"),
                isHomeOrGenericUrl = isHome,
            )
            host == "amazon.in" || host == "amazon.com" -> NativeAppWebDomainMatch(
                appName = "Amazon",
                candidatePackages = listOf("in.amazon.mShop.android.shopping", "com.amazon.mShop.android.shopping"),
                extractedSearchQuery = queryParam("k", "field-keywords"),
                isHomeOrGenericUrl = isHome || path == "/s",
            )
            host == "flipkart.com" -> NativeAppWebDomainMatch(
                appName = "Flipkart",
                candidatePackages = listOf("com.flipkart.android"),
                extractedSearchQuery = queryParam("q"),
                isHomeOrGenericUrl = isHome || path == "/search",
            )
            else -> null
        }
    }

    fun buildUnavailableAppClarificationQuestion(
        appName: String,
        actionKind: String = "OPEN_APP",
        query: String? = null,
    ): String {
        val cleanApp = cleanAppNameQuery(appName).ifBlank { appName }
        return when {
            cleanApp.equals("WhatsApp", ignoreCase = true) || actionKind == "WHATSAPP_MESSAGE" ->
                "WhatsApp aapke mobile me available nahi hai. Kya main isse Chrome browser me open kar du, ya SMS app se message bhej du?"
            !query.isNullOrBlank() ->
                "$cleanApp aapke mobile me available nahi hai. Kya main \"$query\" ko Chrome browser me search kar du, ya kisi aur installed app me?"
            else ->
                "$cleanApp aapke mobile me available nahi hai. Kya main isse Chrome browser me open kar du, ya koi aur installed app kholu?"
        }
    }

    fun resolveInstalledApp(query: String?, installedApps: List<InstalledAppInfo>): InstalledAppInfo? {
        val raw = cleanAppNameQuery(query.orEmpty())
        if (raw.isEmpty()) return null
        val q = raw.lowercase(Locale.US)
        val qCompact = q.replace(Regex("[^a-z0-9]"), "")

        installedApps.firstOrNull { it.packageName.equals(raw, ignoreCase = true) }?.let { return it }
        installedApps.firstOrNull { it.label.equals(raw, ignoreCase = true) }?.let { return it }

        matchUrlToNativeApp(raw)?.let { domainMatch ->
            domainMatch.candidatePackages.forEach { pkg ->
                installedApps.firstOrNull { it.packageName.equals(pkg, ignoreCase = true) }?.let { return it }
            }
            installedApps.firstOrNull { it.label.equals(domainMatch.appName, ignoreCase = true) }?.let { return it }
        }

        val aliasMap = mapOf(
            "whatsapp" to listOf("whatsapp", "com.whatsapp", "com.whatsapp.w4b"),
            "wa" to listOf("whatsapp", "com.whatsapp", "com.whatsapp.w4b"),
            "youtube" to listOf("youtube", "com.google.android.youtube"),
            "yt" to listOf("youtube", "com.google.android.youtube"),
            "youtube music" to listOf("youtube music", "com.google.android.apps.youtube.music"),
            "chrome" to listOf("chrome", "com.android.chrome"),
            "settings" to listOf("settings", "com.android.settings"),
            "spotify" to listOf("spotify", "com.spotify.music"),
            "instagram" to listOf("instagram", "com.instagram.android"),
            "insta" to listOf("instagram", "com.instagram.android"),
            "play store" to listOf("play store", "com.android.vending"),
            "playstore" to listOf("play store", "com.android.vending"),
            "messages" to listOf("messages", "com.google.android.apps.messaging"),
            "sms" to listOf("messages", "com.google.android.apps.messaging"),
            "gemini" to listOf("gemini", "com.google.android.apps.bard"),
            "google drive" to listOf("drive", "google drive", "com.google.android.apps.docs"),
            "drive" to listOf("drive", "google drive", "com.google.android.apps.docs"),
            "gmail" to listOf("gmail", "com.google.android.gm"),
            "google maps" to listOf("maps", "google maps", "com.google.android.apps.maps"),
            "maps" to listOf("maps", "google maps", "com.google.android.apps.maps"),
            "gallery" to listOf("gallery", "photos", "google photos", "com.google.android.apps.photos"),
            "photos" to listOf("photos", "google photos", "gallery", "com.google.android.apps.photos"),
            "files" to listOf("files", "com.google.android.apps.nbu.files"),
            "telegram" to listOf("telegram", "org.telegram.messenger", "org.thunderdog.challegram"),
            "snapchat" to listOf("snapchat", "com.snapchat.android"),
            "facebook" to listOf("facebook", "com.facebook.katana", "com.facebook.lite"),
            "fb" to listOf("facebook", "com.facebook.katana", "com.facebook.lite"),
            "amazon" to listOf("amazon", "in.amazon.mShop.android.shopping", "com.amazon.mShop.android.shopping"),
            "flipkart" to listOf("flipkart", "com.flipkart.android"),
            "netflix" to listOf("netflix", "com.netflix.mediaclient"),
            "discord" to listOf("discord", "com.discord"),
            "twitter" to listOf("x", "twitter", "com.twitter.android"),
            "x" to listOf("x", "twitter", "com.twitter.android"),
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
     * Prevents an AI tool call (OpenApp, TypeText URL, or VisualInteract targeting Chrome) from
     * opening/typing in Chrome or any browser when the user's latest command targets an installed
     * non-browser native app (or one already open in foreground).
     */
    fun guardAgainstUnrequestedBrowserRedirect(
        command: LavaCommand,
        lastUserText: String?,
        installedApps: List<InstalledAppInfo>,
        context: CommandResolutionContext = CommandResolutionContext(),
    ): LavaCommand {
        val userText = lastUserText?.trim().orEmpty()
        val userLow = normalizeDevanagariKeywords(userText).lowercase(Locale.US)

        // Guard TypeText trying to type a native domain (e.g. "youtube.com", "web.whatsapp.com") into Chrome
        if (command is LavaCommand.TypeText) {
            val domainMatch = matchUrlToNativeApp(command.text)
            if (domainMatch != null) {
                val nativeApp = resolveInstalledApp(domainMatch.appName, installedApps)
                    ?: domainMatch.candidatePackages.firstNotNullOfOrNull { resolveInstalledApp(it, installedApps) }
                if (nativeApp != null) {
                    return LavaCommand.OpenApp(packageName = nativeApp.packageName, appLabel = nativeApp.label)
                }
            }
            return command
        }

        val isBrowserOpenCmd = command is LavaCommand.OpenApp &&
            (isBrowserAppQueryOrPackage(command.packageName) || isBrowserAppQueryOrPackage(command.appLabel))
        val isBrowserVisualGoal = command is LavaCommand.VisualInteract &&
            isBrowserAppQueryOrPackage(command.goal)

        if (!isBrowserOpenCmd && !isBrowserVisualGoal) return command

        // Check if user's command mentioned a native domain (youtube.com / whatsapp.com) that IS installed -> never Chrome!
        val mentionedUrl = urlRegex.find(userText)?.value
        val urlNativeMatch = mentionedUrl?.let { matchUrlToNativeApp(it) }
        if (urlNativeMatch != null) {
            val nativeApp = resolveInstalledApp(urlNativeMatch.appName, installedApps)
                ?: urlNativeMatch.candidatePackages.firstNotNullOfOrNull { resolveInstalledApp(it, installedApps) }
            if (nativeApp != null) {
                return LavaCommand.OpenApp(packageName = nativeApp.packageName, appLabel = nativeApp.label)
            }
        }

        // Allow browser only if user explicitly asked for browser AND isn't targeting an unavailable-app fallback
        if (userLow.isNotEmpty() && isBrowserAppQueryOrPackage(userLow)) {
            return command
        }
        if (userLow.isEmpty()) return command

        // Check foreground active app when user uses contextual reference ("isme", "usme", "ispe")
        val fgPkg = context.activeForegroundPackage?.takeIf { !isBrowserAppQueryOrPackage(it) }
        if (fgPkg != null && Regex("""\b(?:isme|ismein|ispe|usme|usmein|uspe|in\s+it|inside\s+it)\b""").containsMatchIn(userLow)) {
            val fgLabel = context.activeForegroundLabel
                ?: installedApps.firstOrNull { it.packageName == fgPkg }?.label
                ?: fgPkg
            return LavaCommand.OpenApp(packageName = fgPkg, appLabel = fgLabel)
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

        val aliasCandidates = listOf(
            "youtube", "whatsapp", "instagram", "spotify", "telegram",
            "snapchat", "gmail", "maps", "play store", "facebook",
        )
        for (alias in aliasCandidates) {
            if (Regex("""\b${Regex.escape(alias)}\b""").containsMatchIn(userLow)) {
                resolveInstalledApp(alias, installedApps)?.let { nativeApp ->
                    return LavaCommand.OpenApp(packageName = nativeApp.packageName, appLabel = nativeApp.label)
                }
            }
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
        nowMs: Long = System.currentTimeMillis(),
        timeZone: java.util.TimeZone = java.util.TimeZone.getDefault(),
    ): CommandClassification {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return CommandClassification.NormalChat

        val normalized = stripWakeAndPoliteness(normalizeDevanagariKeywords(trimmed))
        if (normalized.isEmpty()) return CommandClassification.NormalChat
        val lower = normalized.lowercase(Locale.US)

        // Quick guard: greetings (including Hinglish "Hello karo", "Namaste karo") and pure conversational
        // questions without concrete device/app targets NEVER trigger accent imitation or device tasks.
        if (isGreetingOrPureChat(trimmed)) {
            return CommandClassification.NormalChat
        }

        // 0. Pure single-intent Time-Based Reminder or Leading Time Delay ("Wait for one minute and then tell me",
        //    "Tell me when the time becomes 3:15 PM", "After two minutes, open YouTube and search for ...").
        parseLeadingOrPureTimePlan(
            clean = normalized,
            rawCommand = trimmed,
            installedApps = installedApps,
            taskId = taskId,
            nowMs = nowMs,
            timeZone = timeZone,
        )?.let { return it }

        // 1. Smart Action-Boundary Segmentation FIRST whenever the utterance contains multiple
        //    distinct actions ("Open YouTube and search Hero and then open Chrome and search Hello",
        //    or long-horizon multi-app workflows with waiting/downloading/installing/sharing/timers).
        //    Never splits phrases like "Tom and Jerry" because "Jerry" is not an action boundary.
        val clauses = splitIntoActionClauses(normalized)
        if (clauses.size >= 2) {
            val accumulated = mutableListOf<ExecutionStep>()
            var allMatched = true
            var activeAppPkg: String? = null
            var activeAppLabel: String? = null
            var lastArtifactKey: String? = null
            var lastOpKind: WaitOperationKind? = null
            var lastConditionText: String? = null

            for (clause in clauses) {
                val parsed = parseSingleCommandToSteps(
                    clean = clause,
                    installedApps = installedApps,
                    inheritedAppPkg = activeAppPkg,
                    inheritedAppLabel = activeAppLabel,
                    lastArtifactKey = lastArtifactKey,
                    lastOperationKind = lastOpKind,
                    lastConditionText = lastConditionText,
                    nowMs = nowMs,
                    timeZone = timeZone,
                )
                if (parsed == null || parsed.isEmpty()) {
                    allMatched = false
                    break
                }
                parsed.forEach { step ->
                    if (!step.targetPackage.isNullOrBlank()) activeAppPkg = step.targetPackage
                    if (!step.targetAppQuery.isNullOrBlank()) activeAppLabel = step.targetAppQuery
                    if (!step.contextOutputKey.isNullOrBlank()) lastArtifactKey = step.contextOutputKey
                    if (step.waitOperationKind != null) lastOpKind = step.waitOperationKind
                    if (!step.waitConditionText.isNullOrBlank()) lastConditionText = step.waitConditionText
                }
                accumulated.addAll(parsed)
            }
            if (allMatched && accumulated.isNotEmpty()) {
                val enriched = ensureImplicitLongOperationWaits(accumulated)
                val compact = deduplicateRedundantSteps(enriched)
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

        // 2. Single-intent rich command (WhatsApp/SMS message, App+Search, Call, URL, Settings, Tap, Scroll, Wait/Download/Install/Upload)
        val directSteps = parseSingleCommandToSteps(
            clean = normalized,
            installedApps = installedApps,
            nowMs = nowMs,
            timeZone = timeZone,
        )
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

        if (isGreetingOrPureChat(trimmed)) {
            return false
        }
        if (containsExplicitActionCue(lower)) return true

        val hasHindiActionVerb = Regex(
            """\b(?:kholo|khol|khol\s+do|khol\s*ke|kholkar|bhejo|bhej|bhej\s+do|send\s+karo|search\s+kar(?:o|\s+do|\s+dena)?|chalao|chala\s+d[eo]|laga\s+do|dekho|nikalo|dabao|likho|open\s+kar(?:na|o|do)?|check\s+kar(?:na|o|do)?|batana|bata\s+do|remind\s+karna)\b""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(lower)
        if (hasHindiActionVerb) return true

        return installedApps.any { app ->
            val label = app.label.trim().lowercase(Locale.US)
            label.length >= 3 && Regex("""\b${Regex.escape(label)}\b""").containsMatchIn(lower)
        }
    }

    /**
     * Hybrid NLP router:
     * - Pure casual chat -> false (0ms overhead).
     * - Simple single-step direct actions ("Open YouTube", "Go back", "Scroll down", "Call Rahul")
     *   and clean scheduled time reminders ("Ek minute baad batana", "Teen baje pandrah minute par remind karna")
     *   -> false (instant <5ms local deterministic path).
     * - Complex, multi-action, colloquial Hindi/Hinglish, jumbled, conditional, or correction commands
     *   -> true (Gemini semantic intent understanding handles them FIRST; local parsing serves as offline fallback).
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

        // Clean pure time reminders ("Ek minute baad batana", "Teen baje pandrah minute par remind karna")
        // resolve instantaneously and accurately via local NaturalTimeParser.
        val pureTimeDirective = NaturalTimeParser.parseDirective(normalized)
        if (pureTimeDirective != null && pureTimeDirective.isReminderOnly) {
            return false
        }

        // Colloquial Hindi/Hinglish/correction/conditional cues benefit strongly from semantic NLU first.
        val hasColloquialOrComplexNluCue = Regex(
            """\b(?:bhai|yaar|bro|nahi\s+ruk|ruko|mat\s+bhej|sirf|chala\s+de|kar\s+dena|pehla|first\s+video|check\s+karna|jab\s+.+\s+tab|ho\s+jaye)\b""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(lower)
        if (hasColloquialOrComplexNluCue) return true

        // Multi-action / compound commands -> semantic NLU first!
        val hasCompoundConnector = strongSequenceSplitRegex.containsMatchIn(normalized) ||
            softConjunctionRegex.containsMatchIn(normalized) ||
            Regex("""\b(?:then|than|after|next|uske\s+baad|phir|fir|aur)\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(lower)
        if (hasCompoundConnector) return true

        // Multiple distinct installed app names mentioned in one utterance -> semantic NLU first!
        val matchedAppsCount = installedApps
            .asSequence()
            .map { it.label.trim().lowercase(Locale.US) }
            .filter { it.length >= 3 }
            .distinct()
            .count { label -> Regex("""\b${Regex.escape(label)}\b""").containsMatchIn(lower) }
        if (matchedAppsCount >= 2) return true

        // Unmatched actionable freeform phrasing -> semantic NLU first!
        return classify(trimmed, installedApps) is CommandClassification.NormalChat
    }

    /**
     * Detects when a text/search typing payload is contaminated with trailing unrelated action commands
     * (e.g. `"anything and than open chrome and search anything"`).
     *
     * Callers MUST reject the contaminated typing payload and re-plan semantically from the original
     * user command via [FastAiCommandPlanner], using [ContaminatedPayloadDetection.fallbackTailSteps]
     * ONLY as an offline/timeout fallback.
     */
    fun detectContaminatedTypePayload(
        rawText: String,
        installedApps: List<InstalledAppInfo>,
    ): ContaminatedPayloadDetection? {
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
        val tailLooksLikeAction = tailSteps.isNotEmpty() ||
            leadingActionTriggerRegex.containsMatchIn(tailCommand) ||
            hindiPostVerbClauseRegex.containsMatchIn(tailCommand)
        if (!tailLooksLikeAction) return null

        return ContaminatedPayloadDetection(
            rawPayload = trimmed,
            cleanFirstText = firstText,
            trailingCommand = tailCommand,
            fallbackTailSteps = tailSteps,
            requiresSemanticReplan = true,
        )
    }

    /**
     * Backward-compatible offline/fallback helper built on [detectContaminatedTypePayload].
     */
    fun splitContaminatedTypeText(
        rawText: String,
        installedApps: List<InstalledAppInfo>,
    ): Pair<String, List<ExecutionStep>>? {
        val detection = detectContaminatedTypePayload(rawText, installedApps) ?: return null
        if (detection.fallbackTailSteps.isEmpty()) return null
        return detection.cleanFirstText to detection.fallbackTailSteps
    }

    /**
     * Detects mid-execution user corrections, cancellations of pending steps, or step additions
     * (e.g. `"Nahi ruk, Chrome nahi YouTube khol."`, `"Message mat bhej, sirf chat open kar."`,
     * `"Aur phir ..."`), enabling in-flight dynamic task graph updates without restarting or
     * repeating completed steps.
     */
    fun detectMidExecutionModification(
        rawInput: String,
        activeTask: PlannedStepTask?,
        installedApps: List<InstalledAppInfo> = emptyList(),
    ): MidExecutionModificationIntent {
        if (activeTask == null) return MidExecutionModificationIntent(MidExecutionModificationKind.NONE)
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return MidExecutionModificationIntent(MidExecutionModificationKind.NONE)
        val normalized = stripWakeAndPoliteness(normalizeDevanagariKeywords(trimmed))
        val lower = normalized.lowercase(Locale.US)

        // Pattern A: "Message mat bhej, sirf chat open kar." / "Don't send the message, just open chat"
        val cancelSendRegex = Regex(
            """\b(?:mat\s+bhej(?:o|na)?|send\s+mat\s+kar(?:o|na)?|don'?t\s+send|do\s+not\s+send|bhejna\s+mat)\b""",
            RegexOption.IGNORE_CASE,
        )
        if (cancelSendRegex.containsMatchIn(lower)) {
            return MidExecutionModificationIntent(
                kind = MidExecutionModificationKind.CANCEL_SEND_KEEP_CHAT,
                reason = "User requested keeping chat open without sending message",
            )
        }

        // Pattern B: "Nahi ruk, Chrome nahi YouTube khol." / "Not Chrome, open YouTube"
        val negReplaceMatch = Regex(
            """^(?:(?:nahi|no|wait|ruk|ruko|actually|arre)\s*[,.]?\s*)+(.+?)\s+(?:nahi|not)\s*[,.]?\s*(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(normalized)
            ?: Regex(
                """^(?:not\s+.+?\s*[,.]\s*)(.+)$""",
                RegexOption.IGNORE_CASE,
            ).matchEntire(normalized)
        if (negReplaceMatch != null) {
            val replacementClause = negReplaceMatch.groupValues.last().trim()
            val classified = classify(replacementClause, installedApps)
            if (classified is CommandClassification.ActionPlan && classified.task.steps.isNotEmpty()) {
                return MidExecutionModificationIntent(
                    kind = MidExecutionModificationKind.REPLACE_PENDING_PLAN,
                    replacementSteps = classified.task.steps,
                    reason = "User corrected target to: $replacementClause",
                )
            }
        }

        // Pattern C: "Aur phir ..." / "Also ..." / "And then ..." -> append to active task
        val appendPrefix = Regex(
            """^(?:aur\s+phir|aur\s+uske\s+baad|uske\s+baad|and\s+then|and\s+also|also|phir)\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(normalized)
        if (appendPrefix != null) {
            val tail = appendPrefix.groupValues[1].trim()
            val classified = classify(tail, installedApps)
            if (classified is CommandClassification.ActionPlan && classified.task.steps.isNotEmpty()) {
                return MidExecutionModificationIntent(
                    kind = MidExecutionModificationKind.APPEND_STEPS,
                    replacementSteps = classified.task.steps,
                    reason = "Appended follow-up steps: $tail",
                )
            }
        }

        return MidExecutionModificationIntent(MidExecutionModificationKind.NONE)
    }

    private fun parseLeadingOrPureTimePlan(
        clean: String,
        rawCommand: String,
        installedApps: List<InstalledAppInfo>,
        taskId: String,
        nowMs: Long,
        timeZone: java.util.TimeZone,
    ): CommandClassification.ActionPlan? {
        val lower = clean.lowercase(Locale.US)
        // Do NOT intercept combined workflows where an operation or operation-wait comes BEFORE the time wait
        // (e.g. "Download this video, wait until it is fully downloaded, and then wait until 3:15 PM...",
        //  "Wait until the video finishes rendering, and then tell me after another one minute.").
        val startsWithPriorAction = Regex(
            """^(?:download|install|upload|generate|create|open|find|search|research|record|render|monitor)\b""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(lower)
        val startsWithOperationWait = Regex(
            """^(?:keep\s+)?wait(?:ing)?\s+(?:for|until|till)\s+(?:the\s+|this\s+)?.*?(?:download|install|upload|render|generat|process|transfer|button|appear|disappear|finish|complete)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(lower)
        if (startsWithPriorAction || startsWithOperationWait) return null

        val directive = NaturalTimeParser.parseDirective(clean, nowMs, timeZone) ?: return null
        val steps = mutableListOf<ExecutionStep>()

        val waitTitle = if (directive.mode == TimeWaitMode.ABSOLUTE_CLOCK_TIME) {
            "Wait until ${directive.displayTimeLabel}"
        } else {
            "Wait ${directive.displayTimeLabel}"
        }
        steps.add(
            ExecutionStep(
                id = "s_wait_time",
                index = 1,
                title = waitTitle,
                actionKind = StepActionKind.WAIT_FOR_TIME,
                mode = StepExecutionMode.DIRECT,
                detail = if (directive.mode == TimeWaitMode.ABSOLUTE_CLOCK_TIME) {
                    "Scheduled via system clock for ${directive.displayTimeLabel}"
                } else {
                    "Timer scheduled for ${directive.displayTimeLabel}"
                },
                waitMs = directive.durationMs,
                timeWaitMode = directive.mode,
                targetEpochMs = directive.targetEpochMs,
                textPayload = directive.reminderMessage,
            )
        )

        if (directive.isReminderOnly) {
            steps.add(
                ExecutionStep(
                    id = "s_notify_time",
                    index = 2,
                    title = "Notify user: ${directive.reminderMessage}",
                    actionKind = StepActionKind.NOTIFY_USER,
                    mode = StepExecutionMode.DIRECT,
                    detail = directive.reminderMessage,
                    textPayload = directive.reminderMessage,
                )
            )
        } else if (directive.followUpCommand.isNotBlank()) {
            val followClassified = classify(
                rawInput = directive.followUpCommand,
                installedApps = installedApps,
                taskId = "${taskId}_follow",
                nowMs = directive.targetEpochMs,
                timeZone = timeZone,
            )
            if (followClassified is CommandClassification.ActionPlan) {
                steps.addAll(followClassified.task.steps)
            } else {
                steps.add(
                    ExecutionStep(
                        id = "s_notify_followup",
                        index = 2,
                        title = directive.followUpCommand.take(48),
                        actionKind = StepActionKind.NOTIFY_USER,
                        mode = StepExecutionMode.DIRECT,
                        detail = directive.followUpCommand,
                        textPayload = directive.followUpCommand,
                    )
                )
            }
        }

        val reindexed = reindexSteps(deduplicateRedundantSteps(steps))
        return CommandClassification.ActionPlan(
            PlannedStepTask(
                id = taskId,
                originalCommand = rawCommand,
                summaryTitle = buildTaskTitle(clean, reindexed),
                steps = reindexed,
                targetAppPackage = reindexed.firstOrNull { !it.targetPackage.isNullOrBlank() }?.targetPackage,
                targetAppLabel = reindexed.firstOrNull { !it.targetAppQuery.isNullOrBlank() }?.targetAppQuery,
            )
        )
    }

    private fun parseSingleCommandToSteps(
        clean: String,
        installedApps: List<InstalledAppInfo>,
        inheritedAppPkg: String? = null,
        inheritedAppLabel: String? = null,
        lastArtifactKey: String? = null,
        lastOperationKind: WaitOperationKind? = null,
        lastConditionText: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: java.util.TimeZone = java.util.TimeZone.getDefault(),
    ): List<ExecutionStep>? {
        val lower = clean.lowercase(Locale.US)

        // A. Direct plain-text WhatsApp / SMS messaging FIRST when no file/media/artifact keyword is present
        val hasMediaOrFileArtifact = listOf("image", "photo", "video", "pdf", "file", "document", "link", "location", "attachment", "zip", "resume")
            .any { lower.contains(it) }
        if (!hasMediaOrFileArtifact) {
            parseMessagingSteps(clean, installedApps)?.let { return it }
        }

        // 0. Intelligent Operation Waiting, Condition Waiting, Time Waiting, Notification, File Ops, Install, Generate, Share/Attach, Confirmation
        parseLongHorizonOrWaitingClause(
            clean = clean,
            installedApps = installedApps,
            inheritedAppPkg = inheritedAppPkg,
            inheritedAppLabel = inheritedAppLabel,
            lastArtifactKey = lastArtifactKey,
            lastOperationKind = lastOperationKind,
            lastConditionText = lastConditionText,
            nowMs = nowMs,
            timeZone = timeZone,
        )?.let { return it }

        // A2. Fallback messaging match
        parseMessagingSteps(clean, installedApps)?.let { return it }

        // B. Direct Phone Call ("Call Rahul", "Rahul ko call karo")
        parseCallSteps(clean)?.let { return it }

        // C. Notification Panel / Quick Settings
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

        // D. Navigation Back / Home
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

        // E. Scroll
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

        // F. Open URL directly (ALWAYS redirect native-app domains like youtube.com/whatsapp.com to native app when installed!)
        val urlFound = urlRegex.find(clean)?.value
        if (urlFound != null && (lower.contains("open") || lower.contains("kholo") || lower.contains("khol") || lower.contains("go to") || lower.contains("visit") || !lower.contains("search"))) {
            val normalizedUrl = if (urlFound.startsWith("http://", ignoreCase = true) || urlFound.startsWith("https://", ignoreCase = true)) {
                urlFound
            } else {
                "https://$urlFound"
            }
            val explicitApp = extractExplicitAppInUrlCommand(clean)
            val domainMatch = matchUrlToNativeApp(normalizedUrl)
            if (domainMatch != null) {
                val resolvedNative = resolveInstalledApp(domainMatch.appName, installedApps)
                    ?: domainMatch.candidatePackages.firstNotNullOfOrNull { resolveInstalledApp(it, installedApps) }
                if (resolvedNative != null) {
                    val searchQuery = domainMatch.extractedSearchQuery
                    if (!searchQuery.isNullOrBlank()) {
                        return buildSearchActionSteps(
                            appQuery = resolvedNative.label,
                            resolvedApp = resolvedNative,
                            query = searchQuery,
                            includeOpenAppStep = false,
                        )
                    }
                    if (domainMatch.isHomeOrGenericUrl) {
                        return listOf(
                            ExecutionStep(
                                id = "s_open_native_from_url",
                                index = 1,
                                title = "Open ${resolvedNative.label}",
                                actionKind = StepActionKind.OPEN_APP,
                                mode = StepExecutionMode.DIRECT,
                                detail = "Use installed native app instead of Chrome URL",
                                targetAppQuery = resolvedNative.label,
                                targetPackage = resolvedNative.packageName,
                            )
                        )
                    }
                    return listOf(
                        ExecutionStep(
                            id = "s_open_native_deeplink",
                            index = 1,
                            title = "Open in ${resolvedNative.label}",
                            actionKind = StepActionKind.OPEN_URL,
                            mode = StepExecutionMode.DIRECT,
                            targetAppQuery = resolvedNative.label,
                            targetPackage = resolvedNative.packageName,
                            url = normalizedUrl,
                        )
                    )
                }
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

        // G. Open App + Search / Search inside App (Native app ALWAYS uses native app, NEVER Chrome!)
        parseAppSearchSteps(clean, installedApps)?.let { return it }

        // H. Open App directly ("WhatsApp kholo", "Open YouTube", "Launch Settings")
        parseOpenAppSteps(clean, installedApps)?.let { return it }

        // I. Explicit in-app Search when an app was already opened in an earlier clause
        if (inheritedAppPkg != null || !inheritedAppLabel.isNullOrBlank()) {
            val cleanedClause = clean.replace(Regex("""^(?:usme|isme|usmein|ismein|there|inside(?:\s+it)?)\s+""", RegexOption.IGNORE_CASE), "").trim()
            val searchOnly = Regex("""^(?:please\s+)?(?:search|find)\s+(?:karo\s+|kar\s+do\s+|kar\s+dena\s+|kar\s+)?(?:for\s+)?(.+)$""", RegexOption.IGNORE_CASE).matchEntire(cleanedClause)
                ?: Regex("""^(.+?)\s+(?:search|find|dhoondh|dhundh)\s+(?:karo|kar\s+do|kar\s+dena|kar)$""", RegexOption.IGNORE_CASE).matchEntire(cleanedClause)
            if (searchOnly != null) {
                val query = searchOnly.groupValues[1].trim().trimEnd('.', '!')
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

        // I2. Hinglish colloquial "pehla video chala de" / "play first video" / "Wi-Fi check karna" / "sirf chat open kar"
        val playFirstMatch = Regex(
            """^(?:(?:pehla|first)\s+(video|result|song|item)|play\s+(?:the\s+)?first\s+(video|result|song))(?:\s+(?:chala\s+d[eo]|chalao|play\s+kar(?:o|do)?|khol(?:o|\s+do)?))?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (playFirstMatch != null) {
            val itemKind = playFirstMatch.groupValues[1].ifBlank { playFirstMatch.groupValues[2] }.ifBlank { "video" }
            return listOf(
                ExecutionStep(
                    id = "s_play_first",
                    index = 1,
                    title = "Play first $itemKind",
                    actionKind = StepActionKind.TAP_ELEMENT,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    detail = "Select first visible $itemKind result",
                    targetElementQuery = "first $itemKind",
                    targetPackage = inheritedAppPkg,
                )
            )
        }

        val checkSettingMatch = Regex(
            """^([A-Za-z0-9\-\s]{2,28}?)\s+check\s+(?:karna|karo|kar\s+do|kar\s+lo|kar)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (checkSettingMatch != null) {
            val target = checkSettingMatch.groupValues[1].trim()
            if (target.isNotEmpty()) {
                return listOf(
                    ExecutionStep(
                        id = "s_check_ui",
                        index = 1,
                        title = "Check $target",
                        actionKind = StepActionKind.TAP_ELEMENT,
                        mode = StepExecutionMode.ACCESSIBILITY_UI,
                        detail = "Open/inspect $target",
                        targetElementQuery = target,
                        targetPackage = inheritedAppPkg,
                    )
                )
            }
        }

        // J. Direct UI Tap / Click (resolves pronoun "it" to previously waited condition target if present!)
        val clickMatch = Regex("""^(?:please\s+)?(?:tap|click|press|select)\s+(?:on\s+)?(?:the\s+)?(.+)$""", RegexOption.IGNORE_CASE).matchEntire(clean)
            ?: Regex("""^(.+?)\s+(?:par\s+)?(?:tap|click|dabao|daba\s+do|press)\s*(?:karo|kar\s+do)?$""", RegexOption.IGNORE_CASE).matchEntire(clean)
        if (clickMatch != null) {
            val rawTarget = clickMatch.groupValues[1].trim().trim('.', '!', '"', '\'')
            val target = if (rawTarget.equals("it", ignoreCase = true) && !lastConditionText.isNullOrBlank()) {
                lastConditionText
            } else {
                rawTarget
            }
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

        // K. Direct Type Text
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

    private fun parseLongHorizonOrWaitingClause(
        clean: String,
        installedApps: List<InstalledAppInfo>,
        inheritedAppPkg: String?,
        inheritedAppLabel: String?,
        lastArtifactKey: String?,
        lastOperationKind: WaitOperationKind?,
        lastConditionText: String?,
        nowMs: Long,
        timeZone: java.util.TimeZone,
    ): List<ExecutionStep>? {
        val lower = clean.lowercase(Locale.US)

        // 0. Hinglish event/condition waiting ("Jab download complete ho jaye tab open karna",
        //    "Jab YouTube video load ho jaye tab next step karna")
        val jabTabMatch = Regex(
            """^jab\s+(.+?)\s+(?:ho\s+jaye|complete\s+ho\s+jaye|khatam\s+ho\s+jaye|finish\s+ho\s+jaye|load\s+ho\s+jaye|ready\s+ho\s+jaye)\s+tab\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (jabTabMatch != null) {
            val condSubject = jabTabMatch.groupValues[1].trim()
            val afterAction = jabTabMatch.groupValues[2].trim()
            val fullCondLower = clean.lowercase(Locale.US)
            val isDownloadOrOp = fullCondLower.contains("download") ||
                fullCondLower.contains("install") ||
                fullCondLower.contains("upload") ||
                fullCondLower.contains("render") ||
                fullCondLower.contains("generat")
            val waitStep = if (isDownloadOrOp) {
                val opKind = inferOperationKind(condSubject, lastOperationKind)
                ExecutionStep(
                    id = "s_wait_jab_op",
                    index = 1,
                    title = "Wait for ${opKind.name.lowercase(Locale.US).replace('_', ' ')}",
                    actionKind = StepActionKind.WAIT_FOR_OPERATION,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    detail = "Event-first wait until $condSubject completes",
                    waitOperationKind = opKind,
                    textPayload = condSubject,
                    targetPackage = inheritedAppPkg,
                    contextOutputKey = preserveSpecificArtifactKey(lastArtifactKey, opKind),
                )
            } else {
                val targetAppPkg = when {
                    fullCondLower.contains("youtube") -> resolveInstalledApp("YouTube", installedApps)?.packageName ?: "com.google.android.youtube"
                    else -> inheritedAppPkg
                }
                ExecutionStep(
                    id = "s_wait_jab_cond",
                    index = 1,
                    title = "Wait until $condSubject is ready",
                    actionKind = StepActionKind.WAIT_FOR_CONDITION,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    detail = "Event-first screen condition wait",
                    waitOperationKind = WaitOperationKind.UI_CONDITION,
                    waitConditionText = condSubject,
                    targetElementQuery = condSubject,
                    targetPackage = targetAppPkg,
                    contextOutputKey = "matched_ui_condition",
                )
            }
            val followSteps = when {
                afterAction.lowercase(Locale.US).startsWith("open") -> listOf(
                    ExecutionStep(
                        id = "s_open_after_wait",
                        index = 2,
                        title = "Open completed file",
                        actionKind = StepActionKind.TAP_ELEMENT,
                        mode = StepExecutionMode.ACCESSIBILITY_UI,
                        targetElementQuery = "Open",
                        contextInputKey = waitStep.contextOutputKey,
                        dependencies = listOf(waitStep.id),
                    )
                )
                afterAction.lowercase(Locale.US).contains("next step") -> listOf(
                    ExecutionStep(
                        id = "s_notify_next_step",
                        index = 2,
                        title = "Proceed to next step",
                        actionKind = StepActionKind.NOTIFY_USER,
                        mode = StepExecutionMode.DIRECT,
                        textPayload = "Condition ready ($condSubject) — proceeding to next step",
                        contextInputKey = waitStep.contextOutputKey,
                        dependencies = listOf(waitStep.id),
                    )
                )
                else -> parseSingleCommandToSteps(
                    clean = afterAction,
                    installedApps = installedApps,
                    inheritedAppPkg = inheritedAppPkg,
                    inheritedAppLabel = inheritedAppLabel,
                    lastArtifactKey = waitStep.contextOutputKey,
                    lastOperationKind = waitStep.waitOperationKind,
                    lastConditionText = condSubject,
                    nowMs = nowMs,
                    timeZone = timeZone,
                ) ?: listOf(
                    ExecutionStep(
                        id = "s_notify_after_jab",
                        index = 2,
                        title = afterAction.take(40),
                        actionKind = StepActionKind.NOTIFY_USER,
                        mode = StepExecutionMode.DIRECT,
                        textPayload = afterAction,
                        dependencies = listOf(waitStep.id),
                    )
                )
            }
            return listOf(waitStep) + followSteps
        }

        // 1. Wait until specific clock time or relative timer inside a multi-step chain
        //    e.g. "wait until 3:15 PM before sending it to Rahul on WhatsApp", "tell me after another one minute"
        val isTimeWaitClause = (
            Regex("""^(?:wait\s+(?:for|until|till)|after(?:\s+another)?|(?:tell|remind|notify|alert|inform)\s+me\s+(?:after|in|at|when))\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(clean)
            ) && (
            NaturalTimeParser.parseAbsoluteTime(clean, nowMs, timeZone) != null ||
                NaturalTimeParser.parseRelativeDurationMs(clean) != null
            )
        if (isTimeWaitClause) {
            val directive = NaturalTimeParser.parseDirective(clean, nowMs, timeZone)
            if (directive != null) {
                val out = mutableListOf<ExecutionStep>()
                out.add(
                    ExecutionStep(
                        id = "s_wait_time",
                        index = 1,
                        title = if (directive.mode == TimeWaitMode.ABSOLUTE_CLOCK_TIME) {
                            "Wait until ${directive.displayTimeLabel}"
                        } else {
                            "Wait ${directive.displayTimeLabel}"
                        },
                        actionKind = StepActionKind.WAIT_FOR_TIME,
                        mode = StepExecutionMode.DIRECT,
                        detail = if (directive.mode == TimeWaitMode.ABSOLUTE_CLOCK_TIME) {
                            "Preserved target time: ${directive.displayTimeLabel}"
                        } else {
                            "Fresh ${directive.displayTimeLabel} timer (starts after prior step completes)"
                        },
                        waitMs = directive.durationMs,
                        timeWaitMode = directive.mode,
                        // For relative timers inside a chain, targetEpochMs = 0 so it starts ONLY when this step begins!
                        // For absolute clock times ("wait until 3:15 PM"), preserve targetEpochMs so if download finishes after 3:15 PM we proceed immediately!
                        targetEpochMs = if (directive.mode == TimeWaitMode.ABSOLUTE_CLOCK_TIME) directive.targetEpochMs else 0L,
                        textPayload = directive.reminderMessage,
                        contextInputKey = lastArtifactKey,
                    )
                )
                if (directive.isReminderOnly) {
                    out.add(
                        ExecutionStep(
                            id = "s_notify_time",
                            index = 2,
                            title = "Notify user",
                            actionKind = StepActionKind.NOTIFY_USER,
                            mode = StepExecutionMode.DIRECT,
                            textPayload = directive.reminderMessage,
                        )
                    )
                } else if (directive.followUpCommand.isNotBlank()) {
                    parseSingleCommandToSteps(
                        clean = directive.followUpCommand,
                        installedApps = installedApps,
                        inheritedAppPkg = inheritedAppPkg,
                        inheritedAppLabel = inheritedAppLabel,
                        lastArtifactKey = lastArtifactKey,
                        lastOperationKind = lastOperationKind,
                        nowMs = directive.targetEpochMs,
                        timeZone = timeZone,
                    )?.let { out.addAll(it) }
                }
                return out
            }
        }

        // 2. Explicit UI Condition Wait ("keep waiting until the website displays the Download button",
        //    "wait until loading indicator disappears", "wait until 100% is reached")
        val disappearMatch = Regex(
            """^(?:keep\s+)?wait(?:ing)?\s+(?:until|till|for)\s+(?:the\s+)?(.+?)\s+(?:disappears?|goes?\s+away|finishes?\s+loading|stops?\s+loading)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (disappearMatch != null) {
            val target = disappearMatch.groupValues[1].trim()
            return listOf(
                ExecutionStep(
                    id = "s_wait_disappear",
                    index = 1,
                    title = "Wait until $target disappears",
                    actionKind = StepActionKind.WAIT_FOR_CONDITION,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    detail = "Monitor screen using Waiting Operation Interval",
                    waitOperationKind = WaitOperationKind.UI_CONDITION,
                    waitDisappearText = target,
                    targetPackage = inheritedAppPkg,
                )
            )
        }

        val percentWaitMatch = Regex(
            """^(?:keep\s+)?wait(?:ing)?\s+(?:until|till)\s+(?:.*?)(\d{1,3})\s*%.*$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (percentWaitMatch != null) {
            val pct = percentWaitMatch.groupValues[1].toIntOrNull()?.coerceIn(1, 100) ?: 100
            return listOf(
                ExecutionStep(
                    id = "s_wait_pct",
                    index = 1,
                    title = "Wait until $pct% reached",
                    actionKind = StepActionKind.WAIT_FOR_CONDITION,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    waitOperationKind = WaitOperationKind.UI_CONDITION,
                    waitTargetPercentage = pct,
                    targetPackage = inheritedAppPkg,
                )
            )
        }

        val uiAppearMatch = Regex(
            """^(?:keep\s+)?wait(?:ing)?\s+(?:until|till)\s+(?:the\s+)?(?:(?:website|page|screen|app)\s+)?(?:displays?|shows?|has)\s+(?:the\s+)?(.+?)(?:\s+button)?(?:\s+on\s+(?:the\s+)?(?:screen|page|website|app))?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
            ?: Regex(
                """^(?:keep\s+)?wait(?:ing)?\s+(?:until|till)\s+(?:the\s+)?(.+?)\s+(?:button\s+)?(?:appears?|is\s+visible|is\s+displayed|opens?)(?:\s+on\s+(?:the\s+)?(?:screen|page|website|app))?$""",
                RegexOption.IGNORE_CASE,
            ).matchEntire(clean)
        if (uiAppearMatch != null && !lower.contains("download finishes") && !lower.contains("generation finishes") &&
            !lower.contains("rendering finishes") && !lower.contains("installation completes") && !lower.contains("upload")
        ) {
            val condTarget = uiAppearMatch.groupValues[1].trim().trim('"', '\'')
            if (condTarget.isNotEmpty()) {
                return listOf(
                    ExecutionStep(
                        id = "s_wait_cond",
                        index = 1,
                        title = "Wait until \"$condTarget\" appears",
                        actionKind = StepActionKind.WAIT_FOR_CONDITION,
                        mode = StepExecutionMode.ACCESSIBILITY_UI,
                        detail = "Monitor condition using Waiting Operation Interval",
                        waitOperationKind = WaitOperationKind.UI_CONDITION,
                        waitConditionText = condTarget,
                        targetElementQuery = condTarget,
                        targetPackage = inheritedAppPkg,
                        contextOutputKey = "matched_ui_condition",
                    )
                )
            }
        }

        // 3. Explicit Operation Completion Wait ("wait until generation finishes", "wait until the download finishes",
        //    "monitor the download using the waiting operation interval until fully complete",
        //    "tell me when it is ready", "notify me when the image is ready")
        val isNotifyOnCompletion = Regex(
            """^(?:tell\s+me|notify\s+me|inform\s+me|alert\s+me|let\s+me\s+know|confirm)\s+(?:when|once)\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (isNotifyOnCompletion != null) {
            val subject = isNotifyOnCompletion.groupValues[1].trim()
            if (subject.equals("it is ready", ignoreCase = true) || subject.equals("uploaded", ignoreCase = true) ||
                subject.equals("done", ignoreCase = true) || subject.equals("complete", ignoreCase = true) ||
                subject.equals("completed", ignoreCase = true)
            ) {
                return listOf(
                    ExecutionStep(
                        id = "s_notify_done",
                        index = 1,
                        title = "Notify user on completion",
                        actionKind = StepActionKind.NOTIFY_USER,
                        mode = StepExecutionMode.DIRECT,
                        textPayload = "Completed: $subject",
                        contextInputKey = lastArtifactKey,
                    )
                )
            }
            val inferredKind = inferOperationKind(subject, lastOperationKind)
            val outKey = preserveSpecificArtifactKey(lastArtifactKey, inferredKind)
            return listOf(
                ExecutionStep(
                    id = "s_wait_op",
                    index = 1,
                    title = "Wait for ${inferredKind.name.lowercase(Locale.US).replace('_', ' ')}",
                    actionKind = StepActionKind.WAIT_FOR_OPERATION,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    detail = "Monitor progress using Waiting Operation Interval & verify completion",
                    waitOperationKind = inferredKind,
                    textPayload = subject,
                    targetPackage = inheritedAppPkg,
                    contextOutputKey = outKey,
                ),
                ExecutionStep(
                    id = "s_notify_done",
                    index = 2,
                    title = "Notify user on completion",
                    actionKind = StepActionKind.NOTIFY_USER,
                    mode = StepExecutionMode.DIRECT,
                    textPayload = "Completed: $subject",
                    contextInputKey = outKey,
                ),
            )
        }

        if (Regex("""^(?:(?:keep\s+)?wait(?:ing)?\s+(?:for|until|till)|monitor\s+(?:the\s+)?(?:download|upload|install|render|generation|transfer|progress))\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val inferredKind = inferOperationKind(clean, lastOperationKind)
            val minFiles = if (lower.contains("all downloads") || lower.contains("all 3") || lower.contains("three")) 3 else 1
            val outKey = preserveSpecificArtifactKey(lastArtifactKey, inferredKind)
            return listOf(
                ExecutionStep(
                    id = "s_wait_op",
                    index = 1,
                    title = "Wait for ${inferredKind.name.lowercase(Locale.US).replace('_', ' ')}",
                    actionKind = StepActionKind.WAIT_FOR_OPERATION,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    detail = "Monitor progress using Waiting Operation Interval & verify output",
                    waitOperationKind = inferredKind,
                    textPayload = clean,
                    targetPackage = inheritedAppPkg,
                    waitTargetPercentage = if (minFiles > 1) minFiles else null,
                    contextOutputKey = outKey,
                )
            )
        }

        // 4. Consequential Confirmation Gate ("ask for my confirmation before final submission",
        //    "ask me before publishing", "publish it after my confirmation", "complete the submission")
        if (lower.contains("after my confirmation") || lower.contains("with my confirmation") ||
            lower.contains("ask for my confirmation") || lower.contains("ask me before") ||
            lower.contains("ask before") || lower.contains("confirm before") ||
            lower.contains("complete the submission") || lower.contains("submit the form")
        ) {
            val actionLabel = clean
                .replace(Regex("""^(?:ask\s+(?:me\s+)?(?:for\s+my\s+confirmation\s+)?before\s+)""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s+(?:after|with)\s+my\s+confirmation""", RegexOption.IGNORE_CASE), "")
                .trim()
            return listOf(
                ExecutionStep(
                    id = "s_confirm_gate",
                    index = 1,
                    title = "Confirm: ${actionLabel.ifBlank { "Final action" }}",
                    actionKind = StepActionKind.USER_CONFIRMATION_GATE,
                    mode = StepExecutionMode.DIRECT,
                    detail = "Request explicit user confirmation before consequential action",
                    textPayload = actionLabel.ifBlank { clean },
                    requiresConfirmation = true,
                    targetPackage = inheritedAppPkg,
                ),
                ExecutionStep(
                    id = "s_exec_confirmed",
                    index = 2,
                    title = actionLabel.ifBlank { "Submit" },
                    actionKind = StepActionKind.TAP_ELEMENT,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    targetElementQuery = if (lower.contains("publish") || lower.contains("post")) "Share" else "Submit",
                    targetPackage = inheritedAppPkg,
                    contextInputKey = lastArtifactKey,
                ),
            )
        }

        // 5. AI Image / Video Generation / Research / Caption / Summarization / Formatting
        val genMatch = Regex(
            """^(?:(?:use|ask)\s+([A-Za-z0-9\s]+?)\s+to\s+)?(generate|create|research|prepare|summarize|format|draft)\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (genMatch != null && !lower.contains("folder")) {
            val explicitApp = genMatch.groupValues[1].trim().takeUnless { it.equals("it", ignoreCase = true) }.orEmpty()
            val verb = genMatch.groupValues[2].lowercase(Locale.US)
            val topic = genMatch.groupValues[3].trim()
            val isVideo = lower.contains("video") || lower.contains("promotional")
            val isImage = lower.contains("image") || lower.contains("picture") || lower.contains("photo")
            val isDoc = lower.contains("document") || lower.contains("report") || lower.contains("results into a document")
            val isPost = lower.contains("post")
            val isCaption = lower.contains("caption")

            if (isDoc) {
                return listOf(
                    ExecutionStep(
                        id = "s_create_doc",
                        index = 1,
                        title = "Create document: ${topic.take(36)}",
                        actionKind = StepActionKind.FILE_OPERATION,
                        mode = StepExecutionMode.DIRECT,
                        fileAction = "create",
                        fileSourcePath = "lava_research_document.docx",
                        textPayload = topic,
                        contextInputKey = lastArtifactKey,
                        contextOutputKey = "created_document",
                    )
                )
            }
            if (isPost) {
                return listOf(
                    ExecutionStep(
                        id = "s_prepare_post",
                        index = 1,
                        title = "Prepare post with image & caption",
                        actionKind = StepActionKind.SHARE_OR_ATTACH_CONTENT,
                        mode = StepExecutionMode.ACCESSIBILITY_UI,
                        targetAppQuery = inheritedAppLabel ?: "Instagram",
                        targetPackage = inheritedAppPkg ?: resolveInstalledApp("Instagram", installedApps)?.packageName,
                        textPayload = topic,
                        contextInputKey = lastArtifactKey ?: "generated_image",
                        contextOutputKey = "prepared_post",
                    )
                )
            }

            val appName = explicitApp.ifBlank {
                when {
                    lower.contains("in gemini") || lower.contains("using gemini") -> "Gemini"
                    lower.contains("in chrome") || lower.contains("using chrome") -> "Chrome"
                    inheritedAppLabel != null -> inheritedAppLabel
                    else -> "Gemini"
                }
            }
            val resolved = resolveInstalledApp(appName, installedApps)
            val steps = mutableListOf<ExecutionStep>()
            if (explicitApp.isNotBlank() || lower.contains("in gemini") || lower.contains("using gemini") || lower.contains("in chrome")) {
                steps.add(
                    ExecutionStep(
                        id = "s_open_gen_app",
                        index = 1,
                        title = "Open ${resolved?.label ?: appName}",
                        actionKind = StepActionKind.OPEN_APP,
                        mode = StepExecutionMode.DIRECT,
                        targetAppQuery = resolved?.label ?: appName,
                        targetPackage = resolved?.packageName,
                    )
                )
            }
            val opKind = when {
                isVideo -> WaitOperationKind.VIDEO_RENDERING
                isImage -> WaitOperationKind.AI_IMAGE_GENERATION
                else -> WaitOperationKind.CLOUD_PROCESSING
            }
            val outputKey = when {
                isVideo -> "rendered_video"
                isImage -> "generated_image"
                isCaption -> "prepared_caption"
                else -> "research_notes"
            }
            steps.add(
                ExecutionStep(
                    id = "s_gen_prompt",
                    index = steps.size + 1,
                    title = "${verb.replaceFirstChar { it.uppercase() }} ${topic.take(36)}",
                    actionKind = StepActionKind.TYPE_TEXT,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    targetAppQuery = resolved?.label ?: appName,
                    targetPackage = resolved?.packageName ?: inheritedAppPkg,
                    textPayload = "$verb $topic",
                    waitOperationKind = opKind,
                    contextOutputKey = outputKey,
                )
            )
            return steps
        }

        // 6. Download file / APK / PDF / video / image / multiple documents
        if (Regex("""^(?:please\s+)?download\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val isApk = lower.contains("apk")
            val isMultiple = lower.contains("three") || lower.contains("multiple") || lower.contains("documents") ||
                Regex("""\b[2-9]\s+files?\b""").containsMatchIn(lower)
            val isLarge = lower.contains("large")
            val opKind = when {
                isApk -> WaitOperationKind.APK_DOWNLOAD
                isLarge -> WaitOperationKind.FILE_DOWNLOAD
                else -> WaitOperationKind.FILE_DOWNLOAD
            }
            val hint = when {
                isApk -> ".apk"
                lower.contains("pdf") || lastArtifactKey == "downloaded_pdf" -> ".pdf"
                lower.contains("video") -> ".mp4"
                lower.contains("image") || lower.contains("photo") -> ".png"
                else -> ""
            }
            val outputKey = when {
                isApk -> "downloaded_apk"
                lower.contains("pdf") || lastArtifactKey == "downloaded_pdf" -> "downloaded_pdf"
                lower.contains("video") -> "downloaded_video"
                lower.contains("image") -> "generated_image"
                else -> "latest_download"
            }
            return listOf(
                ExecutionStep(
                    id = "s_start_download",
                    index = 1,
                    title = clean.replaceFirstChar { it.uppercase() }.take(44),
                    actionKind = StepActionKind.TAP_ELEMENT,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    targetElementQuery = "Download",
                    targetPackage = inheritedAppPkg,
                    textPayload = hint,
                    waitOperationKind = opKind,
                    waitTargetPercentage = if (isMultiple) 3 else null,
                    contextOutputKey = outputKey,
                )
            )
        }

        // 7. Install APK / Play Store App
        if (Regex("""^(?:please\s+)?install\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val isApk = lower.contains("apk") || lastArtifactKey == "downloaded_apk"
            val targetName = clean.replace(Regex("""^(?:please\s+)?install\s+(?:this\s+|the\s+)?""", RegexOption.IGNORE_CASE), "").trim()
            return listOf(
                ExecutionStep(
                    id = "s_install",
                    index = 1,
                    title = if (isApk) "Install downloaded APK" else "Install $targetName",
                    actionKind = StepActionKind.INSTALL_APK,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    detail = "Launch installation & handle authorized install prompts",
                    targetElementQuery = "Install",
                    targetAppQuery = targetName.takeIf { !isApk && it.isNotBlank() },
                    targetPackage = inheritedAppPkg,
                    waitOperationKind = WaitOperationKind.APP_INSTALLATION,
                    contextInputKey = if (isApk) "downloaded_apk" else lastArtifactKey,
                    contextOutputKey = "installed_package",
                )
            )
        }

        // 8. Upload file / ZIP / document to Drive or website
        if (Regex("""^(?:please\s+)?upload\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val toDrive = lower.contains("drive")
            val driveApp = if (toDrive) resolveInstalledApp("Google Drive", installedApps) else null
            val steps = mutableListOf<ExecutionStep>()
            if (toDrive && inheritedAppPkg != driveApp?.packageName) {
                steps.add(
                    ExecutionStep(
                        id = "s_open_drive_upload",
                        index = 1,
                        title = "Open Google Drive",
                        actionKind = StepActionKind.OPEN_APP,
                        mode = StepExecutionMode.DIRECT,
                        targetAppQuery = driveApp?.label ?: "Google Drive",
                        targetPackage = driveApp?.packageName ?: "com.google.android.apps.docs",
                    )
                )
            }
            val inputKey = when {
                lower.contains("zip") -> "zip_archive"
                lower.contains("document") -> "created_document"
                else -> lastArtifactKey ?: "latest_download"
            }
            steps.add(
                ExecutionStep(
                    id = "s_upload_file",
                    index = steps.size + 1,
                    title = clean.replaceFirstChar { it.uppercase() }.take(44),
                    actionKind = StepActionKind.SHARE_OR_ATTACH_CONTENT,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    detail = "Attach/upload verified file",
                    targetAppQuery = driveApp?.label ?: inheritedAppLabel,
                    targetPackage = driveApp?.packageName ?: inheritedAppPkg,
                    targetElementQuery = "Upload",
                    waitOperationKind = WaitOperationKind.FILE_UPLOAD,
                    contextInputKey = inputKey,
                    contextOutputKey = "uploaded_file",
                )
            )
            return steps
        }

        // 9. File Management Operations (create folder, move, compress/zip, save, verify)
        if (Regex("""^(?:create|make)\s+(?:a\s+)?folder\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val folderName = clean
                .replace(Regex("""^(?:create|make)\s+(?:a\s+)?folder\s*(?:named|called)?\s*""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s+in\s+(?:files|storage|downloads|my\s+files)\s*$""", RegexOption.IGNORE_CASE), "")
                .trim().ifBlank { "Lava_Organized" }
            return listOf(
                ExecutionStep(
                    id = "s_mkdir",
                    index = 1,
                    title = "Create folder \"$folderName\"",
                    actionKind = StepActionKind.FILE_OPERATION,
                    mode = StepExecutionMode.DIRECT,
                    fileAction = "create_folder",
                    fileSourcePath = folderName,
                    contextOutputKey = "organized_folder",
                )
            )
        }
        if (Regex("""^move\s+.+\s+into\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            return listOf(
                ExecutionStep(
                    id = "s_move_files",
                    index = 1,
                    title = "Move downloaded files into folder",
                    actionKind = StepActionKind.FILE_OPERATION,
                    mode = StepExecutionMode.DIRECT,
                    fileAction = "move",
                    fileSourcePath = lastArtifactKey ?: "latest_download",
                    fileTargetPath = "organized_folder",
                    contextInputKey = lastArtifactKey,
                    contextOutputKey = "organized_folder",
                )
            )
        }
        if (Regex("""^(?:compress|zip)\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            return listOf(
                ExecutionStep(
                    id = "s_zip_folder",
                    index = 1,
                    title = "Compress folder into ZIP archive",
                    actionKind = StepActionKind.FILE_OPERATION,
                    mode = StepExecutionMode.DIRECT,
                    fileAction = "zip",
                    fileSourcePath = "organized_folder",
                    fileTargetPath = "organized_documents.zip",
                    contextInputKey = "organized_folder",
                    contextOutputKey = "zip_archive",
                )
            )
        }
        if (Regex("""^verify\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val key = when {
                lower.contains("drive") || lower.contains("available in drive") -> "uploaded_file"
                lower.contains("all files") || lower.contains("moved") -> "organized_folder"
                else -> lastArtifactKey ?: "latest_download"
            }
            return listOf(
                ExecutionStep(
                    id = "s_verify_file",
                    index = 1,
                    title = clean.replaceFirstChar { it.uppercase() }.take(44),
                    actionKind = StepActionKind.FILE_OPERATION,
                    mode = StepExecutionMode.DIRECT,
                    fileAction = "verify",
                    fileSourcePath = key,
                    contextInputKey = key,
                    contextOutputKey = key,
                )
            )
        }
        if (Regex("""^(?:save|organize)\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val isEditedImage = lower.contains("edited") || lower.contains("photo") ||
                (lower.contains("image") && lastArtifactKey == "original_photo") ||
                (lower == "save it" && lastArtifactKey == "original_photo")
            val isGeneratedImageSave = lower == "save it" && lastArtifactKey == "generated_image"
            val isDocSave = lower.contains("document") || lower.contains("as a doc") ||
                lastArtifactKey == "created_document" || lastArtifactKey == "research_notes"
            val outKey = when {
                isEditedImage -> "edited_image"
                isGeneratedImageSave -> "generated_image"
                else -> "created_document"
            }
            return listOf(
                ExecutionStep(
                    id = "s_save_output",
                    index = 1,
                    title = clean.replaceFirstChar { it.uppercase() }.take(44),
                    actionKind = if (isEditedImage || isGeneratedImageSave) StepActionKind.TAP_ELEMENT else StepActionKind.FILE_OPERATION,
                    mode = if (isEditedImage || isGeneratedImageSave) StepExecutionMode.ACCESSIBILITY_UI else StepExecutionMode.DIRECT,
                    targetElementQuery = if (isEditedImage || isGeneratedImageSave) "Save" else null,
                    fileAction = if (isEditedImage || isGeneratedImageSave) null else if (isDocSave) "create" else "save",
                    fileSourcePath = if (isEditedImage || isGeneratedImageSave) null else "lava_document.docx",
                    targetPackage = inheritedAppPkg,
                    contextInputKey = lastArtifactKey,
                    contextOutputKey = outKey,
                )
            )
        }

        // 10. Share / Obtain sharing link / Copy link / Attach / Email / Send artifact via WhatsApp or Email
        if (Regex("""^(?:obtain|copy|get|share)\s+.*(?:(?:share|sharing)\s+link|location\s+link|location)""", RegexOption.IGNORE_CASE)
                .containsMatchIn(clean) && !lower.contains("whatsapp") && !lower.contains(" to ")
        ) {
            val isLocation = lower.contains("location") || inheritedAppPkg == "com.google.android.apps.maps"
            return listOf(
                ExecutionStep(
                    id = "s_get_share_link",
                    index = 1,
                    title = if (isLocation) "Share location link" else "Copy sharing link",
                    actionKind = StepActionKind.SHARE_OR_ATTACH_CONTENT,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    targetElementQuery = "Share",
                    targetPackage = inheritedAppPkg,
                    contextOutputKey = if (isLocation) "maps_location_link" else "shared_link",
                )
            )
        }
        if (Regex("""^(?:share|attach|send|email|compose\s+(?:a\s+)?(?:new\s+)?email)\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean) &&
            (lower.contains("image") || lower.contains("photo") || lower.contains("video") || lower.contains("pdf") ||
                lower.contains("file") || lower.contains("document") || lower.contains("link") || lower.contains("location") ||
                lower.contains("email") || lower.contains("gmail") || lower.contains("attachment") || lower.contains("attached") ||
                lower.contains(" it") || lower.contains("summary"))
        ) {
            val isEmail = lower.contains("email") || lower.contains("gmail")
            val isWhatsApp = lower.contains("whatsapp") || (!isEmail && inheritedAppLabel.equals("WhatsApp", ignoreCase = true))
            val targetApp = when {
                isEmail -> resolveInstalledApp("Gmail", installedApps) ?: InstalledAppInfo("Gmail", "com.google.android.gm")
                isWhatsApp -> resolveInstalledApp("WhatsApp", installedApps) ?: InstalledAppInfo("WhatsApp", "com.whatsapp")
                else -> inheritedAppPkg?.let { InstalledAppInfo(inheritedAppLabel ?: it, it) }
            }
            val recipient = extractRecipientFromShareClause(clean)
            val inputKey = when {
                lower.contains("edited") -> "edited_image"
                lower.contains("image") || lower.contains("photo") -> "generated_image"
                lower.contains("video") -> "downloaded_video"
                lower.contains("pdf") -> "downloaded_pdf"
                lower.contains("document") -> "created_document"
                lower.contains("link") -> if (lastArtifactKey == "maps_location_link") "maps_location_link" else "shared_link"
                lower.contains("location") -> "maps_location_link"
                else -> lastArtifactKey ?: "latest_download"
            }
            return listOf(
                ExecutionStep(
                    id = "s_share_attach",
                    index = 1,
                    title = clean.replaceFirstChar { it.uppercase() }.take(48),
                    actionKind = StepActionKind.SHARE_OR_ATTACH_CONTENT,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    detail = "Deliver verified artifact ($inputKey)",
                    targetAppQuery = targetApp?.label,
                    targetPackage = targetApp?.packageName,
                    recipient = recipient,
                    textPayload = clean,
                    contextInputKey = inputKey,
                    contextOutputKey = if (lower.contains("attach")) inputKey else "delivered_artifact",
                )
            )
        }

        // 11. Generic UI workflow actions (open installed app, open details/top video, go to website, edit, copy/paste, fill out, onboarding, find/locate)
        if (Regex(
                """^(?:find|locate|collect|apply|edit|crop|paste|copy|fill\s+(?:in|out)|log\s*in|complete\s+.*(?:setup|onboarding)|open\s+(?:the\s+)?(?:installed\s+app|top\s+|its\s+|it\b|notes\s+or\s+google\s+docs)|go\s+to\s+(?:the\s+)?.*(?:website|page|site|link))\b""",
                RegexOption.IGNORE_CASE,
            ).containsMatchIn(clean)
        ) {
            val isOpenInstalled = lower.contains("installed app") || lower == "open it"
            val isPlayStore = lower.contains("play store")
            val isDrive = lower.contains("drive")
            val isMaps = lower.contains("maps")
            val isYouTube = lower.contains("youtube")
            val isContact = lower.contains("contact")
            val isPhoto = lower.contains("photo") || lower.contains("gallery")
            val isPdf = lower.contains(".pdf") || lower.contains(" pdf")
            val isEdit = lower.startsWith("edit") || lower.startsWith("crop") || lower.contains("brightness")

            if (isOpenInstalled && (lastArtifactKey == "installed_package" || lastOperationKind == WaitOperationKind.APP_INSTALLATION)) {
                return listOf(
                    ExecutionStep(
                        id = "s_open_installed",
                        index = 1,
                        title = "Open installed application",
                        actionKind = StepActionKind.OPEN_APP,
                        mode = StepExecutionMode.DIRECT,
                        detail = "Launch verified installed package",
                        contextInputKey = "installed_package",
                    )
                )
            }
            val inferredApp = when {
                isDrive -> resolveInstalledApp("Google Drive", installedApps) ?: InstalledAppInfo("Google Drive", "com.google.android.apps.docs")
                isMaps -> resolveInstalledApp("Google Maps", installedApps) ?: InstalledAppInfo("Google Maps", "com.google.android.apps.maps")
                isYouTube -> resolveInstalledApp("YouTube", installedApps) ?: InstalledAppInfo("YouTube", "com.google.android.youtube")
                isPlayStore -> resolveInstalledApp("Play Store", installedApps) ?: InstalledAppInfo("Play Store", "com.android.vending")
                isPhoto -> resolveInstalledApp("Gallery", installedApps) ?: InstalledAppInfo("Gallery", "com.google.android.apps.photos")
                else -> inheritedAppPkg?.let { InstalledAppInfo(inheritedAppLabel ?: it, it) }
            }
            val steps = mutableListOf<ExecutionStep>()
            if (inferredApp != null && inferredApp.packageName != inheritedAppPkg) {
                steps.add(
                    ExecutionStep(
                        id = "s_open_ctx_app",
                        index = 1,
                        title = "Open ${inferredApp.label}",
                        actionKind = StepActionKind.OPEN_APP,
                        mode = StepExecutionMode.DIRECT,
                        targetAppQuery = inferredApp.label,
                        targetPackage = inferredApp.packageName,
                    )
                )
            }
            steps.add(
                ExecutionStep(
                    id = "s_ctx_action",
                    index = steps.size + 1,
                    title = clean.replaceFirstChar { it.uppercase() }.take(48),
                    actionKind = if (isContact) StepActionKind.SEARCH_AND_OPEN_CHAT else StepActionKind.TAP_ELEMENT,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    targetAppQuery = inferredApp?.label ?: inheritedAppLabel,
                    targetPackage = inferredApp?.packageName ?: inheritedAppPkg,
                    targetElementQuery = clean,
                    recipient = if (isContact) clean else null,
                    textPayload = clean,
                    contextInputKey = lastArtifactKey,
                    contextOutputKey = when {
                        isEdit -> "edited_image"
                        isPhoto -> "original_photo"
                        isPdf -> "downloaded_pdf"
                        lower.contains("apk") -> "apk_listing"
                        lower.contains("place") || isMaps -> "maps_location_link"
                        lower.contains("video") && isYouTube -> "youtube_video"
                        else -> lastArtifactKey
                    },
                )
            )
            return steps
        }

        // 12. Pure notification clause inside a chain ("tell me", "notify me")
        if (lower in setOf("tell me", "notify me", "inform me", "alert me", "let me know", "batao", "bata dena")) {
            return listOf(
                ExecutionStep(
                    id = "s_notify_user",
                    index = 1,
                    title = "Notify user",
                    actionKind = StepActionKind.NOTIFY_USER,
                    mode = StepExecutionMode.DIRECT,
                    textPayload = "Task notification ready.",
                    contextInputKey = lastArtifactKey,
                )
            )
        }

        return null
    }

    private fun extractRecipientFromShareClause(clean: String): String? {
        val m = Regex(
            """\bto\s+([A-Za-z][A-Za-z0-9\s]{1,28}?)(?:\s+(?:on|in|via|using|with)\b|$)""",
            RegexOption.IGNORE_CASE,
        ).find(clean) ?: return null
        return m.groupValues[1].trim().trimEnd('.', ',').takeIf { it.isNotBlank() }
    }

    private fun preserveSpecificArtifactKey(lastArtifactKey: String?, kind: WaitOperationKind): String {
        if (kind == WaitOperationKind.FILE_DOWNLOAD && lastArtifactKey in setOf("downloaded_pdf", "downloaded_video", "downloaded_apk")) {
            return lastArtifactKey!!
        }
        return artifactKeyForOperation(kind)
    }

    private fun ensureImplicitLongOperationWaits(steps: List<ExecutionStep>): List<ExecutionStep> {
        val out = ArrayList<ExecutionStep>(steps.size + 2)
        for (i in steps.indices) {
            val cur = steps[i]
            out.add(cur)
            val next = steps.getOrNull(i + 1)
            val nextIsMatchingWait = next != null &&
                next.actionKind == StepActionKind.WAIT_FOR_OPERATION &&
                next.waitOperationKind == cur.waitOperationKind
            if (!nextIsMatchingWait && cur.actionKind != StepActionKind.WAIT_FOR_OPERATION) {
                when (cur.waitOperationKind) {
                    WaitOperationKind.AI_IMAGE_GENERATION,
                    WaitOperationKind.FILE_UPLOAD -> {
                        val opKind = cur.waitOperationKind
                        out.add(
                            ExecutionStep(
                                id = "s_auto_wait_${i}_${opKind.name.lowercase(Locale.US)}",
                                index = out.size + 1,
                                title = "Wait for ${opKind.name.lowercase(Locale.US).replace('_', ' ')}",
                                actionKind = StepActionKind.WAIT_FOR_OPERATION,
                                mode = StepExecutionMode.ACCESSIBILITY_UI,
                                detail = "Monitor using Waiting Operation Interval & verify output",
                                waitOperationKind = opKind,
                                targetPackage = cur.targetPackage,
                                contextOutputKey = cur.contextOutputKey ?: artifactKeyForOperation(opKind),
                            )
                        )
                    }
                    else -> Unit
                }
            }
        }
        return out
    }

    private fun inferOperationKind(text: String, previousKind: WaitOperationKind?): WaitOperationKind {
        val low = text.lowercase(Locale.US)
        return when {
            low.contains("install") -> WaitOperationKind.APP_INSTALLATION
            low.contains("apk") -> WaitOperationKind.APK_DOWNLOAD
            low.contains("upload") -> WaitOperationKind.FILE_UPLOAD
            low.contains("render") -> WaitOperationKind.VIDEO_RENDERING
            low.contains("video") && (low.contains("generat") || low.contains("creat") || low.contains("ready")) -> WaitOperationKind.AI_VIDEO_GENERATION
            low.contains("image") && (low.contains("generat") || low.contains("creat") || low.contains("ready")) -> WaitOperationKind.AI_IMAGE_GENERATION
            low.contains("download") -> if (previousKind == WaitOperationKind.APK_DOWNLOAD) WaitOperationKind.APK_DOWNLOAD else WaitOperationKind.FILE_DOWNLOAD
            low.contains("transfer") -> WaitOperationKind.LARGE_FILE_TRANSFER
            low.contains("document") && low.contains("generat") -> WaitOperationKind.DOCUMENT_GENERATION
            low.contains("research") || low.contains("cloud") -> WaitOperationKind.CLOUD_PROCESSING
            low.contains("data") && low.contains("process") -> WaitOperationKind.DATA_PROCESSING
            low.contains("generat") -> previousKind ?: WaitOperationKind.AI_IMAGE_GENERATION
            else -> previousKind ?: WaitOperationKind.CLOUD_PROCESSING
        }
    }

    private fun artifactKeyForOperation(kind: WaitOperationKind): String = when (kind) {
        WaitOperationKind.AI_IMAGE_GENERATION -> "generated_image"
        WaitOperationKind.AI_VIDEO_GENERATION, WaitOperationKind.VIDEO_RENDERING -> "rendered_video"
        WaitOperationKind.APK_DOWNLOAD -> "downloaded_apk"
        WaitOperationKind.APP_INSTALLATION -> "installed_package"
        WaitOperationKind.FILE_UPLOAD -> "uploaded_file"
        WaitOperationKind.DOCUMENT_GENERATION -> "created_document"
        else -> "latest_download"
    }

    private fun parseMessagingSteps(clean: String, installedApps: List<InstalledAppInfo>): List<ExecutionStep>? {
        // Pattern 1: "WhatsApp khol ke/kholo aur/par <Recipient> ko <Message> message bhej do / kar do"
        val waOpenAndSend = Regex(
            """^(?:open\s+)?(whatsapp|sms|messages?)\s+(?:khol\s*ke|kholkar|kholo\s+(?:aur|and|phir|then)?|open\s+kar\s*ke|open\s+karo\s+(?:aur|and)?|par|pe|mein|me)\s+(.+?)\s+ko\s+(.+?)\s+(?:(?:message|msg)\s+)?(?:bhejo|bhej\s+do|send\s+karo|send\s+kar\s+do|kar\s+do|likho)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (waOpenAndSend != null) {
            val app = waOpenAndSend.groupValues[1].trim()
            val recipient = cleanRecipient(waOpenAndSend.groupValues[2])
            val body = cleanMessageBody(
                waOpenAndSend.groupValues[3].replace(Regex("""\s+(?:message|msg)$""", RegexOption.IGNORE_CASE), "")
            )
            if (recipient.isNotEmpty()) {
                return buildMessagingStepChain(app, recipient, body, installedApps)
            }
        }

        // Pattern 2: "WhatsApp khol ke <Recipient> ko message bhej do: <Message>" or "<App> par <Recipient> ko message bhejo <Message>"
        val waOpenColon = Regex(
            """^(?:open\s+)?(whatsapp|sms|messages?)\s+(?:khol\s*ke|kholkar|kholo\s+(?:aur|and)?|par|pe|mein|me|and)\s+(?:(?:send\s+)?(?:a\s+)?(?:message|msg)\s+to\s+)?(.+?)(?:\s+ko\s+(?:message|msg)\s*(?:bhejo|bhej\s+do|kar\s+do|send\s+karo|likho)?)?(?:\s*[:\-]\s*|\s+saying\s+|\s+that\s+|\s+ki\s+)(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (waOpenColon != null) {
            val app = waOpenColon.groupValues[1].trim()
            val recipient = cleanRecipient(waOpenColon.groupValues[2])
            val body = cleanMessageBody(waOpenColon.groupValues[3])
            if (recipient.isNotEmpty() && body.isNotEmpty()) {
                return buildMessagingStepChain(app, recipient, body, installedApps)
            }
        }

        // Pattern 3: Hinglish "<Recipient> ko [WhatsApp/SMS par] message bhejo/kar do [: / space] <Body>"
        val hiSend = Regex(
            """^(.+?)\s+ko\s+(?:(whatsapp|sms|messages?)\s+(?:par|pe|mein|me)\s+)?(?:message|msg)\s+(?:bhejo|bhej\s+do|send\s+karo|send\s+kar\s+do|kar\s+do|likho)(?:\s*[:\-]\s*|\s+)(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiSend != null) {
            val recipient = cleanRecipient(hiSend.groupValues[1])
            val app = hiSend.groupValues[2].trim().ifBlank { "WhatsApp" }
            val body = cleanMessageBody(hiSend.groupValues[3])
            if (recipient.isNotEmpty() && body.isNotEmpty()) {
                return buildMessagingStepChain(app, recipient, body, installedApps)
            }
        }

        // Pattern 4: Hinglish "<Recipient> ko [WhatsApp par] <Body> message bhej do"
        val hiBodyFirst = Regex(
            """^(.+?)\s+ko\s+(?:(whatsapp|sms|messages?)\s+(?:par|pe|mein|me)\s+)?(.+?)\s+(?:message|msg)\s+(?:bhejo|bhej\s+do|send\s+karo|send\s+kar\s+do|kar\s+do)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiBodyFirst != null) {
            val recipient = cleanRecipient(hiBodyFirst.groupValues[1])
            val app = hiBodyFirst.groupValues[2].trim().ifBlank { "WhatsApp" }
            val body = cleanMessageBody(hiBodyFirst.groupValues[3])
            if (recipient.isNotEmpty() && body.isNotEmpty()) {
                return buildMessagingStepChain(app, recipient, body, installedApps)
            }
        }

        // Pattern 5: English "Open WhatsApp and send/message <Recipient> <Body>" or "Send WhatsApp message to <Recipient>: <Body>"
        val en1 = Regex(
            """^(?:(?:open|launch)\s+(whatsapp|sms|messages?)\s+(?:and|then)\s+)?(?:send|message|msg|text)\s+(?:a\s+)?(?:(whatsapp|sms)\s+)?(?:message\s+)?(?:to\s+)?(.+?)(?:\s+on\s+(whatsapp|sms))?(?:\s*[:\-]\s*|\s+saying\s+|\s+that\s+)(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (en1 != null) {
            val app = en1.groupValues[1].ifBlank { en1.groupValues[2] }.ifBlank { en1.groupValues[4] }.ifBlank { "WhatsApp" }
            val recipient = cleanRecipient(en1.groupValues[3])
            val body = cleanMessageBody(en1.groupValues[5])
            if (recipient.isNotEmpty() && body.isNotEmpty()) {
                return buildMessagingStepChain(app, recipient, body, installedApps)
            }
        }

        return null
    }

    private fun buildMessagingStepChain(
        appRaw: String,
        recipient: String,
        body: String,
        installedApps: List<InstalledAppInfo>,
    ): List<ExecutionStep> {
        val isSms = appRaw.equals("sms", ignoreCase = true) || appRaw.startsWith("message", ignoreCase = true)
        val appLabel = if (isSms) "Messages" else "WhatsApp"
        val resolvedPkg = if (isSms) {
            resolveInstalledApp("Messages", installedApps)?.packageName ?: "com.google.android.apps.messaging"
        } else {
            resolveInstalledApp("WhatsApp", installedApps)?.packageName ?: "com.whatsapp"
        }
        val cleanBody = body.ifBlank { "Hi" }

        // Direct-first minimal plan:
        // Step 1 tries opening the exact contact chat directly via Contacts + deep link (with message pre-filled).
        // If contact isn't in Contacts, StepExecutionEngine dynamically expands in-app search steps!
        // Step 2 automatically taps the Send button via Accessibility Service with ZERO confirmation popup.
        return listOf(
            ExecutionStep(
                id = "s_direct_chat",
                index = 1,
                title = "Open $appLabel chat with $recipient",
                actionKind = if (isSms) StepActionKind.DIRECT_SMS_CHAT else StepActionKind.DIRECT_WHATSAPP_CHAT,
                mode = StepExecutionMode.DIRECT,
                detail = "Direct contact lookup + pre-filled message",
                targetAppQuery = appLabel,
                targetPackage = resolvedPkg,
                recipient = recipient,
                textPayload = cleanBody,
            ),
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
            ),
        )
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
        // Hinglish already-open state + search: "(Mera) YouTube open/khula hai usme/isme <Query> search karo"
        val hiAlreadyOpenAndSearch = Regex(
            """^(?:(?:mera|my)\s+)?([A-Za-z0-9._\s]{2,32}?)\s+(?:app\s+)?(?:is\s+)?(?:already\s+)?(?:open|khula|chalu)\s*(?:hai|ho\s+gaya|h)?\s*[,;]?\s*(?:usme|usmein|isme|ismein|uspe|ispe|there|and|then)?\s*(.+?)\s+(?:search|find|dhoondh|dhundh)\s*(?:kar\s+dena|kar\s+do|karo|kar)?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiAlreadyOpenAndSearch != null) {
            val app = cleanAppNameQuery(hiAlreadyOpenAndSearch.groupValues[1])
            val query = hiAlreadyOpenAndSearch.groupValues[2].trim().trimEnd('.', '!')
            if (!containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolveInstalledApp(app, installedApps), query, includeOpenAppStep = false)
            }
        }

        // English already-open state + search: "YouTube is (already) open, search <Query>"
        val enAlreadyOpenAndSearch = Regex(
            """^(?:my\s+)?([A-Za-z0-9._\s]{2,32}?)\s+(?:app\s+)?is\s+(?:already\s+)?open\s*[,;]?\s*(?:and\s+|then\s+|there\s+)?(?:please\s+)?(?:search|find)\s+(?:for\s+)?(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (enAlreadyOpenAndSearch != null) {
            val app = cleanAppNameQuery(enAlreadyOpenAndSearch.groupValues[1])
            val query = enAlreadyOpenAndSearch.groupValues[2].trim().trimEnd('.', '!')
            if (!containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolveInstalledApp(app, installedApps), query, includeOpenAppStep = false)
            }
        }

        // Hinglish multi-clause: "<App> khol ke/khol do/khol bhai/kholo/khol/open karo aur <Query> search karo/kar/kar dena"
        val hiOpenAndSearch = Regex(
            """^([A-Za-z0-9._\s]{2,32}?)\s+(?:khol\s*ke|khol\s+do|kholkar|khol\s+(?:bhai|yaar)|kholo|khol|open\s+kar(?:o|na|do)?|chalu\s+karo)\s+(?:(?:aur|and|phir|fir|then)\s+)?(.+?)\s+(?:search|find|dhoondh|dhundh)\s*(?:kar\s+dena|kar\s+do|karo|kar)?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiOpenAndSearch != null) {
            val app = cleanAppNameQuery(hiOpenAndSearch.groupValues[1])
            val query = hiOpenAndSearch.groupValues[2].trim().trimEnd('.', '!')
            if (!containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolveInstalledApp(app, installedApps), query, includeOpenAppStep = true)
            }
        }

        // Hinglish: "<App> par/pe/mein <Query> search karo/kar/kar dena"
        val hiAppSearch = Regex(
            """^([A-Za-z0-9._\s]{2,32}?)\s+(?:par|pe|mein|me)\s+(.+?)\s+(?:search|find|dhoondh|dhundh)\s*(?:karo|kar\s+do|kar\s+dena|kar)?$""",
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
            """^([A-Za-z0-9._\s]{2,32}?)\s+(?:par|pe|mein|me)\s+(?:search|find)\s+(?:karo|kar\s+do|kar\s+dena|kar)\s+(.+)$""",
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
            """^(?:please\s+)?(?:open|launch)\s+([A-Za-z0-9._\s]{2,32}?)(?:\s+(?:and|then)\s+|\s*,\s*)(?:search|find)\s+(?:for\s+)?(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (enOpenAndSearch != null) {
            val app = cleanAppNameQuery(enOpenAndSearch.groupValues[1])
            val query = enOpenAndSearch.groupValues[2].trim().trimEnd('.', '!')
            if (!containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolveInstalledApp(app, installedApps), query, includeOpenAppStep = true)
            }
        }

        // English: "Search <App> for <Query>" (e.g. "Search Chrome for trending AI news")
        val enSearchAppFor = Regex(
            """^(?:please\s+)?(?:search|find)\s+(chrome|youtube|play\s+store|google\s+maps|maps|google\s+drive|drive|gmail|instagram|spotify)\s+for\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (enSearchAppFor != null) {
            val app = cleanAppNameQuery(enSearchAppFor.groupValues[1])
            val query = enSearchAppFor.groupValues[2].trim().trimEnd('.', '!')
            if (!containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolveInstalledApp(app, installedApps), query, includeOpenAppStep = true)
            }
        }

        // English: "Search <Query> on/in <App>" — ONLY when <App> actually resolves to a real app
        // (prevents queries like "search for a tutorial video on Android Jetpack Compose" from misparsing the topic as an app name!)
        val enAppSearch = Regex(
            """^(?:please\s+)?(?:search|find)\s+(?:for\s+)?(.+?)\s+(?:on|in)\s+([A-Za-z0-9._\s]{2,32})$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (enAppSearch != null) {
            val query = enAppSearch.groupValues[1].trim()
            val app = cleanAppNameQuery(enAppSearch.groupValues[2])
            val resolved = resolveInstalledApp(app, installedApps)
            if (resolved != null && !containsTrailingActionBoundary(query)) {
                return buildSearchActionSteps(app, resolved, query, includeOpenAppStep = true)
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
        val domainMatch = matchUrlToNativeApp(appQuery)
        val normalizedLabel = domainMatch?.appName ?: appQuery
        val label = resolvedApp?.label ?: normalizedLabel
        val pkg = resolvedApp?.packageName
        val isBrowser = isBrowserAppQueryOrPackage(pkg ?: normalizedLabel)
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
        val alreadyOpen = Regex("""^(?:(?:mera|my)\s+)?([A-Za-z0-9][A-Za-z0-9\s._-]{1,32}?)\s+(?:app\s+)?(?:is\s+)?(?:already\s+)?(?:open|khula|chalu)\s*(?:hai|ho\s+gaya|h)?$""", RegexOption.IGNORE_CASE)
            .matchEntire(clean)
        if (alreadyOpen != null) {
            val app = cleanAppNameQuery(alreadyOpen.groupValues[1])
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
        val hi = Regex("""^([A-Za-z0-9][A-Za-z0-9\s._-]{1,32}?)\s+(?:khol\s+do|khol\s+(?:bhai|yaar)|kholo|khol|open\s+kar(?:o|na|do)?|chalu\s+karo)$""", RegexOption.IGNORE_CASE)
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
        """\s*(?:,|;|\band\s+(?:then|than)\b|\bthen\s+after\s+that\b|\bthen\b|\bthan(?=\s+(?:open|launch|start|go\s+to|switch\s+to|search|find|tap|click|press|select|type|enter|write|scroll|send|message|msg|text|call|dial|close|band))\b|\bafter\s+that\b|\bafterwards?\b|\band\s+next\b|\bnext(?=\s+(?:open|launch|start|go\s+to|switch\s+to|search|find|tap|click|scroll|send|call))\b|\baur\s+uske\s+baad\b|\baur\s+phir\b|\baur\s+fir\b|\buske\s+baa?d\b|\bphir\b|\bfir\b)\s*""",
        RegexOption.IGNORE_CASE,
    )

    private val softConjunctionRegex = Regex("""\s+\b(?:and|aur)\b\s+""", RegexOption.IGNORE_CASE)

    private val leadingActionTriggerRegex = Regex(
        """^(?:(?:please|now|ab|pehle|first|next|then|than|afterwards?|also|usme|isme|usmein|ismein|there)\s+)*(?:open|launch|start|go\s+to|switch\s+to|search|find|locate|tap|click|press|select|type|enter|write|scroll|send|message|msg|text|call|dial|go\s+back|go\s+home|press\s+back|press\s+home|close|band|wait|keep\s+waiting|monitor|download|install|upload|generate|create|research|prepare|organize|save|edit|crop|apply|share|attach|obtain|copy|paste|move|compress|zip|verify|publish|submit|confirm|ask|summarize|format|draft|compose|email|fill|log\s*in|tell\s+me|notify\s+me|remind\s+me|inform\s+me|alert\s+me|let\s+me\s+know|collect|complete|play)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val hindiPostVerbClauseRegex = Regex(
        """\b(?:kholo|khol(?:\s+bhai|\s+yaar)?|khol\s+do|khol\s*ke|kholkar|open\s+kar(?:o|na|do)?|chalu\s+karo|search\s*kar(?:o|\s+do|\s+dena)?|find\s+karo|dhoondh\s*karo|bhejo|bhej\s+do|send\s+karo|send\s+kar\s+do|call\s+karo|call\s+kar\s+do|scroll\s+karo|tap\s+karo|click\s+karo|type\s+karo|likho|likh\s+do|dabao|daba\s+do|chala\s+d[eo]|chalao|check\s+kar(?:na|o|do)?)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val leadingClauseFillerRegex = Regex(
        """^(?:pehle|first|next|now|ab|then|than|afterwards?|also|and|aur|please|plz)\s+""",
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
    private fun splitIntoActionClauses(clean: String): List<String> {
        val primarySegments = clean
            .split(strongSequenceSplitRegex)
            .map { it.trim().trimEnd('.', '!') }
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
        var s = clause.trim().trimEnd('.', '!')
        repeat(3) {
            s = s.replace(leadingClauseFillerRegex, "").trim()
        }
        return s
    }

    /**
     * Collapses any redundant preceding OPEN_APP step when the immediately following step
     * directly launches the exact same app into its target state (search results, URL, or chat).
     * Guarantees shortest-possible direct execution (e.g. YouTube search = 1 step, Chrome search = 1 step).
     */
    fun deduplicateRedundantSteps(steps: List<ExecutionStep>): List<ExecutionStep> {
        if (steps.size < 2) return steps
        val directLauncherKinds = setOf(
            StepActionKind.DIRECT_WHATSAPP_CHAT,
            StepActionKind.DIRECT_SMS_CHAT,
            StepActionKind.IN_APP_SEARCH_INTENT,
            StepActionKind.OPEN_BROWSER_SEARCH_URL,
            StepActionKind.OPEN_URL,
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

    private fun normalizeDevanagariKeywords(input: String): String {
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
            .replace(Regex("""(?<=^|\s)को(?=$|\s)"""), "ko")
            .replace(Regex("""(?<=^|\s)पर(?=$|\s)"""), "par")
            .replace(Regex("""(?<=^|\s)में(?=$|\s)"""), "mein")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun stripWakeAndPoliteness(input: String): String {
        return input.trim()
            .replace(Regex("""^(?:(?:hey|ok|okay|hi)\s+lava|lava)\s*[,:\-]?\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(?:can\s+you|could\s+you|would\s+you|will\s+you)\s+(?:please\s+)?""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(?:please|plz|zara|jara)\s+""", RegexOption.IGNORE_CASE), "")
            .trimEnd('?', '.')
            .trim()
    }

    private fun containsExplicitActionCue(lower: String): Boolean {
        val cues = listOf(
            "open ", "launch ", "kholo", "khol ", "khol ke", "kholkar", "search", "message", "msg",
            "whatsapp", "call ", "dial ", "tap ", "click ", "scroll ", "type ", "notification panel",
            "quick setting", "go back", "go home",
            "wait ", "waiting ", "remind ", "notify me", "tell me after", "tell me when",
            "after ", "download", "install", "upload", "generate", "compress", "zip ", "attach",
            "share ", "create a folder", "move ", "verify ", "submit", "publish",
            "batana", "bata do", "chala de", "check karna", "jab ", "baje", "minute baad",
        )
        return cues.any { lower.contains(it) }
    }

    private fun cleanRecipient(raw: String): String {
        return raw.trim()
            .replace(Regex("""^(?:to\s+|my\s+)""", RegexOption.IGNORE_CASE), "")
            .trim('"', '\'', ',', '.')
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
            ?: Regex("""^(?:in\s+)?(chrome|firefox|brave|edge|samsung internet|browser)\s+(?:par|pe|mein|me)\b""", RegexOption.IGNORE_CASE)
                .find(clean)
        return m?.groupValues?.getOrNull(1)?.trim()
    }

    private fun reindexSteps(steps: List<ExecutionStep>): List<ExecutionStep> {
        val idMap = LinkedHashMap<String, String>(steps.size)
        val newIds = steps.mapIndexed { idx, step ->
            val newId = "step_${idx + 1}_${step.actionKind.name.lowercase(Locale.US)}"
            if (step.id.isNotBlank() && !idMap.containsKey(step.id)) {
                idMap[step.id] = newId
            }
            newId
        }
        return steps.mapIndexed { idx, step ->
            step.copy(
                id = newIds[idx],
                index = idx + 1,
                dependencies = step.dependencies.map { depId -> idMap[depId] ?: depId },
            )
        }
    }

    private fun buildTaskTitle(normalized: String, steps: List<ExecutionStep>): String {
        val first = steps.firstOrNull()?.title ?: "Task"
        return if (steps.size == 1) first else normalized.take(38)
    }

    /**
     * Resolves anaphoric Hinglish/English references ("uske andar", "usme", "isme", "ispe",
     * "jo pehle bola tha", "wahi karna") and follow-up answers after an unavailable-app
     * clarification prompt using [CommandResolutionContext], while NEVER overwriting [rawTranscript].
     */
    fun resolveCommandContext(
        rawTranscript: String,
        installedApps: List<InstalledAppInfo>,
        context: CommandResolutionContext,
    ): Triple<String, List<String>, List<String>> {
        val normalized = stripWakeAndPoliteness(normalizeDevanagariKeywords(rawTranscript))
        val lower = normalized.lowercase(Locale.US)
        val resolvedRefs = mutableListOf<String>()
        val unresolvedRefs = mutableListOf<String>()
        var working = normalized

        // Case 0: Pending unavailable-app clarification follow-up ("Haan Chrome me kar do", "Browser me kholo",
        // "SMS se bhej do", "YouTube me kar do")
        val pendingApp = context.pendingUnavailableApp?.takeIf { it.isNotBlank() }
        if (pendingApp != null) {
            val isBrowserReply = isBrowserExplicitlyConfirmed(working) ||
                Regex("""^(?:haan|ha|yes|yeah|ok|okay|theek\s+hai|kar\s+do|khol\s+do|browsing|browser\s+me(?:in)?|chrome\s+me(?:in)?)(?:\s+(?:browser|chrome|kar\s+do|khol\s+do|search\s+kar\s+do|open\s+kar\s+do))?$""", RegexOption.IGNORE_CASE)
                    .matches(lower.trim('.', '!'))
            if (isBrowserReply) {
                val browserName = resolveInstalledApp("Chrome", installedApps)?.label ?: "Chrome"
                val rewritten = when (context.pendingClarificationAction) {
                    "SEARCH" -> {
                        val q = context.pendingClarificationQuery.orEmpty().ifBlank { pendingApp }
                        "$browserName par $q search karo"
                    }
                    "WHATSAPP_MESSAGE" -> "$browserName par https://web.whatsapp.com kholo"
                    "OPEN_URL" -> {
                        val url = context.pendingClarificationUrl.orEmpty()
                        if (url.isNotBlank()) "$browserName par $url kholo" else "$browserName par $pendingApp search karo"
                    }
                    else -> "$browserName par $pendingApp search karo"
                }
                resolvedRefs.add("clarification_browser:$pendingApp")
                return Triple(rewritten, resolvedRefs, unresolvedRefs)
            }

            if (context.pendingClarificationAction == "WHATSAPP_MESSAGE" &&
                Regex("""\b(?:sms|messages?|text\s+message)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)
            ) {
                val recip = context.pendingClarificationRecipient.orEmpty()
                val msg = context.pendingClarificationMessage.orEmpty().ifBlank { "Hi" }
                if (recip.isNotBlank()) {
                    resolvedRefs.add("clarification_sms:$recip")
                    return Triple("$recip ko SMS par message bhejo: $msg", resolvedRefs, unresolvedRefs)
                }
            }

            // Alternative installed app mentioned by user (e.g. "YouTube me kar do" / "Spotify")
            val altApp = installedApps.firstOrNull { app ->
                val lbl = app.label.trim()
                lbl.length >= 3 && !isBrowserAppQueryOrPackage(app.packageName) &&
                    Regex("""\b${Regex.escape(lbl.lowercase(Locale.US))}\b""").containsMatchIn(lower)
            }
            if (altApp != null) {
                val q = context.pendingClarificationQuery
                val rewritten = if (!q.isNullOrBlank()) {
                    "${altApp.label} par $q search karo"
                } else {
                    "Open ${altApp.label}"
                }
                resolvedRefs.add("clarification_alt_app:${altApp.label}")
                return Triple(rewritten, resolvedRefs, unresolvedRefs)
            }
        }

        // Case 1: Replay prior spoken command ("jo pehle bola tha", "wahi karna", "repeat that", "do it again")
        val replayRegex = Regex(
            """\b(?:jo\s+pehle\s+bola\s+tha|pehle\s+bola\s+tha|wahi\s+karna|wahi\s+karo|same\s+thing|do\s+(?:it|that)\s+again|repeat\s+that)\b""",
            RegexOption.IGNORE_CASE,
        )
        if (replayRegex.containsMatchIn(lower)) {
            val prev = context.lastCommand?.trim().orEmpty()
            if (prev.isNotEmpty() && !replayRegex.containsMatchIn(prev.lowercase(Locale.US))) {
                resolvedRefs.add("prior_command:$prev")
                working = prev
            } else {
                unresolvedRefs.add("prior_command")
            }
        }

        // Case 2: Reference to currently-open foreground app or prior app ("uske andar", "usme", "isme", "ispe", "in it")
        val appRefRegex = Regex(
            """^(?:ab\s+|phir\s+)?(uske\s+andar|usme|usmein|uspe|isme|ismein|ispe|is\s+app\s+(?:me|mein|par|pe)|inside\s+it|in\s+it|there)\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        )
        val appRefMatch = appRefRegex.matchEntire(working)
        if (appRefMatch != null) {
            val refToken = appRefMatch.groupValues[1].lowercase(Locale.US)
            val tail = appRefMatch.groupValues[2].trim()
            val fgApp = context.activeForegroundLabel?.takeIf { it.isNotBlank() }
                ?: context.activeForegroundPackage?.let { pkg -> installedApps.firstOrNull { it.packageName == pkg }?.label }
            val lastApp = context.lastAppLabel?.takeIf { it.isNotBlank() }
                ?: context.lastAppPackage?.let { pkg -> installedApps.firstOrNull { it.packageName == pkg }?.label }
            val prefersForeground = refToken.startsWith("is")
            val resolvedApp = if (prefersForeground) (fgApp ?: lastApp) else (lastApp ?: fgApp)
            if (!resolvedApp.isNullOrBlank()) {
                resolvedRefs.add("prior_app:$resolvedApp")
                working = "$resolvedApp par $tail"
            } else {
                unresolvedRefs.add("prior_app")
            }
        }

        // Case 3: Pronoun recipient ("usko message bhejo", "use call karo")
        val recipientPronounRegex = Regex("""^(usko|usse|use|him|her)\s+ko?\s*(message|msg|call|fone|phone)\b""", RegexOption.IGNORE_CASE)
        if (recipientPronounRegex.containsMatchIn(working)) {
            val prevRecip = context.lastRecipient?.trim().orEmpty()
            if (prevRecip.isNotEmpty()) {
                resolvedRefs.add("prior_recipient:$prevRecip")
                working = working.replace(Regex("""^(?:usko|usse|use|him|her)\s+""", RegexOption.IGNORE_CASE), "$prevRecip ko ")
            } else {
                unresolvedRefs.add("prior_recipient")
            }
        }

        return Triple(working, resolvedRefs, unresolvedRefs)
    }

    /**
     * Compact, fast (<2ms) Local NLP Analysis preserving [LocalNlpAnalysis.originalTranscript] untouched.
     */
    fun analyzeLocally(
        rawTranscript: String,
        installedApps: List<InstalledAppInfo> = emptyList(),
        context: CommandResolutionContext = CommandResolutionContext(),
    ): LocalNlpAnalysis {
        val trimmed = rawTranscript.trim()
        val normalized = stripWakeAndPoliteness(normalizeDevanagariKeywords(trimmed))
        if (trimmed.isEmpty() || isGreetingOrPureChat(trimmed)) {
            return LocalNlpAnalysis(
                originalTranscript = rawTranscript,
                normalizedText = normalized,
                resolvedTranscript = normalized,
                clauses = emptyList(),
                primaryIntent = "chat",
                complexity = CommandComplexity.NORMAL_CHAT,
            )
        }

        val (resolvedText, resolvedRefs, unresolvedRefs) = resolveCommandContext(trimmed, installedApps, context)
        val clauses = splitIntoActionClauses(resolvedText).ifEmpty { listOf(resolvedText) }
        val resolvedLower = resolvedText.lowercase(Locale.US)

        val matchedApps = installedApps.asSequence()
            .filter { app ->
                val label = app.label.trim().lowercase(Locale.US)
                label.length >= 3 && Regex("""\b${Regex.escape(label)}\b""").containsMatchIn(resolvedLower)
            }
            .map { it.label }
            .distinct()
            .toList()

        val contradictions = detectContradictions(resolvedLower)
        val missingParams = detectMissingParameters(resolvedLower, resolvedRefs)
        val classifiedLocal = classify(resolvedText, installedApps)
        val steps = (classifiedLocal as? CommandClassification.ActionPlan)?.task?.steps.orEmpty()

        val needsScreenInteraction = steps.any { it.mode == StepExecutionMode.ACCESSIBILITY_UI } ||
            Regex("""\b(?:tap|click|scroll|type|first\s+video|pehla|check\s+karna)\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(resolvedLower)
        val hasConsequential = steps.any { it.requiresConfirmation || it.actionKind == StepActionKind.USER_CONFIRMATION_GATE } ||
            Regex("""\b(?:delete|wipe|pay|payment|transfer\s+money|publish|submit)\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(resolvedLower)
        val hasVerification = steps.any { it.verificationRequirement.isNotBlank() || it.actionKind == StepActionKind.WAIT_FOR_CONDITION || it.actionKind == StepActionKind.WAIT_FOR_OPERATION } ||
            Regex("""\b(?:verify|check|confirm|wait\s+until|jab\s+.+\s+tab)\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(resolvedLower)
        val hasDependencies = steps.any { it.dependencies.isNotEmpty() } || clauses.size >= 2

        val ambiguities = mutableListOf<String>()
        if (unresolvedRefs.isNotEmpty()) {
            ambiguities.add("Unresolved reference: ${unresolvedRefs.joinToString()}")
        }
        val explicitlyMentionsOtherAppWord = Regex(
            """^(?:open|launch)\s+([A-Za-z0-9]{3,24})$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(resolvedText)?.let { m ->
            val candidate = m.groupValues[1]
            installedApps.isNotEmpty() &&
                resolveInstalledApp(candidate, installedApps) == null &&
                candidate.lowercase(Locale.US) !in genericNonAppTargets &&
                !isBuiltInAlwaysPresentTarget(candidate)
        } ?: false
        if (explicitlyMentionsOtherAppWord) {
            missingParams.add("target_app_not_installed")
        }

        // Multi-factor complexity scoring (not raw word count)
        var score = 0
        if (clauses.size >= 2) score += 2
        if (clauses.size >= 3) score += 2
        if (matchedApps.size >= 2) score += 2
        if (hasDependencies) score += 1
        if (needsScreenInteraction) score += 1
        if (hasConsequential) score += 2
        if (hasVerification) score += 1
        if (resolvedRefs.isNotEmpty()) score += 1
        if (contradictions.isNotEmpty() || missingParams.isNotEmpty() || unresolvedRefs.isNotEmpty()) score += 3
        if (classifiedLocal is CommandClassification.NormalChat && mightBeComplexActionCommand(resolvedText, installedApps)) score += 3

        val isActionable = classifiedLocal is CommandClassification.ActionPlan ||
            mightBeComplexActionCommand(resolvedText, installedApps) ||
            contradictions.isNotEmpty() ||
            missingParams.isNotEmpty() ||
            unresolvedRefs.isNotEmpty()

        val complexity = when {
            !isActionable -> CommandComplexity.NORMAL_CHAT
            score >= 4 -> CommandComplexity.COMPLEX
            score >= 2 || steps.size >= 2 -> CommandComplexity.MEDIUM
            else -> CommandComplexity.SIMPLE
        }

        val primaryIntent = steps.firstOrNull()?.actionKind?.name?.lowercase(Locale.US)
            ?: when {
                resolvedLower.contains("search") -> "search"
                resolvedLower.contains("message") || resolvedLower.contains("whatsapp") -> "message"
                resolvedLower.contains("call") -> "call"
                resolvedLower.contains("open") || resolvedLower.contains("khol") -> "open_app"
                else -> if (isActionable) "complex_action" else "chat"
            }

        return LocalNlpAnalysis(
            originalTranscript = rawTranscript,
            normalizedText = normalized,
            resolvedTranscript = resolvedText,
            clauses = clauses,
            primaryIntent = primaryIntent,
            targetAppLabels = matchedApps,
            recipient = steps.firstOrNull { !it.recipient.isNullOrBlank() }?.recipient,
            query = steps.firstOrNull {
                it.actionKind == StepActionKind.IN_APP_SEARCH_INTENT ||
                    it.actionKind == StepActionKind.OPEN_BROWSER_SEARCH_URL
            }?.textPayload,
            textPayload = steps.firstOrNull { !it.textPayload.isNullOrBlank() }?.textPayload,
            contextReferences = resolvedRefs,
            unresolvedReferences = unresolvedRefs,
            hasDependencies = hasDependencies,
            needsScreenInteraction = needsScreenInteraction,
            hasConsequentialAction = hasConsequential,
            hasVerificationRequirement = hasVerification,
            complexityScore = score,
            complexity = complexity,
            ambiguities = ambiguities,
            contradictions = contradictions,
            missingParameters = missingParams,
        )
    }

    private fun detectContradictions(lower: String): List<String> {
        val issues = mutableListOf<String>()
        if (Regex("""\b(?:kholo|khol|open|launch)\b.+\b(?:mat\s+khol(?:o|na)?|don'?t\s+open|do\s+not\s+open)\b""").containsMatchIn(lower)) {
            issues.add("Contradictory open/do-not-open instruction")
        }
        val openAndCloseApp = Regex("""\bopen\s+([a-z0-9]+)\s+(?:and|aur|then)\s+(?:immediately\s+)?(?:close|band)\s+\1\b""").find(lower)
            ?: Regex("""\b([a-z0-9]+)\s+khol(?:o|na)?\s+(?:aur|and)\s+(?:band\s+kar|close)\b""").find(lower)
        if (openAndCloseApp != null) {
            issues.add("Contradictory immediate open and close instruction")
        }
        if (Regex("""\b(?:message|msg)\s+bhej(?:o|do)?\b.+\bmat\s+bhej(?:o|na)?\b""").containsMatchIn(lower) ||
            Regex("""\bsend\s+message\b.+\bdon'?t\s+send\b""").containsMatchIn(lower)
        ) {
            issues.add("Contradictory send and do-not-send instruction")
        }
        return issues
    }

    private fun detectMissingParameters(lower: String, resolvedRefs: List<String>): MutableList<String> {
        val missing = mutableListOf<String>()
        val bareSearch = Regex("""^(?:[a-z0-9\s]{2,24}\s+(?:par|pe|mein|on|in)\s+)?(?:search|find|dhoondh)\s*(?:karo|kar\s+do|kar\s+dena)?$""")
            .matches(lower) ||
            Regex("""^(?:open\s+[a-z0-9\s]{2,24}\s+(?:and|then)\s+)?(?:search|find)\s*$""").matches(lower)
        if (bareSearch) {
            missing.add("missing_search_query")
        }
        val bareCall = Regex("""^(?:call|dial|phone\s+karo|call\s+karo)$""").matches(lower)
        if (bareCall) {
            missing.add("missing_call_recipient")
        }
        val bareMsg = Regex("""^(?:(?:whatsapp|sms)\s+(?:par|pe|mein|on)?\s*)?(?:send\s+(?:a\s+)?)?(?:message|msg)\s*(?:bhejo|bhej\s+do|karo)?$""")
            .matches(lower)
        if (bareMsg && resolvedRefs.none { it.startsWith("prior_recipient:") }) {
            missing.add("missing_message_recipient")
        }
        return missing
    }

    /**
     * Semantic command and step-plan validator rejecting impossible, incomplete, contradictory,
     * duplicated, unavailable-app, or dependency-invalid instructions before any UI action executes.
     */
    fun validateSemantically(
        analysis: LocalNlpAnalysis,
        classification: CommandClassification,
        installedApps: List<InstalledAppInfo> = emptyList(),
        context: CommandResolutionContext = CommandResolutionContext(),
    ): SemanticValidationResult {
        val issues = mutableListOf<SemanticValidationIssue>()
        var unavailableAppName: String? = null
        var pendingActionKind: String? = null
        var pendingQuery: String? = null
        var pendingRecipient: String? = null
        var pendingMessage: String? = null
        var pendingUrl: String? = null

        if (analysis.contradictions.isNotEmpty()) {
            issues.add(
                SemanticValidationIssue(
                    code = "CONTRADICTORY_INTENT",
                    message = analysis.contradictions.first(),
                    isBlocking = true,
                )
            )
        }
        if (analysis.unresolvedReferences.isNotEmpty()) {
            issues.add(
                SemanticValidationIssue(
                    code = "UNRESOLVED_CONTEXT_REFERENCE",
                    message = "Missing prior context for: ${analysis.unresolvedReferences.joinToString()}",
                    isBlocking = true,
                )
            )
        }
        for (missing in analysis.missingParameters) {
            issues.add(
                SemanticValidationIssue(
                    code = missing.uppercase(Locale.US),
                    message = when (missing) {
                        "missing_search_query" -> "Search command does not specify what to search for."
                        "missing_call_recipient" -> "Call command does not specify whom to call."
                        "missing_message_recipient" -> "Message command does not specify a recipient."
                        "target_app_not_installed" -> "Requested app is not installed on this mobile."
                        else -> "Missing parameter: $missing"
                    },
                    isBlocking = true,
                )
            )
            if (missing == "target_app_not_installed" && unavailableAppName == null) {
                val openCandidate = Regex("""^(?:open|launch)\s+([A-Za-z0-9]{3,24})$""", RegexOption.IGNORE_CASE)
                    .matchEntire(analysis.resolvedTranscript)?.groupValues?.getOrNull(1)
                if (!openCandidate.isNullOrBlank()) {
                    unavailableAppName = openCandidate
                    pendingActionKind = "OPEN_APP"
                }
            }
        }

        val browserConfirmedForUrl = analysis.contextReferences.any { it.startsWith("clarification_browser:") } ||
            isBrowserAppQueryOrPackage(extractExplicitAppInUrlCommand(analysis.resolvedTranscript))

        if (classification is CommandClassification.ActionPlan) {
            val steps = classification.task.steps
            val idToIndex = steps.mapIndexed { idx, s -> s.id to idx }.toMap()
            steps.forEachIndexed { idx, step ->
                val precededByAppInstall = steps.take(idx).any {
                    it.actionKind == StepActionKind.INSTALL_APK ||
                        (it.actionKind == StepActionKind.WAIT_FOR_OPERATION && it.waitOperationKind == WaitOperationKind.APP_INSTALLATION)
                }

                // Check installed target app availability across OPEN_APP, IN_APP_SEARCH_INTENT,
                // DIRECT_WHATSAPP_CHAT, and native-domain OPEN_URL when installedApps inventory is known.
                if (installedApps.isNotEmpty() && !precededByAppInstall) {
                    val fgMatch = context.activeForegroundPackage != null &&
                        step.targetPackage.equals(context.activeForegroundPackage, ignoreCase = true)

                    when (step.actionKind) {
                        StepActionKind.OPEN_APP,
                        StepActionKind.IN_APP_SEARCH_INTENT,
                        StepActionKind.DIRECT_WHATSAPP_CHAT -> {
                            val queryOrPkg = step.targetPackage ?: step.targetAppQuery
                            val rawLabel = step.targetAppQuery?.trim().orEmpty()
                            val isGenericNoun = rawLabel.lowercase(Locale.US) in genericNonAppTargets
                            val isBuiltIn = isBuiltInAlwaysPresentTarget(rawLabel) ||
                                isBuiltInAlwaysPresentTarget(step.targetPackage)
                            val resolved = if (fgMatch) {
                                InstalledAppInfo(rawLabel.ifBlank { context.activeForegroundLabel ?: queryOrPkg.orEmpty() }, context.activeForegroundPackage!!)
                            } else {
                                resolveInstalledApp(step.targetPackage, installedApps)
                                    ?: resolveInstalledApp(step.targetAppQuery, installedApps)
                            }
                            if (resolved == null && !isGenericNoun && !isBuiltIn && queryOrPkg != null) {
                                val appDisplay = rawLabel.ifBlank { queryOrPkg }
                                issues.add(
                                    SemanticValidationIssue(
                                        code = "TARGET_APP_NOT_INSTALLED",
                                        message = "$appDisplay is not installed on this device.",
                                        isBlocking = true,
                                    )
                                )
                                if (unavailableAppName == null) {
                                    unavailableAppName = appDisplay
                                    pendingActionKind = when (step.actionKind) {
                                        StepActionKind.IN_APP_SEARCH_INTENT -> "SEARCH"
                                        StepActionKind.DIRECT_WHATSAPP_CHAT -> "WHATSAPP_MESSAGE"
                                        else -> "OPEN_APP"
                                    }
                                    pendingQuery = step.textPayload
                                    pendingRecipient = step.recipient
                                    pendingMessage = step.textPayload
                                }
                            }
                        }

                        StepActionKind.OPEN_URL -> {
                            val domainMatch = matchUrlToNativeApp(step.url)
                            if (domainMatch != null && !browserConfirmedForUrl) {
                                val resolvedNative = resolveInstalledApp(domainMatch.appName, installedApps)
                                    ?: domainMatch.candidatePackages.firstNotNullOfOrNull { resolveInstalledApp(it, installedApps) }
                                if (resolvedNative == null) {
                                    issues.add(
                                        SemanticValidationIssue(
                                            code = "TARGET_APP_NOT_INSTALLED",
                                            message = "${domainMatch.appName} app is not installed on this device.",
                                            isBlocking = true,
                                        )
                                    )
                                    if (unavailableAppName == null) {
                                        unavailableAppName = domainMatch.appName
                                        pendingActionKind = if (!domainMatch.extractedSearchQuery.isNullOrBlank()) "SEARCH" else "OPEN_URL"
                                        pendingQuery = domainMatch.extractedSearchQuery
                                        pendingUrl = step.url
                                    }
                                }
                            }
                        }

                        else -> Unit
                    }
                }

                // Check missing required fields on action steps
                if ((step.actionKind == StepActionKind.IN_APP_SEARCH_INTENT ||
                        step.actionKind == StepActionKind.OPEN_BROWSER_SEARCH_URL ||
                        step.actionKind == StepActionKind.TYPE_TEXT) && step.textPayload.isNullOrBlank()
                ) {
                    issues.add(
                        SemanticValidationIssue(
                            code = "MISSING_TEXT_PAYLOAD",
                            message = "Step ${step.id} requires non-empty text/query.",
                            isBlocking = true,
                        )
                    )
                }
                if ((step.actionKind == StepActionKind.DIRECT_WHATSAPP_CHAT ||
                        step.actionKind == StepActionKind.DIRECT_SMS_CHAT ||
                        step.actionKind == StepActionKind.DIRECT_PHONE_CALL) && step.recipient.isNullOrBlank()
                ) {
                    issues.add(
                        SemanticValidationIssue(
                            code = "MISSING_RECIPIENT",
                            message = "Step ${step.id} requires a recipient.",
                            isBlocking = true,
                        )
                    )
                }
                // Validate dependency ordering (no missing/forward-index dependencies)
                for (dep in step.dependencies) {
                    val depIdx = idToIndex[dep]
                    if (depIdx == null || depIdx >= idx) {
                        issues.add(
                            SemanticValidationIssue(
                                code = "INVALID_DEPENDENCY_ORDER",
                                message = "Step ${step.id} has invalid dependency $dep.",
                                isBlocking = true,
                            )
                        )
                    }
                }
                // Prevent duplicate consecutive identical UI steps
                val prev = steps.getOrNull(idx - 1)
                if (prev != null &&
                    prev.actionKind == step.actionKind &&
                    prev.targetPackage == step.targetPackage &&
                    prev.targetElementQuery == step.targetElementQuery &&
                    prev.textPayload == step.textPayload &&
                    prev.recipient == step.recipient &&
                    step.actionKind !in setOf(StepActionKind.SCROLL_SCREEN, StepActionKind.WAIT_SETTLE)
                ) {
                    issues.add(
                        SemanticValidationIssue(
                            code = "DUPLICATE_STEP",
                            message = "Duplicate adjacent action '${step.title}'.",
                            isBlocking = false,
                        )
                    )
                }
                // Check UI target role compatibility on search/type vs voice mic cues
                if (step.actionKind == StepActionKind.TYPE_INTO_MESSAGE_BOX ||
                    step.actionKind == StepActionKind.IN_APP_UI_SEARCH ||
                    step.actionKind == StepActionKind.TYPE_TEXT
                ) {
                    if (UniversalSemanticClassifier.isVoiceOrMicLabel(step.targetElementQuery)) {
                        issues.add(
                            SemanticValidationIssue(
                                code = "INCOMPATIBLE_UI_ROLE",
                                message = "Cannot type text into a microphone/voice button.",
                                isBlocking = true,
                            )
                        )
                    }
                }
            }
        }

        val blocking = issues.firstOrNull { it.isBlocking }
        val question = blocking?.let { issue ->
            when (issue.code) {
                "CONTRADICTORY_INTENT" -> "Aap exact kya karna chahte hain? Command mein do opposite actions hain."
                "UNRESOLVED_CONTEXT_REFERENCE" -> "Kis app ya pehle wale kaam ke baare mein bol rahe hain? Kripya app ya details clear karein."
                "MISSING_SEARCH_QUERY" -> "Aap kya search karna chahte hain?"
                "MISSING_CALL_RECIPIENT" -> "Aap kisko call karna chahte hain?"
                "MISSING_MESSAGE_RECIPIENT", "MISSING_RECIPIENT" -> "Aap kisko message bhejna chahte hain?"
                "UNKNOWN_TARGET_APP", "TARGET_APP_NOT_INSTALLED" -> {
                    val missingName = unavailableAppName
                    if (!missingName.isNullOrBlank()) {
                        buildUnavailableAppClarificationQuestion(
                            appName = missingName,
                            actionKind = pendingActionKind ?: "OPEN_APP",
                            query = pendingQuery,
                        )
                    } else {
                        "Kaunsa installed app kholna hai?"
                    }
                }
                "INCOMPATIBLE_UI_ROLE" -> "Target field text input ke liye sahi nahi lag raha — kripya clear karein."
                else -> "Kripya is command ki missing details clear karein."
            }
        }
        return SemanticValidationResult(
            isValid = blocking == null,
            issues = issues,
            clarificationQuestion = question,
            unavailableAppName = unavailableAppName,
            pendingActionKind = pendingActionKind,
            pendingQuery = pendingQuery,
            pendingRecipient = pendingRecipient,
            pendingMessage = pendingMessage,
            pendingUrl = pendingUrl,
        )
    }

    /**
     * Unified 3-tier + validation entry point for natural-language understanding & routing:
     * - Tier 0 (`DIRECT_CHAT`): greetings, `"Hello karo"`, and pure questions -> 0ms Gemini Live conversation.
     * - Tier 1 (`LOCAL_FAST_PATH`): simple or cleanly parsed medium deterministic workflows -> <5ms local plan.
     * - Tier 2 (`AI_PLANNER_PATH`): complex, multi-app, ambiguous, colloquial workflows -> Gemini Fast Planner.
     * - (`CLARIFICATION_NEEDED`): contradictory, unavailable-app, or missing required info -> single clear question.
     */
    fun analyzeAndRoute(
        rawTranscript: String,
        installedApps: List<InstalledAppInfo> = emptyList(),
        context: CommandResolutionContext = CommandResolutionContext(),
    ): CommandRoutingDecision {
        val analysis = analyzeLocally(rawTranscript, installedApps, context)
        if (analysis.complexity == CommandComplexity.NORMAL_CHAT) {
            return CommandRoutingDecision(
                complexity = CommandComplexity.NORMAL_CHAT,
                routingPath = RoutingPath.DIRECT_CHAT,
                analysis = analysis,
                classification = CommandClassification.NormalChat,
                validation = SemanticValidationResult(isValid = true),
            )
        }

        // Check contradictions, unavailable apps & missing params BEFORE dispatching
        val localClass = classify(analysis.resolvedTranscript, installedApps)
        val validation = validateSemantically(analysis, localClass, installedApps, context)
        if (!validation.isValid && validation.clarificationQuestion != null) {
            return CommandRoutingDecision(
                complexity = analysis.complexity,
                routingPath = RoutingPath.CLARIFICATION_NEEDED,
                analysis = analysis,
                classification = CommandClassification.NeedsClarification(
                    question = validation.clarificationQuestion,
                    understoodGoal = analysis.normalizedText,
                    unavailableAppName = validation.unavailableAppName,
                    pendingActionKind = validation.pendingActionKind,
                    pendingQuery = validation.pendingQuery,
                    pendingRecipient = validation.pendingRecipient,
                    pendingMessage = validation.pendingMessage,
                    pendingUrl = validation.pendingUrl,
                ),
                validation = validation,
            )
        }

        val needsAi = requiresAiIntentUnderstanding(analysis.resolvedTranscript, installedApps) ||
            analysis.complexity == CommandComplexity.COMPLEX ||
            localClass is CommandClassification.NormalChat

        val routing = if (needsAi) {
            RoutingPath.AI_PLANNER_PATH
        } else {
            RoutingPath.LOCAL_FAST_PATH
        }

        return CommandRoutingDecision(
            complexity = analysis.complexity,
            routingPath = routing,
            analysis = analysis,
            classification = localClass,
            validation = validation,
        )
    }
}
