package com.example.execution

import com.example.control.UiElementSnapshot
import com.example.model.InstalledAppInfo
import com.example.model.LavaCommand
import com.example.model.ScrollDirection
import com.example.screen.PixelBounds
import com.example.screen.RecognitionLevel
import java.net.URLEncoder
import java.util.Locale

/**
 * Universal semantic UI roles shared across ALL applications (zero app-specific automation rules).
 * Roles are inferred from live Accessibility + context + visual evidence, falling back to [UNKNOWN]
 * whenever evidence is insufficient.
 */
enum class SemanticUiRole {
    BUTTON,
    TEXT_INPUT,
    SEARCH_INPUT,
    ADDRESS_INPUT,
    MESSAGE_COMPOSER,
    SEND_BUTTON,
    MENU,
    LIST_ITEM,
    TAB,
    CHECKBOX,
    SCROLL_CONTAINER,
    DIALOG,
    BACK_BUTTON,
    UNKNOWN;

    val isEditableInputRole: Boolean
        get() = this == TEXT_INPUT ||
            this == SEARCH_INPUT ||
            this == ADDRESS_INPUT ||
            this == MESSAGE_COMPOSER

    companion object {
        fun fromString(raw: String?): SemanticUiRole {
            val cleaned = raw?.trim()?.uppercase(Locale.US)?.replace('-', '_')?.replace(' ', '_') ?: return UNKNOWN
            return entries.firstOrNull { it.name == cleaned } ?: UNKNOWN
        }
    }
}

/**
 * Universal intent catalog for the single shared Intent Router across all apps.
 */
enum class UniversalIntent {
    OPEN_APP,
    OPEN_URL,
    WEB_SEARCH,
    APP_SEARCH,
    OPEN_DEEP_LINK,
    OPEN_WEBSITE_IN_APP,
    OPEN_CONTACT_CHAT,
    MESSAGE_PREPARE,
    MESSAGE_SEND,
    CHAT_SEARCH,
    SETTINGS_SEARCH,
    CLICK_ELEMENT,
    TYPE_TEXT,
    SCROLL,
    NAVIGATE,
    DEVICE_NOTIFICATION_PANEL,
    DEVICE_QUICK_SETTINGS,
    GENERAL_AI,
}

/**
 * Structured representation produced by Command Understanding + Intent Router before any execution.
 */
data class StructuredCommandIntent(
    val originalCommand: String,
    val mainIntent: UniversalIntent,
    val targetAppQuery: String? = null,
    val targetElementQuery: String? = null,
    val targetRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    val searchQuery: String? = null,
    val urlOrDeepLink: String? = null,
    val recipient: String? = null,
    val messageContent: String? = null,
    val scrollDirection: ScrollDirection? = null,
    val desiredOutcome: String = "",
    val parameters: Map<String, String> = emptyMap(),
    val requiresConfirmation: Boolean = false,
    val explicitDestinationRequested: Boolean = false,
) {
    val isDeterministicRoutable: Boolean
        get() = mainIntent != UniversalIntent.GENERAL_AI
}

/**
 * Reusable action verbs executed by the Universal Action Engine.
 */
enum class UniversalActionType {
    OPEN_APP,
    OPEN_URL,
    OPEN_DEEP_LINK,
    FIND_ELEMENT,
    CLICK,
    TYPE,
    SUBMIT,
    SCROLL,
    SWIPE,
    LONG_PRESS,
    BACK,
    WAIT_FOR_STATE,
    SELECT_ITEM,
    VERIFY,
    NOTIFICATION_PANEL,
    QUICK_SETTINGS,
}

enum class ExecutionMethod {
    DIRECT,
    UI_AUTOMATION,
    NONE,
}

enum class VerificationStatus {
    VERIFIED,
    FAILED,
    UNKNOWN,
}

enum class ExecutionGoalStatus {
    PENDING,
    IN_PROGRESS,
    VERIFIED,
    FAILED,
    BLOCKED_CONFIRMATION,
    SKIPPED,
}

enum class DirectRouteKind {
    ANDROID_APP_LAUNCH_INTENT,
    ANDROID_IN_APP_SEARCH_INTENT,
    ACTION_VIEW_URL,
    ACTION_VIEW_SEARCH_URL,
    APP_DEEP_LINK,
    NOTIFICATION_REMOTE_INPUT,
    COMMUNICATION_WORKFLOW,
    GOOGLE_CONNECTOR,
    NOTIFICATION_PANEL_GLOBAL_ACTION,
    UNSUPPORTED,
}

/**
 * Strict separation contract: Screen Intelligence ONLY identifies and validates [ScreenTarget].
 */
data class ScreenTarget(
    val semanticRole: SemanticUiRole,
    val textOrLabel: String? = null,
    val resourceId: String? = null,
    val packageContext: String? = null,
    val bounds: PixelBounds? = null,
    val pixelX: Int = -1,
    val pixelY: Int = -1,
    val recognitionMethod: RecognitionLevel = RecognitionLevel.NONE,
    val confidence: Float = 0f,
    val isValidated: Boolean = false,
    val isAmbiguous: Boolean = false,
    val capturedAtMs: Long = System.currentTimeMillis(),
    val screenDigest: Int = 0,
    val canPerformNativeClick: Boolean = false,
    val matchedSelectorId: String? = null,
    val reason: String = "",
)

data class ActionRequest(
    val actionType: UniversalActionType,
    val target: ScreenTarget? = null,
    val targetQuery: String? = null,
    val targetRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    val inputText: String? = null,
    val parameters: Map<String, String> = emptyMap(),
    val expectedResult: String = "",
    val preconditions: List<String> = emptyList(),
)

data class ActionResult(
    val dispatched: Boolean,
    val executionMethod: ExecutionMethod,
    val actionType: UniversalActionType,
    val detail: String,
    val requiresManualStep: Boolean = false,
    val errorReason: String? = null,
    val targetPackage: String? = null,
)

data class VerificationResult(
    val status: VerificationStatus,
    val summary: String,
    val observedPackage: String? = null,
    val observedText: String? = null,
    val evidence: String = "",
) {
    val isVerified: Boolean get() = status == VerificationStatus.VERIFIED
}

data class ExecutionGoal(
    val id: String,
    val description: String,
    val intent: UniversalIntent,
    val actionType: UniversalActionType,
    val targetAppQuery: String? = null,
    val targetAppPackage: String? = null,
    val targetElementQuery: String? = null,
    val targetRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    val inputText: String? = null,
    val destinationUrlOrDeepLink: String? = null,
    val recipient: String? = null,
    val scrollDirection: ScrollDirection? = null,
    val preconditions: List<String> = emptyList(),
    val dependencies: List<String> = emptyList(),
    val expectedScreenState: String = "",
    val expectedResult: String = "",
    val verificationCondition: String = "",
    val requiresConfirmation: Boolean = false,
    val status: ExecutionGoalStatus = ExecutionGoalStatus.PENDING,
    val retryCount: Int = 0,
)

data class DirectRouteDecision(
    val supported: Boolean,
    val routeKind: DirectRouteKind,
    val targetPackage: String? = null,
    val uriString: String? = null,
    val verificationExpectation: String = "",
    val reason: String = "",
)

data class DirectRouteContext(
    val installedApps: List<InstalledAppInfo> = emptyList(),
    val activeForegroundPackage: String? = null,
    val hasNotificationReplyForRecipient: Boolean = false,
    val hasContactsPermission: Boolean = false,
    val connectedGoogleServices: Set<String> = emptySet(),
    val failedRoutesForGoal: Set<DirectRouteKind> = emptySet(),
    val explicitDestinationRequested: Boolean = false,
)

/**
 * Compact live execution progress state published to [com.example.model.LavaAssistantUiState]
 * and rendered inside the existing UI without touching any audio/voice presentation.
 */
data class ExecutionProgressSnapshot(
    val taskCommand: String,
    val currentGoalTitle: String,
    val completedGoals: List<String> = emptyList(),
    val pendingGoals: List<String> = emptyList(),
    val currentAction: String = "",
    val executionMethod: ExecutionMethod = ExecutionMethod.NONE,
    val recognitionMethod: RecognitionLevel = RecognitionLevel.NONE,
    val verificationStatus: VerificationStatus = VerificationStatus.UNKNOWN,
    val recoveryStatus: String? = null,
    val isActive: Boolean = true,
    val isBlockedWaitingUser: Boolean = false,
    val blockerPrompt: String? = null,
)

/**
 * Universal semantic UI classifier shared across every application.
 * Infers [SemanticUiRole] purely from live Accessibility attributes and context — never app-specific rules.
 */
object UniversalSemanticClassifier {
    private val addressTokens = listOf(
        "url_bar", "url_field", "address", "location_bar", "omnibox", "search or type web address",
        "search or type url", "enter url", "web address", "website",
    )
    private val searchTokens = listOf(
        "search", "find", "lookup", "query", "filter", "search_src_text", "search_bar",
        "search_box", "search_edit", "search_plate", "search_input", "action_search",
    )
    private val composerTokens = listOf(
        "message", "compose", "chat_input", "entry", "reply", "comment", "type a message",
        "write a message", "send a message", "caption", "sms", "text_entry",
    )
    private val sendTokens = listOf(
        "send", "submit", "post", "reply_send", "btn_send", "send_button", "ic_send", "paper_plane",
    )
    private val backTokens = listOf(
        "navigate up", "back", "go back", "close", "dismiss", "toolbar_back", "nav_back",
    )
    private val menuTokens = listOf(
        "more options", "menu", "overflow", "navigation drawer", "open drawer", "hamburger", "more_vert",
    )

    fun classify(element: UiElementSnapshot, screenContext: String? = null): SemanticUiRole {
        val cls = element.className?.lowercase(Locale.US).orEmpty()
        val id = element.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
        val text = element.text?.trim()?.lowercase(Locale.US).orEmpty()
        val desc = element.contentDescription?.trim()?.lowercase(Locale.US).orEmpty()
        val hint = element.hintText?.trim()?.lowercase(Locale.US).orEmpty()
        val combined = listOf(id, text, desc, hint).filter { it.isNotEmpty() }.joinToString(" ")

        if (cls.contains("dialog") || id.contains("alerttitle") || id.contains("dialog")) {
            return SemanticUiRole.DIALOG
        }
        if (element.isCheckable || cls.contains("checkbox") || cls.contains("switch") || cls.contains("toggle") || cls.contains("radiobutton")) {
            return SemanticUiRole.CHECKBOX
        }

        val isEditableLike = element.isEditable || cls.contains("edittext") || cls.contains("autocompletetextview")
        if (isEditableLike) {
            if (addressTokens.any { combined.contains(it) }) return SemanticUiRole.ADDRESS_INPUT
            if (composerTokens.any { combined.contains(it) }) return SemanticUiRole.MESSAGE_COMPOSER
            if (searchTokens.any { combined.contains(it) } || cls.contains("search")) return SemanticUiRole.SEARCH_INPUT
            return SemanticUiRole.TEXT_INPUT
        }

        // Non-editable clickable URL/search containers (e.g. collapsed browser URL bar, toolbar menu_search icon, or Search tab/pill).
        if (element.isClickable && addressTokens.any { combined.contains(it) }) {
            return SemanticUiRole.ADDRESS_INPUT
        }
        if ((element.isClickable || element.parentClickable) &&
            searchTokens.any { token ->
                id.contains(token) || hint.contains(token) || text == token || desc == token || desc.startsWith("$token ")
            }
        ) {
            return SemanticUiRole.SEARCH_INPUT
        }
        if ((element.isClickable || element.parentClickable) && sendTokens.any { token ->
                id == token || id.contains(token) || text == token || desc == token || desc.startsWith("$token ")
            }
        ) {
            return SemanticUiRole.SEND_BUTTON
        }
        if ((element.isClickable || element.parentClickable) && backTokens.any { token ->
                desc == token || text == token || id.contains(token)
            }
        ) {
            return SemanticUiRole.BACK_BUTTON
        }
        if ((element.isClickable || element.parentClickable) && menuTokens.any { token ->
                desc.contains(token) || id.contains(token) || text == token
            }
        ) {
            return SemanticUiRole.MENU
        }
        if (cls.contains("tabwidget") || cls.contains("tablayout") || id.contains("tab") && element.isClickable) {
            return SemanticUiRole.TAB
        }
        if (cls.contains("button") || (element.isClickable && !element.isScrollable && element.height in 24..220 && element.width in 24..720)) {
            return SemanticUiRole.BUTTON
        }
        if (element.isScrollable && !element.isClickable) {
            return SemanticUiRole.SCROLL_CONTAINER
        }
        if (element.parentClickable && (text.isNotEmpty() || desc.isNotEmpty())) {
            return SemanticUiRole.LIST_ITEM
        }
        return SemanticUiRole.UNKNOWN
    }

    /**
     * Checks whether a candidate node's semantic role is safely compatible with [expectedRole].
     * Strictly prevents typing search text into a message composer, URLs into a generic field, etc.
     */
    fun isRoleCompatible(candidateRole: SemanticUiRole, expectedRole: SemanticUiRole): Boolean {
        if (expectedRole == SemanticUiRole.UNKNOWN) return true
        if (candidateRole == expectedRole) return true
        return when (expectedRole) {
            SemanticUiRole.SEARCH_INPUT -> candidateRole == SemanticUiRole.ADDRESS_INPUT || candidateRole == SemanticUiRole.TEXT_INPUT
            SemanticUiRole.ADDRESS_INPUT -> candidateRole == SemanticUiRole.SEARCH_INPUT
            SemanticUiRole.TEXT_INPUT -> candidateRole.isEditableInputRole
            SemanticUiRole.MESSAGE_COMPOSER -> candidateRole == SemanticUiRole.TEXT_INPUT
            SemanticUiRole.SEND_BUTTON -> candidateRole == SemanticUiRole.BUTTON
            SemanticUiRole.BUTTON -> candidateRole == SemanticUiRole.SEND_BUTTON || candidateRole == SemanticUiRole.TAB || candidateRole == SemanticUiRole.MENU || candidateRole == SemanticUiRole.BACK_BUTTON
            else -> false
        }
    }
}

/**
 * Phases 2 & 3 — Universal Command Understanding & Single Shared Intent Router.
 * Converts English, Hindi, and Hinglish natural-language instructions into [StructuredCommandIntent]
 * without any per-application automation engines.
 */
object UniversalCommandRouter {
    private val urlRegex = Regex("""https?://[^\s]+|\b(?:www\.)?[a-z0-9-]+\.(?:com|org|net|in|io|dev|edu|gov|ai|co)(?:/[^\s]*)?""", RegexOption.IGNORE_CASE)

    fun parseCommand(rawCommand: String): StructuredCommandIntent {
        val clean = rawCommand.trim()
            .replace(Regex("""^(?:(?:hey|ok|okay|hi)\s+lava|lava)\s*[,:\-]?\s*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""^(?:can\s+you|could\s+you|would\s+you|will\s+you)\s+(?:please\s+)?""", RegexOption.IGNORE_CASE), "")
            .trimEnd('?')
            .trim()
        val lower = clean.lowercase(Locale.US)
        if (clean.isEmpty()) {
            return StructuredCommandIntent(originalCommand = rawCommand, mainIntent = UniversalIntent.GENERAL_AI)
        }

        // 1. Notification Panel / Quick Settings (strictly within allowed Android Device Control scope)
        if (lower.contains("quick setting") || lower.contains("quick panel")) {
            val action = if (lower.contains("close") || lower.contains("band")) "close" else "open_quick_settings"
            return StructuredCommandIntent(
                originalCommand = clean,
                mainIntent = UniversalIntent.DEVICE_QUICK_SETTINGS,
                desiredOutcome = "Control Quick Settings shade ($action)",
                parameters = mapOf("panelAction" to action),
            )
        }
        if (lower.contains("notification panel") || lower.contains("notification shade")) {
            val action = when {
                lower.contains("close") || lower.contains("band") -> "close"
                lower.contains("expand") || lower.contains("full") -> "expand_full"
                else -> "open"
            }
            return StructuredCommandIntent(
                originalCommand = clean,
                mainIntent = UniversalIntent.DEVICE_NOTIFICATION_PANEL,
                desiredOutcome = "Control Notification Panel ($action)",
                parameters = mapOf("panelAction" to action),
            )
        }

        // 2. Navigation back / home
        if (lower in setOf("go back", "press back", "back", "peeche jao", "piche jao")) {
            return StructuredCommandIntent(
                originalCommand = clean,
                mainIntent = UniversalIntent.NAVIGATE,
                targetElementQuery = "back",
                targetRole = SemanticUiRole.BACK_BUTTON,
                desiredOutcome = "Navigate back",
                parameters = mapOf("navAction" to "back"),
            )
        }

        // 3. Scroll commands
        val scrollMatch = Regex("""^(?:please\s+)?scroll\s+(up|down|left|right)\b.*""", RegexOption.IGNORE_CASE).matchEntire(clean)
        if (scrollMatch != null) {
            val dir = ScrollDirection.entries.firstOrNull {
                it.name.equals(scrollMatch.groupValues[1], ignoreCase = true)
            } ?: ScrollDirection.DOWN
            return StructuredCommandIntent(
                originalCommand = clean,
                mainIntent = UniversalIntent.SCROLL,
                scrollDirection = dir,
                targetRole = SemanticUiRole.SCROLL_CONTAINER,
                desiredOutcome = "Scroll screen ${dir.apiValue}",
            )
        }

        // 4. WhatsApp / SMS message send or prepare (English + Hinglish)
        parseMessageCommand(clean)?.let { return it }

        // 5. Settings search ("Settings mein Wi-Fi search karo" / "Search Wi-Fi in Settings")
        parseSettingsSearch(clean)?.let { return it }

        // 6. Open URL / Open website in specific app
        val urlFound = urlRegex.find(clean)?.value
        if (urlFound != null && (lower.contains("open") || lower.contains("kholo") || lower.contains("go to") || lower.contains("visit"))) {
            val normalizedUrl = if (urlFound.startsWith("http://", ignoreCase = true) || urlFound.startsWith("https://", ignoreCase = true)) {
                urlFound
            } else {
                "https://$urlFound"
            }
            val explicitApp = extractExplicitAppInCommand(clean)
            return StructuredCommandIntent(
                originalCommand = clean,
                mainIntent = if (explicitApp != null) UniversalIntent.OPEN_WEBSITE_IN_APP else UniversalIntent.OPEN_URL,
                targetAppQuery = explicitApp,
                urlOrDeepLink = normalizedUrl,
                targetRole = SemanticUiRole.ADDRESS_INPUT,
                desiredOutcome = "Open $normalizedUrl${explicitApp?.let { " in $it" }.orEmpty()}",
                explicitDestinationRequested = explicitApp != null,
            )
        }

        // 7. In-app / web search ("Chrome par Minecraft search karo", "YouTube par Minecraft search karo", "Search X on Y")
        parseSearchCommand(clean)?.let { return it }

        // 8. Open App ("Chrome kholo", "Open YouTube", "Launch Settings")
        parseOpenAppCommand(clean)?.let { return it }

        // 9. Explicit direct UI click / type commands
        val clickMatch = Regex("""^(?:please\s+)?(?:tap|click|press|select)\s+(?:on\s+)?(?:the\s+)?(.+)$""", RegexOption.IGNORE_CASE).matchEntire(clean)
        if (clickMatch != null) {
            val target = clickMatch.groupValues[1].trim().trim('.', '!', '"', '\'')
            if (target.isNotEmpty() && target.length <= 60) {
                return StructuredCommandIntent(
                    originalCommand = clean,
                    mainIntent = UniversalIntent.CLICK_ELEMENT,
                    targetElementQuery = target,
                    targetRole = inferRoleFromTargetQuery(target),
                    desiredOutcome = "Click \"$target\"",
                )
            }
        }

        val typeMatch = Regex("""^(?:please\s+)?(?:type|enter|write)\s+(.+)$""", RegexOption.IGNORE_CASE).matchEntire(clean)
        if (typeMatch != null) {
            val text = typeMatch.groupValues[1].trim().trim('"', '\'')
            if (text.isNotEmpty()) {
                return StructuredCommandIntent(
                    originalCommand = clean,
                    mainIntent = UniversalIntent.TYPE_TEXT,
                    messageContent = text,
                    targetRole = SemanticUiRole.TEXT_INPUT,
                    desiredOutcome = "Type \"$text\" into validated input field",
                )
            }
        }

        return StructuredCommandIntent(
            originalCommand = clean,
            mainIntent = UniversalIntent.GENERAL_AI,
            desiredOutcome = clean,
        )
    }

    private fun parseMessageCommand(clean: String): StructuredCommandIntent? {
        // Hinglish: "<Recipient> ko <App> par message bhejo: <Body>" or "<Recipient> ko message bhejo <Body>"
        val hinglish = Regex(
            """^(.+?)\s+ko\s+(?:(whatsapp|sms|messages?)\s+(?:par|pe|mein|me)\s+)?(?:message|msg)\s+(bhejo|bhej\s+do|likho|prepare\s+karo|type\s+karo)(?:\s*[:\-]\s*|\s+)(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hinglish != null) {
            val recipient = hinglish.groupValues[1].trim()
            val app = hinglish.groupValues[2].trim().ifBlank { "WhatsApp" }
            val verb = hinglish.groupValues[3].lowercase(Locale.US)
            val body = hinglish.groupValues[4].trim().trim('"', '\'')
            val isSend = verb.contains("bhej")
            return StructuredCommandIntent(
                originalCommand = clean,
                mainIntent = if (isSend) UniversalIntent.MESSAGE_SEND else UniversalIntent.MESSAGE_PREPARE,
                targetAppQuery = app,
                recipient = recipient,
                messageContent = body,
                targetRole = SemanticUiRole.MESSAGE_COMPOSER,
                desiredOutcome = if (isSend) "Send $app message to $recipient" else "Prepare $app message to $recipient",
                requiresConfirmation = isSend,
                explicitDestinationRequested = true,
            )
        }

        // English: "Send a WhatsApp message to <Recipient>: <Body>" or "Message <Recipient> on WhatsApp saying <Body>"
        val eng1 = Regex(
            """^(?:please\s+)?(send|prepare|draft|write)\s+(?:a\s+)?(?:(whatsapp|sms)\s+)?message\s+to\s+(.+?)(?:\s+on\s+(whatsapp|sms))?(?:\s*[:\-]\s*|\s+saying\s+|\s+that\s+)(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (eng1 != null) {
            val verb = eng1.groupValues[1].lowercase(Locale.US)
            val app = eng1.groupValues[2].ifBlank { eng1.groupValues[4] }.ifBlank { "WhatsApp" }
            val recipient = eng1.groupValues[3].trim()
            val body = eng1.groupValues[5].trim().trim('"', '\'')
            val isSend = verb == "send"
            return StructuredCommandIntent(
                originalCommand = clean,
                mainIntent = if (isSend) UniversalIntent.MESSAGE_SEND else UniversalIntent.MESSAGE_PREPARE,
                targetAppQuery = app,
                recipient = recipient,
                messageContent = body,
                targetRole = SemanticUiRole.MESSAGE_COMPOSER,
                desiredOutcome = if (isSend) "Send $app message to $recipient" else "Prepare $app message to $recipient",
                requiresConfirmation = isSend,
                explicitDestinationRequested = true,
            )
        }

        return null
    }

    private fun parseSettingsSearch(clean: String): StructuredCommandIntent? {
        val hi = Regex(
            """^settings\s+(?:mein|me|par|pe)\s+(.+?)\s+(?:search|dhoondh|dhundh|find)\s*(?:karo|kar\s+do)?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hi != null) {
            val query = hi.groupValues[1].trim()
            return StructuredCommandIntent(
                originalCommand = clean,
                mainIntent = UniversalIntent.SETTINGS_SEARCH,
                targetAppQuery = "Settings",
                searchQuery = query,
                targetRole = SemanticUiRole.SEARCH_INPUT,
                desiredOutcome = "Search \"$query\" inside Settings",
                explicitDestinationRequested = true,
            )
        }
        val en = Regex(
            """^(?:please\s+)?search\s+(?:for\s+)?(.+?)\s+in\s+settings$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (en != null) {
            val query = en.groupValues[1].trim()
            return StructuredCommandIntent(
                originalCommand = clean,
                mainIntent = UniversalIntent.SETTINGS_SEARCH,
                targetAppQuery = "Settings",
                searchQuery = query,
                targetRole = SemanticUiRole.SEARCH_INPUT,
                desiredOutcome = "Search \"$query\" inside Settings",
                explicitDestinationRequested = true,
            )
        }
        return null
    }

    private fun parseSearchCommand(clean: String): StructuredCommandIntent? {
        // Hinglish multi-clause: "<App> kholo/open karo aur <Query> search karo"
        val hiOpenAndSearch = Regex(
            """^([A-Za-z0-9\s]{2,32}?)\s+(?:kholo|khol\s+do|open\s+karo|chalu\s+karo)\s+(?:aur|and|phir|fir|then)\s+(.+?)\s+(?:search|find|dhoondh|dhundh)\s*(?:karo|kar\s+do)?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiOpenAndSearch != null) {
            val app = cleanAppNameQuery(hiOpenAndSearch.groupValues[1])
            val query = hiOpenAndSearch.groupValues[2].trim().trimEnd('.', '!')
            return buildSearchIntent(clean, app, query)
        }

        // Hinglish: "<App> par/pe/mein <Query> search karo"
        val hiAppSearch = Regex(
            """^([A-Za-z0-9\s]{2,32}?)\s+(?:par|pe|mein|me)\s+(.+?)\s+(?:search|find|dhoondh|dhundh)\s*(?:karo|kar\s+do)?$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiAppSearch != null) {
            val app = cleanAppNameQuery(hiAppSearch.groupValues[1])
            val query = hiAppSearch.groupValues[2].trim().trimEnd('.', '!')
            return buildSearchIntent(clean, app, query)
        }

        // Hinglish reversed: "<App> par/pe/mein search karo <Query>"
        val hiAppSearchAfter = Regex(
            """^([A-Za-z0-9\s]{2,32}?)\s+(?:par|pe|mein|me)\s+(?:search|find)\s+(?:karo|kar\s+do)\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (hiAppSearchAfter != null) {
            val app = cleanAppNameQuery(hiAppSearchAfter.groupValues[1])
            val query = hiAppSearchAfter.groupValues[2].trim().trimEnd('.', '!')
            return buildSearchIntent(clean, app, query)
        }

        // English: "Open <App> and/then/, search <Query>"
        val enOpenAndSearch = Regex(
            """^(?:please\s+)?(?:open|launch)\s+([A-Za-z0-9\s]{2,32}?)(?:\s+(?:and|then)\s+|\s*,\s*)(?:search|find)\s+(?:for\s+)?(.+)$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (enOpenAndSearch != null) {
            val app = cleanAppNameQuery(enOpenAndSearch.groupValues[1])
            val query = enOpenAndSearch.groupValues[2].trim().trimEnd('.', '!')
            return buildSearchIntent(clean, app, query)
        }

        // English: "Search <Query> on/in <App>"
        val enAppSearch = Regex(
            """^(?:please\s+)?(?:search|find)\s+(?:for\s+)?(.+?)\s+(?:on|in)\s+([A-Za-z0-9\s]{2,32})$""",
            RegexOption.IGNORE_CASE,
        ).matchEntire(clean)
        if (enAppSearch != null) {
            val query = enAppSearch.groupValues[1].trim()
            val app = cleanAppNameQuery(enAppSearch.groupValues[2])
            return buildSearchIntent(clean, app, query)
        }

        return null
    }

    private fun cleanAppNameQuery(raw: String): String {
        return raw.trim()
            .trimEnd('.', '!', ',')
            .replace(Regex("""^(?:the\s+)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+(?:app|application)$""", RegexOption.IGNORE_CASE), "")
            .trim()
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

    /**
     * Prevents an AI tool call from opening Chrome/any browser when the user's latest command
     * explicitly asked for an installed non-browser native app (e.g. YouTube, Spotify, Amazon).
     * Works universally across all installed apps without hardcoding app-specific rules.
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

        val parsed = parseCommand(userText)
        if (parsed.mainIntent == UniversalIntent.WEB_SEARCH || isBrowserAppQueryOrPackage(parsed.targetAppQuery)) {
            return command
        }

        // 1. If the structured parser already extracted an explicit non-browser app destination, enforce it.
        if (parsed.explicitDestinationRequested && !parsed.targetAppQuery.isNullOrBlank()) {
            val resolved = DirectActionResolver.resolveUniqueApp(parsed.targetAppQuery, installedApps)
            if (resolved != null && !isBrowserAppQueryOrPackage(resolved.packageName) && !isBrowserAppQueryOrPackage(resolved.label)) {
                return LavaCommand.OpenApp(
                    packageName = resolved.packageName,
                    appLabel = resolved.label,
                )
            }
        }

        // 2. Fallback for casual spoken sentences where the user explicitly named an installed
        //    non-browser app without mentioning any browser.
        val userLow = userText.lowercase(Locale.US)
        if (isBrowserAppQueryOrPackage(userLow)) return command

        val matchedNativeApps = installedApps.filter { app ->
            val label = app.label.trim()
            if (label.length < 3) return@filter false
            if (isBrowserAppQueryOrPackage(app.packageName) || isBrowserAppQueryOrPackage(label)) return@filter false
            Regex("""\b${Regex.escape(label.lowercase(Locale.US))}\b""").containsMatchIn(userLow)
        }.distinctBy { it.packageName }

        if (matchedNativeApps.size == 1) {
            val nativeApp = matchedNativeApps.first()
            return LavaCommand.OpenApp(
                packageName = nativeApp.packageName,
                appLabel = nativeApp.label,
            )
        }

        return command
    }

    private fun buildSearchIntent(clean: String, appQuery: String, searchQuery: String): StructuredCommandIntent {
        val normalizedApp = cleanAppNameQuery(appQuery)
        val appLow = normalizedApp.lowercase(Locale.US)
        val isBrowser = isBrowserAppQueryOrPackage(appLow)
        val isSettings = appLow == "settings"
        val intent = when {
            isSettings -> UniversalIntent.SETTINGS_SEARCH
            isBrowser -> UniversalIntent.WEB_SEARCH
            else -> UniversalIntent.APP_SEARCH
        }
        val role = if (isBrowser) SemanticUiRole.ADDRESS_INPUT else SemanticUiRole.SEARCH_INPUT
        return StructuredCommandIntent(
            originalCommand = clean,
            mainIntent = intent,
            targetAppQuery = normalizedApp,
            searchQuery = searchQuery,
            targetRole = role,
            desiredOutcome = "Search \"$searchQuery\" inside $normalizedApp",
            explicitDestinationRequested = true,
        )
    }

    private fun parseOpenAppCommand(clean: String): StructuredCommandIntent? {
        // Hinglish: "<App> kholo" / "<App> open karo"
        val hi = Regex("""^([A-Za-z0-9][A-Za-z0-9\s._-]{1,32}?)\s+(?:kholo|khol\s+do|open\s+karo|chalu\s+karo)$""", RegexOption.IGNORE_CASE)
            .matchEntire(clean)
        if (hi != null) {
            val app = cleanAppNameQuery(hi.groupValues[1])
            return StructuredCommandIntent(
                originalCommand = clean,
                mainIntent = UniversalIntent.OPEN_APP,
                targetAppQuery = app,
                desiredOutcome = "Open $app",
                explicitDestinationRequested = true,
            )
        }
        // English: "Open <App>" / "Launch <App>" (short single app request)
        val en = Regex("""^(?:please\s+)?(?:open|launch|start)\s+([A-Za-z0-9][A-Za-z0-9\s._-]{1,32})$""", RegexOption.IGNORE_CASE)
            .matchEntire(clean)
        if (en != null) {
            val app = cleanAppNameQuery(en.groupValues[1])
            if (!app.contains(" and ", ignoreCase = true) && !app.contains(" with ", ignoreCase = true)) {
                return StructuredCommandIntent(
                    originalCommand = clean,
                    mainIntent = UniversalIntent.OPEN_APP,
                    targetAppQuery = app,
                    desiredOutcome = "Open $app",
                    explicitDestinationRequested = true,
                )
            }
        }
        return null
    }

    private fun extractExplicitAppInCommand(clean: String): String? {
        val m = Regex("""\b(?:in|on|using)\s+(chrome|firefox|brave|edge|samsung internet|youtube|browser)\b""", RegexOption.IGNORE_CASE)
            .find(clean)
        return m?.groupValues?.getOrNull(1)?.trim()
    }

    private fun inferRoleFromTargetQuery(query: String): SemanticUiRole {
        val low = query.lowercase(Locale.US)
        return when {
            low.contains("search") -> SemanticUiRole.SEARCH_INPUT
            low.contains("address") || low.contains("url") -> SemanticUiRole.ADDRESS_INPUT
            low.contains("send") -> SemanticUiRole.SEND_BUTTON
            low.contains("back") -> SemanticUiRole.BACK_BUTTON
            low.contains("menu") || low.contains("more") -> SemanticUiRole.MENU
            low.contains("message") || low.contains("reply") -> SemanticUiRole.MESSAGE_COMPOSER
            else -> SemanticUiRole.BUTTON
        }
    }
}

/**
 * Phase 5 — Single Dynamic Goal Planner shared across all applications.
 * Converts a [StructuredCommandIntent] into an ordered, dependency-aware sequence of [ExecutionGoal]s.
 * Enforces separation between TYPE and SUBMIT, and explicit confirmation on consequential sends.
 */
object DynamicGoalPlanner {

    fun buildInitialPlan(intent: StructuredCommandIntent): List<ExecutionGoal> {
        return when (intent.mainIntent) {
            UniversalIntent.OPEN_APP -> listOf(
                ExecutionGoal(
                    id = "g1_open_app",
                    description = "Open ${intent.targetAppQuery.orEmpty()}",
                    intent = UniversalIntent.OPEN_APP,
                    actionType = UniversalActionType.OPEN_APP,
                    targetAppQuery = intent.targetAppQuery,
                    expectedScreenState = "App ${intent.targetAppQuery.orEmpty()} is in foreground",
                    expectedResult = "${intent.targetAppQuery.orEmpty()} opened",
                    verificationCondition = "FOREGROUND_PACKAGE_MATCH",
                )
            )

            UniversalIntent.OPEN_URL, UniversalIntent.OPEN_WEBSITE_IN_APP -> listOf(
                ExecutionGoal(
                    id = "g1_open_url",
                    description = "Open ${intent.urlOrDeepLink.orEmpty()}",
                    intent = intent.mainIntent,
                    actionType = UniversalActionType.OPEN_URL,
                    targetAppQuery = intent.targetAppQuery,
                    destinationUrlOrDeepLink = intent.urlOrDeepLink,
                    targetRole = SemanticUiRole.ADDRESS_INPUT,
                    expectedScreenState = "Requested destination URL is visible",
                    expectedResult = "URL loaded",
                    verificationCondition = "DESTINATION_VISIBLE",
                )
            )

            UniversalIntent.WEB_SEARCH, UniversalIntent.APP_SEARCH, UniversalIntent.SETTINGS_SEARCH -> {
                val appName = intent.targetAppQuery.orEmpty()
                val query = intent.searchQuery.orEmpty()
                val inputRole = if (intent.mainIntent == UniversalIntent.WEB_SEARCH) {
                    SemanticUiRole.ADDRESS_INPUT
                } else {
                    SemanticUiRole.SEARCH_INPUT
                }
                listOf(
                    ExecutionGoal(
                        id = "g1_open_destination",
                        description = "Open $appName",
                        intent = UniversalIntent.OPEN_APP,
                        actionType = UniversalActionType.OPEN_APP,
                        targetAppQuery = appName,
                        expectedScreenState = "$appName is foreground",
                        expectedResult = "$appName foreground",
                        verificationCondition = "FOREGROUND_PACKAGE_MATCH",
                    ),
                    ExecutionGoal(
                        id = "g2_type_search",
                        description = "Type \"$query\" into search input",
                        intent = intent.mainIntent,
                        actionType = UniversalActionType.TYPE,
                        targetAppQuery = appName,
                        targetElementQuery = if (inputRole == SemanticUiRole.ADDRESS_INPUT) "address bar" else "search",
                        targetRole = inputRole,
                        inputText = query,
                        dependencies = listOf("g1_open_destination"),
                        preconditions = listOf("$appName is foreground"),
                        expectedScreenState = "Search query \"$query\" appears in $inputRole",
                        expectedResult = "Query typed",
                        verificationCondition = "FIELD_TEXT_MATCH",
                    ),
                    ExecutionGoal(
                        id = "g3_submit_search",
                        description = "Submit search for \"$query\"",
                        intent = intent.mainIntent,
                        actionType = UniversalActionType.SUBMIT,
                        targetAppQuery = appName,
                        targetElementQuery = "search",
                        targetRole = inputRole,
                        inputText = query,
                        dependencies = listOf("g2_type_search"),
                        preconditions = listOf("Query \"$query\" is entered in search input"),
                        expectedScreenState = "Search results for \"$query\" are visible",
                        expectedResult = "Search results displayed",
                        verificationCondition = "SCREEN_STATE_CHANGED",
                    ),
                )
            }

            UniversalIntent.MESSAGE_PREPARE, UniversalIntent.MESSAGE_SEND -> {
                val app = intent.targetAppQuery ?: "WhatsApp"
                val recipient = intent.recipient.orEmpty()
                val body = intent.messageContent.orEmpty()
                val goals = mutableListOf(
                    ExecutionGoal(
                        id = "g1_open_chat",
                        description = "Open $app chat with $recipient",
                        intent = UniversalIntent.OPEN_CONTACT_CHAT,
                        actionType = UniversalActionType.OPEN_DEEP_LINK,
                        targetAppQuery = app,
                        recipient = recipient,
                        inputText = body,
                        expectedScreenState = "Chat with $recipient is open",
                        expectedResult = "Recipient chat verified",
                        verificationCondition = "RECIPIENT_VISIBLE",
                    ),
                    ExecutionGoal(
                        id = "g2_prepare_message",
                        description = "Type message into composer for $recipient",
                        intent = UniversalIntent.MESSAGE_PREPARE,
                        actionType = UniversalActionType.TYPE,
                        targetAppQuery = app,
                        targetElementQuery = "message",
                        targetRole = SemanticUiRole.MESSAGE_COMPOSER,
                        recipient = recipient,
                        inputText = body,
                        dependencies = listOf("g1_open_chat"),
                        preconditions = listOf("Chat with $recipient is open"),
                        expectedScreenState = "Message text appears in MESSAGE_COMPOSER",
                        expectedResult = "Message prepared in composer",
                        verificationCondition = "FIELD_TEXT_MATCH",
                    ),
                )
                if (intent.mainIntent == UniversalIntent.MESSAGE_SEND) {
                    goals.add(
                        ExecutionGoal(
                            id = "g3_send_message",
                            description = "Send message to $recipient on $app",
                            intent = UniversalIntent.MESSAGE_SEND,
                            actionType = UniversalActionType.CLICK,
                            targetAppQuery = app,
                            targetElementQuery = "Send",
                            targetRole = SemanticUiRole.SEND_BUTTON,
                            recipient = recipient,
                            inputText = body,
                            dependencies = listOf("g2_prepare_message"),
                            preconditions = listOf("Message text verified in composer", "Explicit user approval granted"),
                            expectedScreenState = "Message sent state observed",
                            expectedResult = "Message sent to $recipient",
                            verificationCondition = "MESSAGE_SENT_OBSERVED",
                            requiresConfirmation = true,
                        )
                    )
                }
                goals
            }

            UniversalIntent.CLICK_ELEMENT -> listOf(
                ExecutionGoal(
                    id = "g1_click",
                    description = "Click \"${intent.targetElementQuery.orEmpty()}\"",
                    intent = UniversalIntent.CLICK_ELEMENT,
                    actionType = UniversalActionType.CLICK,
                    targetElementQuery = intent.targetElementQuery,
                    targetRole = intent.targetRole,
                    expectedScreenState = "UI responds to clicking ${intent.targetElementQuery.orEmpty()}",
                    expectedResult = "Element activated",
                    verificationCondition = "SCREEN_STATE_CHANGED",
                )
            )

            UniversalIntent.TYPE_TEXT -> listOf(
                ExecutionGoal(
                    id = "g1_type",
                    description = "Type \"${intent.messageContent.orEmpty()}\"",
                    intent = UniversalIntent.TYPE_TEXT,
                    actionType = UniversalActionType.TYPE,
                    targetRole = intent.targetRole,
                    inputText = intent.messageContent,
                    expectedScreenState = "Typed text visible in validated field",
                    expectedResult = "Text typed",
                    verificationCondition = "FIELD_TEXT_MATCH",
                )
            )

            UniversalIntent.SCROLL -> listOf(
                ExecutionGoal(
                    id = "g1_scroll",
                    description = "Scroll ${intent.scrollDirection?.apiValue ?: "DOWN"}",
                    intent = UniversalIntent.SCROLL,
                    actionType = UniversalActionType.SCROLL,
                    scrollDirection = intent.scrollDirection ?: ScrollDirection.DOWN,
                    expectedScreenState = "Screen content scrolls",
                    expectedResult = "Scroll movement verified",
                    verificationCondition = "SCREEN_STATE_CHANGED",
                )
            )

            UniversalIntent.NAVIGATE -> listOf(
                ExecutionGoal(
                    id = "g1_nav",
                    description = "Navigate back",
                    intent = UniversalIntent.NAVIGATE,
                    actionType = UniversalActionType.BACK,
                    expectedScreenState = "Previous screen displayed",
                    expectedResult = "Back navigation completed",
                    verificationCondition = "SCREEN_STATE_CHANGED",
                )
            )

            UniversalIntent.DEVICE_NOTIFICATION_PANEL -> listOf(
                ExecutionGoal(
                    id = "g1_notif_panel",
                    description = "Control Notification Panel",
                    intent = UniversalIntent.DEVICE_NOTIFICATION_PANEL,
                    actionType = UniversalActionType.NOTIFICATION_PANEL,
                    inputText = intent.parameters["panelAction"] ?: "open",
                    expectedScreenState = "Notification Panel updated",
                    expectedResult = "Notification Panel action completed",
                    verificationCondition = "ACTION_VERIFIED",
                )
            )

            UniversalIntent.DEVICE_QUICK_SETTINGS -> listOf(
                ExecutionGoal(
                    id = "g1_quick_settings",
                    description = "Control Quick Settings",
                    intent = UniversalIntent.DEVICE_QUICK_SETTINGS,
                    actionType = UniversalActionType.QUICK_SETTINGS,
                    inputText = intent.parameters["panelAction"] ?: "open_quick_settings",
                    expectedScreenState = "Quick Settings updated",
                    expectedResult = "Quick Settings action completed",
                    verificationCondition = "ACTION_VERIFIED",
                )
            )

            else -> emptyList()
        }
    }

    /**
     * Replans remaining uncompleted goals while strictly preserving every already [ExecutionGoalStatus.VERIFIED] goal.
     */
    fun replanPreservingVerified(
        existingGoals: List<ExecutionGoal>,
        replacementPendingGoals: List<ExecutionGoal>,
    ): List<ExecutionGoal> {
        val verified = existingGoals.filter { it.status == ExecutionGoalStatus.VERIFIED }
        val verifiedIds = verified.map { it.id }.toSet()
        val filteredNew = replacementPendingGoals.filterNot { it.id in verifiedIds }
        return verified + filteredNew
    }
}

/**
 * Phase 4 — Single Reusable Direct Action Resolver.
 * Evaluated fresh before EVERY individual goal step to choose a supported Android-native direct route
 * (Launch Intent, ACTION_VIEW URL/search URL, Deep Link, Notification RemoteInput, CommunicationWorkflow,
 * Google Connectors, or Notification Panel global action) before falling back to UI automation.
 */
object DirectActionResolver {

    fun evaluateForGoal(
        goal: ExecutionGoal,
        context: DirectRouteContext,
    ): DirectRouteDecision {
        fun isAllowed(kind: DirectRouteKind): Boolean = kind !in context.failedRoutesForGoal

        // 1. Notification Panel / Quick Settings global actions
        if (goal.actionType == UniversalActionType.NOTIFICATION_PANEL ||
            goal.actionType == UniversalActionType.QUICK_SETTINGS
        ) {
            return if (isAllowed(DirectRouteKind.NOTIFICATION_PANEL_GLOBAL_ACTION)) {
                DirectRouteDecision(
                    supported = true,
                    routeKind = DirectRouteKind.NOTIFICATION_PANEL_GLOBAL_ACTION,
                    verificationExpectation = "Accessibility global action executed",
                    reason = "Supported Android Accessibility global action.",
                )
            } else {
                unsupported("Notification panel global action already failed for this goal.")
            }
        }

        // 2. OPEN_APP via unique PackageManager launch Intent
        if (goal.actionType == UniversalActionType.OPEN_APP) {
            if (!isAllowed(DirectRouteKind.ANDROID_APP_LAUNCH_INTENT)) {
                return unsupported("Direct launch intent already failed for this goal.")
            }
            val resolved = resolveUniqueApp(goal.targetAppPackage ?: goal.targetAppQuery, context.installedApps)
                ?: return unsupported("Target app \"${goal.targetAppQuery.orEmpty()}\" could not be uniquely resolved among installed apps.")
            return DirectRouteDecision(
                supported = true,
                routeKind = DirectRouteKind.ANDROID_APP_LAUNCH_INTENT,
                targetPackage = resolved.packageName,
                verificationExpectation = "Foreground package equals ${resolved.packageName}",
                reason = "Resolved unique launchable package ${resolved.packageName} (${resolved.label}).",
            )
        }

        // 3. OPEN_URL via ACTION_VIEW (preserving explicitly requested browser/app without switching)
        if (goal.actionType == UniversalActionType.OPEN_URL && !goal.destinationUrlOrDeepLink.isNullOrBlank()) {
            if (!isAllowed(DirectRouteKind.ACTION_VIEW_URL)) {
                return unsupported("Direct ACTION_VIEW URL route already failed for this goal.")
            }
            val targetApp = if (!goal.targetAppQuery.isNullOrBlank()) {
                resolveUniqueApp(goal.targetAppQuery, context.installedApps)
                    ?: return unsupported("Explicitly requested app \"${goal.targetAppQuery}\" is not installed; refusing to switch destinations.")
            } else {
                null
            }
            return DirectRouteDecision(
                supported = true,
                routeKind = DirectRouteKind.ACTION_VIEW_URL,
                targetPackage = targetApp?.packageName,
                uriString = goal.destinationUrlOrDeepLink,
                verificationExpectation = "URL destination opened in ${targetApp?.packageName ?: "default handler"}",
                reason = "Direct ACTION_VIEW URL supported.",
            )
        }

        // 4. Direct Search routes (strictly separated: browser WEB_SEARCH vs native app APP_SEARCH)
        if ((goal.intent == UniversalIntent.WEB_SEARCH || goal.intent == UniversalIntent.APP_SEARCH) &&
            goal.actionType == UniversalActionType.TYPE &&
            !goal.inputText.isNullOrBlank()
        ) {
            val app = resolveUniqueApp(goal.targetAppPackage ?: goal.targetAppQuery, context.installedApps)

            // 4a. Explicit browser destination ONLY -> direct Google search URL scoped strictly to that browser package
            if (goal.intent == UniversalIntent.WEB_SEARCH &&
                app != null &&
                isAllowed(DirectRouteKind.ACTION_VIEW_SEARCH_URL)
            ) {
                val encoded = URLEncoder.encode(goal.inputText.trim(), "UTF-8")
                return DirectRouteDecision(
                    supported = true,
                    routeKind = DirectRouteKind.ACTION_VIEW_SEARCH_URL,
                    targetPackage = app.packageName,
                    uriString = "https://www.google.com/search?q=$encoded",
                    verificationExpectation = "Search results page visible in ${app.packageName}",
                    reason = "Direct browser search URL scoped strictly to ${app.packageName}.",
                )
            }

            // 4b. Native non-browser app destination (YouTube, Spotify, Amazon, Play Store, etc.):
            //     NEVER open Chrome or an https:// web URL! Try native Android ACTION_SEARCH scoped strictly
            //     to the installed app package; if unsupported by that app, fall back to in-app UI search inside the app.
            if (goal.intent == UniversalIntent.APP_SEARCH &&
                app != null &&
                !UniversalCommandRouter.isBrowserAppQueryOrPackage(app.packageName) &&
                isAllowed(DirectRouteKind.ANDROID_IN_APP_SEARCH_INTENT)
            ) {
                return DirectRouteDecision(
                    supported = true,
                    routeKind = DirectRouteKind.ANDROID_IN_APP_SEARCH_INTENT,
                    targetPackage = app.packageName,
                    verificationExpectation = "In-app search for \"${goal.inputText.trim()}\" verified inside ${app.packageName}",
                    reason = "Direct Android ACTION_SEARCH intent scoped strictly to native app ${app.packageName} (never opens browser).",
                )
            }
        }

        // 5. Messaging / Open contact chat direct routes (Notification RemoteInput or existing CommunicationWorkflowController)
        if (goal.intent == UniversalIntent.OPEN_CONTACT_CHAT || goal.actionType == UniversalActionType.OPEN_DEEP_LINK) {
            if (goal.intent == UniversalIntent.MESSAGE_SEND &&
                context.hasNotificationReplyForRecipient &&
                isAllowed(DirectRouteKind.NOTIFICATION_REMOTE_INPUT)
            ) {
                return DirectRouteDecision(
                    supported = true,
                    routeKind = DirectRouteKind.NOTIFICATION_REMOTE_INPUT,
                    targetPackage = resolveUniqueApp(goal.targetAppQuery, context.installedApps)?.packageName,
                    verificationExpectation = "Notification RemoteInput quick-reply dispatched and verified",
                    reason = "Active replyable notification exists for recipient.",
                )
            }
            if (isAllowed(DirectRouteKind.COMMUNICATION_WORKFLOW) && !goal.recipient.isNullOrBlank()) {
                val app = resolveUniqueApp(goal.targetAppQuery, context.installedApps)
                return DirectRouteDecision(
                    supported = true,
                    routeKind = DirectRouteKind.COMMUNICATION_WORKFLOW,
                    targetPackage = app?.packageName,
                    verificationExpectation = "Chat screen for ${goal.recipient} opened and verified",
                    reason = "Existing CommunicationWorkflowController deep-link route available.",
                )
            }
        }

        return unsupported("No supported direct route for ${goal.actionType}; proceed with universal UI recognition.")
    }

    fun resolveUniqueApp(query: String?, installedApps: List<InstalledAppInfo>): InstalledAppInfo? {
        val norm = query?.trim()
            ?.replace(Regex("""\s+(?:app|application)$""", RegexOption.IGNORE_CASE), "")
            ?.trim()
            ?.lowercase(Locale.US)
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        // 1. Exact package match
        installedApps.firstOrNull { it.packageName.equals(norm, ignoreCase = true) }?.let { return it }
        // 2. Exact label match
        val exactLabel = installedApps.filter { it.label.equals(norm, ignoreCase = true) }
        if (exactLabel.size == 1) return exactLabel.first()
        // 3. Unique contains match (refuse to guess if multiple distinct apps match ambiguously)
        val partial = installedApps.filter { it.label.lowercase(Locale.US).contains(norm) }
        if (partial.size == 1) return partial.first()
        // Prefer standard single browser/app match when exact token matches word boundary
        val wordRegex = Regex("""\b${Regex.escape(norm)}\b""")
        val wordMatches = installedApps.filter { wordRegex.containsMatchIn(it.label.lowercase(Locale.US)) }
        return if (wordMatches.size == 1) wordMatches.first() else null
    }

    private fun unsupported(reason: String) = DirectRouteDecision(
        supported = false,
        routeKind = DirectRouteKind.UNSUPPORTED,
        reason = reason,
    )
}
