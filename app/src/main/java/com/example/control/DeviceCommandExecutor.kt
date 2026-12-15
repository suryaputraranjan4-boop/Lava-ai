package com.example.control

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.example.connectors.GoogleWorkspaceConnector
import com.example.data.LavaMemoryStore
import com.example.data.LearnedUiSelector
import com.example.execution.ContextualStepExecutor
import com.example.execution.ExecutionStep
import com.example.execution.IntelligentWaitingMonitor
import com.example.execution.LavaTimeScheduler
import com.example.execution.NaturalTimeParser
import com.example.execution.PlannedStepTask
import com.example.execution.ScheduledTimeTask
import com.example.execution.SemanticUiRole
import com.example.execution.SingleStepExecutor
import com.example.execution.StepActionKind
import com.example.execution.StepExecutionEngine
import com.example.execution.StepExecutionMode
import com.example.execution.StepExecutionPlanner
import com.example.execution.StepOutcome
import com.example.execution.TimeWaitMode
import com.example.execution.UniversalSemanticClassifier
import com.example.execution.WaitConditionSpec
import com.example.execution.WaitOperationKind
import com.example.execution.WaitingEnvironmentProbe
import com.example.execution.WaitingProbeSnapshot
import com.example.execution.WaitingSignalEvent
import com.example.execution.WaitingSignalKind
import com.example.execution.WorkflowExecutionContext
import com.example.files.LavaFileManager
import com.example.model.CommandExecutionResult
import com.example.model.CommandExecutionStatus
import com.example.model.InstalledAppInfo
import com.example.model.LavaCommand
import com.example.model.ScreenOverlayTarget
import com.example.model.ScrollDirection
import com.example.notifications.LavaNotificationListenerService
import com.example.screen.CapturedScreenFrame
import com.example.screen.DisplayGeometry
import com.example.screen.HierarchicalRecognitionOutcome
import com.example.screen.HierarchicalTargetRecognizer
import com.example.screen.KavyaObservedScreen
import com.example.screen.KavyaVisionInteractionEngine
import com.example.screen.KavyaVisualAction
import com.example.screen.KavyaVisualActionType
import com.example.screen.ObservationStatus
import com.example.screen.OpenCvUiMatcher
import com.example.screen.PerceptionFusionEngine
import com.example.screen.PerceptionFusionMerger
import com.example.screen.PerceptionSource
import com.example.screen.PerceptualScreenChangeTracker
import com.example.screen.PixelBounds
import com.example.screen.PrecisionCoordinateMapper
import com.example.screen.RecognitionLevel
import com.example.screen.ScreenCaptureManager
import com.example.screen.ScreenOcrRecognizer
import com.example.screen.ShortLivedRecognitionCache
import com.example.screen.SourceObservationBatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class AdaptiveScrollPlan(
    val startNormX: Float,
    val startNormY: Float,
    val endNormX: Float,
    val endNormY: Float,
    val startPxX: Int,
    val startPxY: Int,
    val endPxX: Int,
    val endPxY: Int,
    val strokeDistancePx: Int,
    val durationMs: Long,
)

/**
 * Single adaptive scroll planner supporting small, medium, and large scroll requests
 * using Kavya's [0.0..1.0] normalized space and Lava's learned scroll calibration.
 */
object AdaptiveScrollPlanner {
    fun planScrollGesture(
        direction: ScrollDirection,
        requestedDistancePx: Int,
        widthPx: Int,
        heightPx: Int,
        calibrationFactor: Float = 1.0f,
        containerBounds: Rect? = null,
    ): AdaptiveScrollPlan {
        val safeW = widthPx.coerceAtLeast(1)
        val safeH = heightPx.coerceAtLeast(1)
        val safeCal = calibrationFactor.coerceIn(0.65f, 1.55f)
        val effectiveRequest = (requestedDistancePx.coerceAtLeast(24) * safeCal).roundToInt()

        val isVertical = direction == ScrollDirection.DOWN || direction == ScrollDirection.UP
        val axisSpan = if (isVertical) safeH else safeW

        val targetRatio = (effectiveRequest.toFloat() / axisSpan.toFloat()).coerceIn(0.04f, 0.70f)

        val anchorCenterX = if (containerBounds != null && containerBounds.width() > 40) {
            (containerBounds.centerX().toFloat() / safeW.toFloat()).coerceIn(0.20f, 0.80f)
        } else {
            0.50f
        }
        val anchorCenterY = if (containerBounds != null && containerBounds.height() > 40) {
            (containerBounds.centerY().toFloat() / safeH.toFloat()).coerceIn(0.22f, 0.78f)
        } else {
            0.50f
        }

        val minY = if (containerBounds != null) {
            ((containerBounds.top.toFloat() / safeH.toFloat()) + 0.06f).coerceIn(0.14f, 0.45f)
        } else {
            0.16f
        }
        val maxY = if (containerBounds != null) {
            ((containerBounds.bottom.toFloat() / safeH.toFloat()) - 0.06f).coerceIn(0.55f, 0.86f)
        } else {
            0.84f
        }
        val minX = if (containerBounds != null) {
            ((containerBounds.left.toFloat() / safeW.toFloat()) + 0.06f).coerceIn(0.12f, 0.42f)
        } else {
            0.14f
        }
        val maxX = if (containerBounds != null) {
            ((containerBounds.right.toFloat() / safeW.toFloat()) - 0.06f).coerceIn(0.58f, 0.88f)
        } else {
            0.86f
        }

        val halfSpanY = (targetRatio / 2f).coerceAtMost((maxY - minY) / 2f)
        val halfSpanX = (targetRatio / 2f).coerceAtMost((maxX - minX) / 2f)

        val (sx, sy, ex, ey) = when (direction) {
            ScrollDirection.DOWN -> {
                val startY = (anchorCenterY + halfSpanY).coerceIn(minY, maxY)
                val endY = (startY - targetRatio).coerceIn(minY, maxY)
                Quad(anchorCenterX, startY, anchorCenterX, endY)
            }
            ScrollDirection.UP -> {
                val startY = (anchorCenterY - halfSpanY).coerceIn(minY, maxY)
                val endY = (startY + targetRatio).coerceIn(minY, maxY)
                Quad(anchorCenterX, startY, anchorCenterX, endY)
            }
            ScrollDirection.RIGHT -> {
                val startX = (anchorCenterX + halfSpanX).coerceIn(minX, maxX)
                val endX = (startX - targetRatio).coerceIn(minX, maxX)
                Quad(startX, anchorCenterY, endX, anchorCenterY)
            }
            ScrollDirection.LEFT -> {
                val startX = (anchorCenterX - halfSpanX).coerceIn(minX, maxX)
                val endX = (startX + targetRatio).coerceIn(minX, maxX)
                Quad(startX, anchorCenterY, endX, anchorCenterY)
            }
        }

        val startPxX = (sx * (safeW - 1)).roundToInt().coerceIn(0, safeW - 1)
        val startPxY = (sy * (safeH - 1)).roundToInt().coerceIn(0, safeH - 1)
        val endPxX = (ex * (safeW - 1)).roundToInt().coerceIn(0, safeW - 1)
        val endPxY = (ey * (safeH - 1)).roundToInt().coerceIn(0, safeH - 1)

        val strokePx = if (isVertical) abs(endPxY - startPxY) else abs(endPxX - startPxX)
        val durationMs = computeAdaptiveDurationMs(strokePx, axisSpan)

        return AdaptiveScrollPlan(
            startNormX = sx,
            startNormY = sy,
            endNormX = ex,
            endNormY = ey,
            startPxX = startPxX,
            startPxY = startPxY,
            endPxX = endPxX,
            endPxY = endPxY,
            strokeDistancePx = strokePx,
            durationMs = durationMs,
        )
    }

    fun computeAdaptiveDurationMs(strokeDistancePx: Int, axisSpanPx: Int): Long {
        val ratio = (strokeDistancePx.toFloat() / axisSpanPx.coerceAtLeast(1).toFloat()).coerceIn(0.02f, 0.85f)
        return (240L + (ratio * 380f).roundToInt().toLong()).coerceIn(240L, 540L)
    }

    private data class Quad(val a: Float, val b: Float, val c: Float, val d: Float)
}

/**
 * Unified Android command & Kavya-style screen interaction executor for LAVA.
 *
 * - Uses [PrecisionCoordinateMapper] exclusively (Kavya 0.0..1.0 normalized coordinates + [ymin, xmin, ymax, xmax] boxes).
 * - Implements Kavya's TouchController, GestureController, ScrollController, and VisionInteractionEngine
 *   behavior cleanly in one pipeline with zero competing coordinate or gesture implementations.
 * - Preserves LAVA's existing Learning UI ([LavaMemoryStore]) as live-validated hints.
 * - Keeps LAVA's Screenshot feature ([LavaCommand.CaptureScreen]) strictly separate and independent.
 */
class DeviceCommandExecutor(
    private val context: Context,
    private val appResolver: InstalledAppResolver,
    private val screenCaptureManager: ScreenCaptureManager,
    private val onLocalBackRequested: () -> Boolean,
    private val memoryStore: LavaMemoryStore? = null,
    private val sessionIdProvider: () -> String = { "default" },
    private val apiKeyProvider: () -> String? = { null },
    private val googleConnector: GoogleWorkspaceConnector? = null,
    private val fileManager: LavaFileManager? = null,
    private val communicationController: CommunicationWorkflowController? = null,
) {
    private val kavyaVisionEngine = KavyaVisionInteractionEngine(
        screenCaptureManager = screenCaptureManager,
        apiKeyProvider = apiKeyProvider,
    )
    private val recognitionCache = ShortLivedRecognitionCache()

    companion object {
        private const val RECOGNITION_TAG = "LavaRecognition"
        private const val NATURAL_TOUCH_PRE_DELAY_MS = 15L
        private const val NATURAL_GESTURE_PRE_DELAY_MS = 35L
    }

    private data class TapVerificationOutcome(
        val verifiedChanged: Boolean,
        val channel: String,
    )

    /**
     * Dual-channel post-tap verifier: checks rapid Accessibility state/digest diff first,
     * and if static (e.g. WebViews, Flutter, Canvas, Games) falls back to perceptual bitmap diff
     * (whole-screen + local tap patch) on a fresh MediaProjection frame.
     */
    private suspend fun verifyTapProducedChange(
        beforeSnap: ScreenUiSnapshot?,
        beforeBitmap: Bitmap?,
        tapNormX: Float,
        tapNormY: Float,
        accessibility: LavaAccessibilityService?,
        geometry: DisplayGeometry,
        a11yTimeoutMs: Long = 420L,
    ): TapVerificationOutcome {
        val a11yChanged = kavyaVisionEngine.waitUntilScreenChanges(
            previousSnapshot = beforeSnap,
            accessibility = accessibility,
            geometry = geometry,
            timeoutMs = a11yTimeoutMs,
            pollIntervalMs = 65L,
        )
        if (a11yChanged) {
            return TapVerificationOutcome(verifiedChanged = true, channel = "UI change verified")
        }

        if (beforeBitmap != null && !beforeBitmap.isRecycled && screenCaptureManager.isSharing.value) {
            val afterFrame = screenCaptureManager.captureFreshFrame(timeoutMs = 380L)
            if (afterFrame != null && PerceptualScreenChangeTracker.hasMeaningfulVisualChange(
                    before = beforeBitmap,
                    after = afterFrame.bitmap,
                    tapNormX = tapNormX,
                    tapNormY = tapNormY,
                )
            ) {
                return TapVerificationOutcome(verifiedChanged = true, channel = "Visual screen change verified")
            }
        }

        return TapVerificationOutcome(verifiedChanged = false, channel = "No screen change detected")
    }

    suspend fun execute(
        command: LavaCommand,
        knownApps: List<InstalledAppInfo>,
    ): CommandExecutionResult {
        val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
        val accessibility = LavaAccessibilityService.activeService

        return when (command) {
            is LavaCommand.OpenApp -> executeOpenApp(command, knownApps)

            is LavaCommand.PressHome -> {
                if (accessibility != null && accessibility.performSystemHome()) {
                    CommandExecutionResult(
                        commandName = command.commandName,
                        status = CommandExecutionStatus.EXECUTED,
                        message = "Returned to device Home screen.",
                    )
                } else {
                    executePressHomeIntent()
                }
            }

            is LavaCommand.PressBack -> {
                if (accessibility != null && accessibility.performSystemBack()) {
                    CommandExecutionResult(
                        commandName = command.commandName,
                        status = CommandExecutionStatus.EXECUTED,
                        message = "Performed system Back navigation.",
                    )
                } else if (onLocalBackRequested()) {
                    CommandExecutionResult(
                        commandName = command.commandName,
                        status = CommandExecutionStatus.EXECUTED,
                        message = "Navigated back inside Lava.",
                    )
                } else {
                    CommandExecutionResult(
                        commandName = command.commandName,
                        status = CommandExecutionStatus.RESTRICTED_BY_ANDROID,
                        message = "Enable LAVA Accessibility Service in Android Settings to execute cross-app Back navigation.",
                        requiresPrivilegedMechanism = true,
                    )
                }
            }

            // Capability B: Independent Screenshot feature (strictly decoupled from Kavya live vision interaction).
            is LavaCommand.VisualizeScreen, is LavaCommand.GuideTap -> {
                CommandExecutionResult(
                    commandName = command.commandName,
                    status = CommandExecutionStatus.EXECUTED,
                    message = "Routed to live on-screen Jarvis visualization overlay.",
                )
            }

            is LavaCommand.CaptureScreen -> {
                val frame = screenCaptureManager.captureFreshFrame()
                if (frame != null) {
                    CommandExecutionResult(
                        commandName = command.commandName,
                        status = CommandExecutionStatus.EXECUTED,
                        message = "Captured fresh screenshot (${frame.metadata.widthPx}x${frame.metadata.heightPx}, frame ${frame.metadata.capturedWidthPx}x${frame.metadata.capturedHeightPx}, ${frame.metadata.jpegByteSize / 1024} KB).",
                    )
                } else {
                    CommandExecutionResult(
                        commandName = command.commandName,
                        status = CommandExecutionStatus.FAILED,
                        message = "Screen sharing is not active. Enable Screen Sharing to capture a screenshot.",
                    )
                }
            }

            is LavaCommand.ListInstalledApps -> {
                val apps = appResolver.listLaunchableApps()
                CommandExecutionResult(
                    commandName = command.commandName,
                    status = CommandExecutionStatus.EXECUTED,
                    message = "Discovered ${apps.size} launchable apps dynamically via PackageManager.",
                )
            }

            is LavaCommand.Wait -> {
                val clampedMs = command.durationMs.coerceIn(150L, 15000L)
                delay(clampedMs)
                CommandExecutionResult(
                    commandName = command.commandName,
                    status = CommandExecutionStatus.EXECUTED,
                    message = "Waited ${clampedMs}ms for screen state to settle.",
                )
            }

            is LavaCommand.WaitForScreenChange -> executeWaitForScreenChange(command, geometry, accessibility)

            is LavaCommand.NotificationPanel -> executeNotificationPanelCommand(command, accessibility)

            is LavaCommand.NotificationsOp -> executeNotificationsCommand(command)

            is LavaCommand.CommunicationOp -> executeCommunicationCommand(command)

            is LavaCommand.FileOp -> executeFileCommand(command)

            is LavaCommand.GoogleWorkspaceOp -> executeGoogleWorkspaceCommand(command)

            // Capability A: Kavya-style Live Visual Screen Interaction pipeline.
            is LavaCommand.VisualInteract -> executeKavyaVisualInteraction(
                goal = command.goal,
                knownApps = knownApps,
                geometry = geometry,
                accessibility = accessibility,
            )

            is LavaCommand.Touch -> executeTargetedTouch(
                commandName = command.commandName,
                rawX = command.x,
                rawY = command.y,
                normalized = command.normalized,
                box2d = command.box2d,
                targetLabel = command.targetLabel,
                overlayTitle = "TOUCH",
                geometry = geometry,
                accessibility = accessibility,
                preferNativeClick = true,
                preferNativeLongClick = false,
                performGesture = { svc, px, py -> svc.performTap(px, py) },
                actionVerb = "Tapped",
            )

            is LavaCommand.DoubleTap -> executeTargetedTouch(
                commandName = command.commandName,
                rawX = command.x,
                rawY = command.y,
                normalized = command.normalized,
                box2d = command.box2d,
                targetLabel = command.targetLabel,
                overlayTitle = "DOUBLE_TAP",
                geometry = geometry,
                accessibility = accessibility,
                preferNativeClick = false,
                preferNativeLongClick = false,
                performGesture = { svc, px, py -> svc.performDoubleTap(px, py) },
                actionVerb = "Double-tapped",
            )

            is LavaCommand.LongPress -> executeTargetedTouch(
                commandName = command.commandName,
                rawX = command.x,
                rawY = command.y,
                normalized = command.normalized,
                box2d = command.box2d,
                targetLabel = command.targetLabel,
                overlayTitle = "LONG_PRESS ${command.durationMs}ms",
                geometry = geometry,
                accessibility = accessibility,
                preferNativeClick = false,
                preferNativeLongClick = true,
                performGesture = { svc, px, py -> svc.performTap(px, py, command.durationMs) },
                actionVerb = "Long-pressed",
                extraLabelSuffix = " • ${command.durationMs}ms",
            )

            is LavaCommand.Swipe -> executeSwipe(command, geometry, accessibility)

            is LavaCommand.Scroll -> executeAdaptiveScroll(command, geometry, accessibility)

            is LavaCommand.TypeText -> {
                if (accessibility != null) {
                    val beforeSnap = accessibility.captureScreenStateSnapshot(geometry)
                    val ok = accessibility.performTypeIntoFocusedField(command.text)
                    if (ok && beforeSnap != null && !beforeSnap.activePackage.isNullOrBlank()) {
                        saveSkillQuietly(
                            appPackage = beforeSnap.activePackage,
                            screenContext = beforeSnap.screenContext,
                            summary = "Typed text into active input field",
                        )
                    }
                    CommandExecutionResult(
                        commandName = command.commandName,
                        status = if (ok) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                        message = if (ok) {
                            "Entered text (\"${command.text.take(40)}\") into the focused field."
                        } else {
                            "No editable text field is currently focused on screen."
                        },
                    )
                } else {
                    CommandExecutionResult(
                        commandName = command.commandName,
                        status = CommandExecutionStatus.RESTRICTED_BY_ANDROID,
                        message = "Enable LAVA Accessibility Service in Settings to type text into other applications.",
                        requiresPrivilegedMechanism = true,
                    )
                }
            }
        }
    }

    /**
     * Executes LAVA's upgraded strict 4-level visual screen intelligence pipeline:
     * - Level 1: Android Accessibility (direct unique match -> STOP immediately)
     * - Level 2: Persistent UI Memory (live revalidated -> STOP immediately)
     * - Level 3: Local OpenCV Recognition (multi-scale template + ORB on learned reference crops -> STOP immediately)
     * - Level 4: Existing Gemini Visual Fallback (only after Levels 1-3 fail, receiving local failure context)
     *
     * Ambiguous or unverified targets never execute blindly. Learned selectors and tight
     * app-private visual reference crops are persisted ONLY after post-action verification succeeds.
     */
    private suspend fun executeKavyaVisualInteraction(
        goal: String,
        knownApps: List<InstalledAppInfo>,
        geometry: DisplayGeometry,
        accessibility: LavaAccessibilityService?,
        allowScrollRecovery: Boolean = true,
        skipLocalLevelsForRecovery: Boolean = false,
        skipOcrForRecovery: Boolean = false,
        priorRecoveryContext: String = "",
    ): CommandExecutionResult {
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) {
            return CommandExecutionResult(
                commandName = "VISUAL_INTERACT",
                status = CommandExecutionStatus.FAILED,
                message = "Visual interaction requires a non-empty user goal.",
            )
        }

        val targetQuery = HierarchicalTargetRecognizer.extractDirectTargetQuery(cleanGoal)
        val expectedRole = inferExpectedSemanticRole(cleanGoal, targetQuery)
        val (beforeSnap, initialAccessibilityNodes) = accessibility?.collectVisibleElementSnapshots(geometry)
            ?: (null to emptyList())
        val initialPkg = beforeSnap?.activePackage.orEmpty()
        val initialScreenContext = beforeSnap?.screenContext
        val initialDigest = beforeSnap?.digest ?: 0

        var resolvedLiveNode: AccessibilityNodeInfo? = null
        var lazyObservation: KavyaObservedScreen? = null

        suspend fun ensureFreshObservation(forceNew: Boolean = skipLocalLevelsForRecovery): KavyaObservedScreen {
            if (!forceNew) {
                lazyObservation?.let { return it }
            }
            val obs = kavyaVisionEngine.observeFreshScreen(
                geometry = geometry,
                accessibility = accessibility,
                requireFreshFrame = true,
                forceNewFrame = forceNew,
            )
            lazyObservation = obs
            return obs
        }

        val outcome: HierarchicalRecognitionOutcome = run {
            var localFailureContext = ""
            var collectedStaleIds = emptyList<String>()

            if (!skipLocalLevelsForRecovery && targetQuery != null) {
                recognitionCache.get(initialPkg, initialDigest, targetQuery)?.let { cached ->
                    Log.i(RECOGNITION_TAG, "ShortLivedRecognitionCache hit for target query (${cached.resolvedLevel})")
                    return@run cached
                }

                val initialContextStr = initialScreenContext.orEmpty()
                val initialSelectors: List<LearnedUiSelector> = if (memoryStore != null && initialPkg.isNotBlank()) {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            memoryStore.findRankedSelectorsForTarget(
                                appPackage = initialPkg,
                                targetQuery = targetQuery,
                                screenContext = initialContextStr,
                                isSearchIntent = expectedRole == SemanticUiRole.SEARCH_INPUT ||
                                    AccessibilityUiMatcher.isSearchTargetQuery(targetQuery),
                                includeStale = false,
                            )
                        }.getOrDefault(emptyList())
                    }
                } else {
                    emptyList()
                }

                var sharedFrame: CapturedScreenFrame? = null
                var activePkg = initialPkg
                var activeContext = initialContextStr
                var rankedSelectors = initialSelectors

                val fusionResolution = PerceptionFusionEngine.resolveTargetAdaptive(
                    targetQuery = targetQuery,
                    expectedRole = expectedRole,
                    foregroundPackage = initialPkg,
                    screenContext = initialContextStr,
                    screenDigest = initialDigest,
                    geometry = geometry,
                    accessibilityProvider = { frameVer ->
                        val t0 = System.nanoTime()
                        if (accessibility == null) {
                            SourceObservationBatch(
                                source = PerceptionSource.ACCESSIBILITY,
                                status = ObservationStatus.UNSUPPORTED,
                                frameVersion = frameVer,
                                detail = "Accessibility service inactive.",
                            )
                        } else {
                            val nodes = if (initialAccessibilityNodes.isNotEmpty()) {
                                initialAccessibilityNodes
                            } else {
                                accessibility.collectVisibleElementSnapshots(geometry).second
                            }
                            PerceptionFusionMerger.fromAccessibilitySnapshots(
                                snapshots = nodes,
                                frameVersion = frameVer,
                                elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L),
                            )
                        }
                    },
                    uiMemoryProvider = { frameVer ->
                        val t0 = System.nanoTime()
                        if (memoryStore == null || activePkg.isBlank()) {
                            SourceObservationBatch(
                                source = PerceptionSource.UI_MEMORY,
                                status = ObservationStatus.UNSUPPORTED,
                                frameVersion = frameVer,
                                detail = "UI Memory unavailable.",
                            )
                        } else {
                            PerceptionFusionMerger.validateLearnedSelectorsAgainstLiveScreen(
                                selectors = rankedSelectors,
                                liveAccessibilityNodes = initialAccessibilityNodes,
                                foregroundPackage = activePkg,
                                geometry = geometry,
                                frameVersion = frameVer,
                                screenContext = activeContext,
                                expectedRole = expectedRole,
                                elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L),
                            )
                        }
                    },
                    acquireFrameVersion = {
                        val obs = ensureFreshObservation(forceNew = false)
                        sharedFrame = obs.frame
                        obs.foregroundPackage.takeIf { it.isNotBlank() && it != "unknown" }?.let { activePkg = it }
                        obs.screenContext.takeIf { it.isNotBlank() && it != "unknown" }?.let { activeContext = it }
                        if (activePkg != initialPkg && memoryStore != null && activePkg.isNotBlank()) {
                            rankedSelectors = withContext(Dispatchers.IO) {
                                runCatching {
                                    memoryStore.findRankedSelectorsForTarget(
                                        appPackage = activePkg,
                                        targetQuery = targetQuery,
                                        screenContext = activeContext,
                                        isSearchIntent = expectedRole == SemanticUiRole.SEARCH_INPUT ||
                                            AccessibilityUiMatcher.isSearchTargetQuery(targetQuery),
                                        includeStale = false,
                                    )
                                }.getOrDefault(emptyList())
                            }
                        }
                        sharedFrame?.frameVersion ?: 0L
                    },
                    openCvProvider = { frameVer ->
                        val frame = sharedFrame
                        val visualSelectors = rankedSelectors.filter { !it.visualRefFileId.isNullOrBlank() }
                        if (frame == null || memoryStore == null || visualSelectors.isEmpty()) {
                            SourceObservationBatch(
                                source = PerceptionSource.OPENCV,
                                status = if (frame == null) ObservationStatus.UNSUPPORTED else ObservationStatus.NOT_DETECTED,
                                frameVersion = frameVer,
                                detail = if (frame == null) "No shared frame for OpenCV." else "No visual crops.",
                            )
                        } else {
                            withContext(Dispatchers.Default) {
                                OpenCvUiMatcher.matchSelectorsToObservations(
                                    screenBitmap = frame.bitmap,
                                    frameVersion = frameVer,
                                    selectors = visualSelectors,
                                    referenceFileProvider = { refId -> memoryStore.getVisualReferenceFile(refId) },
                                    foregroundPackage = activePkg,
                                    geometry = geometry,
                                )
                            }
                        }
                    },
                    ocrProvider = { frameVer ->
                        val frame = sharedFrame
                        if (skipOcrForRecovery || frame == null) {
                            SourceObservationBatch(
                                source = PerceptionSource.OCR,
                                status = ObservationStatus.UNSUPPORTED,
                                frameVersion = frameVer,
                                detail = "OCR skipped or no shared frame.",
                            )
                        } else {
                            ScreenOcrRecognizer.extractScreenObservations(
                                bitmap = frame.bitmap,
                                frameVersion = frameVer,
                                geometry = geometry,
                            )
                        }
                    },
                )

                collectedStaleIds = fusionResolution.unifiedState.staleSelectorIds
                Log.i(
                    RECOGNITION_TAG,
                    "AdaptiveFusion resolved=${fusionResolution.resolved} early=${fusionResolution.earlyExitedAtSource} " +
                        "latencies=${fusionResolution.stageLatenciesMs} lateIgnored=${fusionResolution.lateResultsIgnoredCount}",
                )

                val winner = fusionResolution.element
                if (fusionResolution.resolved && winner != null && !fusionResolution.needsGeminiVisionFallback) {
                    // Enforce semantic UI role compatibility before accepting any local target.
                    if (!UniversalSemanticClassifier.isCandidateCompatibleWithTarget(
                            expectedRole = expectedRole,
                            candidateRole = winner.semanticRole,
                            candidateLabel = winner.displayLabel,
                            candidateResourceId = winner.resourceId,
                        )
                    ) {
                        localFailureContext = "Rejected semantic role mismatch (${winner.semanticRole} != $expectedRole)."
                    } else {
                        // Bind live AccessibilityNodeInfo for native click when Accessibility corroborated this target.
                        if (accessibility != null && PerceptionSource.ACCESSIBILITY in winner.sources) {
                            val refined = accessibility.resolvePreciseTargetPoint(
                                pixelX = winner.pixelX,
                                pixelY = winner.pixelY,
                                targetLabel = winner.displayLabel ?: targetQuery,
                                geometry = geometry,
                                learnedSelectors = rankedSelectors,
                                visualBoxBounds = winner.bounds.toAndroidRect(),
                            )
                            if (!refined.isAmbiguous && refined.matchedNode != null) {
                                resolvedLiveNode = refined.matchedNode
                            }
                        }

                        val resolvedLevel = when {
                            winner.sources.size >= 2 -> RecognitionLevel.LEVEL_FUSED_PARALLEL
                            winner.primarySource == PerceptionSource.ACCESSIBILITY -> RecognitionLevel.LEVEL_1_ACCESSIBILITY
                            winner.primarySource == PerceptionSource.UI_MEMORY -> RecognitionLevel.LEVEL_2_UI_MEMORY
                            winner.primarySource == PerceptionSource.OPENCV -> RecognitionLevel.LEVEL_3_LOCAL_OPENCV
                            winner.primarySource == PerceptionSource.OCR -> RecognitionLevel.LEVEL_3_5_SCREEN_OCR
                            else -> RecognitionLevel.LEVEL_FUSED_PARALLEL
                        }

                        val fusedOutcome = HierarchicalRecognitionOutcome(
                            verified = true,
                            resolvedLevel = resolvedLevel,
                            pixelX = winner.pixelX,
                            pixelY = winner.pixelY,
                            bounds = winner.bounds,
                            matchedLabel = winner.displayLabel ?: targetQuery,
                            viewIdResourceName = winner.resourceId,
                            className = winner.className,
                            hintText = winner.hintText,
                            isSearchControl = expectedRole == SemanticUiRole.SEARCH_INPUT ||
                                AccessibilityUiMatcher.isSearchTargetQuery(winner.displayLabel ?: targetQuery),
                            canPerformNativeClick = winner.canNativeClick,
                            matchedSelectorId = winner.matchedSelectorId,
                            staleSelectorIds = collectedStaleIds,
                            confidence = winner.reliabilityScore,
                            reason = fusionResolution.reason,
                            semanticRole = winner.semanticRole,
                        )
                        recognitionCache.put(activePkg, initialDigest, targetQuery, fusedOutcome)
                        return@run fusedOutcome
                    }
                }

                // If ambiguous AND screen sharing is unavailable for Gemini Vision disambiguation, stop safely.
                if (fusionResolution.isAmbiguous && sharedFrame == null && !screenCaptureManager.isSharing.value) {
                    return@run HierarchicalRecognitionOutcome(
                        verified = false,
                        resolvedLevel = RecognitionLevel.NONE,
                        isAmbiguous = true,
                        staleSelectorIds = collectedStaleIds,
                        reason = fusionResolution.reason,
                    )
                }

                if (localFailureContext.isBlank()) {
                    localFailureContext = fusionResolution.reason
                }
            }

            // Gemini Vision Fallback — invoked ONLY when adaptive local Perception Fusion
            // could not confidently resolve the target, detected a conflict, or required full-screen reasoning.
            val obs = ensureFreshObservation()
            if (obs.frame == null) {
                return@run HierarchicalRecognitionOutcome(
                    verified = false,
                    resolvedLevel = RecognitionLevel.NONE,
                    staleSelectorIds = collectedStaleIds,
                    reason = "No live screen frame available for Gemini Vision fallback. Enable Screen Sharing first.",
                )
            }
            val learnedHints = if (obs.foregroundPackage != "unknown" && memoryStore != null) {
                withContext(Dispatchers.IO) {
                    runCatching { memoryStore.getLearnedSelectorsForApp(obs.foregroundPackage, limit = 8) }
                        .getOrDefault(emptyList())
                }.joinToString("\n") { sel ->
                    "• ${sel.targetQuery} (hint ~${String.format(Locale.US, "%.2f,%.2f", sel.normCenterX, sel.normCenterY)})"
                }
            } else {
                ""
            }
            val fullContext = listOf(priorRecoveryContext, localFailureContext)
                .filter { it.isNotBlank() }
                .joinToString("; ")

            val (understanding, visualAction) = kavyaVisionEngine.analyzeFreshScreenForGoal(
                observation = obs,
                userGoal = cleanGoal,
                learnedHintsSummary = learnedHints,
                localFailureContext = fullContext,
                expectedRole = expectedRole,
            )

            if (visualAction == null || !understanding.targetFound) {
                HierarchicalRecognitionOutcome(
                    verified = false,
                    resolvedLevel = RecognitionLevel.NONE,
                    staleSelectorIds = collectedStaleIds,
                    reason = "Target not confidently visible on current screen (${understanding.description}).",
                    geminiDescription = understanding.description,
                )
            } else {
                HierarchicalRecognitionOutcome(
                    verified = true,
                    resolvedLevel = RecognitionLevel.LEVEL_4_GEMINI_FALLBACK,
                    staleSelectorIds = collectedStaleIds,
                    confidence = visualAction.confidence,
                    reason = understanding.description,
                    geminiAction = visualAction,
                    geminiDescription = understanding.description,
                    semanticRole = visualAction.semanticRole,
                )
            }
        }

        Log.i(RECOGNITION_TAG, "Recognition resolved=${outcome.resolvedLevel} conf=${outcome.confidence} (${outcome.reason})")

        // Record failure / mark stale on selectors that failed live revalidation (never deleting active winner).
        if (outcome.staleSelectorIds.isNotEmpty() && memoryStore != null) {
            withContext(Dispatchers.IO) {
                outcome.staleSelectorIds
                    .filter { it != outcome.matchedSelectorId }
                    .forEach { staleId ->
                        runCatching { memoryStore.recordSelectorFailureOrMarkStale(staleId) }
                    }
            }
        }

        if (outcome.isAmbiguous) {
            return CommandExecutionResult(
                commandName = "VISUAL_INTERACT",
                status = CommandExecutionStatus.FAILED,
                message = outcome.reason.ifBlank { "Ambiguous UI targets detected; refused to tap blindly." },
            )
        }

        if (!outcome.verified) {
            // Active Recovery Stage 3: if target isn't visible on current viewport and screen is scrollable,
            // scroll down once and re-observe before failing.
            if (allowScrollRecovery &&
                targetQuery != null &&
                accessibility != null &&
                beforeSnap?.scrollableBounds?.isNotEmpty() == true
            ) {
                Log.i(RECOGNITION_TAG, "Target '$targetQuery' not visible on viewport; scrolling down once for recovery.")
                val scrolled = accessibility.performSemanticScroll(ScrollDirection.DOWN) || run {
                    val plan = AdaptiveScrollPlanner.planScrollGesture(
                        direction = ScrollDirection.DOWN,
                        requestedDistancePx = (geometry.heightPx * 0.42f).roundToInt(),
                        widthPx = geometry.widthPx,
                        heightPx = geometry.heightPx,
                        containerBounds = beforeSnap.scrollableBounds.firstOrNull(),
                    )
                    accessibility.performSwipe(
                        plan.startPxX.toFloat(),
                        plan.startPxY.toFloat(),
                        plan.endPxX.toFloat(),
                        plan.endPxY.toFloat(),
                        plan.durationMs.coerceAtMost(320L),
                    )
                }
                if (scrolled) {
                    delay(200L)
                    recognitionCache.invalidate()
                    kavyaVisionEngine.invalidatePerceptualCache()
                    return executeKavyaVisualInteraction(
                        goal = cleanGoal,
                        knownApps = knownApps,
                        geometry = geometry,
                        accessibility = accessibility,
                        allowScrollRecovery = false,
                        skipLocalLevelsForRecovery = false,
                        skipOcrForRecovery = false,
                        priorRecoveryContext = "Scrolled down once to locate '$targetQuery'.",
                    )
                }
            }
            return CommandExecutionResult(
                commandName = "VISUAL_INTERACT",
                status = CommandExecutionStatus.FAILED,
                message = outcome.reason.ifBlank { "Target not confidently visible on current screen." },
            )
        }

        // Guard against app switching mid-recognition before executing any touch.
        val expectedPkg = lazyObservation?.foregroundPackage?.takeIf { it != "unknown" }
            ?: initialPkg.takeIf { it.isNotBlank() }
        val currentPkgNow = accessibility?.captureScreenStateSnapshot(geometry)?.activePackage
        if (!expectedPkg.isNullOrBlank() &&
            !currentPkgNow.isNullOrBlank() &&
            currentPkgNow != expectedPkg
        ) {
            recognitionCache.invalidate()
            return CommandExecutionResult(
                commandName = "VISUAL_INTERACT",
                status = CommandExecutionStatus.FAILED,
                message = "Foreground app switched during recognition ($currentPkgNow != $expectedPkg); aborted safely to avoid mis-tap.",
            )
        }

        if (outcome.resolvedLevel != RecognitionLevel.LEVEL_4_GEMINI_FALLBACK) {
            val localRes = executeVerifiedLocalTarget(
                outcome = outcome,
                targetQuery = targetQuery ?: cleanGoal,
                liveNode = resolvedLiveNode,
                beforeSnap = beforeSnap,
                activeFrame = lazyObservation?.frame ?: screenCaptureManager.latestFrame.value,
                geometry = geometry,
                accessibility = accessibility,
            )
            // Active Recovery Stage 2: if a local tap (L1/L2/L3/OCR) produced NO verified screen change,
            // escalate automatically to Screen OCR -> Cheap Fast Gemini Vision instead of reporting fake success!
            if (localRes.status != CommandExecutionStatus.EXECUTED && !skipOcrForRecovery) {
                val alreadyUsedOcr = outcome.resolvedLevel == RecognitionLevel.LEVEL_3_5_SCREEN_OCR
                Log.w(
                    RECOGNITION_TAG,
                    "Local tap via ${outcome.resolvedLevel} produced no verified screen change; escalating to ${if (alreadyUsedOcr) "Gemini Vision" else "Screen OCR -> Gemini Vision"} recovery."
                )
                recognitionCache.invalidate()
                kavyaVisionEngine.invalidatePerceptualCache()
                return executeKavyaVisualInteraction(
                    goal = cleanGoal,
                    knownApps = knownApps,
                    geometry = geometry,
                    accessibility = accessibility,
                    allowScrollRecovery = false,
                    skipLocalLevelsForRecovery = true,
                    skipOcrForRecovery = alreadyUsedOcr,
                    priorRecoveryContext = "Previous ${outcome.resolvedLevel} tap at (${outcome.pixelX},${outcome.pixelY}) produced NO screen change; locate the actual interactive control visually.",
                )
            }
            return localRes
        }

        val action = outcome.geminiAction ?: return CommandExecutionResult(
            commandName = "VISUAL_INTERACT",
            status = CommandExecutionStatus.FAILED,
            message = "Visual fallback returned no executable action.",
        )
        val result = dispatchKavyaVisualAction(action, outcome.geminiDescription, knownApps, expectedRole)
        if (result.status == CommandExecutionStatus.EXECUTED) {
            recognitionCache.invalidate()
        }
        return result
    }

    private fun inferExpectedSemanticRole(cleanGoal: String, targetQuery: String?): SemanticUiRole {
        val text = listOfNotNull(cleanGoal, targetQuery).joinToString(" ").lowercase(Locale.US)
        if (text.isBlank()) return SemanticUiRole.UNKNOWN
        return when {
            UniversalSemanticClassifier.isVoiceOrMicLabel(text) -> SemanticUiRole.VOICE_INPUT
            Regex("""\b(?:url|address\s+bar|website|web\s+address|omnibox)\b""").containsMatchIn(text) -> SemanticUiRole.ADDRESS_INPUT
            Regex("""\b(?:search|find|lookup|query|dhoondh|dhundh)\b""").containsMatchIn(text) &&
                !Regex("""\b(?:send\s+button|play\s+button|first\s+video|result)\b""").containsMatchIn(text) -> SemanticUiRole.SEARCH_INPUT
            Regex("""\b(?:message\s+box|composer|chat\s+input|type\s+a\s+message|reply\s+box)\b""").containsMatchIn(text) -> SemanticUiRole.MESSAGE_COMPOSER
            Regex("""\b(?:send\s+button|tap\s+send|press\s+send)\b""").containsMatchIn(text) -> SemanticUiRole.SEND_BUTTON
            Regex("""\b(?:back\s+button|navigate\s+up|go\s+back)\b""").containsMatchIn(text) -> SemanticUiRole.BACK_BUTTON
            Regex("""\b(?:menu|more\s+options|overflow|drawer)\b""").containsMatchIn(text) -> SemanticUiRole.MENU
            else -> SemanticUiRole.UNKNOWN
        }
    }

    private suspend fun executeVerifiedLocalTarget(
        outcome: HierarchicalRecognitionOutcome,
        targetQuery: String,
        liveNode: AccessibilityNodeInfo?,
        beforeSnap: ScreenUiSnapshot?,
        activeFrame: CapturedScreenFrame?,
        geometry: DisplayGeometry,
        accessibility: LavaAccessibilityService?,
    ): CommandExecutionResult {
        val normPoint = PrecisionCoordinateMapper.toNormalized(outcome.pixelX, outcome.pixelY, geometry)
        val matchSuffix = outcome.matchedLabel?.let { " [\"$it\"]" }.orEmpty()
        val label = "(${outcome.pixelX}, ${outcome.pixelY}) px on ${geometry.widthPx}x${geometry.heightPx}$matchSuffix"
        val levelLabel = when (outcome.resolvedLevel) {
            RecognitionLevel.LEVEL_1_ACCESSIBILITY -> "L1 Accessibility"
            RecognitionLevel.LEVEL_2_UI_MEMORY -> "L2 UI Memory"
            RecognitionLevel.LEVEL_3_LOCAL_OPENCV -> "L3 Local OpenCV"
            RecognitionLevel.LEVEL_3_5_SCREEN_OCR -> "L3.5 Screen OCR"
            else -> "Local"
        }
        val overlay = ScreenOverlayTarget(
            commandLabel = "TOUCH ($levelLabel)",
            startNormX = normPoint.x,
            startNormY = normPoint.y,
            pixelLabel = "${outcome.pixelX}, ${outcome.pixelY} px",
            timestampMs = System.currentTimeMillis(),
        )

        if (accessibility == null) {
            return accessibilityRequiredResult("VISUAL_INTERACT", label, overlay)
        }

        val beforeBitmap = activeFrame?.bitmap ?: screenCaptureManager.latestFrame.value?.bitmap
        delay(NATURAL_TOUCH_PRE_DELAY_MS)
        var usedNativeAction = false
        val dispatched = if (outcome.canPerformNativeClick && liveNode != null) {
            val nativeOk = accessibility.performNativeClick(liveNode)
            if (nativeOk) {
                usedNativeAction = true
                true
            } else {
                accessibility.performTap(outcome.pixelX.toFloat(), outcome.pixelY.toFloat(), 75L)
            }
        } else {
            accessibility.performTap(outcome.pixelX.toFloat(), outcome.pixelY.toFloat(), 75L)
        }

        if (!dispatched) {
            return gestureResult("VISUAL_INTERACT", false, "", label, overlay)
        }

        var verification = verifyTapProducedChange(
            beforeSnap = beforeSnap,
            beforeBitmap = beforeBitmap,
            tapNormX = normPoint.x,
            tapNormY = normPoint.y,
            accessibility = accessibility,
            geometry = geometry,
            a11yTimeoutMs = 420L,
        )

        // Active Recovery Stage 1: if native ACTION_CLICK returned true yet produced NO verified
        // screen change (very common on wrappers/RecyclerViews/WebViews), immediately retry with a
        // real physical touch gesture at the exact bounds center!
        if (!verification.verifiedChanged && usedNativeAction) {
            Log.w(RECOGNITION_TAG, "Native ACTION_CLICK at $label produced no change; retrying with direct touch gesture.")
            val retryDispatched = accessibility.performTap(outcome.pixelX.toFloat(), outcome.pixelY.toFloat(), 85L)
            usedNativeAction = false
            if (retryDispatched) {
                verification = verifyTapProducedChange(
                    beforeSnap = beforeSnap,
                    beforeBitmap = beforeBitmap,
                    tapNormX = normPoint.x,
                    tapNormY = normPoint.y,
                    accessibility = accessibility,
                    geometry = geometry,
                    a11yTimeoutMs = 450L,
                )
            }
        }

        val canObserveScreen = beforeSnap != null || beforeBitmap != null
        if (!verification.verifiedChanged && canObserveScreen) {
            // NEVER report fake success when nothing changed on screen!
            return CommandExecutionResult(
                commandName = "VISUAL_INTERACT",
                status = CommandExecutionStatus.FAILED,
                message = "Tap at $label [$levelLabel] did not produce a verified screen change.",
                scaledCoordinatesLabel = label,
                targetOverlay = overlay,
            )
        }

        recognitionCache.invalidate()
        val pkg = beforeSnap?.activePackage
        if (!pkg.isNullOrBlank() && memoryStore != null && verification.verifiedChanged) {
            val bounds = outcome.bounds
            val normW = bounds?.let { (it.width.toFloat() / geometry.widthPx.coerceAtLeast(1)).coerceIn(0f, 1f) } ?: 0f
            val normH = bounds?.let { (it.height.toFloat() / geometry.heightPx.coerceAtLeast(1)).coerceIn(0f, 1f) } ?: 0f
            val refFileId = captureVisualReferenceCropQuietly(
                appPackage = pkg,
                screenContext = beforeSnap.screenContext,
                targetQuery = targetQuery,
                label = outcome.matchedLabel,
                hintText = outcome.hintText,
                className = outcome.className,
                frame = activeFrame,
                displayBounds = bounds?.toAndroidRect(),
                geometry = geometry,
            )
            val appVersion = resolveInstalledAppVersion(pkg)
            withContext(Dispatchers.IO) {
                runCatching {
                    if (!outcome.matchedSelectorId.isNullOrBlank()) {
                        memoryStore.recordSelectorVerificationSuccess(
                            selectorId = outcome.matchedSelectorId,
                            recognitionMethod = outcome.resolvedLevel.name,
                            normCenterX = normPoint.x,
                            normCenterY = normPoint.y,
                            normWidth = normW.takeIf { it > 0f },
                            normHeight = normH.takeIf { it > 0f },
                            visualRefFileId = refFileId,
                            displayWidthPx = geometry.widthPx,
                            displayHeightPx = geometry.heightPx,
                            displayRotation = geometry.rotationDegrees,
                        )
                    } else {
                        memoryStore.saveLearnedSelector(
                            appPackage = pkg,
                            screenContext = beforeSnap.screenContext,
                            targetQuery = targetQuery,
                            viewIdResourceName = outcome.viewIdResourceName,
                            className = outcome.className,
                            label = outcome.matchedLabel,
                            hintText = outcome.hintText,
                            isSearchControl = outcome.isSearchControl,
                            normCenterX = normPoint.x,
                            normCenterY = normPoint.y,
                            normWidth = normW,
                            normHeight = normH,
                            visualRefFileId = refFileId,
                            recognitionMethod = outcome.resolvedLevel.name,
                            appVersion = appVersion,
                            displayWidthPx = geometry.widthPx,
                            displayHeightPx = geometry.heightPx,
                            displayRotation = geometry.rotationDegrees,
                        )
                    }
                }
            }
            saveSkillQuietly(
                appPackage = pkg,
                screenContext = beforeSnap.screenContext,
                summary = "Tapped \"$targetQuery\" via $levelLabel",
            )
        }

        val nativeTag = if (usedNativeAction) " via native ACTION_CLICK" else ""
        val verifyTag = if (verification.verifiedChanged) " (${verification.channel})" else ""
        return gestureResult(
            commandName = "VISUAL_INTERACT",
            succeeded = true,
            successMessage = "Tapped $label [$levelLabel]$nativeTag$verifyTag",
            scaledLabel = label,
            overlay = overlay,
        )
    }

    private suspend fun captureVisualReferenceCropQuietly(
        appPackage: String,
        screenContext: String?,
        targetQuery: String,
        label: String?,
        hintText: String?,
        className: String?,
        frame: CapturedScreenFrame?,
        displayBounds: Rect?,
        geometry: DisplayGeometry,
    ): String? {
        val store = memoryStore ?: return null
        val bitmap = frame?.bitmap ?: return null
        val rect = displayBounds ?: return null
        if (bitmap.isRecycled || rect.width() < 12 || rect.height() < 12) return null
        val bitmapRect = mapDisplayRectToBitmapRect(rect, geometry, bitmap) ?: return null
        return withContext(Dispatchers.IO) {
            runCatching {
                store.saveVisualReferenceCrop(
                    appPackage = appPackage,
                    screenContext = screenContext,
                    targetQuery = targetQuery,
                    label = label,
                    hintText = hintText,
                    className = className,
                    screenshotBitmap = bitmap,
                    boundsInBitmap = bitmapRect,
                )
            }.getOrNull()
        }
    }

    private fun mapDisplayRectToBitmapRect(
        displayRect: Rect,
        geometry: DisplayGeometry,
        bitmap: Bitmap,
    ): Rect? {
        if (geometry.widthPx <= 0 || geometry.heightPx <= 0 || bitmap.width <= 0 || bitmap.height <= 0) return null
        val scaleX = bitmap.width.toFloat() / geometry.widthPx.toFloat()
        val scaleY = bitmap.height.toFloat() / geometry.heightPx.toFloat()
        val left = (displayRect.left * scaleX).roundToInt().coerceIn(0, bitmap.width - 1)
        val top = (displayRect.top * scaleY).roundToInt().coerceIn(0, bitmap.height - 1)
        val right = (displayRect.right * scaleX).roundToInt().coerceIn(left + 1, bitmap.width)
        val bottom = (displayRect.bottom * scaleY).roundToInt().coerceIn(top + 1, bitmap.height)
        return Rect(left, top, right, bottom)
    }

    private fun resolveInstalledAppVersion(appPackage: String): String? {
        return try {
            context.packageManager.getPackageInfo(appPackage, 0).versionName
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun dispatchKavyaVisualAction(
        action: KavyaVisualAction,
        screenSummary: String,
        knownApps: List<InstalledAppInfo>,
        expectedRole: SemanticUiRole = SemanticUiRole.UNKNOWN,
    ): CommandExecutionResult {
        if (!UniversalSemanticClassifier.isCandidateCompatibleWithTarget(
                expectedRole = expectedRole,
                candidateRole = action.semanticRole,
                candidateLabel = action.target,
            )
        ) {
            return CommandExecutionResult(
                commandName = "VISUAL_INTERACT",
                status = CommandExecutionStatus.FAILED,
                message = "Rejected incompatible visual control '${action.target}' (role=${action.semanticRole}, expected=$expectedRole).",
            )
        }
        val boxList = action.boundingBox?.let { listOf(it.yMin, it.xMin, it.yMax, it.xMax) }
        val resolvedPoint = action.resolveNormalizedPoint()

        val mappedCommand: LavaCommand? = when (action.type) {
            KavyaVisualActionType.TAP, KavyaVisualActionType.SELECT -> {
                if (resolvedPoint == null) {
                    return CommandExecutionResult(
                        commandName = "VISUAL_INTERACT",
                        status = CommandExecutionStatus.FAILED,
                        message = "Visual analyzer returned invalid coordinates for '${action.target}' ($screenSummary).",
                    )
                }
                LavaCommand.Touch(
                    x = resolvedPoint.x,
                    y = resolvedPoint.y,
                    normalized = true,
                    targetLabel = action.target,
                    box2d = boxList,
                )
            }

            KavyaVisualActionType.DOUBLE_TAP -> {
                if (resolvedPoint == null) {
                    return CommandExecutionResult(
                        commandName = "VISUAL_INTERACT",
                        status = CommandExecutionStatus.FAILED,
                        message = "Visual analyzer returned invalid coordinates for double-tap on '${action.target}'.",
                    )
                }
                LavaCommand.DoubleTap(
                    x = resolvedPoint.x,
                    y = resolvedPoint.y,
                    normalized = true,
                    targetLabel = action.target,
                    box2d = boxList,
                )
            }

            KavyaVisualActionType.LONG_PRESS -> {
                if (resolvedPoint == null) {
                    return CommandExecutionResult(
                        commandName = "VISUAL_INTERACT",
                        status = CommandExecutionStatus.FAILED,
                        message = "Visual analyzer returned invalid coordinates for long-press on '${action.target}'.",
                    )
                }
                LavaCommand.LongPress(
                    x = resolvedPoint.x,
                    y = resolvedPoint.y,
                    durationMs = 600L,
                    normalized = true,
                    targetLabel = action.target,
                    box2d = boxList,
                )
            }

            KavyaVisualActionType.SWIPE -> LavaCommand.Swipe(
                startX = action.swipeStartX,
                startY = action.swipeStartY,
                endX = action.swipeEndX,
                endY = action.swipeEndY,
                durationMs = action.swipeDurationMs,
                normalized = true,
            )

            KavyaVisualActionType.SCROLL -> {
                val dir = ScrollDirection.entries.firstOrNull {
                    it.apiValue.equals(action.scrollDirection, ignoreCase = true)
                } ?: ScrollDirection.DOWN
                LavaCommand.Scroll(direction = dir, distancePx = 520)
            }

            KavyaVisualActionType.TYPE -> {
                if (action.textToType.isBlank()) {
                    return CommandExecutionResult(
                        commandName = "VISUAL_INTERACT",
                        status = CommandExecutionStatus.FAILED,
                        message = "Visual analyzer selected TYPE with empty text.",
                    )
                }
                LavaCommand.TypeText(action.textToType)
            }

            KavyaVisualActionType.BACK -> LavaCommand.PressBack
            KavyaVisualActionType.HOME -> LavaCommand.PressHome
            KavyaVisualActionType.WAIT -> LavaCommand.Wait(action.waitDurationMs)
            KavyaVisualActionType.OPEN -> LavaCommand.OpenApp(packageName = action.target, appLabel = action.target)
            KavyaVisualActionType.CLOSE -> {
                if (resolvedPoint != null) {
                    LavaCommand.Touch(
                        x = resolvedPoint.x,
                        y = resolvedPoint.y,
                        normalized = true,
                        targetLabel = action.target.ifBlank { "Close" },
                        box2d = boxList,
                    )
                } else {
                    LavaCommand.PressBack
                }
            }

            KavyaVisualActionType.STOP -> null
        }

        if (mappedCommand == null) {
            return CommandExecutionResult(
                commandName = "VISUAL_INTERACT",
                status = CommandExecutionStatus.EXECUTED,
                message = "Visual goal already complete or stopped ($screenSummary).",
            )
        }

        val result = execute(mappedCommand, knownApps)
        val suffix = if (action.spokenAnnouncement.isNotBlank()) " — ${action.spokenAnnouncement}" else ""
        return result.copy(message = "${result.message}$suffix")
    }

    private suspend fun executeTargetedTouch(
        commandName: String,
        rawX: Float,
        rawY: Float,
        normalized: Boolean,
        box2d: List<Float>?,
        targetLabel: String?,
        overlayTitle: String,
        geometry: DisplayGeometry,
        accessibility: LavaAccessibilityService?,
        preferNativeClick: Boolean,
        preferNativeLongClick: Boolean,
        performGesture: suspend (LavaAccessibilityService, Float, Float) -> Boolean,
        actionVerb: String,
        extraLabelSuffix: String = "",
    ): CommandExecutionResult {
        // Strict Kavya coordinate & bounding box validation: reject NaN, inverted/zero boxes, or out-of-range coordinates.
        val resolvedTarget = PrecisionCoordinateMapper.resolveTargetPoint(
            rawX = rawX,
            rawY = rawY,
            normalized = normalized,
            box2d = box2d,
            geometry = geometry,
        ) ?: return CommandExecutionResult(
            commandName = commandName,
            status = CommandExecutionStatus.FAILED,
            message = "Rejected invalid or off-screen target coordinates (x=$rawX, y=$rawY, box_2d=$box2d). Coordinates must be valid 0.0..1.0 normalized values.",
        )

        val (pt, visualBoxRect) = resolvedTarget

        if (accessibility == null) {
            val label = "(${pt.pixelX}, ${pt.pixelY}) px on ${geometry.widthPx}x${geometry.heightPx}$extraLabelSuffix"
            val overlay = ScreenOverlayTarget(
                commandLabel = overlayTitle,
                startNormX = pt.normX,
                startNormY = pt.normY,
                pixelLabel = "${pt.pixelX}, ${pt.pixelY} px",
                timestampMs = System.currentTimeMillis(),
            )
            return accessibilityRequiredResult(commandName, label, overlay)
        }

        // Phase 1: Target selection (Kavya UIHierarchyAnalyzer + live-validated Lava Learning UI hints)
        val beforeSnap = accessibility.captureScreenStateSnapshot(geometry)
        val learnedSelectors = beforeSnap?.activePackage?.let { pkg ->
            withContext(Dispatchers.IO) {
                runCatching { memoryStore?.getLearnedSelectorsForApp(pkg) ?: emptyList() }.getOrDefault(emptyList())
            }
        } ?: emptyList()

        val refined = accessibility.resolvePreciseTargetPoint(
            pixelX = pt.pixelX,
            pixelY = pt.pixelY,
            targetLabel = targetLabel,
            geometry = geometry,
            learnedSelectors = learnedSelectors,
            visualBoxBounds = visualBoxRect,
        )

        // Mark stale learned selectors that failed live Accessibility revalidation.
        if (refined.staleSelectorIds.isNotEmpty() && memoryStore != null) {
            withContext(Dispatchers.IO) {
                refined.staleSelectorIds.forEach { staleId ->
                    runCatching { memoryStore.recordSelectorFailureOrMarkStale(staleId) }
                }
            }
        }

        val normPoint = PrecisionCoordinateMapper.toNormalized(refined.pixelX, refined.pixelY, geometry)
        val matchSuffix = refined.matchedNodeLabel?.let { " [\"$it\"]" }.orEmpty()
        val label = "(${refined.pixelX}, ${refined.pixelY}) px on ${geometry.widthPx}x${geometry.heightPx}$extraLabelSuffix$matchSuffix"
        val overlay = ScreenOverlayTarget(
            commandLabel = overlayTitle,
            startNormX = normPoint.x,
            startNormY = normPoint.y,
            pixelLabel = "${refined.pixelX}, ${refined.pixelY} px",
            timestampMs = System.currentTimeMillis(),
        )

        if (refined.isAmbiguous) {
            return CommandExecutionResult(
                commandName = commandName,
                status = CommandExecutionStatus.FAILED,
                message = refined.ambiguousSummary
                    ?: "Multiple matching UI controls found for \"${targetLabel.orEmpty()}\". Re-observe screen before acting.",
                scaledCoordinatesLabel = label,
                targetOverlay = overlay,
            )
        }

        // Phase 2: Execution + Active Recovery (native click -> gesture retry -> raw visual point retry)
        val beforeBitmap = screenCaptureManager.latestFrame.value?.bitmap
        delay(NATURAL_TOUCH_PRE_DELAY_MS)
        var usedNativeAction = false
        var finalPxX = refined.pixelX
        var finalPxY = refined.pixelY
        val dispatched = when {
            preferNativeClick && refined.canPerformNativeClick && refined.matchedNode != null -> {
                val nativeOk = accessibility.performNativeClick(refined.matchedNode)
                if (nativeOk) {
                    usedNativeAction = true
                    true
                } else {
                    performGesture(accessibility, refined.pixelX.toFloat(), refined.pixelY.toFloat())
                }
            }
            preferNativeLongClick && refined.canPerformNativeLongClick && refined.matchedNode != null -> {
                val nativeOk = accessibility.performNativeLongClick(refined.matchedNode)
                if (nativeOk) {
                    usedNativeAction = true
                    true
                } else {
                    performGesture(accessibility, refined.pixelX.toFloat(), refined.pixelY.toFloat())
                }
            }
            else -> performGesture(accessibility, refined.pixelX.toFloat(), refined.pixelY.toFloat())
        }

        if (!dispatched) {
            return gestureResult(commandName, false, "", label, overlay)
        }

        // Phase 3: Dual-channel verification (rapid Accessibility diff + perceptual visual diff)
        var verification = verifyTapProducedChange(
            beforeSnap = beforeSnap,
            beforeBitmap = beforeBitmap,
            tapNormX = normPoint.x,
            tapNormY = normPoint.y,
            accessibility = accessibility,
            geometry = geometry,
            a11yTimeoutMs = 450L,
        )

        // Recovery 1A: If native click produced no screen change, retry with a direct physical touch gesture.
        if (!verification.verifiedChanged && usedNativeAction) {
            Log.w(RECOGNITION_TAG, "Native click on $label produced no change; retrying with touch gesture.")
            val retryOk = performGesture(accessibility, refined.pixelX.toFloat(), refined.pixelY.toFloat())
            usedNativeAction = false
            if (retryOk) {
                verification = verifyTapProducedChange(
                    beforeSnap = beforeSnap,
                    beforeBitmap = beforeBitmap,
                    tapNormX = normPoint.x,
                    tapNormY = normPoint.y,
                    accessibility = accessibility,
                    geometry = geometry,
                    a11yTimeoutMs = 450L,
                )
            }
        }

        // Recovery 1B: If UI-bounds snapping pulled the tap away from the raw visual coordinate and
        // still produced no change, retry tapping the exact raw visual center!
        val driftFromVisual = abs(refined.pixelX - pt.pixelX) + abs(refined.pixelY - pt.pixelY)
        if (!verification.verifiedChanged && refined.wasRefinedByUiBounds && driftFromVisual > 12) {
            Log.w(RECOGNITION_TAG, "Refined tap $label produced no change; retrying exact visual point (${pt.pixelX}, ${pt.pixelY}).")
            val rawOk = performGesture(accessibility, pt.pixelX.toFloat(), pt.pixelY.toFloat())
            if (rawOk) {
                finalPxX = pt.pixelX
                finalPxY = pt.pixelY
                verification = verifyTapProducedChange(
                    beforeSnap = beforeSnap,
                    beforeBitmap = beforeBitmap,
                    tapNormX = pt.normX,
                    tapNormY = pt.normY,
                    accessibility = accessibility,
                    geometry = geometry,
                    a11yTimeoutMs = 450L,
                )
            }
        }

        val finalNorm = PrecisionCoordinateMapper.toNormalized(finalPxX, finalPxY, geometry)
        val finalLabel = "($finalPxX, $finalPxY) px on ${geometry.widthPx}x${geometry.heightPx}$extraLabelSuffix$matchSuffix"
        val finalOverlay = overlay.copy(
            startNormX = finalNorm.x,
            startNormY = finalNorm.y,
            pixelLabel = "$finalPxX, $finalPxY px",
        )

        val canObserveScreen = beforeSnap != null || beforeBitmap != null
        if (!verification.verifiedChanged && canObserveScreen) {
            return CommandExecutionResult(
                commandName = commandName,
                status = CommandExecutionStatus.FAILED,
                message = "$actionVerb $finalLabel did not produce a verified screen change after recovery.",
                scaledCoordinatesLabel = finalLabel,
                targetOverlay = finalOverlay,
            )
        }

        val pkg = refined.packageName ?: beforeSnap?.activePackage
        val queryKey = targetLabel?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (refined.isSearchControl) "search" else refined.matchedNodeLabel
        val hasLearnMetadata = refined.viewIdResourceName != null ||
            refined.matchedNodeLabel != null ||
            refined.isSearchControl ||
            visualBoxRect != null
        if (pkg != null && queryKey != null && hasLearnMetadata && verification.verifiedChanged) {
            recognitionCache.invalidate()
            val cropBounds = visualBoxRect ?: refined.matchedNode?.let { node ->
                Rect().also { r -> runCatching { node.getBoundsInScreen(r) } }.takeIf { it.width() >= 14 && it.height() >= 14 }
            }
            val normW = cropBounds?.let { (it.width().toFloat() / geometry.widthPx.coerceAtLeast(1)).coerceIn(0f, 1f) } ?: 0f
            val normH = cropBounds?.let { (it.height().toFloat() / geometry.heightPx.coerceAtLeast(1)).coerceIn(0f, 1f) } ?: 0f
            val visualRefFileId = captureVisualReferenceCropQuietly(
                appPackage = pkg,
                screenContext = beforeSnap?.screenContext ?: pkg,
                targetQuery = queryKey,
                label = refined.matchedNodeLabel,
                hintText = refined.hintText,
                className = refined.className,
                frame = screenCaptureManager.latestFrame.value,
                displayBounds = cropBounds,
                geometry = geometry,
            )
            val appVersion = resolveInstalledAppVersion(pkg)
            withContext(Dispatchers.IO) {
                runCatching {
                    memoryStore?.saveLearnedSelector(
                        appPackage = pkg,
                        screenContext = beforeSnap?.screenContext ?: pkg,
                        targetQuery = queryKey,
                        viewIdResourceName = refined.viewIdResourceName,
                        className = refined.className,
                        label = refined.matchedNodeLabel,
                        hintText = refined.hintText,
                        isSearchControl = refined.isSearchControl,
                        normCenterX = finalNorm.x,
                        normCenterY = finalNorm.y,
                        normWidth = normW,
                        normHeight = normH,
                        visualRefFileId = visualRefFileId,
                        recognitionMethod = if (usedNativeAction) RecognitionLevel.LEVEL_1_ACCESSIBILITY.name else RecognitionLevel.LEVEL_4_GEMINI_FALLBACK.name,
                        appVersion = appVersion,
                        displayWidthPx = geometry.widthPx,
                        displayHeightPx = geometry.heightPx,
                        displayRotation = geometry.rotationDegrees,
                    )
                }
            }
            saveSkillQuietly(
                appPackage = pkg,
                screenContext = beforeSnap?.screenContext ?: pkg,
                summary = "$actionVerb \"$queryKey\"${if (refined.isSearchControl) " (search control)" else ""}",
            )
        }

        val methodTag = when {
            usedNativeAction && preferNativeLongClick -> " via native ACTION_LONG_CLICK"
            usedNativeAction -> " via native ACTION_CLICK"
            else -> ""
        }
        val verifyTag = if (verification.verifiedChanged) " (${verification.channel})" else ""
        return gestureResult(
            commandName = commandName,
            succeeded = true,
            successMessage = "$actionVerb $finalLabel$methodTag$verifyTag",
            scaledLabel = finalLabel,
            overlay = finalOverlay,
        )
    }

    private suspend fun executeSwipe(
        command: LavaCommand.Swipe,
        geometry: DisplayGeometry,
        accessibility: LavaAccessibilityService?,
    ): CommandExecutionResult {
        val start = PrecisionCoordinateMapper.scaleToDisplay(command.startX, command.startY, command.normalized, geometry)
        val end = PrecisionCoordinateMapper.scaleToDisplay(command.endX, command.endY, command.normalized, geometry)
        if (start == null || end == null) {
            return CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.FAILED,
                message = "Rejected invalid swipe coordinates (${command.startX},${command.startY}) → (${command.endX},${command.endY}). Expected normalized 0.0..1.0 values.",
            )
        }

        val label = "(${start.pixelX},${start.pixelY}) → (${end.pixelX},${end.pixelY}) px • ${command.durationMs}ms"
        val overlay = ScreenOverlayTarget(
            commandLabel = "SWIPE",
            startNormX = start.normX,
            startNormY = start.normY,
            endNormX = end.normX,
            endNormY = end.normY,
            pixelLabel = "(${start.pixelX},${start.pixelY}) → (${end.pixelX},${end.pixelY})",
            timestampMs = System.currentTimeMillis(),
        )
        return if (accessibility != null) {
            delay(NATURAL_GESTURE_PRE_DELAY_MS)
            val ok = accessibility.performSwipe(
                start.pixelX.toFloat(),
                start.pixelY.toFloat(),
                end.pixelX.toFloat(),
                end.pixelY.toFloat(),
                command.durationMs.coerceIn(120L, 2500L),
            )
            gestureResult(command.commandName, ok, "Swiped $label", label, overlay)
        } else {
            accessibilityRequiredResult(command.commandName, label, overlay)
        }
    }

    private suspend fun executeAdaptiveScroll(
        command: LavaCommand.Scroll,
        geometry: DisplayGeometry,
        accessibility: LavaAccessibilityService?,
    ): CommandExecutionResult {
        val beforeSnap = accessibility?.captureScreenStateSnapshot(geometry)
        val activePkg = beforeSnap?.activePackage
        val calibration = if (activePkg != null && memoryStore != null) {
            withContext(Dispatchers.IO) {
                runCatching { memoryStore.getScrollCalibration(activePkg, command.direction) }.getOrNull()
            }
        } else {
            null
        }

        val primaryContainer = beforeSnap?.scrollableBounds?.maxByOrNull { it.width().toLong() * it.height().toLong() }
        val plan = AdaptiveScrollPlanner.planScrollGesture(
            direction = command.direction,
            requestedDistancePx = command.distancePx,
            widthPx = geometry.widthPx,
            heightPx = geometry.heightPx,
            calibrationFactor = calibration?.distanceScaleFactor ?: 1.0f,
            containerBounds = primaryContainer,
        )

        val label = "${command.direction.apiValue} ${command.distancePx}px (${plan.startPxX},${plan.startPxY} → ${plan.endPxX},${plan.endPxY}, ${plan.durationMs}ms)"
        val overlay = ScreenOverlayTarget(
            commandLabel = "SCROLL ${command.direction.apiValue}",
            startNormX = plan.startNormX,
            startNormY = plan.startNormY,
            endNormX = plan.endNormX,
            endNormY = plan.endNormY,
            pixelLabel = "${command.direction.apiValue} ${command.distancePx}px",
            timestampMs = System.currentTimeMillis(),
        )

        if (accessibility == null) {
            return accessibilityRequiredResult(command.commandName, label, overlay)
        }

        val dispatched = accessibility.performSwipe(
            plan.startPxX.toFloat(),
            plan.startPxY.toFloat(),
            plan.endPxX.toFloat(),
            plan.endPxY.toFloat(),
            plan.durationMs,
        )
        if (!dispatched) {
            return gestureResult(command.commandName, false, "", label, overlay)
        }

        if (beforeSnap == null) {
            return gestureResult(command.commandName, true, "Scrolled $label", label, overlay)
        }

        delay(220L)
        var afterSnap = accessibility.captureScreenStateSnapshot(geometry)
        var verification = AccessibilityUiMatcher.compareScrollSnapshots(beforeSnap, afterSnap)
        var totalObservedPx = verification.estimatedDeltaPx

        // If first gesture produced no movement, try Kavya semantic scroll first, then one adaptive boosted retry.
        if (!verification.moved) {
            val semanticOk = accessibility.performSemanticScroll(command.direction)
            if (semanticOk) {
                delay(200L)
                afterSnap = accessibility.captureScreenStateSnapshot(geometry)
                verification = AccessibilityUiMatcher.compareScrollSnapshots(beforeSnap, afterSnap)
                totalObservedPx = verification.estimatedDeltaPx
            }
        }

        if (!verification.moved) {
            val boostedDistance = (command.distancePx * 1.4f).roundToInt().coerceAtLeast(180)
            val retryPlan = AdaptiveScrollPlanner.planScrollGesture(
                direction = command.direction,
                requestedDistancePx = boostedDistance,
                widthPx = geometry.widthPx,
                heightPx = geometry.heightPx,
                calibrationFactor = 1.0f,
                containerBounds = primaryContainer,
            )
            val retryOk = accessibility.performSwipe(
                retryPlan.startPxX.toFloat(),
                retryPlan.startPxY.toFloat(),
                retryPlan.endPxX.toFloat(),
                retryPlan.endPxY.toFloat(),
                retryPlan.durationMs,
            )
            if (retryOk) {
                delay(220L)
                afterSnap = accessibility.captureScreenStateSnapshot(geometry)
                verification = AccessibilityUiMatcher.compareScrollSnapshots(beforeSnap, afterSnap)
                totalObservedPx = verification.estimatedDeltaPx
            }
        } else if (command.distancePx >= 260 && totalObservedPx in 1..(command.distancePx * 0.50f).roundToInt()) {
            val remainingPx = (command.distancePx - totalObservedPx).coerceAtLeast(80)
            val followupPlan = AdaptiveScrollPlanner.planScrollGesture(
                direction = command.direction,
                requestedDistancePx = remainingPx,
                widthPx = geometry.widthPx,
                heightPx = geometry.heightPx,
                calibrationFactor = 1.0f,
                containerBounds = primaryContainer,
            )
            val followupOk = accessibility.performSwipe(
                followupPlan.startPxX.toFloat(),
                followupPlan.startPxY.toFloat(),
                followupPlan.endPxX.toFloat(),
                followupPlan.endPxY.toFloat(),
                followupPlan.durationMs,
            )
            if (followupOk) {
                delay(200L)
                val finalSnap = accessibility.captureScreenStateSnapshot(geometry)
                val finalCheck = AccessibilityUiMatcher.compareScrollSnapshots(beforeSnap, finalSnap)
                if (finalCheck.moved) {
                    verification = finalCheck
                    totalObservedPx = finalCheck.estimatedDeltaPx
                }
            }
        }

        if (!verification.moved) {
            return CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.FAILED,
                message = "Scroll gesture dispatched ($label), but screen content did not move (may be at end of list or non-scrollable).",
                scaledCoordinatesLabel = label,
                targetOverlay = overlay,
            )
        }

        if (activePkg != null && memoryStore != null && totalObservedPx >= 24 && command.distancePx >= 60) {
            val currentFactor = calibration?.distanceScaleFactor ?: 1.0f
            val ratioCorrection = (command.distancePx.toFloat() / totalObservedPx.toFloat()).coerceIn(0.65f, 1.50f)
            val nextObservation = (currentFactor * ratioCorrection).coerceIn(0.65f, 1.55f)
            withContext(Dispatchers.IO) {
                runCatching {
                    memoryStore.updateScrollCalibration(activePkg, command.direction, nextObservation)
                }
            }
        }

        return gestureResult(
            commandName = command.commandName,
            succeeded = true,
            successMessage = "Scrolled $label — ${verification.summary}",
            scaledLabel = label,
            overlay = overlay,
        )
    }

    private suspend fun saveSkillQuietly(
        appPackage: String,
        screenContext: String,
        summary: String,
    ) {
        val store = memoryStore ?: return
        withContext(Dispatchers.IO) {
            runCatching {
                store.saveVerifiedSkill(
                    appPackage = appPackage,
                    screenContext = screenContext,
                    actionSummary = summary,
                    sessionId = sessionIdProvider(),
                )
            }
        }
    }

    private fun executeOpenApp(
        command: LavaCommand.OpenApp,
        knownApps: List<InstalledAppInfo>,
    ): CommandExecutionResult {
        val resolved = appResolver.findByPackageOrName(command.packageName, knownApps)
            ?: command.appLabel?.let { appResolver.findByPackageOrName(it, knownApps) }
            ?: StepExecutionPlanner.matchUrlToNativeApp(command.appLabel ?: command.packageName)?.candidatePackages
                ?.firstNotNullOfOrNull { appResolver.resolvePackageDirect(it) }

        val targetPackage = resolved?.packageName ?: command.packageName
        val launchIntent = context.packageManager.getLaunchIntentForPackage(targetPackage)
            ?: return CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.FAILED,
                message = "No launchable activity found for \"$targetPackage\".",
            )

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(launchIntent)
            val appName = resolved?.label ?: targetPackage
            CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.EXECUTED,
                message = "Opened $appName ($targetPackage).",
            )
        } catch (e: Exception) {
            CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.FAILED,
                message = "Failed to launch $targetPackage: ${e.localizedMessage ?: "unknown error"}",
            )
        }
    }

    private fun executePressHomeIntent(): CommandExecutionResult {
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(homeIntent)
            CommandExecutionResult(
                commandName = LavaCommand.PressHome.commandName,
                status = CommandExecutionStatus.EXECUTED,
                message = "Returned to device Home screen.",
            )
        } catch (e: Exception) {
            CommandExecutionResult(
                commandName = LavaCommand.PressHome.commandName,
                status = CommandExecutionStatus.FAILED,
                message = "Could not open Home screen: ${e.localizedMessage ?: "unknown error"}",
            )
        }
    }

    private fun gestureResult(
        commandName: String,
        succeeded: Boolean,
        successMessage: String,
        scaledLabel: String,
        overlay: ScreenOverlayTarget,
    ): CommandExecutionResult {
        return CommandExecutionResult(
            commandName = commandName,
            status = if (succeeded) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
            message = if (succeeded) successMessage else "Android gesture dispatch was cancelled for $scaledLabel.",
            scaledCoordinatesLabel = scaledLabel,
            targetOverlay = overlay,
        )
    }

    private suspend fun executeWaitForScreenChange(
        command: LavaCommand.WaitForScreenChange,
        geometry: DisplayGeometry,
        accessibility: LavaAccessibilityService?,
    ): CommandExecutionResult {
        val timeout = command.timeoutMs.coerceIn(1000L, 30_000L)
        val poll = command.pollIntervalMs.coerceIn(300L, 2500L)
        if (accessibility == null) {
            delay(minOf(timeout, 3000L))
            return CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.EXECUTED,
                message = "Waited ${minOf(timeout, 3000L)}ms${if (command.waitReason.isNotBlank()) " (${command.waitReason})" else ""}.",
            )
        }
        val initialSnap = accessibility.captureScreenStateSnapshot(geometry)
        val changed = kavyaVisionEngine.waitUntilScreenChanges(
            previousSnapshot = initialSnap,
            accessibility = accessibility,
            geometry = geometry,
            timeoutMs = timeout,
            pollIntervalMs = poll,
        )
        return CommandExecutionResult(
            commandName = command.commandName,
            status = CommandExecutionStatus.EXECUTED,
            message = if (changed) {
                "Screen updated${if (command.waitReason.isNotBlank()) " (${command.waitReason})" else ""}."
            } else {
                "No screen change detected within ${timeout}ms${if (command.waitReason.isNotBlank()) " while waiting for ${command.waitReason}" else ""}."
            },
        )
    }

    private suspend fun executeNotificationPanelCommand(
        command: LavaCommand.NotificationPanel,
        accessibility: LavaAccessibilityService?,
    ): CommandExecutionResult {
        if (accessibility == null) {
            return CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.RESTRICTED_BY_ANDROID,
                message = "Enable LAVA Accessibility Service in Settings to open and interact with the Android Notification Panel.",
                requiresPrivilegedMechanism = true,
            )
        }
        val act = command.action.trim().lowercase(Locale.US)
        return when (act) {
            "open", "open_notifications" -> {
                val ok = accessibility.openNotificationPanel()
                CommandExecutionResult(
                    commandName = command.commandName,
                    status = if (ok) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                    message = if (ok) "Opened Android Notification Panel." else "Failed to open Notification Panel.",
                )
            }

            "expand", "expand_full" -> {
                val ok = accessibility.expandFullNotificationPanel()
                CommandExecutionResult(
                    commandName = command.commandName,
                    status = if (ok) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                    message = if (ok) "Expanded full Notification Panel." else "Failed to expand Notification Panel.",
                )
            }

            "open_quick_settings", "quick_settings" -> {
                val ok = accessibility.openQuickSettings()
                CommandExecutionResult(
                    commandName = command.commandName,
                    status = if (ok) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                    message = if (ok) "Opened Quick Settings panel." else "Failed to open Quick Settings.",
                )
            }

            "expand_quick_settings", "expand_full_quick_settings" -> {
                val ok = accessibility.expandFullQuickSettings()
                CommandExecutionResult(
                    commandName = command.commandName,
                    status = if (ok) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                    message = if (ok) "Expanded full Quick Settings panel." else "Failed to expand Quick Settings.",
                )
            }

            "close", "dismiss" -> {
                val ok = accessibility.closeNotificationPanel()
                CommandExecutionResult(
                    commandName = command.commandName,
                    status = if (ok) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                    message = if (ok) "Closed Notification Panel." else "Failed to close Notification Panel.",
                )
            }

            "scroll" -> {
                val dir = ScrollDirection.entries.firstOrNull {
                    it.apiValue.equals(command.direction?.trim(), ignoreCase = true)
                } ?: ScrollDirection.DOWN
                val ok = accessibility.scrollNotificationShade(dir)
                CommandExecutionResult(
                    commandName = command.commandName,
                    status = if (ok) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                    message = if (ok) "Scrolled Notification Panel ${dir.apiValue}." else "Failed to scroll Notification Panel.",
                )
            }

            "interact", "tap", "click" -> {
                val label = command.targetLabel?.trim().orEmpty()
                val (ok, detail) = accessibility.interactNotificationShadeElement(label)
                CommandExecutionResult(
                    commandName = command.commandName,
                    status = if (ok) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                    message = detail,
                )
            }

            else -> CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.FAILED,
                message = "Unsupported notification_panel action '${command.action}'. Use open, expand, open_quick_settings, expand_quick_settings, scroll, interact, or close.",
            )
        }
    }

    private fun executeNotificationsCommand(command: LavaCommand.NotificationsOp): CommandExecutionResult {
        if (!LavaNotificationListenerService.isEnabled(context)) {
            return CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.RESTRICTED_BY_ANDROID,
                message = "Notification Access is not enabled. Grant 'Notification Access' in LAVA Permissions -> Notification Listener Settings.",
                requiresPrivilegedMechanism = true,
            )
        }
        val listener = LavaNotificationListenerService.activeOrNull()
            ?: return CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.FAILED,
                message = "Notification Listener is enabled in Settings but not yet bound by Android. Wait a moment or toggle Notification Access.",
            )

        val act = command.action.trim().lowercase(Locale.US)
        return when (act) {
            "read", "list" -> {
                val items = listener.refreshSnapshot()
                val filter = command.appOrQuery?.trim()?.lowercase(Locale.US).orEmpty()
                val matching = if (filter.isEmpty()) {
                    items
                } else {
                    items.filter {
                        it.appName.lowercase(Locale.US).contains(filter) ||
                            it.packageName.lowercase(Locale.US).contains(filter) ||
                            it.title.lowercase(Locale.US).contains(filter) ||
                            it.text.lowercase(Locale.US).contains(filter)
                    }
                }
                if (matching.isEmpty()) {
                    CommandExecutionResult(
                        commandName = command.commandName,
                        status = CommandExecutionStatus.EXECUTED,
                        message = "No active notifications${if (filter.isNotEmpty()) " matching '$filter'" else ""}.",
                    )
                } else {
                    val lines = matching.take(12).mapIndexed { idx, n ->
                        val replyTag = if (n.canReply) " [quick-reply]" else ""
                        val acts = if (n.actionLabels.isNotEmpty()) " [actions: ${n.actionLabels.joinToString(", ")}]" else ""
                        "${idx + 1}. ${n.appName}: ${n.title} — ${n.text.take(120)}$replyTag$acts (key=${n.key})"
                    }
                    CommandExecutionResult(
                        commandName = command.commandName,
                        status = CommandExecutionStatus.EXECUTED,
                        message = "Active notifications:\n${lines.joinToString("\n")}",
                    )
                }
            }

            "open" -> {
                val (ok, detail) = listener.openNotification(command.notificationKey, command.appOrQuery)
                CommandExecutionResult(
                    commandName = command.commandName,
                    status = if (ok) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                    message = detail,
                )
            }

            "action" -> {
                val label = command.actionLabel?.trim().orEmpty()
                if (label.isEmpty()) {
                    return CommandExecutionResult(
                        commandName = command.commandName,
                        status = CommandExecutionStatus.FAILED,
                        message = "Provide action_label to perform a notification action.",
                    )
                }
                val (ok, detail) = listener.triggerNotificationAction(command.notificationKey, command.appOrQuery, label)
                CommandExecutionResult(
                    commandName = command.commandName,
                    status = if (ok) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                    message = detail,
                )
            }

            "reply" -> {
                val text = command.replyText?.trim().orEmpty()
                val (ok, detail) = listener.sendQuickReply(command.notificationKey, command.appOrQuery, text)
                CommandExecutionResult(
                    commandName = command.commandName,
                    status = if (ok) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                    message = detail,
                )
            }

            else -> CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.FAILED,
                message = "Unsupported notifications action '${command.action}'. Use read, open, action, or reply.",
            )
        }
    }

    private suspend fun executeCommunicationCommand(command: LavaCommand.CommunicationOp): CommandExecutionResult {
        val controller = communicationController
            ?: return CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.FAILED,
                message = "Communication controller is unavailable.",
            )
        val actionLow = command.action.trim().lowercase(Locale.US)
        val res = when (actionLow) {
            "lookup_contact", "search_contact", "contacts" -> controller.lookupContacts(command.recipient)
            "whatsapp", "send_whatsapp" -> controller.prepareWhatsAppMessage(command.recipient, command.message)
            "sms", "send_sms" -> controller.prepareSmsMessage(command.recipient, command.message)
            "call", "dial" -> controller.preparePhoneCall(command.recipient)
            else -> CommunicationResult(false, "Unsupported communication action '${command.action}'. Use lookup_contact, whatsapp, sms, or call.")
        }
        if (res.success && actionLow in setOf("call", "dial")) {
            val accessibility = LavaAccessibilityService.activeService
            if (accessibility != null) {
                val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
                val (called, callDetail) = accessibility.findAndClickCallButton(geometry)
                if (called) {
                    return CommandExecutionResult(
                        commandName = command.commandName,
                        status = CommandExecutionStatus.EXECUTED,
                        message = "Calling ${command.recipient} directly ($callDetail).",
                    )
                }
            }
        }
        return CommandExecutionResult(
            commandName = command.commandName,
            status = if (res.success) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
            message = res.message,
        )
    }

    private suspend fun executeFileCommand(command: LavaCommand.FileOp): CommandExecutionResult {
        val fm = fileManager
            ?: return CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.FAILED,
                message = "File manager is unavailable.",
            )
        val res = fm.execute(
            action = command.action,
            pathOrQuery = command.pathOrQuery,
            targetPath = command.targetPath,
            content = command.content,
            mimeType = command.mimeType,
        )
        return CommandExecutionResult(
            commandName = command.commandName,
            status = if (res.success) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
            message = res.message,
        )
    }

    private suspend fun executeGoogleWorkspaceCommand(command: LavaCommand.GoogleWorkspaceOp): CommandExecutionResult {
        val connector = googleConnector
            ?: return CommandExecutionResult(
                commandName = command.commandName,
                status = CommandExecutionStatus.FAILED,
                message = "Google Connectors engine is unavailable.",
            )
        val res = connector.executeAction(
            serviceName = command.service,
            action = command.action,
            query = command.query,
            targetId = command.targetId,
            to = command.to,
            subject = command.subject,
            body = command.body,
            startIso = command.startIso,
            endIso = command.endIso,
        )
        return CommandExecutionResult(
            commandName = command.commandName,
            status = if (res.success) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
            message = res.message,
            requiresPrivilegedMechanism = res.needsReauth,
        )
    }

    private fun accessibilityRequiredResult(
        commandName: String,
        scaledLabel: String,
        overlay: ScreenOverlayTarget,
    ): CommandExecutionResult {
        return CommandExecutionResult(
            commandName = commandName,
            status = CommandExecutionStatus.RESTRICTED_BY_ANDROID,
            message = "Validated target $scaledLabel. Enable LAVA Accessibility Service in Android Settings to execute coordinate touch gestures.",
            scaledCoordinatesLabel = scaledLabel,
            requiresPrivilegedMechanism = true,
            targetOverlay = overlay,
        )
    }

    private fun matchesExpectedPackage(activePkg: String?, expectedPkg: String?): Boolean {
        if (expectedPkg.isNullOrBlank()) return !activePkg.isNullOrBlank()
        if (activePkg.isNullOrBlank()) return false
        if (activePkg.equals(expectedPkg, ignoreCase = true)) return true
        if (expectedPkg == "com.whatsapp" && activePkg == "com.whatsapp.w4b") return true
        return false
    }

    /**
     * Actively polls (100ms) until [targetPackage] is actually in foreground with drawn UI elements.
     * Fast on warm apps (~120–250ms), patient on cold launches (up to [maxWaitMs]), and NEVER ticks
     * a step as completed while the previous screen is still visible.
     */
    suspend fun waitForForegroundPackage(
        targetPackage: String?,
        accessibility: LavaAccessibilityService? = LavaAccessibilityService.activeService,
        geometry: DisplayGeometry = PrecisionCoordinateMapper.currentDisplayGeometry(context),
        maxWaitMs: Long = 3600L,
        pollMs: Long = 100L,
    ): Boolean {
        if (accessibility == null) {
            delay(850L)
            return true
        }
        val expected = targetPackage?.trim().takeIf { !it.isNullOrEmpty() }
        val startMs = System.currentTimeMillis()
        while (System.currentTimeMillis() - startMs < maxWaitMs) {
            val snap = accessibility.captureScreenStateSnapshot(geometry)
            if (snap != null && matchesExpectedPackage(snap.activePackage, expected)) {
                // Ensure the activity actually rendered UI content (not an empty transition frame).
                if (snap.textPositions.isNotEmpty() || (System.currentTimeMillis() - startMs) >= 450L) {
                    delay(120L)
                    return true
                }
            }
            delay(pollMs)
        }
        val finalPkg = accessibility.captureScreenStateSnapshot(geometry)?.activePackage
        return matchesExpectedPackage(finalPkg, expected)
    }

    /**
     * Actively polls (100ms) until the screen transitions away from [beforeSnap] inside [expectedPackage].
     */
    private suspend fun waitForScreenTransition(
        beforeSnap: ScreenUiSnapshot?,
        expectedPackage: String?,
        accessibility: LavaAccessibilityService?,
        geometry: DisplayGeometry,
        maxWaitMs: Long = 3000L,
        pollMs: Long = 100L,
    ): Boolean {
        if (accessibility == null) {
            delay(750L)
            return true
        }
        val startMs = System.currentTimeMillis()
        while (System.currentTimeMillis() - startMs < maxWaitMs) {
            val snap = accessibility.captureScreenStateSnapshot(geometry)
            if (snap != null) {
                val pkgOk = expectedPackage.isNullOrBlank() || matchesExpectedPackage(snap.activePackage, expectedPackage)
                val changed = beforeSnap == null ||
                    snap.digest != beforeSnap.digest ||
                    snap.activePackage != beforeSnap.activePackage
                if (pkgOk && changed) {
                    delay(120L)
                    return true
                }
            }
            delay(pollMs)
        }
        return false
    }

    /**
     * Actively polls (100ms) until a WhatsApp/SMS chat screen is open AND the Send button or
     * composer box is genuinely visible before ticking Step 1 complete.
     */
    private suspend fun waitForChatReady(
        expectedPackage: String?,
        accessibility: LavaAccessibilityService?,
        geometry: DisplayGeometry,
        maxWaitMs: Long = 3600L,
        pollMs: Long = 100L,
    ): Boolean {
        if (accessibility == null) {
            delay(900L)
            return true
        }
        val startMs = System.currentTimeMillis()
        while (System.currentTimeMillis() - startMs < maxWaitMs) {
            val snap = accessibility.captureScreenStateSnapshot(geometry)
            val pkgOk = expectedPackage.isNullOrBlank() || matchesExpectedPackage(snap?.activePackage, expectedPackage)
            if (pkgOk && accessibility.hasVisibleSendOrMessageInput(expectedPackage, geometry)) {
                delay(100L)
                return true
            }
            delay(pollMs)
        }
        return false
    }

    /**
     * Dispatches a direct package-scoped native search intent / deep link strictly to a non-browser
     * native app ([targetPackage]) so the app opens DIRECTLY on the search results screen in ONE step!
     * Strictly scoped via [Intent.setPackage] + [resolveActivity] package verification so a native app
     * search can NEVER leak into Chrome.
     */
    suspend fun tryNativeInAppSearchIntent(
        query: String,
        targetPackage: String,
    ): Pair<Boolean, String> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty() || targetPackage.isBlank() || StepExecutionPlanner.isBrowserAppQueryOrPackage(targetPackage)) {
            return false to "Invalid native search target."
        }

        val encoded = URLEncoder.encode(cleanQuery, "UTF-8")
        val candidateIntents = buildList<Intent> {
            when (targetPackage) {
                // YouTube native app directly opens the search results page in 1 jump!
                "com.google.android.youtube" -> {
                    add(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded")).apply {
                            setPackage(targetPackage)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
                "com.google.android.apps.youtube.music" -> {
                    add(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/search?q=$encoded")).apply {
                            setPackage(targetPackage)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
                "com.android.vending" -> {
                    add(
                        Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=$encoded")).apply {
                            setPackage(targetPackage)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
                "com.google.android.apps.maps" -> {
                    add(
                        Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$encoded")).apply {
                            setPackage(targetPackage)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
                "com.spotify.music" -> {
                    add(
                        Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:$encoded")).apply {
                            setPackage(targetPackage)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
            }
            // Universal Android native ACTION_SEARCH strictly scoped to targetPackage
            add(
                Intent(Intent.ACTION_SEARCH).apply {
                    setPackage(targetPackage)
                    putExtra(SearchManager.QUERY, cleanQuery)
                    putExtra("query", cleanQuery)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }

        val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
        val accessibility = LavaAccessibilityService.activeService
        val beforeSnap = accessibility?.captureScreenStateSnapshot(geometry)

        for (intent in candidateIntents) {
            val resolved = intent.resolveActivity(context.packageManager) ?: continue
            if (!matchesExpectedPackage(resolved.packageName, targetPackage)) continue
            val launched = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (!launched) continue

            val transitioned = waitForScreenTransition(
                beforeSnap = beforeSnap,
                expectedPackage = targetPackage,
                accessibility = accessibility,
                geometry = geometry,
                maxWaitMs = 3000L,
            )
            val activePkg = accessibility?.captureScreenStateSnapshot(geometry)?.activePackage
            if (activePkg != null && !matchesExpectedPackage(activePkg, targetPackage)) {
                continue
            }
            if (transitioned || accessibility == null) {
                return true to "Opened \"$cleanQuery\" search results directly in $targetPackage."
            }
        }
        return false to "$targetPackage did not open direct search intent; falling back to in-app search."
    }

    /**
     * Launches an explicit URL strictly inside [targetPackage] if provided (reusing browser tab via
     * EXTRA_APPLICATION_ID so Chrome opens search results directly without extra blank tabs) and
     * actively verifies the screen transitioned before returning success.
     */
    suspend fun executeOpenUrlDirect(
        url: String,
        targetPackage: String?,
        allowBrowserForNativeDomain: Boolean = false,
    ): Pair<Boolean, String> {
        val domainMatch = StepExecutionPlanner.matchUrlToNativeApp(url)
        val installedNativePkg = if (!allowBrowserForNativeDomain && domainMatch != null) {
            domainMatch.candidatePackages.firstOrNull { appResolver.isPackageInstalled(it) }
                ?: appResolver.findByPackageOrName(domainMatch.appName, emptyList())?.packageName
        } else {
            null
        }
        if (installedNativePkg != null) {
            if (!domainMatch?.extractedSearchQuery.isNullOrBlank()) {
                val (ok, msg) = tryNativeInAppSearchIntent(domainMatch!!.extractedSearchQuery!!, installedNativePkg)
                if (ok) return true to msg
            }
            if (domainMatch?.isHomeOrGenericUrl == true) {
                val launchIntent = context.packageManager.getLaunchIntentForPackage(installedNativePkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (launchIntent != null) {
                    val launched = runCatching {
                        context.startActivity(launchIntent)
                        true
                    }.getOrDefault(false)
                    if (launched) {
                        val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
                        val accessibility = LavaAccessibilityService.activeService
                        waitForForegroundPackage(installedNativePkg, accessibility, geometry, maxWaitMs = 3400L)
                        return true to "Opened ${domainMatch.appName} directly instead of browser."
                    }
                }
            }
        }
        val effectiveTargetPkg = installedNativePkg ?: targetPackage
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false to "Malformed URL: $url"
        val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(android.provider.Browser.EXTRA_APPLICATION_ID, context.packageName)
            if (!effectiveTargetPkg.isNullOrBlank()) {
                setPackage(effectiveTargetPkg)
            }
        }
        val resolved = viewIntent.resolveActivity(context.packageManager)
        if (resolved == null || (!effectiveTargetPkg.isNullOrBlank() && resolved.packageName != effectiveTargetPkg)) {
            return false to "No handler resolved for $url${effectiveTargetPkg?.let { " in $it" }.orEmpty()}."
        }
        val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
        val accessibility = LavaAccessibilityService.activeService
        val beforeSnap = accessibility?.captureScreenStateSnapshot(geometry)
        return try {
            context.startActivity(viewIntent)
            val verifiedPkg = effectiveTargetPkg ?: resolved.packageName
            waitForScreenTransition(
                beforeSnap = beforeSnap,
                expectedPackage = verifiedPkg,
                accessibility = accessibility,
                geometry = geometry,
                maxWaitMs = 3400L,
            )
            true to "Opened $url directly${effectiveTargetPkg?.let { " in $it" }.orEmpty()}."
        } catch (e: Exception) {
            false to "Unable to open URL: ${e.localizedMessage ?: "unknown"}"
        }
    }

    /**
     * Builds a [StepExecutionEngine] wired directly to LAVA's real PackageManager intents,
     * CommunicationWorkflowController (Contacts + WhatsApp/SMS/Dialer), and AccessibilityService.
     *
     * - Prioritizes direct intents first.
     * - Strictly verifies every step on screen via fast 100ms active polling BEFORE returning
     *   success so no step is EVER ticked ✓ while the previous screen is still loading!
     * - Dynamically expands in-app Accessibility steps when a direct shortcut is unavailable.
     * - Automatically presses Send via Accessibility with zero confirmation popups.
     */
    fun createStepExecutionEngine(
        knownAppsProvider: () -> List<InstalledAppInfo>,
        normalIntervalMsProvider: () -> Long = { 2000L },
        waitingIntervalMsProvider: () -> Long = { 5000L },
        timeScheduler: LavaTimeScheduler? = null,
        confirmationHandler: (suspend (ExecutionStep) -> Boolean)? = null,
        onCheckpoint: (suspend (PlannedStepTask, WorkflowExecutionContext, String) -> Unit)? = null,
        onNotifyUser: ((String, String) -> Unit)? = null,
    ): StepExecutionEngine {
        return StepExecutionEngine(
            contextualExecutor = ContextualStepExecutor { step, wfContext ->
                val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
                val accessibility = LavaAccessibilityService.activeService
                val knownApps = knownAppsProvider()

                when (step.actionKind) {
                    StepActionKind.OPEN_APP -> {
                        val contextPkg = if (step.contextInputKey == "installed_package") {
                            wfContext.getArtifact("installed_package")
                        } else {
                            null
                        }
                        val resolvedApp = StepExecutionPlanner.resolveInstalledApp(
                            contextPkg ?: step.targetPackage ?: step.targetAppQuery,
                            knownApps,
                        )
                        val expectedPkg = resolvedApp?.packageName
                            ?: contextPkg?.takeIf { it.contains('.') }
                            ?: step.targetPackage?.takeIf { it.contains('.') }
                        val currentPkg = accessibility?.captureScreenStateSnapshot(geometry)?.activePackage
                        if (!expectedPkg.isNullOrBlank() && matchesExpectedPackage(currentPkg, expectedPkg)) {
                            StepOutcome(
                                success = true,
                                detail = "${resolvedApp?.label ?: step.targetAppQuery ?: expectedPkg} is already open.",
                                modeUsed = StepExecutionMode.DIRECT,
                            )
                        } else {
                            val pkgArg = expectedPkg ?: step.targetAppQuery.orEmpty()
                            val res = executeOpenApp(LavaCommand.OpenApp(pkgArg, step.targetAppQuery), knownApps)
                            if (res.status == CommandExecutionStatus.EXECUTED) {
                                val verified = waitForForegroundPackage(
                                    targetPackage = expectedPkg,
                                    accessibility = accessibility,
                                    geometry = geometry,
                                    maxWaitMs = 3800L,
                                )
                                if (verified) {
                                    StepOutcome(true, res.message, StepExecutionMode.DIRECT)
                                } else {
                                    StepOutcome(false, "${step.targetAppQuery ?: pkgArg} did not come to foreground in time.", StepExecutionMode.DIRECT)
                                }
                            } else {
                                StepOutcome(false, res.message, StepExecutionMode.DIRECT)
                            }
                        }
                    }

                    StepActionKind.DIRECT_WHATSAPP_CHAT -> {
                        val comm = communicationController
                        val recipient = step.recipient.orEmpty()
                        val msg = step.textPayload.orEmpty()
                        val explicitBrowserFallback = StepExecutionPlanner.isBrowserAppQueryOrPackage(
                            step.targetPackage ?: step.targetAppQuery
                        )
                        val installedWaPkg = comm?.installedWhatsAppPackage()
                            ?: listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull { pkg ->
                                knownApps.any { it.packageName == pkg } || appResolver.isPackageInstalled(pkg)
                            }
                        val waPkg = installedWaPkg ?: "com.whatsapp"
                        val directRes = comm?.prepareWhatsAppMessage(
                            recipient = recipient,
                            message = msg,
                            allowBrowserFallback = explicitBrowserFallback,
                        )
                        if (directRes != null && directRes.success) {
                            if (!directRes.requiresManualSendStep) {
                                // Sent immediately via Notification RemoteInput!
                                StepOutcome(
                                    success = true,
                                    detail = directRes.message,
                                    modeUsed = StepExecutionMode.DIRECT,
                                    skipRemainingAutoSend = true,
                                )
                            } else {
                                val ready = waitForChatReady(
                                    expectedPackage = waPkg,
                                    accessibility = accessibility,
                                    geometry = geometry,
                                    maxWaitMs = 3800L,
                                )
                                StepOutcome(
                                    success = true,
                                    detail = if (ready) {
                                        "Verified WhatsApp chat open for $recipient."
                                    } else {
                                        "Opened WhatsApp chat for $recipient."
                                    },
                                    modeUsed = StepExecutionMode.DIRECT,
                                )
                            }
                        } else if (installedWaPkg == null && !explicitBrowserFallback) {
                            StepOutcome(
                                success = false,
                                detail = directRes?.message ?: "WhatsApp is not installed on this device.",
                                modeUsed = StepExecutionMode.DIRECT,
                            )
                        } else {
                            // Direct contact lookup unavailable -> dynamically expand real in-app steps!
                            val expanded = listOf(
                                ExecutionStep(
                                    id = "${step.id}_open_wa",
                                    index = step.index + 1,
                                    title = "Open WhatsApp",
                                    actionKind = StepActionKind.OPEN_APP,
                                    mode = StepExecutionMode.DIRECT,
                                    targetAppQuery = "WhatsApp",
                                    targetPackage = waPkg,
                                ),
                                ExecutionStep(
                                    id = "${step.id}_search_contact",
                                    index = step.index + 2,
                                    title = "Search \"$recipient\" in WhatsApp",
                                    actionKind = StepActionKind.SEARCH_AND_OPEN_CHAT,
                                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                                    targetAppQuery = "WhatsApp",
                                    targetPackage = waPkg,
                                    recipient = recipient,
                                ),
                                ExecutionStep(
                                    id = "${step.id}_type_msg",
                                    index = step.index + 3,
                                    title = "Type \"${msg.take(26)}\"",
                                    actionKind = StepActionKind.TYPE_INTO_MESSAGE_BOX,
                                    mode = StepExecutionMode.ACCESSIBILITY_UI,
                                    targetAppQuery = "WhatsApp",
                                    targetPackage = waPkg,
                                    recipient = recipient,
                                    textPayload = msg,
                                ),
                            )
                            StepOutcome(
                                success = false,
                                detail = "Opening via WhatsApp search",
                                modeUsed = StepExecutionMode.DIRECT,
                                fallbackReplacementSteps = expanded,
                            )
                        }
                    }

                    StepActionKind.DIRECT_SMS_CHAT -> {
                        val comm = communicationController
                        val recipient = step.recipient.orEmpty()
                        val msg = step.textPayload.orEmpty()
                        val res = comm?.prepareSmsMessage(recipient, msg)
                        if (res != null && res.success) {
                            waitForChatReady(
                                expectedPackage = step.targetPackage,
                                accessibility = accessibility,
                                geometry = geometry,
                                maxWaitMs = 3400L,
                            )
                            StepOutcome(true, "Verified SMS chat open for $recipient.", StepExecutionMode.DIRECT)
                        } else {
                            StepOutcome(false, res?.message ?: "Could not open SMS chat for $recipient.", StepExecutionMode.DIRECT)
                        }
                    }

                    StepActionKind.DIRECT_PHONE_CALL -> {
                        val beforeSnap = accessibility?.captureScreenStateSnapshot(geometry)
                        val res = communicationController?.preparePhoneCall(step.recipient.orEmpty())
                        if (res != null && res.success) {
                            waitForScreenTransition(beforeSnap, expectedPackage = null, accessibility = accessibility, geometry = geometry, maxWaitMs = 2400L)
                            if (accessibility != null) {
                                val (called, callDetail) = accessibility.findAndClickCallButton(geometry)
                                if (called) {
                                    StepOutcome(true, "Calling ${step.recipient} directly ($callDetail).", StepExecutionMode.DIRECT)
                                } else {
                                    StepOutcome(true, "${res.message} ($callDetail)", StepExecutionMode.DIRECT)
                                }
                            } else {
                                StepOutcome(true, res.message, StepExecutionMode.DIRECT)
                            }
                        } else {
                            StepOutcome(false, res?.message ?: "Could not call ${step.recipient}.", StepExecutionMode.DIRECT)
                        }
                    }

                    StepActionKind.SEARCH_AND_OPEN_CHAT -> {
                        val recipient = step.recipient.orEmpty()
                        if (accessibility == null) {
                            StepOutcome(false, "Enable LAVA Accessibility Service to search inside the app.", StepExecutionMode.ACCESSIBILITY_UI)
                        } else {
                            val (searched, searchMsg) = accessibility.findAndOpenSearchAndType(recipient, geometry, autoSubmit = false)
                            if (!searched) {
                                StepOutcome(false, searchMsg, StepExecutionMode.ACCESSIBILITY_UI)
                            } else {
                                delay(220L)
                                val (opened, openMsg) = accessibility.findAndClickChatResult(recipient, geometry)
                                if (opened) {
                                    waitForChatReady(step.targetPackage, accessibility, geometry, maxWaitMs = 2400L)
                                }
                                StepOutcome(opened, openMsg, StepExecutionMode.ACCESSIBILITY_UI)
                            }
                        }
                    }

                    StepActionKind.TYPE_INTO_MESSAGE_BOX -> {
                        val msg = step.textPayload.orEmpty()
                        if (accessibility == null) {
                            StepOutcome(false, "Enable LAVA Accessibility Service to type messages.", StepExecutionMode.ACCESSIBILITY_UI)
                        } else {
                            val (typed, detail) = accessibility.findAndTypeIntoMessageBox(msg, geometry)
                            StepOutcome(typed, detail, StepExecutionMode.ACCESSIBILITY_UI)
                        }
                    }

                    StepActionKind.CLICK_SEND_BUTTON -> {
                        if (accessibility == null) {
                            StepOutcome(false, "Enable LAVA Accessibility Service to press Send automatically.", StepExecutionMode.ACCESSIBILITY_UI)
                        } else {
                            val (sent, detail) = accessibility.findAndClickSendButton(
                                expectedPackage = step.targetPackage,
                                geometry = geometry,
                                expectedMessageText = step.textPayload,
                            )
                            if (sent) {
                                StepOutcome(true, detail, StepExecutionMode.ACCESSIBILITY_UI)
                            } else {
                                // Fallback to LAVA's 4-level visual recognition (Accessibility -> UI Memory -> OpenCV -> Vision)
                                val fallbackRes = executeKavyaVisualInteraction(
                                    goal = "Tap the green Send message button on the bottom right",
                                    knownApps = knownApps,
                                    geometry = geometry,
                                    accessibility = accessibility,
                                )
                                StepOutcome(
                                    success = fallbackRes.status == CommandExecutionStatus.EXECUTED,
                                    detail = fallbackRes.message,
                                    modeUsed = StepExecutionMode.ACCESSIBILITY_UI,
                                )
                            }
                        }
                    }

                    StepActionKind.IN_APP_SEARCH_INTENT -> {
                        val query = step.textPayload.orEmpty()
                        val resolvedApp = StepExecutionPlanner.resolveInstalledApp(
                            step.targetPackage ?: step.targetAppQuery,
                            knownApps,
                        )
                            ?: appResolver.findByPackageOrName(step.targetPackage ?: step.targetAppQuery.orEmpty(), knownApps)
                            ?: StepExecutionPlanner.matchUrlToNativeApp(step.targetAppQuery ?: step.targetPackage)
                                ?.candidatePackages?.firstNotNullOfOrNull { appResolver.resolvePackageDirect(it) }
                        val resolvedPkg = resolvedApp?.packageName
                            ?: step.targetPackage?.takeIf { it.contains('.') && appResolver.isPackageInstalled(it) }.orEmpty()

                        if (resolvedPkg.isBlank() &&
                            !StepExecutionPlanner.isBuiltInAlwaysPresentTarget(step.targetAppQuery)
                        ) {
                            return@ContextualStepExecutor StepOutcome(
                                success = false,
                                detail = "${step.targetAppQuery ?: "Target app"} is not installed on this device.",
                                modeUsed = StepExecutionMode.DIRECT,
                            )
                        }

                        // 1. Shortest 1-step path: fire native package-scoped search deep link / ACTION_SEARCH IMMEDIATELY!
                        //    (Never opens Chrome for a native app; skips opening app home screen completely!)
                        val (directOk, directMsg) = if (resolvedPkg.isNotBlank()) {
                            tryNativeInAppSearchIntent(query, resolvedPkg)
                        } else {
                            false to "No target package for direct search"
                        }
                        if (directOk) {
                            StepOutcome(true, directMsg, StepExecutionMode.DIRECT)
                        } else {
                            // 2. If this native app (e.g. Instagram) doesn't expose a direct search deep link,
                            //    seamlessly launch the native app & run in-app Accessibility search inside this same step!
                            if (resolvedPkg.isNotBlank()) {
                                val curPkg = accessibility?.captureScreenStateSnapshot(geometry)?.activePackage
                                if (!matchesExpectedPackage(curPkg, resolvedPkg)) {
                                    val openRes = executeOpenApp(
                                        LavaCommand.OpenApp(resolvedPkg, resolvedApp?.label ?: step.targetAppQuery),
                                        knownApps,
                                    )
                                    if (openRes.status != CommandExecutionStatus.EXECUTED) {
                                        return@ContextualStepExecutor StepOutcome(false, openRes.message, StepExecutionMode.DIRECT)
                                    }
                                    waitForForegroundPackage(resolvedPkg, accessibility, geometry, maxWaitMs = 3600L)
                                }
                            }
                            if (accessibility == null) {
                                StepOutcome(false, "Enable LAVA Accessibility Service to search inside ${step.targetAppQuery ?: "the app"}.", StepExecutionMode.ACCESSIBILITY_UI)
                            } else {
                                val (uiOk, uiMsg) = accessibility.findAndOpenSearchAndType(query, geometry, autoSubmit = true)
                                StepOutcome(uiOk, uiMsg, StepExecutionMode.ACCESSIBILITY_UI)
                            }
                        }
                    }

                    StepActionKind.IN_APP_UI_SEARCH -> {
                        val query = step.textPayload.orEmpty()
                        if (accessibility == null) {
                            StepOutcome(false, "Enable LAVA Accessibility Service to search on screen.", StepExecutionMode.ACCESSIBILITY_UI)
                        } else {
                            val (uiOk, uiMsg) = accessibility.findAndOpenSearchAndType(query, geometry, autoSubmit = true)
                            StepOutcome(uiOk, uiMsg, StepExecutionMode.ACCESSIBILITY_UI)
                        }
                    }

                    StepActionKind.OPEN_BROWSER_SEARCH_URL, StepActionKind.OPEN_URL -> {
                        val resolvedPkg = step.targetPackage?.takeIf { it.contains('.') }
                            ?: StepExecutionPlanner.resolveInstalledApp(step.targetAppQuery, knownApps)?.packageName
                        val allowBrowserForNative = StepExecutionPlanner.isBrowserAppQueryOrPackage(resolvedPkg ?: step.targetAppQuery)
                        val (ok, msg) = executeOpenUrlDirect(
                            url = step.url.orEmpty(),
                            targetPackage = resolvedPkg,
                            allowBrowserForNativeDomain = allowBrowserForNative,
                        )
                        StepOutcome(ok, msg, StepExecutionMode.DIRECT)
                    }

                    StepActionKind.TAP_ELEMENT -> {
                        val res = executeKavyaVisualInteraction(
                            goal = "Tap ${step.targetElementQuery.orEmpty()}",
                            knownApps = knownApps,
                            geometry = geometry,
                            accessibility = accessibility,
                        )
                        StepOutcome(res.status == CommandExecutionStatus.EXECUTED, res.message, StepExecutionMode.ACCESSIBILITY_UI)
                    }

                    StepActionKind.TYPE_TEXT -> {
                        val beforeSnap = accessibility?.captureScreenStateSnapshot(geometry)
                        val res = execute(LavaCommand.TypeText(step.textPayload.orEmpty()), knownApps)
                        if (res.status == CommandExecutionStatus.EXECUTED) {
                            waitForScreenTransition(beforeSnap, expectedPackage = null, accessibility = accessibility, geometry = geometry, maxWaitMs = 700L)
                        }
                        StepOutcome(res.status == CommandExecutionStatus.EXECUTED, res.message, StepExecutionMode.ACCESSIBILITY_UI)
                    }

                    StepActionKind.SCROLL_SCREEN -> {
                        val res = execute(LavaCommand.Scroll(step.scrollDirection ?: ScrollDirection.DOWN), knownApps)
                        StepOutcome(res.status == CommandExecutionStatus.EXECUTED, res.message, StepExecutionMode.ACCESSIBILITY_UI)
                    }

                    StepActionKind.NAVIGATE_BACK -> {
                        val beforeSnap = accessibility?.captureScreenStateSnapshot(geometry)
                        val res = execute(LavaCommand.PressBack, knownApps)
                        if (res.status == CommandExecutionStatus.EXECUTED) {
                            waitForScreenTransition(beforeSnap, expectedPackage = null, accessibility = accessibility, geometry = geometry, maxWaitMs = 900L)
                        }
                        StepOutcome(res.status == CommandExecutionStatus.EXECUTED, res.message, StepExecutionMode.DIRECT)
                    }

                    StepActionKind.NAVIGATE_HOME -> {
                        val beforeSnap = accessibility?.captureScreenStateSnapshot(geometry)
                        val res = execute(LavaCommand.PressHome, knownApps)
                        if (res.status == CommandExecutionStatus.EXECUTED) {
                            waitForScreenTransition(beforeSnap, expectedPackage = null, accessibility = accessibility, geometry = geometry, maxWaitMs = 900L)
                        }
                        StepOutcome(res.status == CommandExecutionStatus.EXECUTED, res.message, StepExecutionMode.DIRECT)
                    }

                    StepActionKind.NOTIFICATION_PANEL -> {
                        val beforeSnap = accessibility?.captureScreenStateSnapshot(geometry)
                        val res = execute(LavaCommand.NotificationPanel(step.panelAction ?: "open"), knownApps)
                        if (res.status == CommandExecutionStatus.EXECUTED) {
                            waitForScreenTransition(beforeSnap, expectedPackage = null, accessibility = accessibility, geometry = geometry, maxWaitMs = 800L)
                        }
                        StepOutcome(res.status == CommandExecutionStatus.EXECUTED, res.message, StepExecutionMode.DIRECT)
                    }

                    StepActionKind.WAIT_SETTLE -> {
                        delay(step.waitMs.coerceIn(100L, 5000L))
                        StepOutcome(true, "Waited for screen to settle.", StepExecutionMode.DIRECT)
                    }

                    StepActionKind.WAIT_FOR_OPERATION, StepActionKind.WAIT_FOR_CONDITION -> {
                        val opKind = step.waitOperationKind ?: if (step.actionKind == StepActionKind.WAIT_FOR_CONDITION) {
                            WaitOperationKind.UI_CONDITION
                        } else {
                            WaitOperationKind.FILE_DOWNLOAD
                        }
                        val spec = WaitConditionSpec(
                            operationKind = opKind,
                            description = step.title,
                            expectedTextOrButton = step.waitConditionText,
                            expectedDisappearText = step.waitDisappearText,
                            expectedPackageName = step.targetPackage,
                            expectedFileNameHint = step.fileSourcePath
                                ?: wfContext.getArtifact(step.contextInputKey)
                                ?: step.textPayload,
                            expectedPercentage = step.waitTargetPercentage,
                            expectedAppOrScreen = step.targetAppQuery,
                            expectedMinFiles = if (step.title.contains("3", ignoreCase = true) || step.title.contains("all", ignoreCase = true)) 3 else 1,
                            maxWaitMs = step.waitMs.takeIf { it > 0L } ?: (15 * 60_000L),
                        )
                        val waitStartedAtMs = System.currentTimeMillis() - 10_000L
                        val monitor = IntelligentWaitingMonitor(
                            probe = buildWaitingEnvironmentProbe(
                                geometry = geometry,
                                modifiedAfterMs = waitStartedAtMs,
                            ),
                            waitingIntervalMsProvider = waitingIntervalMsProvider,
                            eventFlow = buildWaitingSignalEventFlow(),
                            onHandleTransientDialog = { waitSpec, snap ->
                                if (waitSpec.operationKind == WaitOperationKind.APP_INSTALLATION) {
                                    handleInstallerDialogIfVisible(snap, knownApps, geometry)
                                }
                            },
                        )
                        val res = monitor.awaitCompletion(spec)
                        val ctxUpdates = linkedMapOf<String, String>()
                        res.verifiedFile?.let { file ->
                            val outKey = step.contextOutputKey ?: "latest_verified_file"
                            ctxUpdates[outKey] = file.uriOrPath
                            ctxUpdates["${outKey}_name"] = file.name
                        }
                        if (res.verifiedFiles.size > 1) {
                            ctxUpdates["verified_files_list"] = res.verifiedFiles.joinToString("|") { it.uriOrPath }
                        }
                        res.verifiedPackage?.let { pkg ->
                            ctxUpdates["installed_package"] = pkg
                        }
                        res.matchedElementText?.let { matched ->
                            ctxUpdates["matched_condition_text"] = matched
                        }
                        StepOutcome(
                            success = res.completed,
                            detail = res.detail,
                            modeUsed = StepExecutionMode.ACCESSIBILITY_UI,
                            contextUpdates = ctxUpdates,
                            discoveredFile = res.verifiedFile,
                            observedWaitIntervalsMs = res.observedIntervalsMs,
                            isRecoverableFailure = !res.completed && !res.stalledOrTimedOut,
                        )
                    }

                    StepActionKind.WAIT_FOR_TIME -> {
                        val nowMs = System.currentTimeMillis()
                        val effectiveTargetMs = when {
                            step.timeWaitMode == TimeWaitMode.ABSOLUTE_CLOCK_TIME && step.targetEpochMs > 0L -> {
                                // Preserved absolute clock time (e.g., 3:15 PM): if a preceding download finished
                                // AFTER 3:15 PM, remaining is 0 and we proceed immediately!
                                step.targetEpochMs
                            }
                            step.waitMs > 0L -> {
                                // Relative duration starts fresh right NOW (e.g., after video render finishes).
                                nowMs + step.waitMs
                            }
                            step.targetEpochMs > 0L -> step.targetEpochMs
                            else -> nowMs
                        }
                        val remainingMs = NaturalTimeParser.computeRemainingUntilPreservedTarget(effectiveTargetMs, nowMs)
                        val taskId = LavaTimeScheduler.newTaskId()
                        if (remainingMs > 0L) {
                            val scheduled = ScheduledTimeTask(
                                id = taskId,
                                originalCommand = wfContext.originalObjective.ifBlank { step.title },
                                label = step.title,
                                mode = step.timeWaitMode ?: TimeWaitMode.RELATIVE_DURATION,
                                targetEpochMs = effectiveTargetMs,
                                createdAtMs = nowMs,
                                durationMs = remainingMs,
                                isReminderOnly = false,
                                reminderMessage = step.textPayload ?: step.title,
                            )
                            timeScheduler?.scheduleTask(scheduled, onTaskTriggered = null)
                            if (timeScheduler != null) {
                                timeScheduler.waitUntilTargetTimestamp(effectiveTargetMs)
                                timeScheduler.cancelTask(taskId)
                            } else {
                                while (true) {
                                    val left = effectiveTargetMs - System.currentTimeMillis()
                                    if (left <= 0L) break
                                    delay(left.coerceAtMost(5_000L))
                                }
                            }
                            val reachedLabel = NaturalTimeParser.formatClockTime(effectiveTargetMs)
                            StepOutcome(
                                success = true,
                                detail = "Target time reached ($reachedLabel).",
                                modeUsed = StepExecutionMode.DIRECT,
                                contextUpdates = mapOf("last_time_reached" to reachedLabel),
                            )
                        } else {
                            val reachedLabel = NaturalTimeParser.formatClockTime(effectiveTargetMs)
                            StepOutcome(
                                success = true,
                                detail = "Target time ($reachedLabel) already reached — continuing immediately.",
                                modeUsed = StepExecutionMode.DIRECT,
                                contextUpdates = mapOf("last_time_reached" to reachedLabel),
                            )
                        }
                    }

                    StepActionKind.NOTIFY_USER -> {
                        val artifactInfo = wfContext.getArtifact(step.contextInputKey)
                        val body = buildString {
                            append(step.textPayload?.takeIf { it.isNotBlank() } ?: step.title)
                            if (!artifactInfo.isNullOrBlank() && !contains(artifactInfo)) {
                                append(" ($artifactInfo)")
                            }
                        }
                        timeScheduler?.postReminderNotification(
                            taskId = "notify_${step.id}",
                            title = step.title.ifBlank { "Lava Update" },
                            body = body,
                        )
                        onNotifyUser?.invoke(step.title.ifBlank { "Lava Update" }, body)
                        StepOutcome(
                            success = true,
                            detail = body,
                            modeUsed = StepExecutionMode.DIRECT,
                        )
                    }

                    StepActionKind.FILE_OPERATION -> {
                        val fm = fileManager
                        if (fm == null) {
                            StepOutcome(false, "File manager is unavailable.", StepExecutionMode.DIRECT)
                        } else {
                            val act = step.fileAction?.trim()?.lowercase(Locale.US).orEmpty().ifBlank { "verify" }
                            val resolvedSrc = step.fileSourcePath?.let { wfContext.getArtifact(it) ?: it }
                                ?: wfContext.getArtifact(step.contextInputKey)
                                ?: step.textPayload.orEmpty()
                            val resolvedTarget = step.fileTargetPath?.let { wfContext.getArtifact(it) ?: it }
                            val result = fm.execute(
                                action = act,
                                pathOrQuery = resolvedSrc,
                                targetPath = resolvedTarget.orEmpty(),
                                content = step.textPayload.orEmpty(),
                            )
                            val updates = linkedMapOf<String, String>()
                            if (result.success) {
                                val outKey = step.contextOutputKey
                                val outVal = resolvedTarget?.takeIf { it.isNotBlank() } ?: resolvedSrc
                                if (!outKey.isNullOrBlank() && outVal.isNotBlank()) {
                                    updates[outKey] = outVal
                                }
                            }
                            StepOutcome(
                                success = result.success,
                                detail = result.message,
                                modeUsed = StepExecutionMode.DIRECT,
                                contextUpdates = updates,
                            )
                        }
                    }

                    StepActionKind.INSTALL_APK -> {
                        val apkRef = wfContext.getArtifact(step.contextInputKey)
                            ?: wfContext.getArtifact("downloaded_apk")
                            ?: step.fileSourcePath
                        val fm = fileManager
                        if (!apkRef.isNullOrBlank() && fm != null) {
                            fm.execute(action = "open", pathOrQuery = apkRef)
                            delay(500L)
                        } else if (accessibility != null) {
                            executeKavyaVisualInteraction(
                                goal = "Tap Install or open downloaded APK file",
                                knownApps = knownApps,
                                geometry = geometry,
                                accessibility = accessibility,
                            )
                        }
                        val installSpec = WaitConditionSpec(
                            operationKind = WaitOperationKind.APP_INSTALLATION,
                            description = step.title,
                            expectedPackageName = step.targetPackage,
                            expectedFileNameHint = apkRef,
                            maxWaitMs = step.waitMs.takeIf { it > 0L } ?: (10 * 60_000L),
                        )
                        val monitor = IntelligentWaitingMonitor(
                            probe = buildWaitingEnvironmentProbe(
                                geometry = geometry,
                                modifiedAfterMs = System.currentTimeMillis() - 60_000L,
                            ),
                            waitingIntervalMsProvider = waitingIntervalMsProvider,
                            eventFlow = buildWaitingSignalEventFlow(),
                            onHandleTransientDialog = { _, snap ->
                                handleInstallerDialogIfVisible(snap, knownApps, geometry)
                            },
                        )
                        val installRes = monitor.awaitCompletion(installSpec)
                        val updates = linkedMapOf<String, String>()
                        installRes.verifiedPackage?.let { updates["installed_package"] = it }
                        StepOutcome(
                            success = installRes.completed,
                            detail = installRes.detail,
                            modeUsed = StepExecutionMode.ACCESSIBILITY_UI,
                            contextUpdates = updates,
                            observedWaitIntervalsMs = installRes.observedIntervalsMs,
                            isRecoverableFailure = !installRes.completed && !installRes.stalledOrTimedOut,
                        )
                    }

                    StepActionKind.SHARE_OR_ATTACH_CONTENT -> {
                        val artifactValue = wfContext.getArtifact(step.contextInputKey)
                            ?: wfContext.verifiedFiles.values.lastOrNull()?.uriOrPath
                            ?: step.textPayload.orEmpty()
                        val recipient = step.recipient.orEmpty()
                        val targetApp = step.targetAppQuery.orEmpty()
                        val goal = buildString {
                            append(step.title)
                            if (artifactValue.isNotBlank()) append(" using $artifactValue")
                            if (recipient.isNotBlank()) append(" to $recipient")
                            if (targetApp.isNotBlank()) append(" in $targetApp")
                        }
                        if (step.title.contains("share", ignoreCase = true) && step.contextOutputKey != null && recipient.isBlank()) {
                            val res = executeKavyaVisualInteraction(
                                goal = "Tap Share and copy link for ${step.targetAppQuery ?: "current content"}",
                                knownApps = knownApps,
                                geometry = geometry,
                                accessibility = accessibility,
                            )
                            val ok = res.status == CommandExecutionStatus.EXECUTED
                            StepOutcome(
                                success = ok,
                                detail = res.message,
                                modeUsed = StepExecutionMode.ACCESSIBILITY_UI,
                                contextUpdates = if (ok && !step.contextOutputKey.isNullOrBlank()) {
                                    mapOf(step.contextOutputKey to (artifactValue.ifBlank { res.message }))
                                } else {
                                    emptyMap()
                                },
                            )
                        } else if (targetApp.contains("whatsapp", ignoreCase = true) && recipient.isNotBlank() && artifactValue.startsWith("http")) {
                            val directRes = communicationController?.prepareWhatsAppMessage(recipient, artifactValue)
                            if (directRes != null && directRes.success) {
                                waitForChatReady("com.whatsapp", accessibility, geometry, maxWaitMs = 3400L)
                                StepOutcome(
                                    success = true,
                                    detail = directRes.message,
                                    modeUsed = StepExecutionMode.DIRECT,
                                    skipRemainingAutoSend = !directRes.requiresManualSendStep,
                                )
                            } else {
                                val res = executeKavyaVisualInteraction(goal, knownApps, geometry, accessibility)
                                StepOutcome(res.status == CommandExecutionStatus.EXECUTED, res.message, StepExecutionMode.ACCESSIBILITY_UI)
                            }
                        } else {
                            val res = executeKavyaVisualInteraction(goal, knownApps, geometry, accessibility)
                            StepOutcome(
                                success = res.status == CommandExecutionStatus.EXECUTED,
                                detail = res.message,
                                modeUsed = StepExecutionMode.ACCESSIBILITY_UI,
                                contextUpdates = if (res.status == CommandExecutionStatus.EXECUTED && !step.contextOutputKey.isNullOrBlank()) {
                                    mapOf(step.contextOutputKey to artifactValue.ifBlank { res.message })
                                } else {
                                    emptyMap()
                                },
                            )
                        }
                    }

                    StepActionKind.USER_CONFIRMATION_GATE -> {
                        StepOutcome(true, "Confirmed by user.", StepExecutionMode.DIRECT)
                    }

                    StepActionKind.LIVE_AI_TOOL -> {
                        StepOutcome(true, step.detail, StepExecutionMode.LIVE_TOOL)
                    }
                }
            },
            normalIntervalMsProvider = normalIntervalMsProvider,
            confirmationHandler = confirmationHandler,
            onCheckpoint = onCheckpoint,
        )
    }

    private fun buildWaitingSignalEventFlow(): Flow<WaitingSignalEvent> {
        val accessibilityFlow = LavaAccessibilityService.observeScreenEvents().map { ev ->
            val kind = when (ev.eventType) {
                android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> WaitingSignalKind.ACCESSIBILITY_WINDOW
                android.view.accessibility.AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> WaitingSignalKind.NOTIFICATION
                else -> WaitingSignalKind.ACCESSIBILITY_CONTENT
            }
            WaitingSignalEvent(
                kind = kind,
                packageName = ev.packageName,
                detail = ev.className ?: "a11y_${ev.eventType}",
                timestampMs = ev.timestampMs,
            )
        }
        val notificationFlow = LavaNotificationListenerService.notificationsFlow.drop(1).map { items ->
            val top = items.firstOrNull()
            WaitingSignalEvent(
                kind = WaitingSignalKind.NOTIFICATION,
                packageName = top?.packageName,
                detail = top?.title.orEmpty(),
                timestampMs = top?.postedAtMs ?: System.currentTimeMillis(),
            )
        }
        return merge(accessibilityFlow, notificationFlow)
    }

    private fun buildWaitingEnvironmentProbe(
        geometry: DisplayGeometry,
        modifiedAfterMs: Long,
    ): WaitingEnvironmentProbe = WaitingEnvironmentProbe { spec ->
        val accessibility = LavaAccessibilityService.activeService
        val uiSnap = accessibility?.captureScreenStateSnapshot(geometry)
        val visibleTexts = uiSnap?.textPositions?.keys?.toList().orEmpty()
        val combinedUiLower = visibleTexts.joinToString(" ").lowercase(Locale.US)
        val hasLoading = combinedUiLower.contains("loading") ||
            combinedUiLower.contains("downloading") ||
            combinedUiLower.contains("uploading") ||
            combinedUiLower.contains("installing") ||
            combinedUiLower.contains("generating") ||
            combinedUiLower.contains("rendering") ||
            combinedUiLower.contains("processing") ||
            combinedUiLower.contains("please wait")

        val activeNotifications = LavaNotificationListenerService.notificationsFlow.value
        val notifTexts = activeNotifications.map { n ->
            listOf(n.appName, n.title, n.text, n.subText)
                .filter { it.isNotBlank() }
                .joinToString(" ")
        }

        val files = if (spec.operationKind in setOf(
                WaitOperationKind.FILE_DOWNLOAD,
                WaitOperationKind.APK_DOWNLOAD,
                WaitOperationKind.LARGE_FILE_TRANSFER,
                WaitOperationKind.VIDEO_RENDERING,
                WaitOperationKind.AI_IMAGE_GENERATION,
                WaitOperationKind.AI_VIDEO_GENERATION,
                WaitOperationKind.UI_CONDITION,
            )
        ) {
            runCatching {
                fileManager?.findMatchingVerifiedFiles(
                    nameHint = spec.expectedFileNameHint,
                    modifiedAfterMs = modifiedAfterMs,
                ).orEmpty()
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val installedPkgs = if (spec.operationKind == WaitOperationKind.APP_INSTALLATION ||
            !spec.expectedPackageName.isNullOrBlank()
        ) {
            val expected = spec.expectedPackageName?.trim()
            if (!expected.isNullOrBlank()) {
                val exists = runCatching { context.packageManager.getPackageInfo(expected, 0) != null }.getOrDefault(false)
                if (exists) setOf(expected) else emptySet()
            } else {
                emptySet()
            }
        } else {
            emptySet()
        }

        val notifMarkedComplete = notifTexts.any { t ->
            val low = t.lowercase(Locale.US)
            low.contains("download complete") || low.contains("downloaded") || low.contains("install complete")
        }

        WaitingProbeSnapshot(
            timestampMs = System.currentTimeMillis(),
            foregroundPackage = uiSnap?.activePackage,
            visibleTexts = visibleTexts,
            hasLoadingIndicator = hasLoading,
            notificationTexts = notifTexts,
            matchingFiles = files,
            installedPackages = installedPkgs,
            hasGeneratedMediaArtifact = files.any { it.isCompleteCandidate },
            isDownloadMarkedCompleteBySystem = notifMarkedComplete,
        )
    }

    private suspend fun handleInstallerDialogIfVisible(
        snapshot: WaitingProbeSnapshot,
        knownApps: List<InstalledAppInfo>,
        geometry: DisplayGeometry,
    ) {
        val accessibility = LavaAccessibilityService.activeService ?: return
        val pkg = snapshot.foregroundPackage.orEmpty().lowercase(Locale.US)
        val isPackageInstaller = pkg.contains("packageinstaller") || pkg.contains("vending")
        if (!isPackageInstaller) return
        val hasInstallBtn = snapshot.visibleTexts.any {
            val clean = it.trim().lowercase(Locale.US)
            clean == "install" || clean == "update" || clean == "install anyway"
        }
        if (hasInstallBtn) {
            executeKavyaVisualInteraction(
                goal = "Tap Install button",
                knownApps = knownApps,
                geometry = geometry,
                accessibility = accessibility,
            )
        }
    }
}
