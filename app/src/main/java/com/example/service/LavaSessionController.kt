package com.example.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.ai.GeminiLiveAiEngine
import com.example.ai.LavaAiEngine
import com.example.ai.LavaAiEvent
import com.example.audio.VoiceAudioPipeline
import com.example.connectors.GoogleAuthOutcome
import com.example.connectors.GoogleWorkspaceConnector
import com.example.control.CommunicationWorkflowController
import com.example.control.DeviceCommandExecutor
import com.example.control.InstalledAppResolver
import com.example.control.LavaAccessibilityService
import com.example.data.LavaMemoryStore
import com.example.data.LavaPreferencesRepository
import com.example.execution.CommandClassification
import com.example.execution.CommandResolutionContext
import com.example.execution.DynamicTaskGraphController
import com.example.execution.ExecutionStep
import com.example.execution.FastAiCommandPlanner
import com.example.execution.LavaTimeScheduler
import com.example.execution.MidExecutionModificationKind
import com.example.execution.PlanRevisionMode
import com.example.execution.PlannedStepTask
import com.example.execution.RoutingPath
import com.example.execution.ScheduledTimeTask
import com.example.execution.StepActionKind
import com.example.execution.StepExecutionMode
import com.example.execution.StepExecutionOverlayState
import com.example.execution.StepExecutionPlanner
import com.example.execution.StepStatus
import com.example.execution.StepTaskRunResult
import com.example.execution.WorkflowCheckpointCodec
import com.example.execution.WorkflowExecutionContext
import com.example.files.LavaFileManager
import com.example.model.CommandExecutionResult
import com.example.model.CommandExecutionStatus
import com.example.model.ConversationMessage
import com.example.model.ConversationRole
import com.example.model.ConversationStyleMode
import com.example.model.GoogleConnectorService
import com.example.model.InstalledAppInfo
import com.example.model.LanguageMode
import com.example.model.LavaAssistantUiState
import com.example.model.LavaCommand
import com.example.model.LavaSessionPhase
import com.example.model.PendingConfirmationRequest
import com.example.model.ToolExecutionLogEntry
import com.example.notifications.LavaNotificationListenerService
import com.example.screen.PrecisionCoordinateMapper
import com.example.screen.ScreenCaptureManager
import com.example.visualization.LavaVisualExplanationEngine
import com.example.visualization.LavaVisualizationOverlayManager
import com.example.visualization.OverlayPresentationState
import com.example.visualization.VisualBeat
import com.example.visualization.VisualExplanationPlan
import com.example.visualization.VisualizationMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

private const val TAG = "LavaSessionController"

/**
 * Pure-Kotlin safety guard for autonomous multi-step execution:
 * - Detects immediate user STOP commands (English + Hindi/Hinglish)
 * - Detects explicit voice/text confirmation/cancellation replies
 * - Identifies consequential actions requiring user confirmation before execution
 */
object AutonomousTaskGuard {
    private val stopPhrases = setOf(
        "stop", "stop now", "stop everything", "cancel", "abort", "halt",
        "ruk", "ruko", "ruk jao", "band karo", "bas karo", "mat karo", "stop lava", "lava stop",
    )

    private val confirmPhrases = setOf(
        "yes", "confirm", "go ahead", "proceed", "do it", "approve", "ok send", "send it",
        "haan", "han", "haan kar do", "kar do", "bhej do", "theek hai",
    )

    private val rejectPhrases = setOf(
        "no", "cancel", "don't", "do not", "reject", "stop", "nahi", "mat bhejo", "mat karo", "cancel karo",
    )

    fun isStopCommand(text: String): Boolean {
        val norm = normalize(text)
        if (norm.isEmpty()) return false
        return norm in stopPhrases || norm.startsWith("stop ") && norm.length <= 24
    }

    fun isConfirmCommand(text: String): Boolean {
        val norm = normalize(text)
        return norm in confirmPhrases
    }

    fun isRejectCommand(text: String): Boolean {
        val norm = normalize(text)
        return norm in rejectPhrases
    }

    fun buildConfirmationIfRequired(callId: String, command: LavaCommand): PendingConfirmationRequest? {
        return when (command) {
            is LavaCommand.FileOp -> {
                val act = command.action.trim().lowercase(Locale.US)
                if (!command.confirmed && act in setOf("delete", "remove")) {
                    PendingConfirmationRequest(
                        id = callId,
                        title = "Confirm File Delete",
                        description = "Delete '${command.pathOrQuery}' in your granted storage folder?",
                        actionSummary = "Delete ${command.pathOrQuery}",
                        confirmLabel = "Delete",
                    )
                } else {
                    null
                }
            }

            // Messaging (WhatsApp, SMS, notification quick reply), calling, and email execute
            // directly step-by-step without repetitive confirmation popups.
            else -> null
        }
    }

    fun markConfirmed(command: LavaCommand): LavaCommand = when (command) {
        is LavaCommand.GoogleWorkspaceOp -> command.copy(confirmed = true)
        is LavaCommand.NotificationsOp -> command.copy(confirmed = true)
        is LavaCommand.CommunicationOp -> command.copy(confirmed = true)
        is LavaCommand.FileOp -> command.copy(confirmed = true)
        else -> command
    }

    private fun normalize(text: String): String =
        text.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9\\s']"), "").replace(Regex("\\s+"), " ")
}

/**
 * Process-scoped session controller shared between [LavaAssistantService] and the UI.
 *
 * Bridges full-duplex audio (16 kHz mic uplink + 24 kHz Gemini Live PCM downlink),
 * instant voice barge-in, MediaProjection screen frames, and pure Android command execution.
 */
class LavaSessionController private constructor(
    private val appContext: Context,
    private val aiEngine: LavaAiEngine = GeminiLiveAiEngine(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val preferencesRepo = LavaPreferencesRepository(appContext)
    private val memoryStore = LavaMemoryStore.getInstance(appContext)
    private val currentSessionId: String = UUID.randomUUID().toString()
    private val appResolver = InstalledAppResolver(appContext)
    private val googleConnector = GoogleWorkspaceConnector(appContext)
    private val fileManager = LavaFileManager(appContext)
    private val communicationController = CommunicationWorkflowController(appContext, googleConnector)
    private val timeScheduler = LavaTimeScheduler(appContext, memoryStore)

    private val _uiState = MutableStateFlow(
        LavaAssistantUiState(isApiKeyConfigured = aiEngine.isApiKeyConfigured)
    )
    val uiState: StateFlow<LavaAssistantUiState> = _uiState.asStateFlow()

    private val _oauthConsentEvents = MutableSharedFlow<GoogleAuthOutcome.NeedsUserConsent>(extraBufferCapacity = 4)
    val oauthConsentEvents: SharedFlow<GoogleAuthOutcome.NeedsUserConsent> = _oauthConsentEvents.asSharedFlow()

    private val connectorErrors = ConcurrentHashMap<GoogleConnectorService, String>()

    @Volatile
    private var busyConnectorService: GoogleConnectorService? = null

    @Volatile
    private var localBackHandler: (() -> Boolean)? = null

    private var activeUserTranscriptId: String? = null
    private var activeAssistantTranscriptId: String? = null
    private var activeToolStepJob: Job? = null
    private var activeStepExecutionJob: Job? = null
    @Volatile
    private var activeDynamicController: DynamicTaskGraphController? = null
    @Volatile
    private var activePlannedTask: PlannedStepTask? = null
    @Volatile
    private var activeWorkflowContext: WorkflowExecutionContext? = null
    @Volatile
    private var lastProvisionalPrefetchKey: String = ""
    private var liveToolSteps: MutableList<ExecutionStep> = mutableListOf()
    private var liveToolCommandLabel: String = ""
    @Volatile
    private var lastAutoPlannedUserMsgId: String? = null
    @Volatile
    private var lastBlockedUnavailableMsgId: String? = null
    @Volatile
    private var commandResolutionContext: CommandResolutionContext = CommandResolutionContext()
    private val fastAiCommandPlanner = FastAiCommandPlanner()
    private var toolQueueChannel = Channel<LavaAiEvent.ToolCallRequested>(Channel.UNLIMITED)
    private var toolQueueWorkerJob: Job? = null
    private val cancelledToolCallIds = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var pendingConfirmationDeferred: CompletableDeferred<Boolean>? = null

    private var activeVisualizationJob: Job? = null
    @Volatile
    private var suppressVoiceForwardForToolPlan: Boolean = false
    @Volatile
    private var pendingVoiceSelection: String? = null
    @Volatile
    private var isApplyingLiveVoiceSwitch: Boolean = false
    private var voicePersistJob: Job? = null
    private var liveVoiceApplyJob: Job? = null
    private val visualExplanationEngine = LavaVisualExplanationEngine()
    private val visualizationOverlayManager: LavaVisualizationOverlayManager by lazy {
        LavaVisualizationOverlayManager(
            appContext = appContext,
            onRequestExplainScreen = {
                triggerLiveVisualExplanation(focusQuery = "", mode = VisualizationMode.EXPLAIN_SCREEN)
            },
            onRequestTapGuide = {
                triggerLiveVisualExplanation(
                    focusQuery = "Identify the primary interactive action or setting on this screen and guide the user visually without auto-tapping.",
                    mode = VisualizationMode.TAP_GUIDE,
                )
            },
            onBeatNarrationChanged = { beat, plan ->
                syncBeatWithVoiceIfActive(beat, plan)
            },
            onPauseVoiceRequested = {
                if (audioPipeline.isSpeaking.value) {
                    interruptAssistantNow()
                }
            },
            onOverlayClosed = {
                activeVisualizationJob?.cancel()
                activeVisualizationJob = null
            },
            onStopStepsRequested = {
                stopAutonomousTaskNow()
            },
        )
    }

    private val screenCaptureManager = ScreenCaptureManager(
        context = appContext,
        onFrameCaptured = { frame ->
            aiEngine.sendScreenFrame(frame.jpegBytes, frame.metadata)
            _uiState.update { state ->
                state.copy(
                    isScreenSharing = true,
                    capturedFramesCount = state.capturedFramesCount + 1,
                    latestScreenMeta = frame.metadata,
                    latestScreenPreview = frame.bitmap,
                )
            }
        },
        onProjectionStopped = {
            _uiState.update { it.copy(isScreenSharing = false) }
            LavaAssistantService.refreshServiceNotification(appContext)
        },
    )

    private val commandExecutor = DeviceCommandExecutor(
        context = appContext,
        appResolver = appResolver,
        screenCaptureManager = screenCaptureManager,
        onLocalBackRequested = { localBackHandler?.invoke() ?: false },
        memoryStore = memoryStore,
        sessionIdProvider = { currentSessionId },
        apiKeyProvider = { aiEngine.getConfiguredApiKey() },
        googleConnector = googleConnector,
        fileManager = fileManager,
        communicationController = communicationController,
    )

    private val audioPipeline = VoiceAudioPipeline(
        context = appContext,
        onAudioFrame = { pcmBytes, level ->
            val state = _uiState.value
            if (state.isSessionActive && state.preferences.continuousListening) {
                aiEngine.sendAudioChunk(pcmBytes, level)
            }
        },
        onBargeInDetected = {
            handleBargeInTriggered(source = "Local voice barge-in")
        },
        onPlaybackStateChanged = { speaking ->
            visualizationOverlayManager.notifyVoiceSpeakingChanged(speaking)
            _uiState.update { state ->
                if (!state.isSessionActive) {
                    state
                } else if (speaking) {
                    state.copy(phase = LavaSessionPhase.SPEAKING)
                } else if (state.phase == LavaSessionPhase.SPEAKING) {
                    state.copy(phase = LavaSessionPhase.LISTENING)
                } else {
                    state
                }
            }
        },
    )

    init {
        startSequentialToolWorker()
        observePreferences()
        observeAudioStreams()
        observeAiEvents()
        observeVisualizationOverlayState()
        observeActiveNotifications()
        refreshAllPermissionStatuses()
        restorePersistedMemoryOnStartup()
        scope.launch(Dispatchers.IO) {
            runCatching {
                timeScheduler.recoverPendingTasksOnStartup { triggered ->
                    handleTriggeredScheduledTask(triggered)
                }
            }.onFailure { e ->
                Log.w(TAG, "Failed recovering pending scheduled time tasks", e)
            }
        }
        // Defer PackageManager scan slightly so cold start frame rendering has 100% CPU & I/O priority.
        scope.launch(Dispatchers.IO) {
            delay(1200L)
            if (_uiState.value.installedApps.isEmpty()) {
                val apps = appResolver.listLaunchableApps()
                _uiState.update { it.copy(installedApps = apps) }
            }
        }
    }

    suspend fun onScheduledAlarmTriggered(taskId: String) {
        timeScheduler.fireOnceIfPending(taskId) { task ->
            handleTriggeredScheduledTask(task)
        }
    }

    private fun handleTriggeredScheduledTask(task: ScheduledTimeTask) {
        scope.launch {
            val body = task.reminderMessage.ifBlank { "Scheduled time reached: ${task.label}" }
            val msg = ConversationMessage(
                id = "sched_done_${task.id}",
                role = ConversationRole.TOOL,
                text = "${task.label} — $body",
                toolStatus = CommandExecutionStatus.EXECUTED,
            )
            appendMessage(msg)
            persistFinalizedMessageAsync(msg, extractUserMemory = false)

            if (task.followUpTaskJson.isNotBlank()) {
                val decoded = WorkflowCheckpointCodec.decode(task.followUpTaskJson)
                if (decoded != null) {
                    launchStepExecutionTask(decoded.first, initialContext = decoded.second)
                }
            }
        }
    }

    private suspend fun requestStepConfirmation(step: ExecutionStep): Boolean {
        val req = PendingConfirmationRequest(
            id = step.id,
            title = "Confirm Action",
            description = step.textPayload?.takeIf { it.isNotBlank() } ?: step.title,
            actionSummary = step.title,
            confirmLabel = "Proceed",
        )
        val deferred = CompletableDeferred<Boolean>()
        pendingConfirmationDeferred = deferred
        _uiState.update { it.copy(pendingConfirmation = req) }
        return try {
            deferred.await()
        } finally {
            if (pendingConfirmationDeferred === deferred) {
                pendingConfirmationDeferred = null
            }
            _uiState.update { it.copy(pendingConfirmation = null) }
        }
    }

    fun registerLocalBackHandler(handler: (() -> Boolean)?) {
        localBackHandler = handler
    }

    fun createScreenShareConsentIntent(): Intent = screenCaptureManager.createConsentIntent()

    fun refreshAccessibilityStatus() {
        scope.launch(Dispatchers.IO) {
            val enabled = try {
                com.example.control.LavaAccessibilityService.isEnabled(appContext)
            } catch (e: Exception) {
                Log.w(TAG, "Failed checking accessibility service status", e)
                false
            }
            _uiState.update { it.copy(isAccessibilityEnabled = enabled) }
        }
    }

    fun refreshOverlayPermissionStatus() {
        val granted = visualizationOverlayManager.hasOverlayPermission()
        _uiState.update { it.copy(isOverlayPermissionGranted = granted) }
    }

    fun refreshAllPermissionStatuses() {
        refreshAccessibilityStatus()
        refreshOverlayPermissionStatus()
        scope.launch(Dispatchers.IO) {
            val notifEnabled = runCatching { LavaNotificationListenerService.isEnabled(appContext) }.getOrDefault(false)
            val safUris = fileManager.getPersistedTreeUris()
            val contactsGranted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.READ_CONTACTS,
            ) == PackageManager.PERMISSION_GRANTED
            val calendarGranted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.READ_CALENDAR,
            ) == PackageManager.PERMISSION_GRANTED
            _uiState.update {
                it.copy(
                    isNotificationListenerEnabled = notifEnabled,
                    isFileAccessGranted = safUris.isNotEmpty(),
                    grantedFoldersCount = safUris.size,
                    isContactsPermissionGranted = contactsGranted,
                    isCalendarPermissionGranted = calendarGranted,
                )
            }
        }
    }

    fun onStorageFolderGranted(treeUri: Uri) {
        scope.launch(Dispatchers.IO) {
            preferencesRepo.addGrantedStorageTreeUri(treeUri.toString())
            refreshAllPermissionStatuses()
        }
    }

    fun connectGoogleService(service: GoogleConnectorService) {
        if (!service.isSupportedForPersonalAccounts) {
            connectorErrors[service] = service.limitationNote ?: "Unsupported for personal accounts."
            publishGoogleConnectorState()
            return
        }
        connectorErrors.remove(service)
        busyConnectorService = service
        publishGoogleConnectorState()

        scope.launch {
            val outcome = googleConnector.requestConnect(service)
            busyConnectorService = null
            when (outcome) {
                is GoogleAuthOutcome.Connected -> {
                    connectorErrors.remove(service)
                    persistAndPublishGoogleState()
                }

                is GoogleAuthOutcome.NeedsUserConsent -> {
                    publishGoogleConnectorState()
                    _oauthConsentEvents.emit(outcome)
                }

                is GoogleAuthOutcome.Failed -> {
                    connectorErrors[service] = outcome.reason
                    publishGoogleConnectorState()
                }
            }
        }
    }

    fun handleGoogleOAuthConsentResult(
        service: GoogleConnectorService,
        resultCode: Int,
        data: Intent?,
    ) {
        busyConnectorService = service
        publishGoogleConnectorState()
        scope.launch {
            val outcome = googleConnector.handleConsentResult(service, resultCode, data)
            busyConnectorService = null
            when (outcome) {
                is GoogleAuthOutcome.Connected -> {
                    connectorErrors.remove(service)
                    persistAndPublishGoogleState()
                }

                is GoogleAuthOutcome.Failed -> {
                    connectorErrors[service] = outcome.reason
                    publishGoogleConnectorState()
                }

                is GoogleAuthOutcome.NeedsUserConsent -> {
                    connectorErrors[service] = "Additional Google consent required."
                    publishGoogleConnectorState()
                }
            }
        }
    }

    fun disconnectGoogleService(service: GoogleConnectorService) {
        busyConnectorService = service
        publishGoogleConnectorState()
        scope.launch {
            googleConnector.disconnect(service)
            busyConnectorService = null
            connectorErrors.remove(service)
            persistAndPublishGoogleState()
        }
    }

    private suspend fun persistAndPublishGoogleState() {
        val email = googleConnector.getConnectedEmail()
        val keys = googleConnector.getConnectedServiceKeys()
        withContext(Dispatchers.IO) {
            preferencesRepo.updateConnectedGoogleState(email, keys)
        }
        publishGoogleConnectorState()
    }

    private fun publishGoogleConnectorState() {
        val summary = googleConnector.buildConnectedServicesSummary()
        aiEngine.updateConnectedServicesSummary(summary)
        _uiState.update { state ->
            state.copy(
                connectedGoogleEmail = googleConnector.getConnectedEmail(),
                googleServiceStatuses = googleConnector.buildStatuses(
                    busyService = busyConnectorService,
                    errorByService = connectorErrors.toMap(),
                ),
            )
        }
    }

    private fun observeActiveNotifications() {
        scope.launch {
            LavaNotificationListenerService.notificationsFlow.collect { list ->
                _uiState.update { it.copy(activeNotifications = list) }
            }
        }
    }

    fun approvePendingConfirmation() {
        val deferred = pendingConfirmationDeferred
        pendingConfirmationDeferred = null
        _uiState.update { it.copy(pendingConfirmation = null) }
        deferred?.complete(true)
    }

    fun rejectPendingConfirmation() {
        val deferred = pendingConfirmationDeferred
        pendingConfirmationDeferred = null
        _uiState.update { it.copy(pendingConfirmation = null) }
        deferred?.complete(false)
    }

    fun stopAutonomousTaskNow() {
        activeStepExecutionJob?.cancel()
        activeStepExecutionJob = null
        clearPendingToolQueue(cancelCurrent = true)
        rejectPendingConfirmation()
        audioPipeline.interruptPlaybackImmediately()
        if (liveToolSteps.isNotEmpty()) {
            visualizationOverlayManager.updateExecutionSteps(
                StepExecutionOverlayState(
                    commandText = liveToolCommandLabel,
                    title = "Steps",
                    steps = liveToolSteps.toList(),
                    isRunning = false,
                    isCompleted = false,
                    hasFailure = true,
                    statusHeadline = "Stopped by user",
                ),
                autoAttachSideTab = false,
            )
        }
        _uiState.update { state ->
            state.copy(
                isAutonomousTaskRunning = false,
                autonomousStepCount = 0,
                phase = if (state.isSessionActive) LavaSessionPhase.LISTENING else LavaSessionPhase.IDLE,
            )
        }
    }

    private fun startSequentialToolWorker() {
        toolQueueWorkerJob?.cancel()
        toolQueueWorkerJob = scope.launch {
            for (event in toolQueueChannel) {
                if (cancelledToolCallIds.remove(event.callId)) {
                    continue
                }
                val stepJob = scope.launch {
                    executeToolCallAndVerify(
                        callId = event.callId,
                        functionName = event.functionName,
                        command = event.command,
                        rationale = event.rationale,
                        reportBackToAi = true,
                    )
                }
                activeToolStepJob = stepJob
                stepJob.join()
                if (activeToolStepJob === stepJob) {
                    activeToolStepJob = null
                }
            }
        }
    }

    private fun clearPendingToolQueue(cancelCurrent: Boolean) {
        while (toolQueueChannel.tryReceive().isSuccess) {
            // Drain queued pending steps immediately on STOP or session end.
        }
        if (cancelCurrent) {
            activeToolStepJob?.cancel()
            activeToolStepJob = null
        }
    }

    fun activateVisualizationOverlay(): Boolean {
        refreshOverlayPermissionStatus()
        if (!visualizationOverlayManager.hasOverlayPermission()) {
            _uiState.update {
                it.copy(lastError = "Grant 'Display over other apps' permission to activate Live Visualization.")
            }
            return false
        }
        val opened = visualizationOverlayManager.showFloatingDock()
        if (opened && _uiState.value.isScreenSharing) {
            triggerLiveVisualExplanation(focusQuery = "", mode = VisualizationMode.EXPLAIN_SCREEN)
        }
        return opened
    }

    fun minimizeVisualizationOverlay() {
        visualizationOverlayManager.minimizeOverlay()
    }

    fun closeVisualizationOverlay() {
        activeVisualizationJob?.cancel()
        activeVisualizationJob = null
        visualizationOverlayManager.closeOverlay()
    }

    fun triggerLiveVisualExplanation(
        focusQuery: String = "",
        mode: VisualizationMode = VisualizationMode.EXPLAIN_SCREEN,
    ) {
        if (!visualizationOverlayManager.hasOverlayPermission()) {
            _uiState.update {
                it.copy(lastError = "Grant 'Display over other apps' permission to render visual explanations over other apps.")
            }
            return
        }
        // Prevent rapid double-taps from burning duplicate API quota while an analysis is already running.
        if (activeVisualizationJob?.isActive == true && _uiState.value.isVisualizationAnalyzing && focusQuery.isBlank()) {
            return
        }
        activeVisualizationJob?.cancel()
        activeVisualizationJob = scope.launch {
            executeVisualExplanationInternal(focusQuery = focusQuery, mode = mode, triggeredByLiveTool = false)
        }
    }

    private fun observeVisualizationOverlayState() {
        scope.launch {
            visualizationOverlayManager.state.collect { vizState ->
                _uiState.update { state ->
                    state.copy(
                        isOverlayPermissionGranted = visualizationOverlayManager.hasOverlayPermission(),
                        isVisualizationOverlayActive = vizState.presentation != OverlayPresentationState.HIDDEN,
                        isVisualizationMinimized = vizState.presentation == OverlayPresentationState.MINIMIZED,
                        isVisualizationAnalyzing = vizState.presentation == OverlayPresentationState.ANALYZING,
                        visualizationTopic = vizState.activePlan?.topic,
                    )
                }
            }
        }
    }

    private fun syncBeatWithVoiceIfActive(beat: VisualBeat, plan: VisualExplanationPlan) {
        // Trigger a single cohesive voice walkthrough on Beat 0 when activated manually from the
        // floating dock while Gemini Live voice is active (skip when already initiated by a Gemini tool call).
        if (beat.index != 0) return
        if (suppressVoiceForwardForToolPlan) {
            suppressVoiceForwardForToolPlan = false
            return
        }
        val current = _uiState.value
        if (!current.isSessionActive || !current.preferences.voiceRepliesEnabled || current.isMuted) return
        val script = plan.beats.mapIndexed { idx, b -> "${idx + 1}. ${b.narration}" }.joinToString(" ")
        if (script.isBlank()) return
        aiEngine.sendUserCommand(
            text = "[LIVE VISUAL EXPLANATION ACTIVE OVER SCREEN for '${plan.topic}'. Speak this concise explanation naturally in sync with the animated on-screen visuals, without calling tools again: $script]",
            languageMode = current.preferences.languageMode,
            bargeInSensitivity = current.preferences.bargeInSensitivity,
            latestScreen = current.latestScreenMeta,
            installedApps = current.installedApps,
        )
    }

    private suspend fun executeVisualExplanationInternal(
        focusQuery: String,
        mode: VisualizationMode,
        triggeredByLiveTool: Boolean,
    ): CommandExecutionResult {
        val cmdName = if (mode == VisualizationMode.TAP_GUIDE) "GUIDE_TAP" else "VISUALIZE_SCREEN"
        if (!visualizationOverlayManager.hasOverlayPermission()) {
            return CommandExecutionResult(
                commandName = cmdName,
                status = CommandExecutionStatus.RESTRICTED_BY_ANDROID,
                message = "Display Over Other Apps permission is required to show LAVA's live visual overlay over other apps.",
                requiresPrivilegedMechanism = true,
            )
        }
        val apiKey = aiEngine.getConfiguredApiKey()
        if (apiKey.isNullOrBlank()) {
            visualizationOverlayManager.showError("Set your Gemini API key to activate Live Visualization.")
            return CommandExecutionResult(
                commandName = cmdName,
                status = CommandExecutionStatus.FAILED,
                message = "Gemini API key is not configured.",
            )
        }
        if (!_uiState.value.isScreenSharing) {
            visualizationOverlayManager.showFloatingDock()
            visualizationOverlayManager.showError("Enable Screen Sharing so LAVA can see and explain your current screen.")
            return CommandExecutionResult(
                commandName = cmdName,
                status = CommandExecutionStatus.RESTRICTED_BY_ANDROID,
                message = "Screen sharing (MediaProjection) must be active so LAVA can understand the current screen.",
                requiresPrivilegedMechanism = true,
            )
        }

        visualizationOverlayManager.setAnalyzing(
            mode = mode,
            statusText = if (mode == VisualizationMode.TAP_GUIDE) {
                "Finding the right button to guide you…"
            } else {
                "Understanding visible content & building 3D visuals…"
            },
        )

        val frame = screenCaptureManager.captureFreshFrame(timeoutMs = 1400L)
        if (frame == null) {
            visualizationOverlayManager.showError("Unable to read current screen frame. Try again.")
            return CommandExecutionResult(
                commandName = cmdName,
                status = CommandExecutionStatus.FAILED,
                message = "No fresh screen frame available.",
            )
        }

        val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(appContext)
        val hierarchy = try {
            LavaAccessibilityService.activeService?.buildCompactHierarchySummary(geometry)
        } catch (_: Exception) {
            null
        }

        val planResult = visualExplanationEngine.generateLiveVisualPlan(
            apiKey = apiKey,
            screenshotJpeg = frame.jpegBytes,
            geometry = geometry,
            mode = mode,
            userQuery = focusQuery.ifBlank { null },
            accessibilitySummary = hierarchy,
            languageMode = _uiState.value.preferences.languageMode,
        )

        return planResult.fold(
            onSuccess = { plan ->
                suppressVoiceForwardForToolPlan = triggeredByLiveTool
                visualizationOverlayManager.presentPlan(plan)
                val beatPreview = plan.beats.joinToString(" | ") { it.narration.take(90) }
                val message = if (triggeredByLiveTool) {
                    "Live Jarvis overlay active for '${plan.topic}' (${plan.beats.size} animated beats${if (plan.scene3d != null) " + 3D ${plan.scene3d.title}" else ""}). Narrate naturally: $beatPreview"
                } else {
                    "Visualizing '${plan.topic}' directly over current screen (${plan.beats.size} beats)."
                }
                CommandExecutionResult(
                    commandName = cmdName,
                    status = CommandExecutionStatus.EXECUTED,
                    message = message,
                )
            },
            onFailure = { err ->
                val detail = err.localizedMessage ?: "Failed generating live visual explanation."
                visualizationOverlayManager.showError(detail)
                CommandExecutionResult(
                    commandName = cmdName,
                    status = CommandExecutionStatus.FAILED,
                    message = detail,
                )
            }
        )
    }

    fun setOnboardingCompleted(completed: Boolean) {
        _uiState.update {
            it.copy(
                preferences = it.preferences.copy(onboardingCompleted = completed),
                isPreferencesLoaded = true,
            )
        }
        scope.launch(Dispatchers.IO) { preferencesRepo.setOnboardingCompleted(completed) }
    }

    fun saveCustomGeminiApiKey(apiKey: String) {
        val trimmed = apiKey.trim()
        aiEngine.updateUserApiKey(trimmed)
        val configured = aiEngine.isApiKeyConfigured
        _uiState.update { state ->
            state.copy(
                isApiKeyConfigured = configured,
                preferences = state.preferences.copy(customGeminiApiKey = trimmed),
                lastError = if (configured) null else state.lastError,
                phase = if (configured && state.phase == LavaSessionPhase.ERROR) LavaSessionPhase.IDLE else state.phase,
            )
        }
        scope.launch(Dispatchers.IO) { preferencesRepo.setCustomGeminiApiKey(trimmed) }
    }

    fun reconnectSession() {
        if (_uiState.value.isSessionActive) return
        startSession()
    }

    fun refreshInstalledApps() {
        scope.launch(Dispatchers.IO) {
            val apps = try {
                appResolver.listLaunchableApps()
            } catch (e: Exception) {
                Log.w(TAG, "Failed querying installed apps", e)
                emptyList()
            }
            _uiState.update { it.copy(installedApps = apps) }
        }
    }

    fun startSession() {
        if (_uiState.value.isSessionActive || _uiState.value.phase == LavaSessionPhase.CONNECTING) return

        if (!aiEngine.isApiKeyConfigured) {
            _uiState.update {
                it.copy(
                    phase = LavaSessionPhase.ERROR,
                    isApiKeyConfigured = false,
                    lastError = "Gemini API key not set. Open Gemini API Key setup and enter your key.",
                )
            }
            return
        }

        if (!audioPipeline.hasRecordAudioPermission()) {
            _uiState.update {
                it.copy(
                    phase = LavaSessionPhase.ERROR,
                    lastError = "Microphone permission is required for live voice conversation and barge-in.",
                )
            }
            return
        }

        _uiState.update {
            it.copy(
                phase = LavaSessionPhase.CONNECTING,
                isApiKeyConfigured = true,
                lastError = null,
            )
        }

        LavaAssistantService.startVoiceForeground(appContext)

        scope.launch {
            val micStarted = withContext(Dispatchers.IO) {
                audioPipeline.startListening()
            }
            if (!micStarted) {
                _uiState.update {
                    it.copy(
                        phase = LavaSessionPhase.ERROR,
                        isSessionActive = false,
                        lastError = "Could not start microphone capture. Check audio permissions.",
                    )
                }
                LavaAssistantService.stopService(appContext)
                return@launch
            }

            if (_uiState.value.installedApps.isEmpty()) {
                val apps = withContext(Dispatchers.IO) {
                    try {
                        appResolver.listLaunchableApps()
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
                _uiState.update { it.copy(installedApps = apps) }
            }

            refreshAiMemoryContext()
            val snapshot = _uiState.value
            aiEngine.connect(
                languageMode = snapshot.preferences.languageMode,
                bargeInSensitivity = snapshot.preferences.bargeInSensitivity,
                screenMetadata = snapshot.latestScreenMeta,
                installedApps = snapshot.installedApps,
            )
        }
    }

    fun stopSession() {
        clearPendingToolQueue(cancelCurrent = true)
        rejectPendingConfirmation()
        activeVisualizationJob?.cancel()
        activeVisualizationJob = null
        visualizationOverlayManager.closeOverlay()
        audioPipeline.interruptPlaybackImmediately()
        audioPipeline.stopListening()
        screenCaptureManager.stopProjection()
        finalizeActiveTranscripts()
        scope.launch {
            aiEngine.disconnect()
        }
        _uiState.update {
            it.copy(
                phase = LavaSessionPhase.IDLE,
                isSessionActive = false,
                isScreenSharing = false,
                isMuted = false,
                isAutonomousTaskRunning = false,
                autonomousStepCount = 0,
                micAmplitude = 0f,
                speechAmplitude = 0f,
                lastError = null,
            )
        }
        LavaAssistantService.stopService(appContext)
    }

    /**
     * Highest-priority interruption callable by automatic VAD barge-in, UI button,
     * server interruption signal, or Foreground Service notification action.
     */
    fun interruptAssistantNow() {
        audioPipeline.interruptPlaybackImmediately()
        handleBargeInTriggered(source = "Instant interrupt")
    }

    private fun handleBargeInTriggered(source: String) {
        aiEngine.notifyUserBargeIn()
        visualizationOverlayManager.onVoiceBargeInInterrupted()
        val interruptedAssistantId = activeAssistantTranscriptId
        activeAssistantTranscriptId = null

        _uiState.update { state ->
            val updatedMessages = state.messages.toMutableList()
            val lastAssistantIdx = updatedMessages.indexOfLast { it.role == ConversationRole.ASSISTANT }
            if (lastAssistantIdx >= 0 && !updatedMessages[lastAssistantIdx].wasInterrupted) {
                updatedMessages[lastAssistantIdx] = updatedMessages[lastAssistantIdx].copy(
                    wasInterrupted = true
                )
            }
            state.copy(
                phase = if (state.isSessionActive) LavaSessionPhase.INTERRUPTED else state.phase,
                bargeInCount = state.bargeInCount + 1,
                messages = updatedMessages,
            )
        }
        finalizeAndPersistTranscript(interruptedAssistantId, extractUserMemory = false)
        Log.i(TAG, "$source prioritized user voice; halted playback immediately.")

        scope.launch {
            delay(450)
            _uiState.update { state ->
                if (state.isSessionActive && state.phase == LavaSessionPhase.INTERRUPTED) {
                    state.copy(phase = LavaSessionPhase.LISTENING)
                } else {
                    state
                }
            }
        }
    }

    fun toggleMute() {
        val nextMuted = !_uiState.value.isMuted
        audioPipeline.setMuted(nextMuted)
        _uiState.update { it.copy(isMuted = nextMuted) }
        LavaAssistantService.refreshServiceNotification(appContext)
    }

    fun startScreenSharing(resultCode: Int, data: Intent) {
        // Android 14+ requires foreground service with MEDIA_PROJECTION type active BEFORE getMediaProjection.
        LavaAssistantService.promoteForMediaProjection(appContext, resultCode, data)
    }

    internal fun attachMediaProjectionFromService(resultCode: Int, data: Intent): Boolean {
        val started = screenCaptureManager.startProjection(resultCode, data)
        if (started) {
            val prefs = _uiState.value.preferences
            screenCaptureManager.setContinuousObservation(
                enabled = prefs.continuousScreenObserve,
                intervalMs = prefs.screenIntervalMs,
            )
            _uiState.update { it.copy(isScreenSharing = true, lastError = null) }
            // Automatically make the floating Visualization control available when screen sharing starts.
            if (visualizationOverlayManager.hasOverlayPermission()) {
                visualizationOverlayManager.showFloatingDock()
            }
        } else {
            _uiState.update {
                it.copy(
                    isScreenSharing = false,
                    lastError = "Unable to start MediaProjection screen capture.",
                )
            }
        }
        return started
    }

    fun stopScreenSharing() {
        screenCaptureManager.stopProjection()
        _uiState.update { it.copy(isScreenSharing = false) }
        LavaAssistantService.refreshServiceNotification(appContext)
    }

    fun captureScreenFrameNow() {
        scope.launch {
            val frame = screenCaptureManager.captureFreshFrame()
            if (frame == null) {
                _uiState.update {
                    it.copy(lastError = "Start screen sharing first to capture a live frame.")
                }
            } else {
                _uiState.update { it.copy(lastError = null) }
            }
        }
    }

    fun submitTextCommand(commandText: String) {
        val trimmed = commandText.trim()
        if (trimmed.isEmpty()) return

        if (AutonomousTaskGuard.isStopCommand(trimmed)) {
            stopAutonomousTaskNow()
            appendMessage(
                ConversationMessage(
                    id = UUID.randomUUID().toString(),
                    role = ConversationRole.SYSTEM,
                    text = "Stopped current autonomous task immediately.",
                )
            )
            return
        }

        if (_uiState.value.pendingConfirmation != null) {
            when {
                AutonomousTaskGuard.isConfirmCommand(trimmed) -> {
                    approvePendingConfirmation()
                    return
                }
                AutonomousTaskGuard.isRejectCommand(trimmed) -> {
                    rejectPendingConfirmation()
                    return
                }
            }
        }

        val currentApps = _uiState.value.installedApps
        if (currentApps.isNotEmpty()) {
            dispatchTextCommandWithApps(trimmed, currentApps)
        } else {
            scope.launch {
                val loadedApps = ensureInstalledAppsLoaded()
                dispatchTextCommandWithApps(trimmed, loadedApps)
            }
        }
    }

    private fun dispatchTextCommandWithApps(
        trimmed: String,
        currentApps: List<InstalledAppInfo>,
    ) {
        // In-flight dynamic task graph mutation: if an autonomous task is currently running and
        // the user issues a mid-execution correction, cancellation of pending send, or step addition
        // (e.g. "Nahi ruk, Chrome nahi YouTube khol." or "Message mat bhej, sirf chat open kar."),
        // mutate ONLY the pending tail without restarting or repeating completed steps!
        val runningController = activeDynamicController
        val runningTask = activePlannedTask
        if (activeStepExecutionJob?.isActive == true && runningController != null && runningTask != null) {
            val localMod = StepExecutionPlanner.detectMidExecutionModification(trimmed, runningTask, currentApps)
            if (localMod.kind != MidExecutionModificationKind.NONE) {
                val userMessage = ConversationMessage(
                    id = UUID.randomUUID().toString(),
                    role = ConversationRole.USER,
                    text = trimmed,
                )
                appendMessage(userMessage)
                persistFinalizedMessageAsync(userMessage, extractUserMemory = true)
                when (localMod.kind) {
                    MidExecutionModificationKind.CANCEL_SEND_KEEP_CHAT -> {
                        runningController.cancelPendingMatching(localMod.reason) { step ->
                            step.actionKind == StepActionKind.CLICK_SEND_BUTTON
                        }
                    }
                    MidExecutionModificationKind.REPLACE_PENDING_PLAN -> {
                        runningController.replacePendingSteps(localMod.replacementSteps, localMod.reason)
                    }
                    MidExecutionModificationKind.APPEND_STEPS -> {
                        runningController.appendSteps(localMod.replacementSteps, localMod.reason)
                    }
                    MidExecutionModificationKind.NONE -> Unit
                }
                return
            }
        }

        val liveContext = contextWithLiveForegroundApp(currentApps)
        val routing = StepExecutionPlanner.analyzeAndRoute(
            rawTranscript = trimmed,
            installedApps = currentApps,
            context = liveContext,
        )

        if (routing.routingPath == RoutingPath.DIRECT_CHAT && !aiEngine.isApiKeyConfigured) {
            _uiState.update {
                it.copy(
                    phase = LavaSessionPhase.ERROR,
                    lastError = "Gemini API key not set. Open Gemini API Key setup and enter your key.",
                )
            }
            return
        }

        // New user input always interrupts any ongoing speech immediately.
        if (audioPipeline.isSpeaking.value) {
            interruptAssistantNow()
        }

        finalizeActiveTranscripts()

        val userMessage = ConversationMessage(
            id = UUID.randomUUID().toString(),
            role = ConversationRole.USER,
            text = trimmed,
        )
        appendMessage(userMessage)
        persistFinalizedMessageAsync(userMessage, extractUserMemory = true)

        // Semantic validation blocked missing/contradictory/unresolved input -> ask ONE clear question.
        if (routing.routingPath == RoutingPath.CLARIFICATION_NEEDED &&
            routing.classification is CommandClassification.NeedsClarification
        ) {
            updateCommandResolutionContextFromClarification(routing.classification, trimmed)
            val clarifyMsg = ConversationMessage(
                id = UUID.randomUUID().toString(),
                role = ConversationRole.ASSISTANT,
                text = routing.classification.question,
            )
            appendMessage(clarifyMsg)
            persistFinalizedMessageAsync(clarifyMsg, extractUserMemory = false)
            return
        }

        // Tier 1 deterministic fast path -> execute immediately (<5ms).
        if (routing.routingPath == RoutingPath.LOCAL_FAST_PATH &&
            routing.classification is CommandClassification.ActionPlan
        ) {
            lastAutoPlannedUserMsgId = userMessage.id
            launchStepExecutionTask(routing.classification.task)
            return
        }

        scope.launch {
            // If a task is actively running, let Gemini dynamically revise the pending plan first.
            val liveController = activeDynamicController
            val liveTask = activePlannedTask
            val liveCtx = activeWorkflowContext
            if (activeStepExecutionJob?.isActive == true && liveController != null && liveTask != null) {
                val revision = fastAiCommandPlanner.planRevisionWithTimeout(
                    followUpCommand = trimmed,
                    activeTask = liveTask,
                    completedStepIds = liveCtx?.verifiedStepIds?.toSet().orEmpty(),
                    installedApps = _uiState.value.installedApps.ifEmpty { currentApps },
                    apiKey = aiEngine.getConfiguredApiKey(),
                )
                if (revision != null && revision.mode != PlanRevisionMode.NEW_TASK) {
                    when (revision.mode) {
                        PlanRevisionMode.CANCEL_PENDING_SEND -> {
                            liveController.cancelPendingMatching(revision.reason.ifBlank { "Cancelled pending send" }) { step ->
                                step.actionKind == StepActionKind.CLICK_SEND_BUTTON
                            }
                            return@launch
                        }
                        PlanRevisionMode.REPLACE_PENDING -> if (revision.steps.isNotEmpty()) {
                            liveController.replacePendingSteps(revision.steps, revision.reason.ifBlank { "Updated pending steps" })
                            return@launch
                        }
                        PlanRevisionMode.APPEND_STEPS -> if (revision.steps.isNotEmpty()) {
                            liveController.appendSteps(revision.steps, revision.reason.ifBlank { "Appended follow-up steps" })
                            return@launch
                        }
                        PlanRevisionMode.NEW_TASK -> Unit
                    }
                }
            }

            // Tier 2 complex/compound/ambiguous/colloquial workflow -> Understand user intent FIRST via fast AI,
            // receiving both untouched raw transcript and resolved context, then validate & execute.
            if (routing.routingPath == RoutingPath.AI_PLANNER_PATH) {
                val appsSnapshot = ensureInstalledAppsLoaded()
                val planned = understandAndPlanCommand(
                    rawText = trimmed,
                    installedApps = appsSnapshot,
                    context = contextWithLiveForegroundApp(appsSnapshot),
                )
                when (planned) {
                    is CommandClassification.NeedsClarification -> {
                        updateCommandResolutionContextFromClarification(planned, trimmed)
                        val clarifyMsg = ConversationMessage(
                            id = UUID.randomUUID().toString(),
                            role = ConversationRole.ASSISTANT,
                            text = planned.question,
                        )
                        appendMessage(clarifyMsg)
                        persistFinalizedMessageAsync(clarifyMsg, extractUserMemory = false)
                        return@launch
                    }
                    is CommandClassification.ActionPlan -> {
                        lastAutoPlannedUserMsgId = userMessage.id
                        launchStepExecutionTask(planned.task)
                        return@launch
                    }
                    CommandClassification.NormalChat -> Unit
                }
                if (!aiEngine.isApiKeyConfigured) {
                    _uiState.update {
                        it.copy(
                            phase = LavaSessionPhase.ERROR,
                            lastError = "Gemini API key not set. Open Gemini API Key setup and enter your key.",
                        )
                    }
                    return@launch
                }
            }

            refreshAiMemoryContext(queryHint = trimmed)

            // Capture fresh screen context right before sending to Gemini when screen sharing is active.
            val freshScreen = if (_uiState.value.isScreenSharing) {
                screenCaptureManager.captureFreshFrame(timeoutMs = 700L)?.metadata
                    ?: _uiState.value.latestScreenMeta
            } else {
                _uiState.value.latestScreenMeta
            }

            val current = _uiState.value
            if (!current.isSessionActive) {
                _uiState.update { it.copy(phase = LavaSessionPhase.CONNECTING, lastError = null) }
            }
            aiEngine.sendUserCommand(
                text = trimmed,
                languageMode = current.preferences.languageMode,
                bargeInSensitivity = current.preferences.bargeInSensitivity,
                latestScreen = freshScreen,
                installedApps = current.installedApps,
            )
        }
    }

    /**
     * Understand-first command planner shared across BOTH text and voice paths:
     * 1. Tier 0 Pure chat (`DIRECT_CHAT`) & greetings ("Hello karo") -> NormalChat (0ms overhead).
     * 2. Validation failures (`CLARIFICATION_NEEDED`) -> single clarification question, zero blind taps.
     * 3. Tier 1 Simple/clean deterministic actions (`LOCAL_FAST_PATH`) -> local ActionPlan (<5ms).
     * 4. Tier 2 Complex/colloquial commands (`AI_PLANNER_PATH`) -> [FastAiCommandPlanner] with untouched
     *    original transcript + [LocalNlpAnalysis] + [CommandResolutionContext], with local fallback.
     */
    private suspend fun understandAndPlanCommand(
        rawText: String,
        installedApps: List<InstalledAppInfo>,
        context: CommandResolutionContext = contextWithLiveForegroundApp(installedApps),
    ): CommandClassification {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return CommandClassification.NormalChat

        val routing = StepExecutionPlanner.analyzeAndRoute(
            rawTranscript = trimmed,
            installedApps = installedApps,
            context = context,
        )
        when (routing.routingPath) {
            RoutingPath.DIRECT_CHAT -> return CommandClassification.NormalChat
            RoutingPath.CLARIFICATION_NEEDED,
            RoutingPath.LOCAL_FAST_PATH -> return routing.classification
            RoutingPath.AI_PLANNER_PATH -> Unit
        }

        val apiKey = aiEngine.getConfiguredApiKey()
        if (!apiKey.isNullOrBlank()) {
            val aiClassified = fastAiCommandPlanner.classifyWithTimeout(
                rawCommand = trimmed,
                installedApps = installedApps,
                apiKey = apiKey,
                timeoutMs = if (trimmed.length > 90) 3600L else 2200L,
                localAnalysis = routing.analysis,
                context = context,
            )
            if (aiClassified != null) {
                return aiClassified
            }
        }

        return routing.classification
    }

    private suspend fun executeUnifiedVoicePlanAndAck(
        plan: PlannedStepTask,
        displayLabel: String,
        callId: String,
        functionName: String,
        reportBackToAi: Boolean = true,
    ) {
        liveToolSteps.clear()
        liveToolCommandLabel = displayLabel

        // Drain any sibling queued tool calls from the same spoken turn so we can ack them cleanly.
        val drainedSiblings = mutableListOf<LavaAiEvent.ToolCallRequested>()
        while (true) {
            val nextQueued = toolQueueChannel.tryReceive().getOrNull() ?: break
            drainedSiblings.add(nextQueued)
        }

        val engine = commandExecutor.createStepExecutionEngine(
            knownAppsProvider = { _uiState.value.installedApps },
            normalIntervalMsProvider = { _uiState.value.preferences.screenIntervalMs },
            waitingIntervalMsProvider = { _uiState.value.preferences.waitingOperationIntervalMs },
            timeScheduler = timeScheduler,
            confirmationHandler = { step -> requestStepConfirmation(step) },
            onCheckpoint = { t, ctx, status ->
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        memoryStore.saveWorkflowCheckpointJson(
                            workflowId = t.id,
                            originalCommand = t.originalCommand,
                            status = status,
                            checkpointJson = WorkflowCheckpointCodec.encode(t, ctx),
                        )
                    }
                }
            },
            onNotifyUser = { title, body ->
                appendMessage(
                    ConversationMessage(
                        id = UUID.randomUUID().toString(),
                        role = ConversationRole.TOOL,
                        text = "$title — $body",
                        toolStatus = CommandExecutionStatus.EXECUTED,
                    ),
                )
            },
        )
        val runResult = engine.executePlan(plan) { overlayState ->
            visualizationOverlayManager.updateExecutionSteps(
                stepsState = overlayState,
                autoAttachSideTab = true,
            )
            _uiState.update { state ->
                state.copy(
                    autonomousStepCount = overlayState.completedCount,
                    isAutonomousTaskRunning = overlayState.isRunning,
                )
            }
        }

        updateCommandResolutionContextFromTask(plan, runResult)

        val unifiedResult = CommandExecutionResult(
            commandName = "STEP_EXECUTION",
            status = if (runResult.completed) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
            message = runResult.summary,
        )
        val logEntry = ToolExecutionLogEntry(
            id = plan.id,
            timestampMs = System.currentTimeMillis(),
            commandName = "STEP_EXECUTION",
            parametersSummary = plan.summaryTitle,
            coordinatesSummary = "${runResult.finalState.completedCount}/${runResult.finalState.totalCount} steps",
            status = unifiedResult.status,
            detail = runResult.summary,
            verifiedWithFreshFrame = true,
        )
        _uiState.update { state ->
            state.copy(
                toolLogs = (listOf(logEntry) + state.toolLogs).take(40),
                isAutonomousTaskRunning = false,
                phase = if (state.isSessionActive) LavaSessionPhase.LISTENING else LavaSessionPhase.IDLE,
            )
        }

        if (reportBackToAi) {
            aiEngine.sendToolResult(
                callId = callId,
                functionName = functionName,
                result = unifiedResult,
                updatedScreen = _uiState.value.latestScreenMeta,
            )
            drainedSiblings.forEach { sibling ->
                aiEngine.sendToolResult(
                    callId = sibling.callId,
                    functionName = sibling.functionName,
                    result = CommandExecutionResult(
                        commandName = sibling.command.commandName,
                        status = unifiedResult.status,
                        message = "Already executed inside unified ${plan.steps.size}-step plan: ${runResult.summary}",
                    ),
                    updatedScreen = _uiState.value.latestScreenMeta,
                )
            }
        }
    }

    private fun launchStepExecutionTask(
        plan: PlannedStepTask,
        initialContext: WorkflowExecutionContext = WorkflowExecutionContext(originalObjective = plan.originalCommand),
    ) {
        activeStepExecutionJob?.cancel()
        liveToolSteps.clear()
        val controller = DynamicTaskGraphController()
        activeDynamicController = controller
        activePlannedTask = plan
        activeWorkflowContext = initialContext
        val job = scope.launch {
            try {
                _uiState.update {
                    it.copy(
                        phase = LavaSessionPhase.EXECUTING_TOOL,
                        isAutonomousTaskRunning = true,
                        autonomousStepCount = 0,
                        lastError = null,
                    )
                }
                val engine = commandExecutor.createStepExecutionEngine(
                    knownAppsProvider = { _uiState.value.installedApps },
                    normalIntervalMsProvider = { _uiState.value.preferences.screenIntervalMs },
                    waitingIntervalMsProvider = { _uiState.value.preferences.waitingOperationIntervalMs },
                    timeScheduler = timeScheduler,
                    confirmationHandler = { step -> requestStepConfirmation(step) },
                    onCheckpoint = { t, ctx, status ->
                        activePlannedTask = t
                        activeWorkflowContext = ctx
                        scope.launch(Dispatchers.IO) {
                            runCatching {
                                memoryStore.saveWorkflowCheckpointJson(
                                    workflowId = t.id,
                                    originalCommand = t.originalCommand,
                                    status = status,
                                    checkpointJson = WorkflowCheckpointCodec.encode(t, ctx),
                                )
                            }
                        }
                    },
                    onNotifyUser = { title, body ->
                        appendMessage(
                            ConversationMessage(
                                id = UUID.randomUUID().toString(),
                                role = ConversationRole.TOOL,
                                text = "$title — $body",
                                toolStatus = CommandExecutionStatus.EXECUTED,
                            ),
                        )
                    },
                )
                val result = engine.executePlan(
                    task = plan,
                    initialContext = initialContext,
                    dynamicController = controller,
                ) { overlayState ->
                    visualizationOverlayManager.updateExecutionSteps(
                        stepsState = overlayState,
                        autoAttachSideTab = true,
                    )
                    _uiState.update { state ->
                        state.copy(
                            autonomousStepCount = overlayState.completedCount,
                            isAutonomousTaskRunning = overlayState.isRunning,
                        )
                    }
                }

                updateCommandResolutionContextFromTask(plan, result)

                val logEntry = ToolExecutionLogEntry(
                    id = plan.id,
                    timestampMs = System.currentTimeMillis(),
                    commandName = "STEP_EXECUTION",
                    parametersSummary = plan.summaryTitle,
                    coordinatesSummary = "${result.finalState.completedCount}/${result.finalState.totalCount} steps",
                    status = if (result.completed) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                    detail = result.summary,
                    verifiedWithFreshFrame = true,
                )
                _uiState.update { state ->
                    state.copy(
                        toolLogs = (listOf(logEntry) + state.toolLogs).take(40),
                        isAutonomousTaskRunning = false,
                        phase = if (state.isSessionActive) LavaSessionPhase.LISTENING else LavaSessionPhase.IDLE,
                    )
                }
                val summaryMsg = ConversationMessage(
                    id = "steps_${plan.id}",
                    role = ConversationRole.TOOL,
                    text = "${plan.summaryTitle} → ${result.summary}",
                    toolStatus = if (result.completed) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                )
                appendMessage(summaryMsg)
                persistFinalizedMessageAsync(summaryMsg, extractUserMemory = false)
            } finally {
                if (activeDynamicController === controller) {
                    activeDynamicController = null
                    activePlannedTask = null
                    activeWorkflowContext = null
                }
            }
        }
        activeStepExecutionJob = job
    }

    private suspend fun ensureInstalledAppsLoaded(): List<InstalledAppInfo> {
        val existing = _uiState.value.installedApps
        if (existing.isNotEmpty()) return existing
        val loaded = withContext(Dispatchers.IO) {
            runCatching { appResolver.listLaunchableApps() }.getOrDefault(emptyList())
        }
        if (loaded.isNotEmpty()) {
            _uiState.update { state ->
                if (state.installedApps.isEmpty()) state.copy(installedApps = loaded) else state
            }
        }
        return _uiState.value.installedApps.ifEmpty { loaded }
    }

    private fun contextWithLiveForegroundApp(apps: List<InstalledAppInfo>): CommandResolutionContext {
        val fgPkg = runCatching {
            LavaAccessibilityService.activeService?.rootInActiveWindow?.packageName?.toString()
                ?.takeIf { it.isNotBlank() && it != appContext.packageName && it != "com.android.systemui" }
        }.getOrNull()
        val fgLabel = fgPkg?.let { pkg ->
            StepExecutionPlanner.resolveInstalledApp(pkg, apps)?.label
                ?: appResolver.resolvePackageDirect(pkg)?.label
        }
        return commandResolutionContext.copy(
            activeForegroundPackage = fgPkg ?: commandResolutionContext.activeForegroundPackage,
            activeForegroundLabel = fgLabel ?: commandResolutionContext.activeForegroundLabel,
        )
    }

    private fun updateCommandResolutionContextFromClarification(
        clarify: CommandClassification.NeedsClarification,
        rawUserCommand: String,
    ) {
        commandResolutionContext = commandResolutionContext.copy(
            lastCommand = rawUserCommand.ifBlank { commandResolutionContext.lastCommand },
            pendingUnavailableApp = clarify.unavailableAppName,
            pendingClarificationAction = clarify.pendingActionKind,
            pendingClarificationQuery = clarify.pendingQuery ?: commandResolutionContext.pendingClarificationQuery,
            pendingClarificationRecipient = clarify.pendingRecipient ?: commandResolutionContext.pendingClarificationRecipient,
            pendingClarificationMessage = clarify.pendingMessage ?: commandResolutionContext.pendingClarificationMessage,
            pendingClarificationUrl = clarify.pendingUrl ?: commandResolutionContext.pendingClarificationUrl,
        )
    }

    private fun updateCommandResolutionContextFromTask(
        task: PlannedStepTask,
        runResult: StepTaskRunResult,
    ) {
        val completed = runResult.finalState.steps.filter { it.status == StepStatus.COMPLETED }
        val lastWithApp = completed.lastOrNull { !it.targetPackage.isNullOrBlank() || !it.targetAppQuery.isNullOrBlank() }
        val lastWithQuery = completed.lastOrNull {
            (it.actionKind == StepActionKind.IN_APP_SEARCH_INTENT ||
                it.actionKind == StepActionKind.OPEN_BROWSER_SEARCH_URL) &&
                !it.textPayload.isNullOrBlank()
        }
        val lastWithRecipient = completed.lastOrNull { !it.recipient.isNullOrBlank() }
        val lastArtifactEntry = runResult.context.artifacts.entries.lastOrNull()
        commandResolutionContext = CommandResolutionContext(
            lastCommand = task.originalCommand.ifBlank { commandResolutionContext.lastCommand },
            lastAppPackage = runResult.context.activeAppPackage
                ?: lastWithApp?.targetPackage
                ?: commandResolutionContext.lastAppPackage,
            lastAppLabel = runResult.context.activeAppLabel
                ?: lastWithApp?.targetAppQuery
                ?: commandResolutionContext.lastAppLabel,
            lastQuery = lastWithQuery?.textPayload ?: commandResolutionContext.lastQuery,
            lastRecipient = lastWithRecipient?.recipient ?: commandResolutionContext.lastRecipient,
            lastArtifactKey = lastArtifactEntry?.key ?: commandResolutionContext.lastArtifactKey,
            lastArtifactValue = lastArtifactEntry?.value ?: commandResolutionContext.lastArtifactValue,
            activeTaskSummary = if (runResult.completed) null else task.summaryTitle,
            activeForegroundPackage = runResult.context.activeAppPackage ?: commandResolutionContext.activeForegroundPackage,
            activeForegroundLabel = runResult.context.activeAppLabel ?: commandResolutionContext.activeForegroundLabel,
            pendingUnavailableApp = null,
            pendingClarificationAction = null,
            pendingClarificationQuery = null,
            pendingClarificationRecipient = null,
            pendingClarificationMessage = null,
            pendingClarificationUrl = null,
        )
    }

    fun executeDirectCommandForVerification(command: LavaCommand) {
        scope.launch {
            executeToolCallAndVerify(
                callId = UUID.randomUUID().toString(),
                functionName = command.commandName.lowercase(),
                command = command,
                rationale = "Direct test: ${command.commandName}",
                reportBackToAi = false,
            )
        }
    }

    fun setLanguageMode(mode: LanguageMode) {
        scope.launch { preferencesRepo.setLanguageMode(mode) }
    }

    fun setBargeInSensitivity(value: Float) {
        scope.launch { preferencesRepo.setBargeInSensitivity(value) }
    }

    fun setContinuousListening(enabled: Boolean) {
        scope.launch { preferencesRepo.setContinuousListening(enabled) }
    }

    fun setContinuousScreenObserve(enabled: Boolean) {
        scope.launch { preferencesRepo.setContinuousScreenObserve(enabled) }
    }

    fun setScreenIntervalMs(intervalMs: Long) {
        scope.launch { preferencesRepo.setScreenIntervalMs(intervalMs) }
    }

    fun setWaitingOperationIntervalMs(intervalMs: Long) {
        scope.launch { preferencesRepo.setWaitingOperationIntervalMs(intervalMs) }
    }

    fun setVoiceRepliesEnabled(enabled: Boolean) {
        scope.launch { preferencesRepo.setVoiceRepliesEnabled(enabled) }
    }

    fun setSelectedVoiceName(voiceName: String) {
        val cleaned = voiceName.trim().ifEmpty { "Aoede" }
        val previousVoice = _uiState.value.preferences.selectedVoiceName
        pendingVoiceSelection = cleaned
        aiEngine.updateSelectedVoice(cleaned)
        _uiState.update { state ->
            state.copy(preferences = state.preferences.copy(selectedVoiceName = cleaned))
        }
        voicePersistJob?.cancel()
        voicePersistJob = scope.launch(Dispatchers.IO) {
            preferencesRepo.setSelectedVoiceName(cleaned)
            if (pendingVoiceSelection == cleaned) {
                pendingVoiceSelection = null
            }
        }
        // If a Gemini Live voice session is currently active, seamlessly refresh the WebSocket
        // config after a short debounce so the newly chosen voice applies right away without
        // touching VoiceAudioPipeline or restarting the foreground service.
        if (_uiState.value.isSessionActive && !previousVoice.equals(cleaned, ignoreCase = true)) {
            liveVoiceApplyJob?.cancel()
            liveVoiceApplyJob = scope.launch {
                kotlinx.coroutines.delay(350L)
                if (!_uiState.value.isSessionActive) return@launch
                isApplyingLiveVoiceSwitch = true
                try {
                    audioPipeline.interruptPlaybackImmediately()
                    aiEngine.disconnect()
                    val snapshot = _uiState.value
                    aiEngine.connect(
                        languageMode = snapshot.preferences.languageMode,
                        bargeInSensitivity = snapshot.preferences.bargeInSensitivity,
                        screenMetadata = snapshot.latestScreenMeta,
                        installedApps = snapshot.installedApps,
                    )
                } finally {
                    isApplyingLiveVoiceSwitch = false
                }
            }
        }
    }

    fun setConversationStyle(style: ConversationStyleMode) {
        aiEngine.updateConversationStyle(style)
        _uiState.update { state ->
            state.copy(preferences = state.preferences.copy(conversationStyle = style))
        }
        scope.launch(Dispatchers.IO) { preferencesRepo.setConversationStyle(style) }
    }

    fun getConfiguredApiKey(): String? = aiEngine.getConfiguredApiKey()

    fun clearError() {
        _uiState.update { it.copy(lastError = null) }
    }

    internal fun setForegroundServiceRunning(running: Boolean) {
        _uiState.update { it.copy(isForegroundServiceRunning = running) }
    }

    private fun observePreferences() {
        scope.launch {
            preferencesRepo.preferencesFlow
                .catch { e ->
                    Log.e(TAG, "Failed reading preferences from DataStore; using defaults", e)
                    _uiState.update { it.copy(isPreferencesLoaded = true) }
                }
                .collect { rawPrefs ->
                    val pinnedVoice = pendingVoiceSelection
                    val prefs = if (!pinnedVoice.isNullOrBlank() && rawPrefs.selectedVoiceName != pinnedVoice) {
                        rawPrefs.copy(selectedVoiceName = pinnedVoice)
                    } else {
                        rawPrefs
                    }
                    aiEngine.updateUserApiKey(prefs.customGeminiApiKey)
                    aiEngine.updateSelectedVoice(prefs.selectedVoiceName)
                    aiEngine.updateConversationStyle(prefs.conversationStyle)
                    googleConnector.restorePersistedState(
                        email = prefs.connectedGoogleEmail.takeIf { it.isNotBlank() },
                        serviceKeys = prefs.connectedGoogleServices,
                    )
                    aiEngine.updateConnectedServicesSummary(googleConnector.buildConnectedServicesSummary())
                    val configured = aiEngine.isApiKeyConfigured
                    audioPipeline.updateBargeInSensitivity(prefs.bargeInSensitivity)
                    audioPipeline.setAudioOutputEnabled(prefs.voiceRepliesEnabled)
                    screenCaptureManager.setContinuousObservation(
                        enabled = prefs.continuousScreenObserve,
                        intervalMs = prefs.screenIntervalMs,
                    )
                    _uiState.update {
                        it.copy(
                            preferences = prefs,
                            isApiKeyConfigured = configured,
                            isPreferencesLoaded = true,
                            connectedGoogleEmail = googleConnector.getConnectedEmail(),
                            googleServiceStatuses = googleConnector.buildStatuses(
                                busyService = busyConnectorService,
                                errorByService = connectorErrors.toMap(),
                            ),
                        )
                    }
                }
        }
    }

    private fun observeAudioStreams() {
        scope.launch {
            var lastPushedMic = -1f
            var lastPushMs = 0L
            audioPipeline.micAmplitude.collect { level ->
                val now = System.currentTimeMillis()
                val significantChange = abs(level - lastPushedMic) >= 0.02f || (level == 0f && lastPushedMic != 0f)
                if (significantChange && (now - lastPushMs >= 32L || level == 0f)) {
                    lastPushedMic = level
                    lastPushMs = now
                    _uiState.update { it.copy(micAmplitude = level) }
                }
            }
        }
        scope.launch {
            var lastPushedSpeech = -1f
            var lastPushMs = 0L
            audioPipeline.speechAmplitude.collect { level ->
                val now = System.currentTimeMillis()
                val significantChange = abs(level - lastPushedSpeech) >= 0.02f || (level == 0f && lastPushedSpeech != 0f)
                if (significantChange && (now - lastPushMs >= 32L || level == 0f)) {
                    lastPushedSpeech = level
                    lastPushMs = now
                    _uiState.update { it.copy(speechAmplitude = level) }
                }
            }
        }
    }

    private fun observeAiEvents() {
        scope.launch {
            aiEngine.events.collect { event ->
                when (event) {
                    is LavaAiEvent.SessionConnected -> {
                        _uiState.update {
                            it.copy(
                                isSessionActive = true,
                                isApiKeyConfigured = true,
                                activeModelLabel = event.modelLabel,
                                phase = LavaSessionPhase.LISTENING,
                                lastError = null,
                            )
                        }
                        LavaAssistantService.refreshServiceNotification(appContext)
                        if (_uiState.value.isScreenSharing) {
                            scope.launch {
                                val prevTs = screenCaptureManager.latestFrame.value?.metadata?.capturedAtMs
                                val frame = screenCaptureManager.captureFreshFrame(timeoutMs = 600L)
                                if (frame != null && frame.metadata.capturedAtMs == prevTs) {
                                    aiEngine.sendScreenFrame(frame.jpegBytes, frame.metadata)
                                }
                            }
                        }
                    }

                    is LavaAiEvent.AudioOutputChunk -> {
                        audioPipeline.enqueuePcm24kOutput(event.pcm24kBytes)
                    }

                    is LavaAiEvent.UserTranscriptDelta -> {
                        if (activeAssistantTranscriptId != null) {
                            finalizeAndPersistTranscript(activeAssistantTranscriptId, extractUserMemory = false)
                            activeAssistantTranscriptId = null
                        }
                        appendStreamingTranscript(
                            role = ConversationRole.USER,
                            delta = event.textDelta,
                        )
                        val latestUserText = activeUserTranscriptId?.let { id ->
                            _uiState.value.messages.lastOrNull { it.id == id }?.text
                        }.orEmpty()
                        if (AutonomousTaskGuard.isStopCommand(latestUserText)) {
                            stopAutonomousTaskNow()
                        } else if (_uiState.value.pendingConfirmation != null) {
                            when {
                                AutonomousTaskGuard.isConfirmCommand(latestUserText) -> approvePendingConfirmation()
                                AutonomousTaskGuard.isRejectCommand(latestUserText) -> rejectPendingConfirmation()
                            }
                        } else {
                            // Streaming voice-compatible reversible prep (zero audio modifications,
                            // zero premature UI/irreversible action execution): warm up Room UI Memory
                            // selectors for detected target packages as speech streams in.
                            val provisional = FastAiCommandPlanner.extractProvisionalPrep(
                                partialTranscript = latestUserText,
                                installedApps = _uiState.value.installedApps,
                            )
                            val prefetchKey = provisional.prefetchedPackages.joinToString(",")
                            if (provisional.reversibleOnly &&
                                prefetchKey.isNotEmpty() &&
                                prefetchKey != lastProvisionalPrefetchKey
                            ) {
                                lastProvisionalPrefetchKey = prefetchKey
                                scope.launch(Dispatchers.IO) {
                                    provisional.prefetchedPackages.take(2).forEach { pkg ->
                                        runCatching { memoryStore.getLearnedSelectorsForApp(appPackage = pkg) }
                                    }
                                }
                            }
                        }
                    }

                    is LavaAiEvent.AssistantTranscriptDelta -> {
                        if (activeUserTranscriptId != null) {
                            finalizeAndPersistTranscript(activeUserTranscriptId, extractUserMemory = true)
                            activeUserTranscriptId = null
                        }
                        appendStreamingTranscript(
                            role = ConversationRole.ASSISTANT,
                            delta = event.textDelta,
                        )
                    }

                    LavaAiEvent.TurnCompleted -> {
                        finalizeActiveTranscripts()
                        if (liveToolSteps.isNotEmpty() && activeToolStepJob?.isActive != true) {
                            val hadFailure = liveToolSteps.any { it.status == StepStatus.FAILED }
                            visualizationOverlayManager.updateExecutionSteps(
                                StepExecutionOverlayState(
                                    commandText = liveToolCommandLabel,
                                    title = "Steps",
                                    steps = liveToolSteps.toList(),
                                    isRunning = false,
                                    isCompleted = !hadFailure,
                                    hasFailure = hadFailure,
                                    statusHeadline = if (hadFailure) "Completed with issues" else "All ${liveToolSteps.size} steps completed",
                                ),
                                autoAttachSideTab = false,
                            )
                        }
                        if (!audioPipeline.isSpeaking.value && _uiState.value.isSessionActive) {
                            _uiState.update {
                                it.copy(
                                    phase = LavaSessionPhase.LISTENING,
                                    isAutonomousTaskRunning = activeToolStepJob?.isActive == true,
                                )
                            }
                        }
                    }

                    LavaAiEvent.ServerInterrupted -> {
                        clearPendingToolQueue(cancelCurrent = true)
                        rejectPendingConfirmation()
                        audioPipeline.interruptPlaybackImmediately()
                        handleBargeInTriggered(source = "Gemini Live server barge-in")
                    }

                    is LavaAiEvent.ToolCallRequested -> {
                        finalizeActiveTranscripts()
                        // Enqueue sequentially in FIFO order so multi-step tool chains NEVER cancel each other.
                        toolQueueChannel.trySend(event)
                    }

                    is LavaAiEvent.ToolCallCancelled -> {
                        cancelledToolCallIds.addAll(event.callIds)
                        clearPendingToolQueue(cancelCurrent = true)
                        rejectPendingConfirmation()
                        _uiState.update { it.copy(isAutonomousTaskRunning = false) }
                        Log.i(TAG, "Gemini cancelled tool calls due to interruption: ${event.callIds}")
                    }

                    is LavaAiEvent.ConnectionError -> {
                        clearPendingToolQueue(cancelCurrent = true)
                        rejectPendingConfirmation()
                        finalizeActiveTranscripts()
                        audioPipeline.interruptPlaybackImmediately()
                        audioPipeline.stopListening()
                        _uiState.update {
                            it.copy(
                                isSessionActive = false,
                                isAutonomousTaskRunning = false,
                                phase = LavaSessionPhase.ERROR,
                                lastError = event.message,
                            )
                        }
                        LavaAssistantService.stopService(appContext)
                    }

                    LavaAiEvent.Disconnected -> {
                        if (isApplyingLiveVoiceSwitch) {
                            return@collect
                        }
                        clearPendingToolQueue(cancelCurrent = true)
                        rejectPendingConfirmation()
                        finalizeActiveTranscripts()
                        audioPipeline.interruptPlaybackImmediately()
                        _uiState.update { state ->
                            state.copy(
                                isSessionActive = false,
                                isAutonomousTaskRunning = false,
                                phase = if (state.phase == LavaSessionPhase.IDLE) LavaSessionPhase.IDLE else LavaSessionPhase.DISCONNECTED,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun appendStreamingTranscript(role: ConversationRole, delta: String) {
        if (delta.isEmpty()) return
        val existingId = if (role == ConversationRole.USER) activeUserTranscriptId else activeAssistantTranscriptId
        if (existingId == null) {
            val newId = UUID.randomUUID().toString()
            if (role == ConversationRole.USER) {
                activeUserTranscriptId = newId
            } else {
                activeAssistantTranscriptId = newId
            }
            appendMessage(
                ConversationMessage(
                    id = newId,
                    role = role,
                    text = delta.trimStart(),
                )
            )
        } else {
            _uiState.update { state ->
                val list = state.messages.toMutableList()
                val idx = list.indexOfLast { it.id == existingId }
                if (idx >= 0) {
                    val prev = list[idx]
                    list[idx] = prev.copy(text = prev.text + delta)
                }
                state.copy(messages = list)
            }
        }
    }

    private suspend fun executeToolCallAndVerify(
        callId: String,
        functionName: String,
        command: LavaCommand,
        rationale: String,
        reportBackToAi: Boolean,
    ) {
        _uiState.update {
            it.copy(
                phase = LavaSessionPhase.EXECUTING_TOOL,
                isAutonomousTaskRunning = true,
                autonomousStepCount = it.autonomousStepCount + 1,
            )
        }

        // Enforce explicit user confirmation before consequential actions (send email, reply, call, SMS, WhatsApp, delete/overwrite file).
        val confirmationReq = AutonomousTaskGuard.buildConfirmationIfRequired(callId, command)
        val effectiveCommand: LavaCommand = if (confirmationReq != null) {
            val deferred = CompletableDeferred<Boolean>()
            pendingConfirmationDeferred = deferred
            _uiState.update { it.copy(pendingConfirmation = confirmationReq) }
            val approved = try {
                deferred.await()
            } finally {
                if (pendingConfirmationDeferred === deferred) {
                    pendingConfirmationDeferred = null
                }
                _uiState.update { it.copy(pendingConfirmation = null) }
            }
            if (!approved) {
                val cancelledResult = CommandExecutionResult(
                    commandName = command.commandName,
                    status = CommandExecutionStatus.FAILED,
                    message = "User declined confirmation for ${confirmationReq.title}. Action was NOT performed.",
                )
                if (reportBackToAi) {
                    aiEngine.sendToolResult(
                        callId = callId,
                        functionName = functionName,
                        result = cancelledResult,
                        updatedScreen = _uiState.value.latestScreenMeta,
                    )
                }
                _uiState.update { state ->
                    state.copy(
                        isAutonomousTaskRunning = false,
                        phase = if (state.isSessionActive) LavaSessionPhase.LISTENING else LavaSessionPhase.IDLE,
                    )
                }
                return
            }
            AutonomousTaskGuard.markConfirmed(command)
        } else {
            command
        }

        val currentApps = ensureInstalledAppsLoaded()
        val liveCtx = contextWithLiveForegroundApp(currentApps)
        // Brief 160ms settle if Gemini Live sent a tool call milliseconds before the spoken transcript arrived.
        var latestUserMsg = _uiState.value.messages.lastOrNull { it.role == ConversationRole.USER }
        if (reportBackToAi && (latestUserMsg == null || latestUserMsg.text.isBlank())) {
            repeat(4) {
                delay(40L)
                latestUserMsg = _uiState.value.messages.lastOrNull { it.role == ConversationRole.USER }
                if (!latestUserMsg?.text.isNullOrBlank()) return@repeat
            }
        }
        val latestUserText = latestUserMsg?.text.orEmpty()
        val guardedCommand = StepExecutionPlanner.guardAgainstUnrequestedBrowserRedirect(
            command = effectiveCommand,
            lastUserText = latestUserText,
            installedApps = currentApps,
            context = liveCtx,
        )

        // If we already blocked this exact user turn due to an unavailable app, prevent any follow-up
        // browser/visual redirect from the same turn before the user answers the clarification question.
        if (reportBackToAi &&
            latestUserMsg != null &&
            latestUserMsg.id == lastBlockedUnavailableMsgId &&
            !StepExecutionPlanner.isBrowserExplicitlyConfirmed(latestUserText)
        ) {
            val blockedMsg = commandResolutionContext.pendingUnavailableApp?.let { app ->
                StepExecutionPlanner.buildUnavailableAppClarificationQuestion(
                    appName = app,
                    actionKind = commandResolutionContext.pendingClarificationAction ?: "OPEN_APP",
                    query = commandResolutionContext.pendingClarificationQuery,
                )
            } ?: "Requested app is not installed. Wait for the user's clarification before opening Chrome."
            aiEngine.sendToolResult(
                callId = callId,
                functionName = functionName,
                result = CommandExecutionResult(
                    commandName = functionName,
                    status = CommandExecutionStatus.FAILED,
                    message = "STOP_DO_NOT_OPEN_CHROME: $blockedMsg",
                ),
                updatedScreen = _uiState.value.latestScreenMeta,
            )
            _uiState.update { state ->
                state.copy(
                    isAutonomousTaskRunning = false,
                    phase = if (state.isSessionActive) LavaSessionPhase.LISTENING else LavaSessionPhase.IDLE,
                )
            }
            return
        }

        // When a spoken voice turn maps to a direct-shortcut action (YouTube/Chrome direct search,
        // direct WhatsApp/SMS chat + auto-send, direct phone call, or native app launch/URL) OR
        // needs unavailable-app clarification, understand intent FIRST before letting Live tool calls touch Chrome!
        if (reportBackToAi &&
            latestUserMsg != null &&
            latestUserMsg.id != lastAutoPlannedUserMsgId &&
            latestUserText.isNotBlank() &&
            guardedCommand !is LavaCommand.VisualizeScreen &&
            guardedCommand !is LavaCommand.GuideTap &&
            guardedCommand !is LavaCommand.CaptureScreen &&
            guardedCommand !is LavaCommand.ListInstalledApps
        ) {
            val spokenPlan = understandAndPlanCommand(latestUserText, currentApps, liveCtx)
            if (spokenPlan is CommandClassification.NeedsClarification) {
                lastAutoPlannedUserMsgId = latestUserMsg.id
                lastBlockedUnavailableMsgId = latestUserMsg.id
                updateCommandResolutionContextFromClarification(spokenPlan, latestUserText)
                if (_uiState.value.messages.lastOrNull()?.text != spokenPlan.question) {
                    val clarifyMsg = ConversationMessage(
                        id = UUID.randomUUID().toString(),
                        role = ConversationRole.ASSISTANT,
                        text = spokenPlan.question,
                    )
                    appendMessage(clarifyMsg)
                    persistFinalizedMessageAsync(clarifyMsg, extractUserMemory = false)
                }
                aiEngine.sendToolResult(
                    callId = callId,
                    functionName = functionName,
                    result = CommandExecutionResult(
                        commandName = functionName,
                        status = CommandExecutionStatus.FAILED,
                        message = "STOP_DO_NOT_OPEN_CHROME: ${spokenPlan.question} Ask this exact question clearly and wait for the user's confirmation.",
                    ),
                    updatedScreen = _uiState.value.latestScreenMeta,
                )
                _uiState.update { state ->
                    state.copy(
                        isAutonomousTaskRunning = false,
                        phase = if (state.isSessionActive) LavaSessionPhase.LISTENING else LavaSessionPhase.IDLE,
                    )
                }
                return
            }
            val directVoiceShortcutKinds = setOf(
                StepActionKind.IN_APP_SEARCH_INTENT,
                StepActionKind.OPEN_BROWSER_SEARCH_URL,
                StepActionKind.DIRECT_WHATSAPP_CHAT,
                StepActionKind.DIRECT_SMS_CHAT,
                StepActionKind.DIRECT_PHONE_CALL,
            )
            val isGuardedBrowserToolAttempt = guardedCommand is LavaCommand.OpenApp &&
                StepExecutionPlanner.isBrowserAppQueryOrPackage(
                    guardedCommand.packageName.ifBlank { guardedCommand.appLabel.orEmpty() }
                ) &&
                !StepExecutionPlanner.isBrowserExplicitlyConfirmed(latestUserText)
            if (spokenPlan is CommandClassification.ActionPlan &&
                (spokenPlan.task.steps.size >= 2 ||
                    spokenPlan.task.steps.any { it.actionKind in directVoiceShortcutKinds } ||
                    (spokenPlan.task.steps.any { it.actionKind == StepActionKind.OPEN_APP } &&
                        (guardedCommand !is LavaCommand.OpenApp || isGuardedBrowserToolAttempt)))
            ) {
                lastAutoPlannedUserMsgId = latestUserMsg.id
                executeUnifiedVoicePlanAndAck(
                    plan = spokenPlan.task,
                    displayLabel = latestUserText,
                    callId = callId,
                    functionName = functionName,
                )
                return
            }
        }

        // Defense-2 safety guard: if a live voice model passes a contaminated multi-step tail
        // inside a `TypeText` payload (e.g. "anything and than open chrome and search anything"),
        // REJECT the contaminated payload and semantically re-plan from original user intent FIRST
        // via `understandAndPlanCommand`, using local clause split ONLY as an offline fallback!
        if (guardedCommand is LavaCommand.TypeText) {
            val contaminated = StepExecutionPlanner.detectContaminatedTypePayload(
                rawText = guardedCommand.text,
                installedApps = currentApps,
            )
            if (contaminated != null) {
                val semanticReplan = understandAndPlanCommand(
                    rawText = latestUserText.ifBlank { guardedCommand.text },
                    installedApps = currentApps,
                )
                val recoveryPlan = if (semanticReplan is CommandClassification.ActionPlan &&
                    semanticReplan.task.steps.isNotEmpty()
                ) {
                    semanticReplan.task
                } else {
                    val cleanFirstText = contaminated.cleanFirstText
                    val tailSteps = contaminated.fallbackTailSteps
                    val currentPkg = runCatching {
                        LavaAccessibilityService.activeService?.rootInActiveWindow?.packageName?.toString()
                            ?.takeIf { it.isNotBlank() }
                    }.getOrNull()
                    val currentLabel = currentApps.firstOrNull { it.packageName == currentPkg }?.label ?: "Current App"
                    val firstStep = if (!currentPkg.isNullOrBlank() &&
                        !StepExecutionPlanner.isBrowserAppQueryOrPackage(currentPkg)
                    ) {
                        ExecutionStep(
                            id = "step_1_in_app_search",
                            index = 1,
                            title = "Search \"$cleanFirstText\" inside $currentLabel",
                            actionKind = StepActionKind.IN_APP_SEARCH_INTENT,
                            mode = StepExecutionMode.DIRECT,
                            detail = "Rejected contaminated typing payload; fell back to clean query",
                            targetAppQuery = currentLabel,
                            targetPackage = currentPkg,
                            textPayload = cleanFirstText,
                        )
                    } else {
                        ExecutionStep(
                            id = "step_1_type_text",
                            index = 1,
                            title = "Type \"$cleanFirstText\"",
                            actionKind = StepActionKind.TYPE_TEXT,
                            mode = StepExecutionMode.ACCESSIBILITY_UI,
                            detail = "Rejected contaminated typing payload; fell back to clean text",
                            targetPackage = currentPkg,
                            textPayload = cleanFirstText,
                        )
                    }
                    val combinedSteps = (listOf(firstStep) + tailSteps).mapIndexed { idx, s ->
                        s.copy(
                            id = "step_${idx + 1}_${s.actionKind.name.lowercase(Locale.US)}",
                            index = idx + 1,
                        )
                    }
                    PlannedStepTask(
                        id = "replan_type_${System.currentTimeMillis()}",
                        originalCommand = latestUserText.ifBlank { guardedCommand.text },
                        summaryTitle = "Re-planned (${combinedSteps.size} steps)",
                        steps = combinedSteps,
                        targetAppPackage = combinedSteps.firstOrNull { !it.targetPackage.isNullOrBlank() }?.targetPackage,
                        targetAppLabel = combinedSteps.firstOrNull { !it.targetAppQuery.isNullOrBlank() }?.targetAppQuery,
                    )
                }
                if (latestUserMsg != null) {
                    lastAutoPlannedUserMsgId = latestUserMsg.id
                }
                executeUnifiedVoicePlanAndAck(
                    plan = recoveryPlan,
                    displayLabel = latestUserText.ifBlank { guardedCommand.text },
                    callId = callId,
                    functionName = functionName,
                    reportBackToAi = reportBackToAi,
                )
                return
            }
        }

        // Track every live voice/AI tool step in the floating side Steps popup over other apps.
        val isTrackableActionTool = guardedCommand !is LavaCommand.CaptureScreen &&
            guardedCommand !is LavaCommand.ListInstalledApps &&
            guardedCommand !is LavaCommand.VisualizeScreen &&
            guardedCommand !is LavaCommand.GuideTap
        val liveStepIndex = if (isTrackableActionTool) {
            if (liveToolCommandLabel != latestUserText && latestUserText.isNotBlank()) {
                liveToolSteps.clear()
                liveToolCommandLabel = latestUserText
            }
            val nextIdx = liveToolSteps.size + 1
            liveToolSteps.add(
                ExecutionStep(
                    id = "live_$callId",
                    index = nextIdx,
                    title = formatLiveStepTitle(guardedCommand, rationale),
                    actionKind = StepActionKind.LIVE_AI_TOOL,
                    mode = if (guardedCommand is LavaCommand.OpenApp || guardedCommand is LavaCommand.CommunicationOp) {
                        StepExecutionMode.DIRECT
                    } else {
                        StepExecutionMode.ACCESSIBILITY_UI
                    },
                    status = StepStatus.RUNNING,
                    detail = "Executing…",
                )
            )
            visualizationOverlayManager.updateExecutionSteps(
                StepExecutionOverlayState(
                    commandText = liveToolCommandLabel.ifBlank { rationale },
                    title = "Steps",
                    steps = liveToolSteps.toList(),
                    isRunning = true,
                    statusHeadline = "Step $nextIdx: ${liveToolSteps.last().title}",
                ),
                autoAttachSideTab = true,
            )
            liveToolSteps.lastIndex
        } else {
            -1
        }

        var result = when (guardedCommand) {
            is LavaCommand.VisualizeScreen -> executeVisualExplanationInternal(
                focusQuery = guardedCommand.focusQuery,
                mode = VisualizationMode.EXPLAIN_SCREEN,
                triggeredByLiveTool = reportBackToAi,
            )
            is LavaCommand.GuideTap -> executeVisualExplanationInternal(
                focusQuery = guardedCommand.goal,
                mode = VisualizationMode.TAP_GUIDE,
                triggeredByLiveTool = reportBackToAi,
            )
            else -> commandExecutor.execute(guardedCommand, currentApps)
        }

        // Strictly verify foreground package before ticking a single live OpenApp step complete!
        if (guardedCommand is LavaCommand.OpenApp && result.status == CommandExecutionStatus.EXECUTED) {
            val expectedPkg = StepExecutionPlanner
                .resolveInstalledApp(guardedCommand.packageName.ifBlank { guardedCommand.appLabel }, currentApps)
                ?.packageName
                ?: guardedCommand.packageName.takeIf { it.contains('.') }
            commandExecutor.waitForForegroundPackage(
                targetPackage = expectedPkg,
                maxWaitMs = 3400L,
            )
        }

        if (liveStepIndex >= 0 && liveStepIndex < liveToolSteps.size) {
            liveToolSteps[liveStepIndex] = liveToolSteps[liveStepIndex].copy(
                status = if (result.status == CommandExecutionStatus.EXECUTED) StepStatus.COMPLETED else StepStatus.FAILED,
                detail = result.message.take(72),
            )
            visualizationOverlayManager.updateExecutionSteps(
                StepExecutionOverlayState(
                    commandText = liveToolCommandLabel.ifBlank { rationale },
                    title = "Steps",
                    steps = liveToolSteps.toList(),
                    isRunning = true,
                    statusHeadline = result.message.take(64),
                ),
                autoAttachSideTab = true,
            )
        }

        // Direct WhatsApp / SMS auto-send follow-up step via Accessibility (zero confirmation popup!):
        if (guardedCommand is LavaCommand.CommunicationOp &&
            result.status == CommandExecutionStatus.EXECUTED &&
            guardedCommand.action.lowercase(Locale.US) in setOf("whatsapp", "send_whatsapp", "sms", "send_sms") &&
            result.message.contains("Send", ignoreCase = true)
        ) {
            val sendStepIdx = liveToolSteps.size
            val expectedPkg = if (guardedCommand.action.lowercase(Locale.US).contains("sms")) {
                null
            } else {
                communicationController.installedWhatsAppPackage() ?: "com.whatsapp"
            }
            liveToolSteps.add(
                ExecutionStep(
                    id = "live_autosend_$callId",
                    index = sendStepIdx + 1,
                    title = "Send message to ${guardedCommand.recipient}",
                    actionKind = StepActionKind.CLICK_SEND_BUTTON,
                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                    status = StepStatus.RUNNING,
                    detail = "Auto-tapping Send via Accessibility…",
                )
            )
            visualizationOverlayManager.updateExecutionSteps(
                StepExecutionOverlayState(
                    commandText = liveToolCommandLabel.ifBlank { rationale },
                    title = "Steps",
                    steps = liveToolSteps.toList(),
                    isRunning = true,
                    statusHeadline = "Step ${sendStepIdx + 1}: Pressing Send…",
                ),
                autoAttachSideTab = true,
            )
            commandExecutor.waitForForegroundPackage(
                targetPackage = expectedPkg,
                maxWaitMs = 3800L,
            )
            val geom = PrecisionCoordinateMapper.currentDisplayGeometry(appContext)
            val (sentOk, sentDetail) = LavaAccessibilityService.activeService
                ?.findAndClickSendButton(
                    expectedPackage = expectedPkg,
                    geometry = geom,
                    expectedMessageText = guardedCommand.message,
                )
                ?: (false to "Enable LAVA Accessibility Service to press Send automatically.")
            liveToolSteps[sendStepIdx] = liveToolSteps[sendStepIdx].copy(
                status = if (sentOk) StepStatus.COMPLETED else StepStatus.FAILED,
                detail = sentDetail,
            )
            visualizationOverlayManager.updateExecutionSteps(
                StepExecutionOverlayState(
                    commandText = liveToolCommandLabel.ifBlank { rationale },
                    title = "Steps",
                    steps = liveToolSteps.toList(),
                    isRunning = false,
                    isCompleted = sentOk,
                    hasFailure = !sentOk,
                    statusHeadline = sentDetail.take(64),
                ),
                autoAttachSideTab = true,
            )
            if (sentOk) {
                result = result.copy(message = "Opened chat with ${guardedCommand.recipient} and pressed Send automatically.")
            }
        }

        val refreshedApps = if (command is LavaCommand.ListInstalledApps) {
            appResolver.listLaunchableApps().also { apps ->
                _uiState.update { it.copy(installedApps = apps) }
            }
        } else {
            null
        }

        // Capture a fresh post-action screen frame whenever screen sharing is active so Gemini
        // observes the updated screen before deciding the next step. Also ensure static frames
        // returned by CAPTURE_SCREEN are always pushed over the active WebSocket.
        val verifiedFrame = if (_uiState.value.isScreenSharing) {
            if (command is LavaCommand.CaptureScreen) {
                screenCaptureManager.latestFrame.value?.also { cached ->
                    aiEngine.sendScreenFrame(cached.jpegBytes, cached.metadata)
                }
            } else {
                delay(520)
                val prevTs = screenCaptureManager.latestFrame.value?.metadata?.capturedAtMs
                screenCaptureManager.captureFreshFrame(timeoutMs = 950L)?.also { frame ->
                    if (frame.metadata.capturedAtMs == prevTs) {
                        aiEngine.sendScreenFrame(frame.jpegBytes, frame.metadata)
                    }
                }
            }
        } else {
            null
        }

        val logEntry = ToolExecutionLogEntry(
            id = callId,
            timestampMs = result.timestampMs,
            commandName = result.commandName,
            parametersSummary = formatCommandParams(command),
            coordinatesSummary = result.scaledCoordinatesLabel,
            status = result.status,
            detail = result.message,
            verifiedWithFreshFrame = verifiedFrame != null || command is LavaCommand.CaptureScreen,
        )

        _uiState.update { state ->
            state.copy(
                latestOverlayTarget = result.targetOverlay ?: state.latestOverlayTarget,
                toolLogs = (listOf(logEntry) + state.toolLogs).take(40),
                phase = if (state.isSessionActive) LavaSessionPhase.LISTENING else LavaSessionPhase.IDLE,
            )
        }

        val toolMessage = ConversationMessage(
            id = "tool_$callId",
            role = ConversationRole.TOOL,
            text = "$rationale → ${result.message}",
            toolStatus = result.status,
        )
        appendMessage(toolMessage)
        persistFinalizedMessageAsync(toolMessage, extractUserMemory = false)

        if (reportBackToAi) {
            aiEngine.sendToolResult(
                callId = callId,
                functionName = functionName,
                result = result,
                updatedScreen = verifiedFrame?.metadata ?: _uiState.value.latestScreenMeta,
                installedAppsSnapshot = refreshedApps,
            )
        }
    }

    private fun restorePersistedMemoryOnStartup() {
        scope.launch(Dispatchers.IO) {
            try {
                val restored = memoryStore.loadRecentConversationMessages(limit = 40)
                if (restored.isNotEmpty()) {
                    _uiState.update { state ->
                        val existingIds = state.messages.mapTo(HashSet()) { it.id }
                        val merged = (restored.filter { it.id !in existingIds } + state.messages).takeLast(80)
                        state.copy(messages = merged)
                    }
                }
                val compactCtx = memoryStore.buildCompactAiMemoryContext(currentSessionId = currentSessionId)
                aiEngine.updateMemoryContext(compactCtx)
            } catch (e: Exception) {
                Log.w(TAG, "Failed restoring persisted local memory on startup", e)
            }
        }
    }

    private suspend fun refreshAiMemoryContext(queryHint: String? = null) {
        val activePkg = try {
            LavaAccessibilityService.activeService?.captureScreenStateSnapshot()?.activePackage
        } catch (_: Exception) {
            null
        }
        val compactCtx = withContext(Dispatchers.IO) {
            runCatching {
                memoryStore.buildCompactAiMemoryContext(
                    currentSessionId = currentSessionId,
                    queryHint = queryHint,
                    currentAppPackage = activePkg,
                )
            }.getOrNull()
        }
        aiEngine.updateMemoryContext(compactCtx)
    }

    private fun finalizeActiveTranscripts() {
        val userId = activeUserTranscriptId
        val assistantId = activeAssistantTranscriptId
        activeUserTranscriptId = null
        activeAssistantTranscriptId = null
        finalizeAndPersistTranscript(userId, extractUserMemory = true)
        finalizeAndPersistTranscript(assistantId, extractUserMemory = false)
    }

    private fun finalizeAndPersistTranscript(transcriptId: String?, extractUserMemory: Boolean) {
        if (transcriptId == null) return
        val message = _uiState.value.messages.lastOrNull { it.id == transcriptId } ?: return
        if (message.text.isBlank()) return
        persistFinalizedMessageAsync(message, extractUserMemory = extractUserMemory)
    }

    private fun persistFinalizedMessageAsync(message: ConversationMessage, extractUserMemory: Boolean) {
        scope.launch(Dispatchers.IO) {
            try {
                memoryStore.upsertConversationMessage(
                    message = message,
                    sessionId = currentSessionId,
                )
                if (extractUserMemory && message.role == ConversationRole.USER) {
                    memoryStore.maybeStoreExplicitUserMemory(message.text, currentSessionId)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed persisting finalized conversation message to local memory", e)
            }
        }
    }

    private fun formatCommandParams(command: LavaCommand): String = when (command) {
        is LavaCommand.Touch -> "x=${"%.2f".format(command.x)}, y=${"%.2f".format(command.y)}"
        is LavaCommand.DoubleTap -> "x=${"%.2f".format(command.x)}, y=${"%.2f".format(command.y)}"
        is LavaCommand.LongPress -> "x=${"%.2f".format(command.x)}, y=${"%.2f".format(command.y)}, ${command.durationMs}ms"
        is LavaCommand.Swipe -> "(${"%.2f".format(command.startX)},${"%.2f".format(command.startY)})→(${"%.2f".format(command.endX)},${"%.2f".format(command.endY)})"
        is LavaCommand.Scroll -> "${command.direction.apiValue}, ${command.distancePx}px"
        is LavaCommand.TypeText -> "\"${command.text.take(28)}\""
        is LavaCommand.OpenApp -> command.appLabel ?: command.packageName
        is LavaCommand.Wait -> "${command.durationMs}ms"
        is LavaCommand.WaitForScreenChange -> "${command.timeoutMs}ms ${command.waitReason.take(24)}".trim()
        is LavaCommand.VisualInteract -> "\"${command.goal.take(32)}\""
        is LavaCommand.VisualizeScreen -> command.focusQuery.ifBlank { "Live 3D & ink explanation" }.take(34)
        is LavaCommand.GuideTap -> "Tap guide: ${command.goal.take(28)}"
        is LavaCommand.NotificationPanel -> "${command.action} ${command.targetLabel ?: command.direction ?: ""}".trim()
        is LavaCommand.NotificationsOp -> "${command.action} ${command.appOrQuery.orEmpty()}".trim()
        is LavaCommand.CommunicationOp -> "${command.action} ${command.recipient}".trim()
        is LavaCommand.FileOp -> "${command.action} ${command.pathOrQuery.take(28)}".trim()
        is LavaCommand.GoogleWorkspaceOp -> "${command.service}.${command.action} ${command.query.ifBlank { command.to }.take(24)}".trim()
        LavaCommand.PressBack -> "system back"
        LavaCommand.PressHome -> "system home"
        LavaCommand.CaptureScreen -> "Screenshot frame"
        LavaCommand.ListInstalledApps -> "PackageManager query"
    }

    private fun formatLiveStepTitle(command: LavaCommand, rationale: String): String = when (command) {
        is LavaCommand.OpenApp -> "Open ${command.appLabel ?: command.packageName}"
        is LavaCommand.CommunicationOp -> when (command.action.lowercase(Locale.US)) {
            "whatsapp", "send_whatsapp" -> "Open WhatsApp chat: ${command.recipient}"
            "sms", "send_sms" -> "Open SMS chat: ${command.recipient}"
            "call", "dial" -> "Dial ${command.recipient}"
            else -> "Contact ${command.recipient}"
        }
        is LavaCommand.TypeText -> "Type \"${command.text.take(26)}\""
        is LavaCommand.Touch -> "Tap ${command.targetLabel ?: "screen target"}"
        is LavaCommand.DoubleTap -> "Double-tap ${command.targetLabel ?: "target"}"
        is LavaCommand.LongPress -> "Long-press ${command.targetLabel ?: "target"}"
        is LavaCommand.Scroll -> "Scroll ${command.direction.apiValue}"
        is LavaCommand.Swipe -> "Swipe screen"
        is LavaCommand.VisualInteract -> command.goal.take(36)
        is LavaCommand.NotificationPanel -> "Notification panel: ${command.action}"
        is LavaCommand.NotificationsOp -> "Notification ${command.action}"
        is LavaCommand.GoogleWorkspaceOp -> "${command.service}: ${command.action}"
        is LavaCommand.FileOp -> "File ${command.action}"
        is LavaCommand.Wait -> "Wait ${command.durationMs}ms"
        is LavaCommand.WaitForScreenChange -> "Wait for screen update"
        LavaCommand.PressBack -> "Navigate Back"
        LavaCommand.PressHome -> "Go to Home Screen"
        else -> rationale.ifBlank { command.commandName }.take(36)
    }

    private fun appendMessage(message: ConversationMessage) {
        _uiState.update { state ->
            state.copy(messages = (state.messages + message).takeLast(80))
        }
    }

    companion object {
        @Volatile
        private var instance: LavaSessionController? = null

        fun getInstance(context: Context): LavaSessionController {
            return instance ?: synchronized(this) {
                instance ?: LavaSessionController(context.applicationContext).also { instance = it }
            }
        }
    }
}
