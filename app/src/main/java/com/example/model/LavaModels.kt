package com.example.model

import android.graphics.Bitmap
import com.example.execution.ExecutionProgressSnapshot

enum class LanguageMode(val displayName: String, val shortCode: String) {
    AUTO("Auto (EN / Hinglish / HI)", "AUTO"),
    ENGLISH("English", "EN"),
    HINGLISH("Hinglish", "HI-EN"),
    HINDI("हिन्दी (Hindi)", "HI"),
}

enum class ConversationStyleMode(
    val displayName: String,
    val tagline: String,
    val systemPromptGuidance: String,
) {
    FRIENDLY_TALK(
        displayName = "Friendly Talk",
        tagline = "Warm, casual, natural, and strictly concise",
        systemPromptGuidance = "CONVERSATION STYLE: FRIENDLY TALK. Speak warmly, naturally, and approachably like a helpful friend. Be strictly concise: keep replies to 1-2 short natural sentences with zero filler, zero rambling, and zero unnecessary repetition unless the user explicitly asks for full detail.",
    ),
    OFFICIAL_TALK(
        displayName = "Official Talk",
        tagline = "Polite, crisp, professional, and strictly concise",
        systemPromptGuidance = "CONVERSATION STYLE: OFFICIAL TALK. Speak politely, crisply, and professionally like an executive assistant. Use clear, formal, respectful phrasing with zero slang. Be strictly concise: keep replies to 1-2 short direct sentences with zero filler or verbosity unless the user explicitly asks for full detail.",
    );

    companion object {
        fun fromStored(value: String?): ConversationStyleMode =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) } ?: FRIENDLY_TALK
    }
}

enum class GoogleConnectorService(
    val key: String,
    val displayName: String,
    val subtitle: String,
    val scopes: List<String>,
    val isSupportedForPersonalAccounts: Boolean = true,
    val limitationNote: String? = null,
) {
    ACCOUNT(
        key = "account",
        displayName = "Google Account",
        subtitle = "Identity, email profile, and connected Google session",
        scopes = listOf(
            "https://www.googleapis.com/auth/userinfo.email",
            "https://www.googleapis.com/auth/userinfo.profile",
        ),
    ),
    GMAIL(
        key = "gmail",
        displayName = "Gmail",
        subtitle = "List, search, read, draft, and send emails (confirmation required)",
        scopes = listOf(
            "https://www.googleapis.com/auth/userinfo.email",
            "https://www.googleapis.com/auth/gmail.modify",
        ),
    ),
    DRIVE(
        key = "drive",
        displayName = "Google Drive",
        subtitle = "Search, list, read, and create Drive files",
        scopes = listOf(
            "https://www.googleapis.com/auth/userinfo.email",
            "https://www.googleapis.com/auth/drive.readonly",
            "https://www.googleapis.com/auth/drive.file",
        ),
    ),
    CONTACTS(
        key = "contacts",
        displayName = "Google Contacts",
        subtitle = "Search and resolve contacts from Google People API",
        scopes = listOf(
            "https://www.googleapis.com/auth/userinfo.email",
            "https://www.googleapis.com/auth/contacts.readonly",
        ),
    ),
    CALENDAR(
        key = "calendar",
        displayName = "Google Calendar",
        subtitle = "List upcoming events and create calendar schedules",
        scopes = listOf(
            "https://www.googleapis.com/auth/userinfo.email",
            "https://www.googleapis.com/auth/calendar",
        ),
    ),
    PHOTOS(
        key = "photos",
        displayName = "Google Photos (Picker)",
        subtitle = "Open official Google Photos Picker session for user-selected media",
        scopes = listOf(
            "https://www.googleapis.com/auth/userinfo.email",
            "https://www.googleapis.com/auth/photospicker.mediaitems.readonly",
        ),
        limitationNote = "Google retired unrestricted Photos Library read scopes in 2025; access uses the official Google Photos Picker session where you choose items.",
    ),
    TASKS(
        key = "tasks",
        displayName = "Google Tasks",
        subtitle = "View, create, and complete task lists and reminders",
        scopes = listOf(
            "https://www.googleapis.com/auth/userinfo.email",
            "https://www.googleapis.com/auth/tasks",
        ),
    ),
    KEEP(
        key = "keep",
        displayName = "Google Keep",
        subtitle = "Workspace Enterprise API restriction",
        scopes = emptyList(),
        isSupportedForPersonalAccounts = false,
        limitationNote = "Google Keep API only supports Google Workspace enterprise Domain-Wide Delegation and is unavailable for personal @gmail.com OAuth accounts. Use Google Tasks for connected checklists/notes.",
    );

    companion object {
        fun fromKey(key: String?): GoogleConnectorService? =
            entries.firstOrNull { it.key.equals(key?.trim(), ignoreCase = true) || it.name.equals(key?.trim(), ignoreCase = true) }
    }
}

data class GoogleServiceStatus(
    val service: GoogleConnectorService,
    val isConnected: Boolean = false,
    val accountEmail: String? = null,
    val statusDetail: String = "Not connected",
    val lastError: String? = null,
    val isBusy: Boolean = false,
)

data class ActiveNotificationItem(
    val key: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val subText: String = "",
    val postedAtMs: Long = 0L,
    val canReply: Boolean = false,
    val actionLabels: List<String> = emptyList(),
)

data class PendingConfirmationRequest(
    val id: String,
    val title: String,
    val description: String,
    val actionSummary: String,
    val confirmLabel: String = "Confirm",
)

enum class LavaSessionPhase {
    IDLE,
    CONNECTING,
    LISTENING,
    THINKING,
    SPEAKING,
    INTERRUPTED,
    EXECUTING_TOOL,
    DISCONNECTED,
    ERROR,
}

enum class PermissionGrantState(val label: String) {
    NOT_REQUESTED("Not requested"),
    AWAITING_APPROVAL("Awaiting approval"),
    GRANTED("Granted"),
    DENIED("Denied"),
    REQUIRES_MANUAL_SETTINGS("Enable in Settings"),
}

enum class ScrollDirection(val apiValue: String) {
    UP("UP"),
    DOWN("DOWN"),
    LEFT("LEFT"),
    RIGHT("RIGHT"),
}

sealed interface LavaCommand {
    val commandName: String

    data class Touch(
        val x: Float,
        val y: Float,
        val normalized: Boolean = true,
        val targetLabel: String? = null,
        val box2d: List<Float>? = null,
    ) : LavaCommand {
        override val commandName: String = "TOUCH"
    }

    data class DoubleTap(
        val x: Float,
        val y: Float,
        val normalized: Boolean = true,
        val targetLabel: String? = null,
        val box2d: List<Float>? = null,
    ) : LavaCommand {
        override val commandName: String = "DOUBLE_TAP"
    }

    data class LongPress(
        val x: Float,
        val y: Float,
        val durationMs: Long = 600L,
        val normalized: Boolean = true,
        val targetLabel: String? = null,
        val box2d: List<Float>? = null,
    ) : LavaCommand {
        override val commandName: String = "LONG_PRESS"
    }

    data class Swipe(
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val durationMs: Long = 320L,
        val normalized: Boolean = true,
    ) : LavaCommand {
        override val commandName: String = "SWIPE"
    }

    data class Scroll(
        val direction: ScrollDirection,
        val distancePx: Int = 520,
    ) : LavaCommand {
        override val commandName: String = "SCROLL"
    }

    data class TypeText(
        val text: String,
        val expectedRole: String? = null,
    ) : LavaCommand {
        override val commandName: String = "TYPE_TEXT"
    }

    data object PressBack : LavaCommand {
        override val commandName: String = "PRESS_BACK"
    }

    data object PressHome : LavaCommand {
        override val commandName: String = "PRESS_HOME"
    }

    data class OpenApp(
        val packageName: String,
        val appLabel: String? = null,
    ) : LavaCommand {
        override val commandName: String = "OPEN_APP"
    }

    data class Wait(
        val durationMs: Long = 800L,
    ) : LavaCommand {
        override val commandName: String = "WAIT"
    }

    data class WaitForScreenChange(
        val timeoutMs: Long = 10_000L,
        val pollIntervalMs: Long = 900L,
        val waitReason: String = "",
    ) : LavaCommand {
        override val commandName: String = "WAIT_FOR_SCREEN_CHANGE"
    }

    data class VisualInteract(
        val goal: String,
    ) : LavaCommand {
        override val commandName: String = "VISUAL_INTERACT"
    }

    data class VisualizeScreen(
        val focusQuery: String = "",
    ) : LavaCommand {
        override val commandName: String = "VISUALIZE_SCREEN"
    }

    data class GuideTap(
        val goal: String,
    ) : LavaCommand {
        override val commandName: String = "GUIDE_TAP"
    }

    data object CaptureScreen : LavaCommand {
        override val commandName: String = "CAPTURE_SCREEN"
    }

    data object ListInstalledApps : LavaCommand {
        override val commandName: String = "LIST_INSTALLED_APPS"
    }

    data class NotificationPanel(
        val action: String,
        val direction: String? = null,
        val targetLabel: String? = null,
    ) : LavaCommand {
        override val commandName: String = "NOTIFICATION_PANEL"
    }

    data class NotificationsOp(
        val action: String,
        val appOrQuery: String? = null,
        val notificationKey: String? = null,
        val actionLabel: String? = null,
        val replyText: String? = null,
        val confirmed: Boolean = false,
    ) : LavaCommand {
        override val commandName: String = "NOTIFICATIONS"
    }

    data class CommunicationOp(
        val action: String,
        val recipient: String = "",
        val message: String = "",
        val confirmed: Boolean = false,
    ) : LavaCommand {
        override val commandName: String = "COMMUNICATION"
    }

    data class FileOp(
        val action: String,
        val pathOrQuery: String = "",
        val targetPath: String = "",
        val content: String = "",
        val mimeType: String = "",
        val confirmed: Boolean = false,
    ) : LavaCommand {
        override val commandName: String = "FILE_OPERATION"
    }

    data class GoogleWorkspaceOp(
        val service: String,
        val action: String,
        val query: String = "",
        val targetId: String = "",
        val to: String = "",
        val subject: String = "",
        val body: String = "",
        val startIso: String = "",
        val endIso: String = "",
        val confirmed: Boolean = false,
    ) : LavaCommand {
        override val commandName: String = "GOOGLE_WORKSPACE"
    }
}

data class ScreenFrameMetadata(
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val rotationDegrees: Int,
    val capturedAtMs: Long,
    val jpegByteSize: Int,
    val capturedWidthPx: Int = widthPx,
    val capturedHeightPx: Int = heightPx,
)

data class ScreenOverlayTarget(
    val commandLabel: String,
    val startNormX: Float,
    val startNormY: Float,
    val endNormX: Float? = null,
    val endNormY: Float? = null,
    val pixelLabel: String,
    val timestampMs: Long,
)

data class InstalledAppInfo(
    val label: String,
    val packageName: String,
)

enum class CommandExecutionStatus {
    EXECUTED,
    RESTRICTED_BY_ANDROID,
    FAILED,
}

data class CommandExecutionResult(
    val commandName: String,
    val status: CommandExecutionStatus,
    val message: String,
    val scaledCoordinatesLabel: String? = null,
    val requiresPrivilegedMechanism: Boolean = false,
    val targetOverlay: ScreenOverlayTarget? = null,
    val timestampMs: Long = System.currentTimeMillis(),
)

data class ToolExecutionLogEntry(
    val id: String,
    val timestampMs: Long,
    val commandName: String,
    val parametersSummary: String,
    val coordinatesSummary: String?,
    val status: CommandExecutionStatus,
    val detail: String,
    val verifiedWithFreshFrame: Boolean,
    val executionMethod: String? = null,
    val recognitionMethod: String? = null,
    val verificationStatus: String? = null,
)

enum class ConversationRole {
    USER,
    ASSISTANT,
    TOOL,
    SYSTEM,
}

data class ConversationMessage(
    val id: String,
    val role: ConversationRole,
    val text: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val wasInterrupted: Boolean = false,
    val toolStatus: CommandExecutionStatus? = null,
)

data class LavaPreferences(
    val languageMode: LanguageMode = LanguageMode.AUTO,
    val bargeInSensitivity: Float = 0.60f,
    val continuousListening: Boolean = true,
    val continuousScreenObserve: Boolean = false,
    val screenIntervalMs: Long = 2000L,
    val waitingOperationIntervalMs: Long = 5000L,
    val voiceRepliesEnabled: Boolean = true,
    val onboardingCompleted: Boolean = false,
    val customGeminiApiKey: String = "",
    val selectedVoiceName: String = "Aoede",
    val conversationStyle: ConversationStyleMode = ConversationStyleMode.FRIENDLY_TALK,
    val connectedGoogleEmail: String = "",
    val connectedGoogleServices: Set<String> = emptySet(),
    val grantedStorageTreeUris: Set<String> = emptySet(),
)

data class LavaAssistantUiState(
    val phase: LavaSessionPhase = LavaSessionPhase.IDLE,
    val isSessionActive: Boolean = false,
    val isMuted: Boolean = false,
    val isScreenSharing: Boolean = false,
    val isAccessibilityEnabled: Boolean = false,
    val isOverlayPermissionGranted: Boolean = false,
    val isNotificationListenerEnabled: Boolean = false,
    val isFileAccessGranted: Boolean = false,
    val grantedFoldersCount: Int = 0,
    val isContactsPermissionGranted: Boolean = false,
    val isCalendarPermissionGranted: Boolean = false,
    val isVisualizationOverlayActive: Boolean = false,
    val isVisualizationMinimized: Boolean = false,
    val isVisualizationAnalyzing: Boolean = false,
    val visualizationTopic: String? = null,
    val isForegroundServiceRunning: Boolean = false,
    val isApiKeyConfigured: Boolean = false,
    val activeModelLabel: String = "Gemini Live",
    val micAmplitude: Float = 0f,
    val speechAmplitude: Float = 0f,
    val bargeInCount: Int = 0,
    val capturedFramesCount: Int = 0,
    val latestScreenMeta: ScreenFrameMetadata? = null,
    val latestScreenPreview: Bitmap? = null,
    val latestOverlayTarget: ScreenOverlayTarget? = null,
    val installedApps: List<InstalledAppInfo> = emptyList(),
    val messages: List<ConversationMessage> = emptyList(),
    val toolLogs: List<ToolExecutionLogEntry> = emptyList(),
    val connectedGoogleEmail: String? = null,
    val googleServiceStatuses: List<GoogleServiceStatus> = GoogleConnectorService.entries.map {
        GoogleServiceStatus(
            service = it,
            isConnected = false,
            statusDetail = if (it.isSupportedForPersonalAccounts) "Not connected" else "Enterprise API only",
        )
    },
    val activeNotifications: List<ActiveNotificationItem> = emptyList(),
    val pendingConfirmation: PendingConfirmationRequest? = null,
    val isAutonomousTaskRunning: Boolean = false,
    val autonomousStepCount: Int = 0,
    val executionProgress: ExecutionProgressSnapshot? = null,
    val preferences: LavaPreferences = LavaPreferences(),
    val isPreferencesLoaded: Boolean = false,
    val lastError: String? = null,
)
