package com.example.execution

import com.example.control.UiElementSnapshot
import com.example.model.InstalledAppInfo
import com.example.model.ScrollDirection
import com.example.screen.PixelBounds
import com.example.screen.RecognitionLevel
import java.util.Locale

/**
 * Canonical normalized action set shared across ALL command entry points:
 * local deterministic NLP, Gemini Flash JSON planner, streaming transcripts, and Gemini Live tool calls.
 */
enum class CanonicalActionType {
    OPEN_APP,
    OPEN_URL,
    SEARCH,
    FIND,
    CLICK,
    TYPE,
    SUBMIT,
    SCROLL,
    SWIPE,
    BACK,
    HOME,
    CALL,
    SEND_MESSAGE,
    SHARE,
    DOWNLOAD,
    WAIT,
    VERIFY,
    OPEN_FILE,
    ATTACH_FILE,
    NOTIFICATION_PANEL,
}

/**
 * Universal action vocabulary used by [UniversalExecutionCoordinator].
 */
enum class UniversalActionType {
    OPEN_APP,
    OPEN_URL,
    TYPE,
    SUBMIT,
    CLICK,
    LONG_PRESS,
    FIND_ELEMENT,
    SELECT_ITEM,
    SCROLL,
    SWIPE,
    BACK,
    HOME,
    CALL,
    MESSAGE_SEND,
    SHARE,
    DOWNLOAD,
    WAIT,
    VERIFY,
    OPEN_FILE,
    ATTACH_FILE,
    NOTIFICATION_PANEL,
}

/**
 * Universal semantic UI roles shared across ALL applications (zero app-specific automation rules).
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
    VOICE_INPUT,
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
    SKIPPED,
    BLOCKED_CONFIRMATION,
}

enum class DirectRouteKind {
    NONE,
    LAUNCH_APP_INTENT,
    ACTION_VIEW_URL,
    ACTION_VIEW_SEARCH_URL,
    ANDROID_IN_APP_SEARCH_INTENT,
    DIRECT_WHATSAPP_CHAT,
    DIRECT_SMS_CHAT,
    DIRECT_PHONE_CALL,
    SYSTEM_BACK_OR_HOME,
    NOTIFICATION_PANEL_INTENT,
}

data class DirectRouteContext(
    val installedApps: List<InstalledAppInfo> = emptyList(),
    val activePackage: String? = null,
    val failedRoutesForGoal: Set<DirectRouteKind> = emptySet(),
    val explicitDestinationRequested: Boolean = false,
)

data class DirectRouteDecision(
    val supported: Boolean,
    val routeKind: DirectRouteKind = DirectRouteKind.NONE,
    val reason: String = "",
)

data class ScreenTarget(
    val recognitionMethod: RecognitionLevel,
    val pixelX: Int,
    val pixelY: Int,
    val bounds: PixelBounds? = null,
    val textOrLabel: String? = null,
    val semanticRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    val confidence: Float = 0f,
    val isValidated: Boolean = true,
    val isAmbiguous: Boolean = false,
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
    val detail: String,
    val targetPackage: String? = null,
    val errorReason: String? = null,
)

data class VerificationResult(
    val status: VerificationStatus,
    val summary: String,
    val observedPackage: String? = null,
)

data class ExecutionGoal(
    val id: String,
    val index: Int,
    val description: String,
    val actionType: UniversalActionType,
    val targetAppQuery: String? = null,
    val targetAppPackage: String? = null,
    val targetElementQuery: String? = null,
    val targetRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    val inputText: String? = null,
    val destinationUrlOrDeepLink: String? = null,
    val recipient: String? = null,
    val scrollDirection: ScrollDirection? = null,
    val expectedResult: String = "",
    val preconditions: List<String> = emptyList(),
    val dependencies: List<String> = emptyList(),
    val requiresConfirmation: Boolean = false,
    val status: ExecutionGoalStatus = ExecutionGoalStatus.PENDING,
    val retryCount: Int = 0,
)

data class StructuredCommandIntent(
    val originalCommand: String,
    val desiredOutcome: String,
    val isDeterministicRoutable: Boolean,
    val explicitDestinationRequested: Boolean = false,
    val steps: List<ExecutionStep> = emptyList(),
)

data class VerifiedFileArtifact(
    val name: String,
    val uriOrPath: String,
    val sizeBytes: Long = 0L,
    val isPartialTemp: Boolean = false,
    val lastModifiedMs: Long = 0L,
) {
    val isCompleteCandidate: Boolean
        get() = !isPartialTemp && sizeBytes > 0L && !hasPartialExtension(name)

    companion object {
        private val partialExtensions = setOf(
            ".crdownload",
            ".part",
            ".tmp",
            ".download",
            ".partial",
            ".temp",
            ".uploading",
        )

        fun hasPartialExtension(fileName: String): Boolean {
            val lower = fileName.trim().lowercase(Locale.US)
            return partialExtensions.any { lower.endsWith(it) }
        }
    }
}

/**
 * Compact live execution progress state published to [com.example.model.LavaAssistantUiState].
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
 * Single unified bridge from raw text to [StructuredCommandIntent] via [StepExecutionPlanner].
 */
object UniversalCommandRouter {
    fun parseCommand(
        rawCommand: String,
        installedApps: List<InstalledAppInfo> = emptyList(),
    ): StructuredCommandIntent {
        val classification = StepExecutionPlanner.classify(rawCommand, installedApps)
        return when (classification) {
            is CommandClassification.ActionPlan -> StructuredCommandIntent(
                originalCommand = rawCommand,
                desiredOutcome = classification.task.summaryTitle,
                isDeterministicRoutable = true,
                explicitDestinationRequested = StepExecutionPlanner.isBrowserAppQueryOrPackage(rawCommand),
                steps = classification.task.steps,
            )
            else -> StructuredCommandIntent(
                originalCommand = rawCommand,
                desiredOutcome = rawCommand,
                isDeterministicRoutable = false,
            )
        }
    }
}

object DynamicGoalPlanner {
    fun buildInitialPlan(intent: StructuredCommandIntent): List<ExecutionGoal> {
        val prevIds = mutableListOf<String>()
        return intent.steps.mapIndexed { idx, step ->
            val id = step.id.ifBlank { "goal_${idx + 1}" }
            val actionType = when (step.actionKind) {
                StepActionKind.OPEN_APP -> UniversalActionType.OPEN_APP
                StepActionKind.OPEN_URL,
                StepActionKind.OPEN_BROWSER_SEARCH_URL -> UniversalActionType.OPEN_URL
                StepActionKind.TYPE_TEXT,
                StepActionKind.TYPE_INTO_MESSAGE_BOX,
                StepActionKind.IN_APP_SEARCH_INTENT,
                StepActionKind.IN_APP_UI_SEARCH -> UniversalActionType.TYPE
                StepActionKind.SCROLL_SCREEN -> UniversalActionType.SCROLL
                StepActionKind.SWIPE_SCREEN -> UniversalActionType.SWIPE
                StepActionKind.NAVIGATE_BACK -> UniversalActionType.BACK
                StepActionKind.NAVIGATE_HOME -> UniversalActionType.HOME
                StepActionKind.DIRECT_PHONE_CALL -> UniversalActionType.CALL
                StepActionKind.DIRECT_WHATSAPP_CHAT,
                StepActionKind.DIRECT_SMS_CHAT,
                StepActionKind.CLICK_SEND_BUTTON -> UniversalActionType.MESSAGE_SEND
                StepActionKind.SHARE_WHATSAPP_MEDIA -> UniversalActionType.SHARE
                StepActionKind.WAIT_SETTLE,
                StepActionKind.WAIT_FOR_CONDITION -> UniversalActionType.WAIT
                StepActionKind.VERIFY_CONDITION -> UniversalActionType.VERIFY
                StepActionKind.OPEN_FILE -> UniversalActionType.OPEN_FILE
                StepActionKind.ATTACH_FILE -> UniversalActionType.ATTACH_FILE
                StepActionKind.DOWNLOAD_FILE -> UniversalActionType.DOWNLOAD
                StepActionKind.NOTIFICATION_PANEL -> UniversalActionType.NOTIFICATION_PANEL
                else -> UniversalActionType.CLICK
            }
            val deps = if (step.dependencies.isNotEmpty()) step.dependencies else prevIds.lastOrNull()?.let { listOf(it) }.orEmpty()
            prevIds.add(id)
            ExecutionGoal(
                id = id,
                index = idx + 1,
                description = step.title,
                actionType = actionType,
                targetAppQuery = step.targetAppQuery,
                targetAppPackage = step.targetPackage,
                targetElementQuery = step.targetElementQuery,
                targetRole = when (step.actionKind) {
                    StepActionKind.IN_APP_UI_SEARCH, StepActionKind.IN_APP_SEARCH_INTENT -> SemanticUiRole.SEARCH_INPUT
                    StepActionKind.TYPE_INTO_MESSAGE_BOX -> SemanticUiRole.MESSAGE_COMPOSER
                    StepActionKind.CLICK_SEND_BUTTON -> SemanticUiRole.SEND_BUTTON
                    StepActionKind.TYPE_TEXT -> SemanticUiRole.TEXT_INPUT
                    else -> SemanticUiRole.UNKNOWN
                },
                inputText = step.textPayload,
                destinationUrlOrDeepLink = step.url,
                recipient = step.recipient,
                scrollDirection = step.scrollDirection,
                dependencies = deps,
                requiresConfirmation = step.requiresConfirmation,
            )
        }
    }
}

object DirectActionResolver {
    fun evaluateForGoal(goal: ExecutionGoal, context: DirectRouteContext): DirectRouteDecision {
        val candidate = when (goal.actionType) {
            UniversalActionType.OPEN_APP -> DirectRouteKind.LAUNCH_APP_INTENT
            UniversalActionType.OPEN_URL -> if (goal.destinationUrlOrDeepLink?.contains("search") == true) {
                DirectRouteKind.ACTION_VIEW_SEARCH_URL
            } else {
                DirectRouteKind.ACTION_VIEW_URL
            }
            UniversalActionType.TYPE -> if (!goal.targetAppPackage.isNullOrBlank() &&
                !StepExecutionPlanner.isBrowserAppQueryOrPackage(goal.targetAppPackage) &&
                goal.targetRole == SemanticUiRole.SEARCH_INPUT
            ) {
                DirectRouteKind.ANDROID_IN_APP_SEARCH_INTENT
            } else {
                DirectRouteKind.NONE
            }
            UniversalActionType.CALL -> DirectRouteKind.DIRECT_PHONE_CALL
            UniversalActionType.MESSAGE_SEND -> DirectRouteKind.DIRECT_WHATSAPP_CHAT
            UniversalActionType.BACK, UniversalActionType.HOME -> DirectRouteKind.SYSTEM_BACK_OR_HOME
            UniversalActionType.NOTIFICATION_PANEL -> DirectRouteKind.NOTIFICATION_PANEL_INTENT
            else -> DirectRouteKind.NONE
        }
        if (candidate == DirectRouteKind.NONE || candidate in context.failedRoutesForGoal) {
            return DirectRouteDecision(supported = false, routeKind = DirectRouteKind.NONE, reason = "No direct route available")
        }
        return DirectRouteDecision(supported = true, routeKind = candidate, reason = "Supported via $candidate")
    }
}

/**
 * Universal semantic UI classifier shared across every application.
 * Infers [SemanticUiRole] purely from live Accessibility attributes and context — never app-specific rules.
 */
object UniversalSemanticClassifier {
    private val voiceTokens = listOf(
        "voice search", "voice_search", "voice input", "microphone", "mic_button", "btn_mic",
        "ic_mic", "speak now", "dictate", "voice query", "audio search", "search by voice",
    )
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

    fun isVoiceOrMicLabel(rawLabel: String?, resourceId: String? = null): Boolean {
        val labelLow = rawLabel?.trim()?.lowercase(Locale.US).orEmpty()
        val idLow = resourceId?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
        val combined = "$idLow $labelLow".trim()
        if (combined.isEmpty()) return false
        if (voiceTokens.any { combined.contains(it) }) return true
        return Regex("""\bmic\b|\bvoice\b""").containsMatchIn(combined) &&
            !combined.contains("search bar") && !combined.contains("search box")
    }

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
        if (!isEditableLike && isVoiceOrMicLabel("$text $desc $hint", id)) {
            return SemanticUiRole.VOICE_INPUT
        }

        if (isEditableLike) {
            if (addressTokens.any { combined.contains(it) }) return SemanticUiRole.ADDRESS_INPUT
            if (composerTokens.any { combined.contains(it) }) return SemanticUiRole.MESSAGE_COMPOSER
            if (searchTokens.any { combined.contains(it) } || cls.contains("search")) return SemanticUiRole.SEARCH_INPUT
            return SemanticUiRole.TEXT_INPUT
        }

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

    fun isRoleCompatible(candidateRole: SemanticUiRole, expectedRole: SemanticUiRole): Boolean {
        if (expectedRole == SemanticUiRole.UNKNOWN) return true
        if (candidateRole == expectedRole) return true
        if (candidateRole == SemanticUiRole.VOICE_INPUT && expectedRole != SemanticUiRole.VOICE_INPUT) {
            return false
        }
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

    fun isCandidateCompatibleWithTarget(
        expectedRole: SemanticUiRole,
        candidateRole: SemanticUiRole,
        candidateLabel: String?,
        candidateResourceId: String? = null,
    ): Boolean {
        if (expectedRole != SemanticUiRole.VOICE_INPUT &&
            expectedRole != SemanticUiRole.UNKNOWN &&
            isVoiceOrMicLabel(candidateLabel, candidateResourceId)
        ) {
            return false
        }
        return isRoleCompatible(candidateRole, expectedRole)
    }
}
