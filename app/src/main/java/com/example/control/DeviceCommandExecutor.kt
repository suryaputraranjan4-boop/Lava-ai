package com.example.control

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import com.example.connectors.GoogleWorkspaceConnector
import com.example.data.LavaMemoryStore
import com.example.files.LavaFileManager
import com.example.model.CommandExecutionResult
import com.example.model.CommandExecutionStatus
import com.example.model.InstalledAppInfo
import com.example.model.LavaCommand
import com.example.model.ScreenOverlayTarget
import com.example.model.ScrollDirection
import com.example.notifications.LavaNotificationListenerService
import com.example.screen.DisplayGeometry
import com.example.screen.KavyaVisionInteractionEngine
import com.example.screen.KavyaVisualAction
import com.example.screen.KavyaVisualActionType
import com.example.screen.PrecisionCoordinateMapper
import com.example.screen.ScreenCaptureManager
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

    companion object {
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
     * Executes Kavya's live fresh-screen visual interaction pipeline:
     * 1. Obtains a verified fresh frame + live Accessibility hierarchy summary.
     * 2. Passes Lava's existing Learning UI selectors for the current app strictly as hints.
     * 3. Calls Kavya Gemini Vision Analyzer for a structured 0.0..1.0 action.
     * 4. Rejects missing targets / invalid coordinates without guessing.
     * 5. Executes the mapped action through the unified Accessibility / Touch pipeline and verifies outcome.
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

        val observation = kavyaVisionEngine.observeFreshScreen(
            geometry = geometry,
            accessibility = accessibility,
            requireFreshFrame = true,
        )

        if (observation.frame == null) {
            return CommandExecutionResult(
                commandName = "VISUAL_INTERACT",
                status = CommandExecutionStatus.FAILED,
                message = "No live screen frame available for visual interaction. Enable Screen Sharing first.",
            )
        }

        val learnedHints = if (observation.foregroundPackage != "unknown" && memoryStore != null) {
            withContext(Dispatchers.IO) {
                runCatching { memoryStore.getLearnedSelectorsForApp(observation.foregroundPackage, limit = 8) }
                    .getOrDefault(emptyList())
            }.joinToString("\n") { sel ->
                "• ${sel.targetQuery} (hint ~${String.format(Locale.US, "%.2f,%.2f", sel.normCenterX, sel.normCenterY)})"
            }
        } else {
            ""
        }

        val (understanding, visualAction) = kavyaVisionEngine.analyzeFreshScreenForGoal(
            observation = observation,
            userGoal = cleanGoal,
            learnedHintsSummary = learnedHints,
        )

        if (visualAction == null || !understanding.targetFound) {
            return CommandExecutionResult(
                commandName = "VISUAL_INTERACT",
                status = CommandExecutionStatus.FAILED,
                message = "Target not confidently visible on current screen (${understanding.description}).",
            )
        }

        // Guard against app switching mid-analysis: if foreground app changed before execution, abort safely.
        val currentPkgNow = accessibility?.captureScreenStateSnapshot(geometry)?.activePackage
        if (observation.foregroundPackage != "unknown" &&
            !currentPkgNow.isNullOrBlank() &&
            currentPkgNow != observation.foregroundPackage
        ) {
            return CommandExecutionResult(
                commandName = "VISUAL_INTERACT",
                status = CommandExecutionStatus.FAILED,
                message = "Foreground app switched during visual analysis ($currentPkgNow != ${observation.foregroundPackage}); aborted safely to avoid mis-tap.",
            )
        }

        return dispatchKavyaVisualAction(visualAction, understanding.description, knownApps)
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

        // Clean up stale learned selectors that failed live Accessibility revalidation.
        if (refined.staleSelectorIds.isNotEmpty() && memoryStore != null) {
            withContext(Dispatchers.IO) {
                refined.staleSelectorIds.forEach { staleId ->
                    runCatching { memoryStore.removeStaleSelector(staleId) }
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
        if (pkg != null && queryKey != null && (refined.viewIdResourceName != null || refined.matchedNodeLabel != null || refined.isSearchControl)) {
            if (uiChanged || usedNativeAction) {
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
}
