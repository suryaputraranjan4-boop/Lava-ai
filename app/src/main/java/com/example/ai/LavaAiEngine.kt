package com.example.ai

import com.example.model.CommandExecutionResult
import com.example.model.ConversationStyleMode
import com.example.model.InstalledAppInfo
import com.example.model.LanguageMode
import com.example.model.LavaCommand
import com.example.model.ScreenFrameMetadata
import kotlinx.coroutines.flow.SharedFlow

/**
 * Real-time events emitted by [LavaAiEngine] over the Gemini Live session.
 */
sealed interface LavaAiEvent {
    data class SessionConnected(val modelLabel: String) : LavaAiEvent
    data class AudioOutputChunk(val pcm24kBytes: ByteArray) : LavaAiEvent
    data class UserTranscriptDelta(val textDelta: String) : LavaAiEvent
    data class AssistantTranscriptDelta(val textDelta: String) : LavaAiEvent
    data object TurnCompleted : LavaAiEvent
    data object ServerInterrupted : LavaAiEvent

    data class ToolCallRequested(
        val callId: String,
        val functionName: String,
        val command: LavaCommand,
        val rationale: String,
    ) : LavaAiEvent

    data class ToolCallCancelled(val callIds: List<String>) : LavaAiEvent
    data class ConnectionError(val message: String) : LavaAiEvent
    data object Disconnected : LavaAiEvent
}

/**
 * Single AI boundary for Lava backed directly by the Gemini Live API WebSocket.
 */
interface LavaAiEngine {
    val isApiKeyConfigured: Boolean
    val events: SharedFlow<LavaAiEvent>

    fun updateUserApiKey(apiKey: String?)

    fun updateMemoryContext(memoryContext: String?)

    fun updateSelectedVoice(voiceName: String)

    fun updateConversationStyle(style: ConversationStyleMode)

    fun updateConnectedServicesSummary(summary: String?)

    fun getConfiguredApiKey(): String?

    suspend fun connect(
        languageMode: LanguageMode,
        bargeInSensitivity: Float,
        screenMetadata: ScreenFrameMetadata?,
        installedApps: List<InstalledAppInfo>,
    )

    suspend fun disconnect()

    fun sendAudioChunk(pcm16k: ByteArray, normalizedLevel: Float)

    fun sendScreenFrame(jpegBytes: ByteArray, metadata: ScreenFrameMetadata)

    /**
     * Local voice barge-in signal: discards buffered uplink/output state and prioritizes new voice input.
     */
    fun notifyUserBargeIn()

    fun sendUserCommand(
        text: String,
        languageMode: LanguageMode,
        bargeInSensitivity: Float,
        latestScreen: ScreenFrameMetadata?,
        installedApps: List<InstalledAppInfo>,
    )

    fun sendToolResult(
        callId: String,
        functionName: String,
        result: CommandExecutionResult,
        updatedScreen: ScreenFrameMetadata?,
        installedAppsSnapshot: List<InstalledAppInfo>? = null,
    )

    fun release()
}
