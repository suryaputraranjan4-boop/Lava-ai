package com.example.execution

import com.example.control.UiElementSnapshot
import com.example.screen.RecognitionLevel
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
     * Strictly prevents typing search text into a message composer, URLs into a generic field,
     * or tapping microphone/voice buttons when targeting search/text fields.
     */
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
