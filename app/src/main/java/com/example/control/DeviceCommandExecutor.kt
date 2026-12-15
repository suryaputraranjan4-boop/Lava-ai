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
import com.example.execution.ActionRequest
import com.example.execution.ActionResult
import com.example.execution.DirectRouteContext
import com.example.execution.DirectRouteDecision
import com.example.execution.DirectRouteKind
import com.example.execution.DirectStepExecutor
import com.example.execution.ExecutionGoal
import com.example.execution.ExecutionMemoryRecorder
import com.example.execution.ExecutionMethod
import com.example.execution.ExecutionProgressSnapshot
import com.example.execution.GoalConfirmationHandler
import com.example.execution.ScreenTarget
import com.example.execution.ScreenTargetRecognizer
import com.example.execution.SemanticUiRole
import com.example.execution.StepVerificationEngine
import com.example.execution.UiStepActionExecutor
import com.example.execution.UniversalActionType
import com.example.execution.UniversalCommandRouter
import com.example.execution.UniversalExecutionCoordinator
import com.example.execution.VerificationResult
import com.example.execution.VerificationStatus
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
import com.example.screen.OpenCvUiMatcher
import com.example.screen.PixelBounds
import com.example.screen.PrecisionCoordinateMapper
import com.example.screen.RecognitionLevel
import com.example.screen.ScreenCaptureManager
import com.example.screen.ShortLivedRecognitionCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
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
        private const val NATURAL_TOUCH_PRE_DELAY_MS = 40L
        private const val NATURAL_GESTURE_PRE_DELAY_MS = 100L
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
                    val expectedRole = SemanticUiRole.fromString(command.expectedRole)
                    val ok = accessibility.performTypeIntoFocusedField(command.text, expectedRole)
                    if (ok) {
                        delay(120L)
                    }
                    val verified = ok && accessibility.verifyTextVisibleOnScreen(command.text, geometry)
                    if (verified && beforeSnap != null && !beforeSnap.activePackage.isNullOrBlank()) {
                        saveSkillQuietly(
                            appPackage = beforeSnap.activePackage,
                            screenContext = beforeSnap.screenContext,
                            summary = "Typed text into validated ${expectedRole.name} input field",
                        )
                    }
                    CommandExecutionResult(
                        commandName = command.commandName,
                        status = if (verified) CommandExecutionStatus.EXECUTED else CommandExecutionStatus.FAILED,
                        message = when {
                            verified -> "Entered and verified text (\"${command.text.take(40)}\") in the focused field."
                            ok -> "Dispatched text entry but could not verify text appeared in the target field."
                            else -> "No compatible editable text field is currently focused on screen."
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
        val beforeSnap = accessibility?.captureScreenStateSnapshot(geometry)
        val initialPkg = beforeSnap?.activePackage.orEmpty()
        val initialScreenContext = beforeSnap?.screenContext
        val initialDigest = beforeSnap?.digest ?: 0

        var resolvedLiveNode: AccessibilityNodeInfo? = null
        var cachedRankedSelectors: List<LearnedUiSelector>? = null
        var lazyObservation: KavyaObservedScreen? = null

        suspend fun ensureFreshObservation(): KavyaObservedScreen {
            lazyObservation?.let { return it }
            val obs = kavyaVisionEngine.observeFreshScreen(
                geometry = geometry,
                accessibility = accessibility,
                requireFreshFrame = true,
            )
            lazyObservation = obs
            return obs
        }

        val outcome = HierarchicalTargetRecognizer.resolve(
            tryLevel1Accessibility = {
                if (targetQuery == null || accessibility == null) {
                    return@resolve null
                }
                val l1 = accessibility.findDirectTargetNode(targetQuery, geometry)
                when (l1.status) {
                    AccessibilityLookupStatus.UNIQUE_VERIFIED -> {
                        resolvedLiveNode = l1.matchedNode
                        HierarchicalRecognitionOutcome(
                            verified = true,
                            resolvedLevel = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                            pixelX = l1.pixelX,
                            pixelY = l1.pixelY,
                            bounds = l1.bounds,
                            matchedLabel = l1.matchedNodeLabel,
                            viewIdResourceName = l1.viewIdResourceName,
                            className = l1.className,
                            hintText = l1.hintText,
                            isSearchControl = l1.isSearchControl,
                            canPerformNativeClick = l1.canPerformNativeClick,
                            confidence = (l1.score / 150f).coerceIn(0.75f, 1.0f),
                            reason = l1.reason,
                        )
                    }
                    AccessibilityLookupStatus.AMBIGUOUS -> HierarchicalRecognitionOutcome(
                        verified = false,
                        resolvedLevel = RecognitionLevel.NONE,
                        isAmbiguous = true,
                        reason = l1.reason,
                    )
                    AccessibilityLookupStatus.NOT_FOUND -> HierarchicalRecognitionOutcome(
                        verified = false,
                        resolvedLevel = RecognitionLevel.NONE,
                        reason = l1.reason,
                    )
                }
            },
            tryLevel2UiMemory = {
                if (targetQuery == null || accessibility == null || memoryStore == null || initialPkg.isBlank()) {
                    return@resolve null
                }
                val ranked = withContext(Dispatchers.IO) {
                    runCatching {
                        memoryStore.findRankedSelectorsForTarget(
                            appPackage = initialPkg,
                            targetQuery = targetQuery,
                            screenContext = initialScreenContext,
                            isSearchIntent = AccessibilityUiMatcher.isSearchTargetQuery(targetQuery),
                            includeStale = false,
                        )
                    }.getOrDefault(emptyList())
                }
                cachedRankedSelectors = ranked
                if (ranked.isEmpty()) {
                    return@resolve HierarchicalRecognitionOutcome(
                        verified = false,
                        resolvedLevel = RecognitionLevel.NONE,
                        reason = "No active learned selector for \"$targetQuery\" in $initialPkg.",
                    )
                }
                val l2 = accessibility.revalidateLearnedSelectorsLive(
                    targetQuery = targetQuery,
                    screenContext = initialScreenContext,
                    learnedSelectors = ranked,
                    geometry = geometry,
                )
                when (l2.status) {
                    AccessibilityLookupStatus.UNIQUE_VERIFIED -> {
                        resolvedLiveNode = l2.matchedNode
                        HierarchicalRecognitionOutcome(
                            verified = true,
                            resolvedLevel = RecognitionLevel.LEVEL_2_UI_MEMORY,
                            pixelX = l2.pixelX,
                            pixelY = l2.pixelY,
                            bounds = l2.bounds,
                            matchedLabel = l2.matchedNodeLabel,
                            viewIdResourceName = l2.viewIdResourceName,
                            className = l2.className,
                            hintText = l2.hintText,
                            isSearchControl = l2.isSearchControl,
                            canPerformNativeClick = l2.canPerformNativeClick,
                            matchedSelectorId = l2.matchedSelectorId,
                            staleSelectorIds = l2.staleSelectorIds,
                            confidence = 0.94f,
                            reason = l2.reason,
                        )
                    }
                    AccessibilityLookupStatus.AMBIGUOUS -> HierarchicalRecognitionOutcome(
                        verified = false,
                        resolvedLevel = RecognitionLevel.NONE,
                        isAmbiguous = true,
                        matchedSelectorId = l2.matchedSelectorId,
                        staleSelectorIds = l2.staleSelectorIds,
                        reason = l2.reason,
                    )
                    AccessibilityLookupStatus.NOT_FOUND -> HierarchicalRecognitionOutcome(
                        verified = false,
                        resolvedLevel = RecognitionLevel.NONE,
                        staleSelectorIds = l2.staleSelectorIds,
                        reason = l2.reason,
                    )
                }
            },
            tryLevel3LocalOpenCv = {
                if (targetQuery == null || memoryStore == null || initialPkg.isBlank()) {
                    return@resolve null
                }
                // Check short-lived cache for identical (package, screenDigest, targetQuery).
                recognitionCache.get(initialPkg, initialDigest, targetQuery)?.let { cached ->
                    if (cached.resolvedLevel == RecognitionLevel.LEVEL_3_LOCAL_OPENCV) {
                        return@resolve cached
                    }
                }

                // Include selectors that have a visual reference crop (even if Accessibility ID drifted
                // after an app layout change) so OpenCV can re-identify the moved icon locally.
                val visualCandidates = withContext(Dispatchers.IO) {
                    val existing = cachedRankedSelectors.orEmpty().filter { !it.visualRefFileId.isNullOrBlank() }
                    if (existing.isNotEmpty()) {
                        existing
                    } else {
                        runCatching {
                            memoryStore.findRankedSelectorsForTarget(
                                appPackage = initialPkg,
                                targetQuery = targetQuery,
                                screenContext = initialScreenContext,
                                isSearchIntent = AccessibilityUiMatcher.isSearchTargetQuery(targetQuery),
                                includeStale = true,
                            ).filter { !it.visualRefFileId.isNullOrBlank() }
                        }.getOrDefault(emptyList())
                    }
                }.take(3)

                if (visualCandidates.isEmpty()) {
                    return@resolve HierarchicalRecognitionOutcome(
                        verified = false,
                        resolvedLevel = RecognitionLevel.NONE,
                        reason = "No learned visual reference crops available for \"$targetQuery\" in $initialPkg.",
                    )
                }

                val obs = ensureFreshObservation()
                val frame = obs.frame ?: return@resolve HierarchicalRecognitionOutcome(
                    verified = false,
                    resolvedLevel = RecognitionLevel.NONE,
                    reason = "Screen frame unavailable for local OpenCV recognition.",
                )

                val failedVisualIds = ArrayList<String>()
                var lastReason = "No local OpenCV candidate met verification threshold."
                for (sel in visualCandidates) {
                    val refFile = memoryStore.getVisualReferenceFile(sel.visualRefFileId)
                    if (refFile == null) {
                        failedVisualIds.add(sel.id)
                        continue
                    }
                    val match = withContext(Dispatchers.Default) {
                        OpenCvUiMatcher.matchLearnedVisualTarget(
                            screenBitmap = frame.bitmap,
                            referenceFile = refFile,
                            selector = sel,
                            foregroundPackage = obs.foregroundPackage.ifBlank { initialPkg },
                            geometry = geometry,
                        )
                    }
                    if (match.isAmbiguous) {
                        return@resolve HierarchicalRecognitionOutcome(
                            verified = false,
                            resolvedLevel = RecognitionLevel.NONE,
                            isAmbiguous = true,
                            matchedSelectorId = sel.id,
                            confidence = match.confidence,
                            reason = match.reason,
                        )
                    }
                    if (match.verified && match.bounds != null) {
                        val verifiedOutcome = HierarchicalRecognitionOutcome(
                            verified = true,
                            resolvedLevel = RecognitionLevel.LEVEL_3_LOCAL_OPENCV,
                            pixelX = match.centerX,
                            pixelY = match.centerY,
                            bounds = match.bounds,
                            matchedLabel = sel.label ?: sel.targetQuery,
                            viewIdResourceName = sel.viewIdResourceName,
                            className = sel.className,
                            hintText = sel.hintText,
                            isSearchControl = sel.isSearchControl,
                            matchedSelectorId = sel.id,
                            confidence = match.confidence,
                            reason = match.reason,
                        )
                        recognitionCache.put(initialPkg, initialDigest, targetQuery, verifiedOutcome)
                        return@resolve verifiedOutcome
                    }
                    failedVisualIds.add(sel.id)
                    lastReason = match.reason
                }

                HierarchicalRecognitionOutcome(
                    verified = false,
                    resolvedLevel = RecognitionLevel.NONE,
                    staleSelectorIds = failedVisualIds,
                    reason = lastReason,
                )
            },
            tryLevel4GeminiFallback = { localFailureContext ->
                val obs = ensureFreshObservation()
                if (obs.frame == null) {
                    return@resolve HierarchicalRecognitionOutcome(
                        verified = false,
                        resolvedLevel = RecognitionLevel.NONE,
                        reason = "No live screen frame available for visual interaction. Enable Screen Sharing first.",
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

                val (understanding, visualAction) = kavyaVisionEngine.analyzeFreshScreenForGoal(
                    observation = obs,
                    userGoal = cleanGoal,
                    learnedHintsSummary = learnedHints,
                    localFailureContext = localFailureContext,
                )

                if (visualAction == null || !understanding.targetFound) {
                    HierarchicalRecognitionOutcome(
                        verified = false,
                        resolvedLevel = RecognitionLevel.NONE,
                        reason = "Target not confidently visible on current screen (${understanding.description}).",
                        geminiDescription = understanding.description,
                    )
                } else {
                    HierarchicalRecognitionOutcome(
                        verified = true,
                        resolvedLevel = RecognitionLevel.LEVEL_4_GEMINI_FALLBACK,
                        confidence = visualAction.confidence,
                        reason = understanding.description,
                        geminiAction = visualAction,
                        geminiDescription = understanding.description,
                    )
                }
            },
        )

        Log.i(RECOGNITION_TAG, outcome.diagnostics.formatSummary(outcome.resolvedLevel))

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
            return executeVerifiedLocalTarget(
                outcome = outcome,
                targetQuery = targetQuery ?: cleanGoal,
                liveNode = resolvedLiveNode,
                beforeSnap = beforeSnap,
                activeFrame = lazyObservation?.frame ?: screenCaptureManager.latestFrame.value,
                geometry = geometry,
                accessibility = accessibility,
            )
        }

        val action = outcome.geminiAction ?: return CommandExecutionResult(
            commandName = "VISUAL_INTERACT",
            status = CommandExecutionStatus.FAILED,
            message = "Visual fallback returned no executable action.",
        )
        val result = dispatchKavyaVisualAction(action, outcome.geminiDescription, knownApps)
        if (result.status == CommandExecutionStatus.EXECUTED) {
            recognitionCache.invalidate()
        }
        return result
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

        delay(NATURAL_TOUCH_PRE_DELAY_MS)
        var usedNativeAction = false
        val succeeded = if (outcome.canPerformNativeClick && liveNode != null) {
            val nativeOk = accessibility.performNativeClick(liveNode)
            if (nativeOk) {
                usedNativeAction = true
                true
            } else {
                accessibility.performTap(outcome.pixelX.toFloat(), outcome.pixelY.toFloat())
            }
        } else {
            accessibility.performTap(outcome.pixelX.toFloat(), outcome.pixelY.toFloat())
        }

        if (!succeeded) {
            return gestureResult("VISUAL_INTERACT", false, "", label, overlay)
        }

        val uiChanged = kavyaVisionEngine.waitUntilScreenChanges(
            previousSnapshot = beforeSnap,
            accessibility = accessibility,
            geometry = geometry,
            timeoutMs = 550L,
            pollIntervalMs = 130L,
        )

        if (uiChanged || usedNativeAction) {
            recognitionCache.invalidate()
            val pkg = beforeSnap?.activePackage
            if (!pkg.isNullOrBlank() && memoryStore != null) {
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
                if (uiChanged) {
                    saveSkillQuietly(
                        appPackage = pkg,
                        screenContext = beforeSnap.screenContext,
                        summary = "Tapped \"$targetQuery\" via $levelLabel",
                    )
                }
            }
        }

        val nativeTag = if (usedNativeAction) " via native ACTION_CLICK" else ""
        val verifyTag = if (uiChanged) " (UI change verified)" else ""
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
    ): CommandExecutionResult {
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

        // Phase 2: Execution (Kavya TouchController priority: native Accessibility action -> element center tap -> validated visual gesture)
        delay(NATURAL_TOUCH_PRE_DELAY_MS)
        var usedNativeAction = false
        val succeeded = when {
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

        if (!succeeded) {
            return gestureResult(commandName, false, "", label, overlay)
        }

        // Phase 3: Event-driven screen verification & Lava Learning UI persistence
        val uiChanged = kavyaVisionEngine.waitUntilScreenChanges(
            previousSnapshot = beforeSnap,
            accessibility = accessibility,
            geometry = geometry,
            timeoutMs = 550L,
            pollIntervalMs = 130L,
        )

        val pkg = refined.packageName ?: beforeSnap?.activePackage
        val queryKey = targetLabel?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (refined.isSearchControl) "search" else refined.matchedNodeLabel
        val hasLearnMetadata = refined.viewIdResourceName != null ||
            refined.matchedNodeLabel != null ||
            refined.isSearchControl ||
            visualBoxRect != null
        if (pkg != null && queryKey != null && hasLearnMetadata) {
            if (uiChanged || usedNativeAction) {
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
                            normCenterX = normPoint.x,
                            normCenterY = normPoint.y,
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
                if (uiChanged) {
                    saveSkillQuietly(
                        appPackage = pkg,
                        screenContext = beforeSnap?.screenContext ?: pkg,
                        summary = "$actionVerb \"$queryKey\"${if (refined.isSearchControl) " (search control)" else ""}",
                    )
                }
            }
        }

        val methodTag = when {
            usedNativeAction && preferNativeLongClick -> " via native ACTION_LONG_CLICK"
            usedNativeAction -> " via native ACTION_CLICK"
            else -> ""
        }
        val verifyTag = if (uiChanged) " (UI change verified)" else ""
        return gestureResult(
            commandName = commandName,
            succeeded = true,
            successMessage = "$actionVerb $label$methodTag$verifyTag",
            scaledLabel = label,
            overlay = overlay,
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
        val res = when (command.action.trim().lowercase(Locale.US)) {
            "lookup_contact", "search_contact", "contacts" -> controller.lookupContacts(command.recipient)
            "whatsapp", "send_whatsapp" -> controller.prepareWhatsAppMessage(command.recipient, command.message)
            "sms", "send_sms" -> controller.prepareSmsMessage(command.recipient, command.message)
            "call", "dial" -> controller.preparePhoneCall(command.recipient)
            else -> CommunicationResult(false, "Unsupported communication action '${command.action}'. Use lookup_contact, whatsapp, sms, or call.")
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

    /**
     * Launches an ACTION_VIEW URL or deep link strictly scoped to [targetPackage] when specified
     * (never silently switching to an unrelated app) and verifies the resulting Android foreground state.
     */
    suspend fun executeOpenUrlDirect(
        url: String,
        targetPackage: String?,
        accessibility: LavaAccessibilityService?,
        geometry: DisplayGeometry,
    ): Pair<ActionResult, VerificationResult> {
        val beforeSnap = accessibility?.captureScreenStateSnapshot(geometry)
        val uri = runCatching { Uri.parse(url) }.getOrNull()
            ?: return ActionResult(
                dispatched = false,
                executionMethod = ExecutionMethod.DIRECT,
                actionType = UniversalActionType.OPEN_URL,
                detail = "Invalid URI: $url",
                errorReason = "Malformed URI",
            ) to VerificationResult(VerificationStatus.FAILED, "Malformed URI: $url")

        val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!targetPackage.isNullOrBlank()) {
                setPackage(targetPackage)
            }
        }
        val resolvedComponent = viewIntent.resolveActivity(context.packageManager)
        val canResolve = resolvedComponent != null &&
            (targetPackage.isNullOrBlank() || resolvedComponent.packageName == targetPackage)
        if (!canResolve) {
            return ActionResult(
                dispatched = false,
                executionMethod = ExecutionMethod.DIRECT,
                actionType = UniversalActionType.OPEN_URL,
                detail = "No handler resolved for $url${targetPackage?.let { " in $it" }.orEmpty()}.",
                errorReason = "Unresolved ACTION_VIEW intent",
                targetPackage = targetPackage,
            ) to VerificationResult(
                status = VerificationStatus.FAILED,
                summary = "Requested app/handler could not resolve $url.",
            )
        }

        return try {
            context.startActivity(viewIntent)
            val verification = verifyForegroundOrScreenChange(
                expectedPackage = targetPackage,
                beforeSnap = beforeSnap,
                accessibility = accessibility,
                geometry = geometry,
                timeoutMs = 1800L,
            )
            ActionResult(
                dispatched = true,
                executionMethod = ExecutionMethod.DIRECT,
                actionType = UniversalActionType.OPEN_URL,
                detail = "Launched $url${targetPackage?.let { " in $it" }.orEmpty()}.",
                targetPackage = targetPackage,
            ) to verification
        } catch (e: Exception) {
            ActionResult(
                dispatched = false,
                executionMethod = ExecutionMethod.DIRECT,
                actionType = UniversalActionType.OPEN_URL,
                detail = "Failed launching $url: ${e.localizedMessage ?: "unknown"}",
                errorReason = e.localizedMessage ?: "startActivity failed",
                targetPackage = targetPackage,
            ) to VerificationResult(
                status = VerificationStatus.FAILED,
                summary = "Failed launching $url: ${e.localizedMessage ?: "unknown"}",
            )
        }
    }

    /**
     * Dispatches Android's native [Intent.ACTION_SEARCH] strictly scoped to a non-browser native app
     * ([targetPackage]). Never opens a web URL or falls through to Chrome/any browser. If the app does
     * not natively resolve [Intent.ACTION_SEARCH] inside [targetPackage], returns FAILED so the
     * coordinator cleanly falls back to in-app UI search inside the already-open native app.
     */
    suspend fun executeInAppSearchDirect(
        query: String,
        targetPackage: String,
        accessibility: LavaAccessibilityService?,
        geometry: DisplayGeometry,
    ): Pair<ActionResult, VerificationResult> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty() || targetPackage.isBlank() || UniversalCommandRouter.isBrowserAppQueryOrPackage(targetPackage)) {
            return ActionResult(
                dispatched = false,
                executionMethod = ExecutionMethod.DIRECT,
                actionType = UniversalActionType.TYPE,
                detail = "Native in-app search requires a non-browser target package and query.",
                errorReason = "Invalid native in-app search target",
                targetPackage = targetPackage,
            ) to VerificationResult(
                status = VerificationStatus.FAILED,
                summary = "Native in-app search not applicable for $targetPackage.",
            )
        }

        val beforeSnap = accessibility?.captureScreenStateSnapshot(geometry)
        val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
            setPackage(targetPackage)
            putExtra(SearchManager.QUERY, cleanQuery)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val resolved = searchIntent.resolveActivity(context.packageManager)
        if (resolved == null || resolved.packageName != targetPackage) {
            return ActionResult(
                dispatched = false,
                executionMethod = ExecutionMethod.DIRECT,
                actionType = UniversalActionType.TYPE,
                detail = "$targetPackage does not expose native ACTION_SEARCH; falling back to in-app UI search.",
                errorReason = "Unresolved native ACTION_SEARCH",
                targetPackage = targetPackage,
            ) to VerificationResult(
                status = VerificationStatus.FAILED,
                summary = "$targetPackage does not expose native ACTION_SEARCH; using in-app UI.",
            )
        }

        return try {
            context.startActivity(searchIntent)
            val verification = verifyForegroundOrScreenChange(
                expectedPackage = targetPackage,
                beforeSnap = beforeSnap,
                accessibility = accessibility,
                geometry = geometry,
                timeoutMs = 1800L,
            )
            // Require strictly that foreground stayed inside the requested native app (never Chrome).
            val safeVerification = if (
                verification.observedPackage != null &&
                verification.observedPackage != targetPackage
            ) {
                VerificationResult(
                    status = VerificationStatus.FAILED,
                    summary = "Native search switched to unexpected package ${verification.observedPackage} instead of $targetPackage.",
                    observedPackage = verification.observedPackage,
                )
            } else {
                verification
            }
            ActionResult(
                dispatched = true,
                executionMethod = ExecutionMethod.DIRECT,
                actionType = UniversalActionType.TYPE,
                detail = "Dispatched native in-app search for \"$cleanQuery\" inside $targetPackage.",
                targetPackage = targetPackage,
            ) to safeVerification
        } catch (e: Exception) {
            ActionResult(
                dispatched = false,
                executionMethod = ExecutionMethod.DIRECT,
                actionType = UniversalActionType.TYPE,
                detail = "Native in-app search failed in $targetPackage: ${e.localizedMessage ?: "unknown"}",
                errorReason = e.localizedMessage ?: "startActivity failed",
                targetPackage = targetPackage,
            ) to VerificationResult(
                status = VerificationStatus.FAILED,
                summary = "Native in-app search failed in $targetPackage; falling back to in-app UI.",
            )
        }
    }

    private suspend fun verifyForegroundOrScreenChange(
        expectedPackage: String?,
        beforeSnap: ScreenUiSnapshot?,
        accessibility: LavaAccessibilityService?,
        geometry: DisplayGeometry,
        timeoutMs: Long = 1600L,
    ): VerificationResult {
        if (accessibility == null) {
            return VerificationResult(
                status = VerificationStatus.UNKNOWN,
                summary = "Intent dispatched; enable Accessibility Service to verify foreground screen state.",
            )
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastPkg: String? = null
        while (System.currentTimeMillis() < deadline) {
            delay(180L)
            val current = accessibility.captureScreenStateSnapshot(geometry)
            lastPkg = current?.activePackage
            if (!expectedPackage.isNullOrBlank()) {
                if (lastPkg == expectedPackage) {
                    val changed = beforeSnap == null || beforeSnap.activePackage != lastPkg || beforeSnap.digest != current.digest
                    if (changed) {
                        return VerificationResult(
                            status = VerificationStatus.VERIFIED,
                            summary = "Verified foreground app $expectedPackage updated.",
                            observedPackage = lastPkg,
                        )
                    }
                }
            } else if (current != null && (beforeSnap == null || current.activePackage != beforeSnap.activePackage || current.digest != beforeSnap.digest)) {
                return VerificationResult(
                    status = VerificationStatus.VERIFIED,
                    summary = "Verified foreground screen changed (${current.activePackage ?: "active window"}).",
                    observedPackage = current.activePackage,
                )
            }
        }
        return if (!expectedPackage.isNullOrBlank() && lastPkg == expectedPackage) {
            VerificationResult(
                status = VerificationStatus.VERIFIED,
                summary = "Verified foreground package is $expectedPackage.",
                observedPackage = lastPkg,
            )
        } else {
            VerificationResult(
                status = VerificationStatus.FAILED,
                summary = "Foreground state did not match expected ${expectedPackage ?: "updated screen"} (observed: ${lastPkg ?: "none"}).",
                observedPackage = lastPkg,
            )
        }
    }

    /**
     * Creates a [UniversalExecutionCoordinator] backed by LAVA's existing single services
     * (PackageManager, Accessibility, Persistent UI Memory, OpenCV, Gemini 3.8/3.1 Pro fallback,
     * CommunicationWorkflowController, NotificationListener, and GoogleWorkspaceConnector).
     */
    fun createUniversalExecutionCoordinator(
        knownAppsProvider: () -> List<InstalledAppInfo>,
        connectedServicesProvider: () -> Set<String>,
        hasContactsPermissionProvider: () -> Boolean,
        confirmationHandler: GoalConfirmationHandler,
    ): UniversalExecutionCoordinator {
        val liveNodeByTargetStamp = mutableMapOf<Long, AccessibilityNodeInfo>()
        var preActionSnapshot: ScreenUiSnapshot? = null

        val contextProvider: suspend () -> DirectRouteContext = {
            val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
            val activePkg = LavaAccessibilityService.activeService
                ?.captureScreenStateSnapshot(geometry)
                ?.activePackage
            val hasNotifReply = LavaNotificationListenerService.activeOrNull()
                ?.refreshSnapshot()
                ?.any { it.canReply } == true
            DirectRouteContext(
                installedApps = knownAppsProvider(),
                activeForegroundPackage = activePkg,
                hasNotificationReplyForRecipient = hasNotifReply,
                hasContactsPermission = hasContactsPermissionProvider(),
                connectedGoogleServices = connectedServicesProvider(),
            )
        }

        val directExecutor = object : DirectStepExecutor {
            override suspend fun executeDirect(
                goal: ExecutionGoal,
                decision: DirectRouteDecision,
            ): Pair<ActionResult, VerificationResult> {
                val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
                val accessibility = LavaAccessibilityService.activeService
                val knownApps = knownAppsProvider()
                val beforeSnap = accessibility?.captureScreenStateSnapshot(geometry)

                return when (decision.routeKind) {
                    DirectRouteKind.ANDROID_APP_LAUNCH_INTENT -> {
                        val pkg = decision.targetPackage ?: goal.targetAppPackage ?: goal.targetAppQuery.orEmpty()
                        val openRes = executeOpenApp(LavaCommand.OpenApp(pkg, goal.targetAppQuery), knownApps)
                        if (openRes.status != CommandExecutionStatus.EXECUTED) {
                            ActionResult(
                                dispatched = false,
                                executionMethod = ExecutionMethod.DIRECT,
                                actionType = UniversalActionType.OPEN_APP,
                                detail = openRes.message,
                                errorReason = openRes.message,
                                targetPackage = pkg,
                            ) to VerificationResult(VerificationStatus.FAILED, openRes.message)
                        } else {
                            val verification = verifyForegroundOrScreenChange(
                                expectedPackage = pkg,
                                beforeSnap = beforeSnap,
                                accessibility = accessibility,
                                geometry = geometry,
                                timeoutMs = 1800L,
                            )
                            ActionResult(
                                dispatched = true,
                                executionMethod = ExecutionMethod.DIRECT,
                                actionType = UniversalActionType.OPEN_APP,
                                detail = openRes.message,
                                targetPackage = pkg,
                            ) to verification
                        }
                    }

                    DirectRouteKind.ACTION_VIEW_URL, DirectRouteKind.ACTION_VIEW_SEARCH_URL -> {
                        val uri = decision.uriString.orEmpty()
                        executeOpenUrlDirect(uri, decision.targetPackage, accessibility, geometry)
                    }

                    DirectRouteKind.ANDROID_IN_APP_SEARCH_INTENT -> {
                        val pkg = decision.targetPackage ?: goal.targetAppPackage.orEmpty()
                        executeInAppSearchDirect(
                            query = goal.inputText.orEmpty(),
                            targetPackage = pkg,
                            accessibility = accessibility,
                            geometry = geometry,
                        )
                    }

                    DirectRouteKind.NOTIFICATION_PANEL_GLOBAL_ACTION -> {
                        val panelAction = goal.inputText ?: if (goal.actionType == UniversalActionType.QUICK_SETTINGS) {
                            "open_quick_settings"
                        } else {
                            "open"
                        }
                        val res = executeNotificationPanelCommand(LavaCommand.NotificationPanel(panelAction), accessibility)
                        val ok = res.status == CommandExecutionStatus.EXECUTED
                        ActionResult(
                            dispatched = ok,
                            executionMethod = ExecutionMethod.DIRECT,
                            actionType = goal.actionType,
                            detail = res.message,
                            errorReason = if (ok) null else res.message,
                        ) to VerificationResult(
                            status = if (ok) VerificationStatus.VERIFIED else VerificationStatus.FAILED,
                            summary = res.message,
                        )
                    }

                    DirectRouteKind.COMMUNICATION_WORKFLOW -> {
                        val comm = communicationController
                        if (comm == null) {
                            ActionResult(
                                dispatched = false,
                                executionMethod = ExecutionMethod.DIRECT,
                                actionType = UniversalActionType.OPEN_DEEP_LINK,
                                detail = "Communication controller unavailable.",
                                errorReason = "Unavailable",
                            ) to VerificationResult(VerificationStatus.FAILED, "Communication controller unavailable.")
                        } else {
                            val appLow = goal.targetAppQuery.orEmpty().lowercase(Locale.US)
                            val commRes = if (appLow.contains("sms") || appLow.contains("message")) {
                                comm.prepareSmsMessage(goal.recipient.orEmpty(), goal.inputText.orEmpty())
                            } else {
                                comm.prepareWhatsAppMessage(goal.recipient.orEmpty(), goal.inputText.orEmpty())
                            }
                            val verification = if (!commRes.success) {
                                VerificationResult(VerificationStatus.FAILED, commRes.message)
                            } else {
                                verifyForegroundOrScreenChange(
                                    expectedPackage = decision.targetPackage,
                                    beforeSnap = beforeSnap,
                                    accessibility = accessibility,
                                    geometry = geometry,
                                    timeoutMs = 1800L,
                                )
                            }
                            ActionResult(
                                dispatched = commRes.success,
                                executionMethod = ExecutionMethod.DIRECT,
                                actionType = UniversalActionType.OPEN_DEEP_LINK,
                                detail = commRes.message,
                                errorReason = if (commRes.success) null else commRes.message,
                                targetPackage = decision.targetPackage,
                            ) to verification
                        }
                    }

                    DirectRouteKind.NOTIFICATION_REMOTE_INPUT -> {
                        val listener = LavaNotificationListenerService.activeOrNull()
                        val (ok, detail) = listener?.sendQuickReply(null, goal.recipient, goal.inputText.orEmpty())
                            ?: (false to "Notification Listener unavailable.")
                        ActionResult(
                            dispatched = ok,
                            executionMethod = ExecutionMethod.DIRECT,
                            actionType = goal.actionType,
                            detail = detail,
                            errorReason = if (ok) null else detail,
                        ) to VerificationResult(
                            status = if (ok) VerificationStatus.VERIFIED else VerificationStatus.FAILED,
                            summary = detail,
                        )
                    }

                    else -> ActionResult(
                        dispatched = false,
                        executionMethod = ExecutionMethod.NONE,
                        actionType = goal.actionType,
                        detail = "Direct route ${decision.routeKind} unsupported.",
                        errorReason = "Unsupported",
                    ) to VerificationResult(VerificationStatus.FAILED, "Direct route unsupported.")
                }
            }
        }

        val recognizer = object : ScreenTargetRecognizer {
            override suspend fun recognizeTarget(goal: ExecutionGoal, attempt: Int): ScreenTarget? {
                val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
                val accessibility = LavaAccessibilityService.activeService
                val query = goal.targetElementQuery ?: goal.targetAppQuery ?: goal.description
                val beforeSnap = accessibility?.captureScreenStateSnapshot(geometry)
                val activePkg = beforeSnap?.activePackage.orEmpty()
                val screenContext = beforeSnap?.screenContext
                val digest = beforeSnap?.digest ?: 0
                var matchedLiveNode: AccessibilityNodeInfo? = null
                var lazyObs: KavyaObservedScreen? = null

                suspend fun ensureObs(): KavyaObservedScreen {
                    lazyObs?.let { return it }
                    return kavyaVisionEngine.observeFreshScreen(geometry, accessibility, requireFreshFrame = true)
                        .also { lazyObs = it }
                }

                val outcome = HierarchicalTargetRecognizer.resolve(
                    tryLevel1Accessibility = {
                        if (accessibility == null) return@resolve null
                        val l1 = accessibility.findDirectTargetNode(query, geometry, expectedRole = goal.targetRole)
                        when (l1.status) {
                            AccessibilityLookupStatus.UNIQUE_VERIFIED -> {
                                matchedLiveNode = l1.matchedNode
                                HierarchicalRecognitionOutcome(
                                    verified = true,
                                    resolvedLevel = RecognitionLevel.LEVEL_1_ACCESSIBILITY,
                                    pixelX = l1.pixelX,
                                    pixelY = l1.pixelY,
                                    bounds = l1.bounds,
                                    matchedLabel = l1.matchedNodeLabel,
                                    viewIdResourceName = l1.viewIdResourceName,
                                    className = l1.className,
                                    hintText = l1.hintText,
                                    semanticRole = l1.semanticRole,
                                    isSearchControl = l1.isSearchControl,
                                    canPerformNativeClick = l1.canPerformNativeClick,
                                    confidence = (l1.score / 150f).coerceIn(0.75f, 1.0f),
                                    reason = l1.reason,
                                )
                            }
                            AccessibilityLookupStatus.AMBIGUOUS -> HierarchicalRecognitionOutcome(
                                verified = false,
                                resolvedLevel = RecognitionLevel.NONE,
                                isAmbiguous = true,
                                semanticRole = l1.semanticRole,
                                reason = l1.reason,
                            )
                            AccessibilityLookupStatus.NOT_FOUND -> HierarchicalRecognitionOutcome(
                                verified = false,
                                resolvedLevel = RecognitionLevel.NONE,
                                reason = l1.reason,
                            )
                        }
                    },
                    tryLevel2UiMemory = {
                        if (accessibility == null || memoryStore == null || activePkg.isBlank()) return@resolve null
                        val ranked = withContext(Dispatchers.IO) {
                            runCatching {
                                memoryStore.findRankedSelectorsForTarget(
                                    appPackage = activePkg,
                                    targetQuery = query,
                                    screenContext = screenContext,
                                    isSearchIntent = goal.targetRole == SemanticUiRole.SEARCH_INPUT || AccessibilityUiMatcher.isSearchTargetQuery(query),
                                    includeStale = false,
                                )
                            }.getOrDefault(emptyList())
                        }
                        if (ranked.isEmpty()) return@resolve null
                        val l2 = accessibility.revalidateLearnedSelectorsLive(
                            targetQuery = query,
                            screenContext = screenContext,
                            learnedSelectors = ranked,
                            geometry = geometry,
                            expectedRole = goal.targetRole,
                        )
                        when (l2.status) {
                            AccessibilityLookupStatus.UNIQUE_VERIFIED -> {
                                matchedLiveNode = l2.matchedNode
                                HierarchicalRecognitionOutcome(
                                    verified = true,
                                    resolvedLevel = RecognitionLevel.LEVEL_2_UI_MEMORY,
                                    pixelX = l2.pixelX,
                                    pixelY = l2.pixelY,
                                    bounds = l2.bounds,
                                    matchedLabel = l2.matchedNodeLabel,
                                    viewIdResourceName = l2.viewIdResourceName,
                                    className = l2.className,
                                    hintText = l2.hintText,
                                    semanticRole = l2.semanticRole,
                                    isSearchControl = l2.isSearchControl,
                                    canPerformNativeClick = l2.canPerformNativeClick,
                                    matchedSelectorId = l2.matchedSelectorId,
                                    staleSelectorIds = l2.staleSelectorIds,
                                    confidence = 0.94f,
                                    reason = l2.reason,
                                )
                            }
                            AccessibilityLookupStatus.AMBIGUOUS -> HierarchicalRecognitionOutcome(
                                verified = false,
                                resolvedLevel = RecognitionLevel.NONE,
                                isAmbiguous = true,
                                matchedSelectorId = l2.matchedSelectorId,
                                staleSelectorIds = l2.staleSelectorIds,
                                reason = l2.reason,
                            )
                            AccessibilityLookupStatus.NOT_FOUND -> HierarchicalRecognitionOutcome(
                                verified = false,
                                resolvedLevel = RecognitionLevel.NONE,
                                staleSelectorIds = l2.staleSelectorIds,
                                reason = l2.reason,
                            )
                        }
                    },
                    tryLevel3LocalOpenCv = {
                        if (memoryStore == null || activePkg.isBlank()) return@resolve null
                        val visualCandidates = withContext(Dispatchers.IO) {
                            runCatching {
                                memoryStore.findRankedSelectorsForTarget(
                                    appPackage = activePkg,
                                    targetQuery = query,
                                    screenContext = screenContext,
                                    isSearchIntent = goal.targetRole == SemanticUiRole.SEARCH_INPUT,
                                    includeStale = true,
                                ).filter { !it.visualRefFileId.isNullOrBlank() }
                            }.getOrDefault(emptyList())
                        }.take(3)
                        if (visualCandidates.isEmpty()) return@resolve null
                        val obs = ensureObs()
                        val frame = obs.frame ?: return@resolve null
                        for (sel in visualCandidates) {
                            val refFile = memoryStore.getVisualReferenceFile(sel.visualRefFileId) ?: continue
                            val match = withContext(Dispatchers.Default) {
                                OpenCvUiMatcher.matchLearnedVisualTarget(
                                    screenBitmap = frame.bitmap,
                                    referenceFile = refFile,
                                    selector = sel,
                                    foregroundPackage = obs.foregroundPackage.ifBlank { activePkg },
                                    geometry = geometry,
                                )
                            }
                            if (match.isAmbiguous) {
                                return@resolve HierarchicalRecognitionOutcome(
                                    verified = false,
                                    resolvedLevel = RecognitionLevel.NONE,
                                    isAmbiguous = true,
                                    matchedSelectorId = sel.id,
                                    reason = match.reason,
                                )
                            }
                            if (match.verified && match.bounds != null) {
                                return@resolve HierarchicalRecognitionOutcome(
                                    verified = true,
                                    resolvedLevel = RecognitionLevel.LEVEL_3_LOCAL_OPENCV,
                                    pixelX = match.centerX,
                                    pixelY = match.centerY,
                                    bounds = match.bounds,
                                    matchedLabel = sel.label ?: sel.targetQuery,
                                    viewIdResourceName = sel.viewIdResourceName,
                                    className = sel.className,
                                    semanticRole = goal.targetRole,
                                    matchedSelectorId = sel.id,
                                    confidence = match.confidence,
                                    reason = match.reason,
                                )
                            }
                        }
                        null
                    },
                    tryLevel4GeminiFallback = { localFailureContext ->
                        val obs = ensureObs()
                        if (obs.frame == null) {
                            return@resolve HierarchicalRecognitionOutcome(
                                verified = false,
                                resolvedLevel = RecognitionLevel.NONE,
                                reason = "Screen frame unavailable for visual fallback.",
                            )
                        }
                        val (understanding, action) = kavyaVisionEngine.analyzeFreshScreenForGoal(
                            observation = obs,
                            userGoal = "${goal.description} (expected role: ${goal.targetRole})",
                            localFailureContext = localFailureContext,
                        )
                        val normPt = action?.resolveNormalizedPoint()
                        if (action == null || !understanding.targetFound || normPt == null) {
                            HierarchicalRecognitionOutcome(
                                verified = false,
                                resolvedLevel = RecognitionLevel.NONE,
                                reason = understanding.description,
                            )
                        } else {
                            val scaled = PrecisionCoordinateMapper.mapNormalizedPoint(normPt.x, normPt.y, geometry)
                            if (scaled == null) {
                                HierarchicalRecognitionOutcome(
                                    verified = false,
                                    resolvedLevel = RecognitionLevel.NONE,
                                    reason = "Visual fallback returned out-of-range coordinates.",
                                )
                            } else {
                                HierarchicalRecognitionOutcome(
                                    verified = true,
                                    resolvedLevel = RecognitionLevel.LEVEL_4_GEMINI_FALLBACK,
                                    pixelX = scaled.pixelX,
                                    pixelY = scaled.pixelY,
                                    matchedLabel = action.target,
                                    semanticRole = action.semanticRole,
                                    confidence = action.confidence,
                                    reason = understanding.description,
                                    geminiAction = action,
                                )
                            }
                        }
                    },
                )

                val stamp = System.currentTimeMillis()
                liveNodeByTargetStamp.clear()
                if (matchedLiveNode != null) {
                    liveNodeByTargetStamp[stamp] = matchedLiveNode!!
                }

                if (outcome.isAmbiguous) {
                    return ScreenTarget(
                        semanticRole = outcome.semanticRole,
                        textOrLabel = outcome.matchedLabel,
                        packageContext = activePkg,
                        recognitionMethod = outcome.resolvedLevel,
                        confidence = outcome.confidence,
                        isValidated = false,
                        isAmbiguous = true,
                        capturedAtMs = stamp,
                        screenDigest = digest,
                        reason = outcome.reason,
                    )
                }

                if (!outcome.verified) return null

                return ScreenTarget(
                    semanticRole = outcome.semanticRole,
                    textOrLabel = outcome.matchedLabel,
                    resourceId = outcome.viewIdResourceName,
                    packageContext = activePkg,
                    bounds = outcome.bounds,
                    pixelX = outcome.pixelX,
                    pixelY = outcome.pixelY,
                    recognitionMethod = outcome.resolvedLevel,
                    confidence = outcome.confidence,
                    isValidated = true,
                    isAmbiguous = false,
                    capturedAtMs = stamp,
                    screenDigest = digest,
                    canPerformNativeClick = outcome.canPerformNativeClick,
                    matchedSelectorId = outcome.matchedSelectorId,
                    reason = outcome.reason,
                )
            }
        }

        val uiExecutor = object : UiStepActionExecutor {
            override suspend fun executeUiAction(request: ActionRequest, goal: ExecutionGoal): ActionResult {
                val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
                val accessibility = LavaAccessibilityService.activeService
                    ?: return ActionResult(
                        dispatched = false,
                        executionMethod = ExecutionMethod.UI_AUTOMATION,
                        actionType = request.actionType,
                        detail = "Enable LAVA Accessibility Service for UI automation.",
                        requiresManualStep = true,
                        errorReason = "Accessibility inactive",
                    )

                preActionSnapshot = accessibility.captureScreenStateSnapshot(geometry)
                val liveNode = request.target?.let { liveNodeByTargetStamp[it.capturedAtMs] }

                return when (request.actionType) {
                    UniversalActionType.CLICK, UniversalActionType.SELECT_ITEM -> {
                        val t = request.target ?: return ActionResult(
                            dispatched = false,
                            executionMethod = ExecutionMethod.UI_AUTOMATION,
                            actionType = request.actionType,
                            detail = "No validated target for CLICK.",
                            errorReason = "Missing target",
                        )
                        val ok = (t.canPerformNativeClick && accessibility.performNativeClick(liveNode)) ||
                            (t.pixelX >= 0 && t.pixelY >= 0 && accessibility.performTap(t.pixelX.toFloat(), t.pixelY.toFloat()))
                        ActionResult(
                            dispatched = ok,
                            executionMethod = ExecutionMethod.UI_AUTOMATION,
                            actionType = request.actionType,
                            detail = if (ok) "Clicked \"${t.textOrLabel ?: request.targetQuery.orEmpty()}\"." else "Click dispatch failed.",
                            errorReason = if (ok) null else "Click dispatch failed",
                        )
                    }

                    UniversalActionType.LONG_PRESS -> {
                        val t = request.target
                        val ok = if (t != null && t.pixelX >= 0 && t.pixelY >= 0) {
                            accessibility.performNativeLongClick(liveNode) ||
                                accessibility.performTap(t.pixelX.toFloat(), t.pixelY.toFloat(), 650L)
                        } else {
                            false
                        }
                        ActionResult(
                            dispatched = ok,
                            executionMethod = ExecutionMethod.UI_AUTOMATION,
                            actionType = UniversalActionType.LONG_PRESS,
                            detail = if (ok) "Long-pressed target." else "Long-press dispatch failed.",
                            errorReason = if (ok) null else "Long-press failed",
                        )
                    }

                    UniversalActionType.TYPE -> {
                        val t = request.target
                        val ok = accessibility.performSafeTypeIntoTarget(
                            text = request.inputText.orEmpty(),
                            expectedRole = request.targetRole,
                            targetNode = liveNode,
                            targetX = t?.pixelX ?: -1,
                            targetY = t?.pixelY ?: -1,
                        )
                        ActionResult(
                            dispatched = ok,
                            executionMethod = ExecutionMethod.UI_AUTOMATION,
                            actionType = UniversalActionType.TYPE,
                            detail = if (ok) "Typed \"${request.inputText.orEmpty().take(40)}\" into ${request.targetRole}." else "Could not type into compatible ${request.targetRole} field.",
                            errorReason = if (ok) null else "No compatible input target",
                        )
                    }

                    UniversalActionType.SUBMIT -> {
                        val ok = accessibility.performSubmitAction(liveNode, geometry)
                        ActionResult(
                            dispatched = ok,
                            executionMethod = ExecutionMethod.UI_AUTOMATION,
                            actionType = UniversalActionType.SUBMIT,
                            detail = if (ok) "Dispatched SUBMIT action." else "SUBMIT action failed.",
                            errorReason = if (ok) null else "SUBMIT failed",
                        )
                    }

                    UniversalActionType.SCROLL -> {
                        val dir = goal.scrollDirection ?: ScrollDirection.DOWN
                        val scrollRes = executeAdaptiveScroll(LavaCommand.Scroll(dir, 520), geometry, accessibility)
                        val ok = scrollRes.status == CommandExecutionStatus.EXECUTED
                        ActionResult(
                            dispatched = ok,
                            executionMethod = ExecutionMethod.UI_AUTOMATION,
                            actionType = UniversalActionType.SCROLL,
                            detail = scrollRes.message,
                            errorReason = if (ok) null else scrollRes.message,
                        )
                    }

                    UniversalActionType.BACK -> {
                        val ok = accessibility.performSystemBack()
                        ActionResult(
                            dispatched = ok,
                            executionMethod = ExecutionMethod.UI_AUTOMATION,
                            actionType = UniversalActionType.BACK,
                            detail = if (ok) "Performed system BACK." else "System BACK failed.",
                            errorReason = if (ok) null else "BACK failed",
                        )
                    }

                    else -> ActionResult(
                        dispatched = false,
                        executionMethod = ExecutionMethod.UI_AUTOMATION,
                        actionType = request.actionType,
                        detail = "Unsupported UI action ${request.actionType}.",
                        errorReason = "Unsupported UI action",
                    )
                }
            }
        }

        val verifier = object : StepVerificationEngine {
            override suspend fun verify(
                goal: ExecutionGoal,
                actionResult: ActionResult,
                target: ScreenTarget?,
            ): VerificationResult {
                if (!actionResult.dispatched) {
                    return VerificationResult(
                        status = VerificationStatus.FAILED,
                        summary = actionResult.errorReason ?: actionResult.detail,
                    )
                }
                val geometry = PrecisionCoordinateMapper.currentDisplayGeometry(context)
                val accessibility = LavaAccessibilityService.activeService
                    ?: return VerificationResult(
                        status = VerificationStatus.UNKNOWN,
                        summary = "Accessibility unavailable to verify post-action state.",
                    )

                return when (goal.actionType) {
                    UniversalActionType.TYPE -> {
                        delay(160L)
                        val expected = goal.inputText.orEmpty()
                        val visible = accessibility.verifyTextVisibleOnScreen(expected, geometry)
                        val observed = accessibility.readFocusedInputText()
                        if (visible) {
                            VerificationResult(
                                status = VerificationStatus.VERIFIED,
                                summary = "Verified text \"${expected.take(36)}\" is present in target input.",
                                observedText = observed,
                            )
                        } else {
                            VerificationResult(
                                status = VerificationStatus.FAILED,
                                summary = "Typed text \"${expected.take(36)}\" was NOT observed in target input.",
                                observedText = observed,
                            )
                        }
                    }

                    UniversalActionType.SCROLL -> {
                        // executeAdaptiveScroll already performed before/after Accessibility movement verification.
                        VerificationResult(
                            status = VerificationStatus.VERIFIED,
                            summary = actionResult.detail,
                        )
                    }

                    else -> {
                        val changed = kavyaVisionEngine.waitUntilScreenChanges(
                            previousSnapshot = preActionSnapshot,
                            accessibility = accessibility,
                            geometry = geometry,
                            timeoutMs = 1100L,
                            pollIntervalMs = 160L,
                        )
                        val currentSnap = accessibility.captureScreenStateSnapshot(geometry)
                        if (changed) {
                            VerificationResult(
                                status = VerificationStatus.VERIFIED,
                                summary = "Verified post-action UI transition (${currentSnap?.activePackage ?: "active screen"}).",
                                observedPackage = currentSnap?.activePackage,
                            )
                        } else {
                            VerificationResult(
                                status = VerificationStatus.FAILED,
                                summary = "No measurable UI change detected after ${goal.actionType.name}.",
                                observedPackage = currentSnap?.activePackage,
                            )
                        }
                    }
                }
            }
        }

        val memoryRecorder = object : ExecutionMemoryRecorder {
            override suspend fun onGoalVerified(
                goal: ExecutionGoal,
                method: ExecutionMethod,
                target: ScreenTarget?,
                verification: VerificationResult,
            ) {
                val store = memoryStore ?: return
                val pkg = verification.observedPackage ?: target?.packageContext ?: goal.targetAppPackage.orEmpty()
                withContext(Dispatchers.IO) {
                    runCatching {
                        store.recordVerifiedActionOutcome(
                            appPackage = pkg,
                            screenContext = goal.expectedScreenState,
                            goalDescription = goal.description,
                            executionMethod = method.name,
                            recognitionMethod = (target?.recognitionMethod ?: RecognitionLevel.NONE).name,
                            verificationSummary = verification.summary,
                            sessionId = sessionIdProvider(),
                        )
                    }
                }
            }

            override suspend fun onGoalFailed(
                goal: ExecutionGoal,
                method: ExecutionMethod,
                target: ScreenTarget?,
                reason: String,
            ) {
                val store = memoryStore ?: return
                val pkg = target?.packageContext ?: goal.targetAppPackage
                withContext(Dispatchers.IO) {
                    runCatching {
                        store.recordExecutionFailure(
                            appPackage = pkg,
                            screenContext = goal.expectedScreenState,
                            goalDescription = goal.description,
                            executionMethod = method.name,
                            reason = reason,
                            sessionId = sessionIdProvider(),
                        )
                    }
                }
            }

            override suspend fun onCheckpointUpdated(
                snapshot: ExecutionProgressSnapshot,
                goals: List<ExecutionGoal>,
            ) {
                val store = memoryStore ?: return
                withContext(Dispatchers.IO) {
                    runCatching {
                        store.saveExecutionCheckpoint(
                            taskCommand = snapshot.taskCommand,
                            checkpointSummary = "${snapshot.currentGoalTitle} (${snapshot.completedGoals.size}/${goals.size}) [${snapshot.verificationStatus}]",
                            sessionId = sessionIdProvider(),
                        )
                        if (!snapshot.isActive && !snapshot.isBlockedWaitingUser && snapshot.completedGoals.isNotEmpty()) {
                            store.saveVerifiedWorkflow(
                                appPackage = goals.firstOrNull { !it.targetAppPackage.isNullOrBlank() }?.targetAppPackage,
                                commandSummary = snapshot.taskCommand,
                                verifiedGoalDescriptions = snapshot.completedGoals,
                                sessionId = sessionIdProvider(),
                            )
                        }
                    }
                }
            }
        }

        return UniversalExecutionCoordinator(
            contextProvider = contextProvider,
            directExecutor = directExecutor,
            recognizer = recognizer,
            uiExecutor = uiExecutor,
            verifier = verifier,
            confirmationHandler = confirmationHandler,
            memoryRecorder = memoryRecorder,
        )
    }
}
