package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import com.example.connectors.GoogleAuthOutcome
import com.example.model.ConversationStyleMode
import com.example.model.GoogleConnectorService
import com.example.model.LanguageMode
import com.example.model.LavaAssistantUiState
import com.example.model.LavaCommand
import com.example.service.LavaSessionController
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

class LavaViewModel(application: Application) : AndroidViewModel(application) {
    private val controller = LavaSessionController.getInstance(application)

    val uiState: StateFlow<LavaAssistantUiState> = controller.uiState
    val oauthConsentEvents: SharedFlow<GoogleAuthOutcome.NeedsUserConsent> = controller.oauthConsentEvents

    fun registerLocalBackHandler(handler: (() -> Boolean)?) {
        controller.registerLocalBackHandler(handler)
    }

    fun startSession() = controller.startSession()

    fun stopSession() = controller.stopSession()

    fun interruptAssistantNow() = controller.interruptAssistantNow()

    fun stopAutonomousTaskNow() = controller.stopAutonomousTaskNow()

    fun approvePendingConfirmation() = controller.approvePendingConfirmation()

    fun rejectPendingConfirmation() = controller.rejectPendingConfirmation()

    fun toggleMute() = controller.toggleMute()

    fun createScreenShareConsentIntent(): Intent = controller.createScreenShareConsentIntent()

    fun startScreenSharing(resultCode: Int, data: Intent) =
        controller.startScreenSharing(resultCode, data)

    fun stopScreenSharing() = controller.stopScreenSharing()

    fun captureScreenFrameNow() = controller.captureScreenFrameNow()

    fun submitTextCommand(text: String) = controller.submitTextCommand(text)

    fun executeDirectCommand(command: LavaCommand) =
        controller.executeDirectCommandForVerification(command)

    fun refreshInstalledApps() = controller.refreshInstalledApps()

    fun refreshAccessibilityStatus() = controller.refreshAccessibilityStatus()

    fun refreshOverlayPermissionStatus() = controller.refreshOverlayPermissionStatus()

    fun refreshAllPermissionStatuses() = controller.refreshAllPermissionStatuses()

    fun onStorageFolderGranted(treeUri: Uri) = controller.onStorageFolderGranted(treeUri)

    fun connectGoogleService(service: GoogleConnectorService) = controller.connectGoogleService(service)

    fun handleGoogleOAuthConsentResult(
        service: GoogleConnectorService,
        resultCode: Int,
        data: Intent?,
    ) = controller.handleGoogleOAuthConsentResult(service, resultCode, data)

    fun disconnectGoogleService(service: GoogleConnectorService) = controller.disconnectGoogleService(service)

    fun activateVisualizationOverlay(): Boolean = controller.activateVisualizationOverlay()

    fun minimizeVisualizationOverlay() = controller.minimizeVisualizationOverlay()

    fun closeVisualizationOverlay() = controller.closeVisualizationOverlay()

    fun triggerLiveVisualExplanation(
        focusQuery: String = "",
        mode: com.example.visualization.VisualizationMode = com.example.visualization.VisualizationMode.EXPLAIN_SCREEN,
    ) = controller.triggerLiveVisualExplanation(focusQuery, mode)

    fun setOnboardingCompleted(completed: Boolean) = controller.setOnboardingCompleted(completed)

    fun saveCustomGeminiApiKey(apiKey: String) = controller.saveCustomGeminiApiKey(apiKey)

    fun reconnectSession() = controller.reconnectSession()

    fun setLanguageMode(mode: LanguageMode) = controller.setLanguageMode(mode)

    fun setBargeInSensitivity(value: Float) = controller.setBargeInSensitivity(value)

    fun setContinuousListening(enabled: Boolean) = controller.setContinuousListening(enabled)

    fun setContinuousScreenObserve(enabled: Boolean) = controller.setContinuousScreenObserve(enabled)

    fun setScreenIntervalMs(intervalMs: Long) = controller.setScreenIntervalMs(intervalMs)

    fun setWaitingOperationIntervalMs(intervalMs: Long) = controller.setWaitingOperationIntervalMs(intervalMs)

    fun setVoiceRepliesEnabled(enabled: Boolean) = controller.setVoiceRepliesEnabled(enabled)

    fun setSelectedVoiceName(voiceName: String) = controller.setSelectedVoiceName(voiceName)

    fun setConversationStyle(style: ConversationStyleMode) = controller.setConversationStyle(style)

    fun getConfiguredApiKey(): String? = controller.getConfiguredApiKey()

    fun clearError() = controller.clearError()
}
