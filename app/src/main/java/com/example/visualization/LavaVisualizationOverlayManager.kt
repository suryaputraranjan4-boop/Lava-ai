package com.example.visualization

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import com.example.execution.StepExecutionOverlayState
import com.example.screen.PixelBounds
import com.example.screen.PrecisionCoordinateMapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val TAG = "LavaVisualOverlayMgr"

/**
 * Manages Lava's real Android `TYPE_APPLICATION_OVERLAY` multi-window visualization stack directly
 * above whatever app the user currently has open, with smooth fade/scale window transitions and
 * ValueAnimator bounds morphing.
 */
class LavaVisualizationOverlayManager(
    private val appContext: Context,
    private val onRequestExplainScreen: () -> Unit,
    private val onRequestTapGuide: () -> Unit,
    private val onBeatNarrationChanged: (beat: VisualBeat, plan: VisualExplanationPlan) -> Unit,
    private val onPauseVoiceRequested: () -> Unit,
    private val onOverlayClosed: () -> Unit,
    private val onStopStepsRequested: () -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val windowManager: WindowManager by lazy {
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    private val _state = MutableStateFlow(VisualizationSessionState())
    val state: StateFlow<VisualizationSessionState> = _state.asStateFlow()

    private var inkView: JarvisInkCanvasView? = null
    private var dockView: LavaFloatingDockView? = null
    private var dockParams: WindowManager.LayoutParams? = null
    private var viewport3DView: Lava3DViewportView? = null
    private var viewport3DParams: WindowManager.LayoutParams? = null
    private var panelView: LavaFloatingPanelView? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var stepsView: LavaExecutionStepsOverlayView? = null
    private var stepsParams: WindowManager.LayoutParams? = null

    private var dockResizeAnimator: ValueAnimator? = null
    private var viewport3DResizeAnimator: ValueAnimator? = null
    private var panelResizeAnimator: ValueAnimator? = null
    private var stepsResizeAnimator: ValueAnimator? = null

    private val enterInterpolator = DecelerateInterpolator(1.8f)
    private val exitInterpolator = AccelerateInterpolator(1.5f)
    private val morphInterpolator = PathInterpolator(0.4f, 0.0f, 0.2f, 1.0f)

    private var playbackJob: Job? = null
    private var is3DExpanded = false
    private var isPanelExpanded = false
    private var isStepsExpanded = false
    private var is3DDismissed = false
    private var isPanelDismissed = false
    private var latestStepsState: StepExecutionOverlayState = StepExecutionOverlayState()
    private var displayedPanels: List<FloatingPanelSpec> = emptyList()
    private var displayedPanelIdx: Int = 0
    private var isAssistantSpeaking = false

    fun hasOverlayPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(appContext)
        } else {
            true
        }
    }

    fun showFloatingDock(): Boolean {
        if (!hasOverlayPermission()) {
            _state.update {
                it.copy(
                    presentation = OverlayPresentationState.HIDDEN,
                    errorMessage = "Grant 'Display over other apps' permission to show LAVA's live visual overlay.",
                )
            }
            return false
        }
        runOnMain {
            ensureInkCanvasAttached()
            ensureDockAttached(minimized = false)
            ensureSideStepsAttached(expanded = isStepsExpanded)
            _state.update { current ->
                val nextPres = if (current.presentation == OverlayPresentationState.HIDDEN ||
                    current.presentation == OverlayPresentationState.MINIMIZED
                ) {
                    if (current.activePlan != null) OverlayPresentationState.ACTIVE_EXPLAINING
                    else OverlayPresentationState.FLOATING_DOCK_READY
                } else {
                    current.presentation
                }
                current.copy(presentation = nextPres, errorMessage = null)
            }
            dockView?.setPresentation(_state.value.presentation)
        }
        return true
    }

    /**
     * Streams live step-by-step execution progress into the side-edge floating popup over other apps.
     * Shows the compact side popup automatically whenever overlay permission is granted so the user
     * can tap it at any time to inspect live steps without cluttering Home UI or the drawer.
     */
    fun updateExecutionSteps(
        stepsState: StepExecutionOverlayState,
        autoAttachSideTab: Boolean = true,
    ) {
        latestStepsState = stepsState
        if (!hasOverlayPermission()) return
        runOnMain {
            if (autoAttachSideTab && stepsView == null) {
                ensureSideStepsAttached(expanded = false)
            }
            stepsView?.updateState(stepsState)
            // If already expanded, smoothly resize height as dynamic steps grow
            if (isStepsExpanded && stepsView != null && stepsParams != null) {
                morphSideStepsWindow(expanded = true)
            }
        }
    }

    fun showSideStepsPopup(expanded: Boolean = false): Boolean {
        if (!hasOverlayPermission()) return false
        runOnMain {
            isStepsExpanded = expanded
            ensureSideStepsAttached(expanded = expanded)
            stepsView?.updateState(latestStepsState)
        }
        return true
    }

    fun setAnalyzing(mode: VisualizationMode, statusText: String = "Understanding visible screen…") {
        if (!hasOverlayPermission()) return
        playbackJob?.cancel()
        runOnMain {
            ensureInkCanvasAttached()
            ensureDockAttached(minimized = false)
            inkView?.clearAllMarks()
            inkView?.setCaption(
                topic = if (mode == VisualizationMode.TAP_GUIDE) "Tap Guide" else "Analyzing",
                caption = statusText,
            )
            _state.update {
                it.copy(
                    presentation = OverlayPresentationState.ANALYZING,
                    mode = mode,
                    statusMessage = statusText,
                    errorMessage = null,
                )
            }
            dockView?.setPresentation(OverlayPresentationState.ANALYZING)
        }
    }

    fun showError(message: String) {
        runOnMain {
            _state.update {
                it.copy(
                    presentation = if (dockView != null) OverlayPresentationState.FLOATING_DOCK_READY else OverlayPresentationState.HIDDEN,
                    errorMessage = message,
                    statusMessage = message,
                )
            }
            inkView?.setCaption("LAVA", message)
            dockView?.setPresentation(_state.value.presentation)
        }
    }

    fun presentPlan(plan: VisualExplanationPlan) {
        if (!hasOverlayPermission()) return
        playbackJob?.cancel()
        is3DDismissed = false
        isPanelDismissed = false
        is3DExpanded = false
        isPanelExpanded = false
        displayedPanels = emptyList()
        displayedPanelIdx = 0

        runOnMain {
            ensureInkCanvasAttached()
            ensureDockAttached(minimized = false)
            inkView?.clearAllMarks()
            inkView?.setPaused(false)

            val geom = PrecisionCoordinateMapper.currentDisplayGeometry(appContext)
            val density = appContext.resources.displayMetrics.density
            val layout = OverlayLayoutSolver.solve(
                screenWidthPx = geom.widthPx,
                screenHeightPx = geom.heightPx,
                density = density,
                subjectBounds = plan.subjectBounds,
                has3DScene = plan.scene3d != null && plan.scene3d.parts.isNotEmpty(),
                is3DExpanded = is3DExpanded,
                isPanelExpanded = isPanelExpanded,
            )

            if (plan.scene3d != null && plan.scene3d.parts.isNotEmpty()) {
                attachOrUpdate3DViewport(plan.scene3d, layout.viewport3DPlacement)
            } else {
                detach3DViewport(animated = true)
            }

            detachPanelWindow(animated = true)

            _state.update {
                it.copy(
                    presentation = OverlayPresentationState.ACTIVE_EXPLAINING,
                    mode = plan.mode,
                    activePlan = plan,
                    currentBeatIndex = 0,
                    currentCaption = plan.summary,
                    activeHighlightPartId = plan.beats.firstOrNull()?.highlightPartId,
                    errorMessage = null,
                    statusMessage = "Explaining ${plan.topic}",
                )
            }
            dockView?.setPresentation(OverlayPresentationState.ACTIVE_EXPLAINING)
            startBeatPlaybackLoop(plan, startIndex = 0)
        }
    }

    /**
     * Draws a crisp non-destructive circular visual highlight ring around an identified on-screen
     * element WITHOUT dispatching any tap or click gesture.
     */
    fun showCircleHighlightOverlay(
        targetLabel: String,
        bounds: PixelBounds?,
        centerX: Int,
        centerY: Int,
        widthPx: Int,
        heightPx: Int,
    ): Boolean {
        if (!hasOverlayPermission()) return false
        val safeW = widthPx.coerceAtLeast(1).toFloat()
        val safeH = heightPx.coerceAtLeast(1).toFloat()
        val normBounds = if (bounds != null && bounds.width > 4 && bounds.height > 4) {
            val padX = (bounds.width * 0.08f).coerceAtLeast(8f)
            val padY = (bounds.height * 0.08f).coerceAtLeast(8f)
            NormRect(
                left = ((bounds.left - padX) / safeW).coerceIn(0.01f, 0.96f),
                top = ((bounds.top - padY) / safeH).coerceIn(0.01f, 0.96f),
                right = ((bounds.right + padX) / safeW).coerceIn(0.04f, 0.99f),
                bottom = ((bounds.bottom + padY) / safeH).coerceIn(0.04f, 0.99f),
            ).clamped()
        } else {
            val cx = (centerX.toFloat() / safeW).coerceIn(0.05f, 0.95f)
            val cy = (centerY.toFloat() / safeH).coerceIn(0.05f, 0.95f)
            NormRect(cx - 0.05f, cy - 0.035f, cx + 0.05f, cy + 0.035f).clamped()
        }

        val cleanLabel = targetLabel.trim().ifBlank { "Target" }
        val plan = VisualExplanationPlan(
            id = "circle_${System.currentTimeMillis()}",
            topic = cleanLabel,
            summary = "Highlighted \"$cleanLabel\"",
            mode = VisualizationMode.TAP_GUIDE,
            subjectBounds = normBounds,
            scene3d = null,
            beats = listOf(
                VisualBeat(
                    id = "circle_beat_0",
                    index = 0,
                    narration = "Highlighted \"$cleanLabel\" visually (no tap performed).",
                    durationMs = 4500L,
                    awaitUserTap = false,
                    marks = listOf(
                        ScreenMark(
                            id = "circle_mark_0",
                            kind = ScreenMarkKind.RING,
                            to = NormPoint(normBounds.centerX, normBounds.centerY).clamped(),
                            bounds = normBounds,
                            label = cleanLabel,
                            tone = LavaVisualTone.MOLTEN_ORANGE,
                        )
                    ),
                )
            ),
        )
        presentPlan(plan)
        return true
    }

    fun notifyVoiceSpeakingChanged(speaking: Boolean) {
        isAssistantSpeaking = speaking
    }

    fun onVoiceBargeInInterrupted() {
        val current = _state.value
        if (current.presentation == OverlayPresentationState.ACTIVE_EXPLAINING) {
            pauseVisualization()
        }
    }

    fun togglePauseResume() {
        when (_state.value.presentation) {
            OverlayPresentationState.ACTIVE_EXPLAINING -> {
                onPauseVoiceRequested()
                pauseVisualization()
            }
            OverlayPresentationState.PAUSED -> resumeVisualization()
            else -> Unit
        }
    }

    fun pauseVisualization() {
        playbackJob?.cancel()
        runOnMain {
            inkView?.setPaused(true)
            viewport3DView?.setPaused(true)
            _state.update {
                if (it.activePlan != null) it.copy(presentation = OverlayPresentationState.PAUSED) else it
            }
            dockView?.setPresentation(_state.value.presentation)
        }
    }

    fun resumeVisualization() {
        val plan = _state.value.activePlan ?: return
        val resumeIndex = _state.value.currentBeatIndex.coerceIn(0, plan.beats.lastIndex)
        runOnMain {
            inkView?.setPaused(false)
            viewport3DView?.setPaused(false)
            _state.update { it.copy(presentation = OverlayPresentationState.ACTIVE_EXPLAINING) }
            dockView?.setPresentation(OverlayPresentationState.ACTIVE_EXPLAINING)
            startBeatPlaybackLoop(plan, startIndex = resumeIndex)
        }
    }

    fun toggleMinimize() {
        if (_state.value.presentation == OverlayPresentationState.MINIMIZED) {
            restoreFromMinimized()
        } else {
            minimizeOverlay()
        }
    }

    fun minimizeOverlay() {
        playbackJob?.cancel()
        runOnMain {
            detachInkCanvas(animated = true)
            detach3DViewport(animated = true)
            detachPanelWindow(animated = true)
            ensureDockAttached(minimized = true)
            _state.update { it.copy(presentation = OverlayPresentationState.MINIMIZED) }
            dockView?.setPresentation(OverlayPresentationState.MINIMIZED)
        }
    }

    fun restoreFromMinimized() {
        if (!hasOverlayPermission()) return
        val plan = _state.value.activePlan
        runOnMain {
            ensureInkCanvasAttached()
            ensureDockAttached(minimized = false)
            if (plan != null) {
                val geom = PrecisionCoordinateMapper.currentDisplayGeometry(appContext)
                val density = appContext.resources.displayMetrics.density
                val layout = OverlayLayoutSolver.solve(
                    screenWidthPx = geom.widthPx,
                    screenHeightPx = geom.heightPx,
                    density = density,
                    subjectBounds = plan.subjectBounds,
                    has3DScene = plan.scene3d != null && !is3DDismissed,
                    is3DExpanded = is3DExpanded,
                    isPanelExpanded = isPanelExpanded,
                )
                if (plan.scene3d != null && !is3DDismissed) {
                    attachOrUpdate3DViewport(plan.scene3d, layout.viewport3DPlacement)
                }
                if (displayedPanels.isNotEmpty() && !isPanelDismissed) {
                    val idx = displayedPanelIdx.coerceIn(0, displayedPanels.lastIndex)
                    attachOrUpdatePanelWindow(displayedPanels[idx], idx, displayedPanels.size, layout.panelPlacement)
                }
                val beat = plan.beats.getOrNull(_state.value.currentBeatIndex)
                if (beat != null) {
                    inkView?.setCaption(plan.topic, beat.narration)
                    inkView?.playBeatMarks(beat.marks, clearPreviousMarks = true)
                }
                _state.update { it.copy(presentation = OverlayPresentationState.ACTIVE_EXPLAINING) }
            } else {
                _state.update { it.copy(presentation = OverlayPresentationState.FLOATING_DOCK_READY) }
            }
            dockView?.setPresentation(_state.value.presentation)
        }
    }

    fun closeOverlay() {
        playbackJob?.cancel()
        playbackJob = null
        runOnMain {
            detachInkCanvas(animated = true)
            detach3DViewport(animated = true)
            detachPanelWindow(animated = true)
            detachDock(animated = true)
            detachStepsOverlay(animated = true)
            _state.value = VisualizationSessionState(presentation = OverlayPresentationState.HIDDEN)
            onOverlayClosed()
        }
    }

    private fun startBeatPlaybackLoop(plan: VisualExplanationPlan, startIndex: Int) {
        playbackJob?.cancel()
        playbackJob = scope.launch {
            val geom = PrecisionCoordinateMapper.currentDisplayGeometry(appContext)
            val density = appContext.resources.displayMetrics.density
            val layout = OverlayLayoutSolver.solve(
                screenWidthPx = geom.widthPx,
                screenHeightPx = geom.heightPx,
                density = density,
                subjectBounds = plan.subjectBounds,
                has3DScene = plan.scene3d != null && !is3DDismissed,
                is3DExpanded = is3DExpanded,
                isPanelExpanded = isPanelExpanded,
            )

            for (i in startIndex until plan.beats.size) {
                if (!isActive) return@launch
                val beat = plan.beats[i]

                _state.update {
                    it.copy(
                        currentBeatIndex = i,
                        currentCaption = beat.narration,
                        activeHighlightPartId = beat.highlightPartId,
                    )
                }

                inkView?.setCaption(plan.topic, beat.narration)
                inkView?.playBeatMarks(
                    marks = beat.marks,
                    clearPreviousMarks = (i == 0 || plan.mode == VisualizationMode.TAP_GUIDE),
                )
                viewport3DView?.setHighlightedPart(beat.highlightPartId)

                beat.panel?.let { newPanel ->
                    if (!isPanelDismissed) {
                        displayedPanels = (displayedPanels + newPanel).distinctBy { it.id }
                        displayedPanelIdx = displayedPanels.lastIndex
                        attachOrUpdatePanelWindow(
                            spec = newPanel,
                            idx = displayedPanelIdx,
                            total = displayedPanels.size,
                            placement = layout.panelPlacement,
                        )
                    }
                }

                onBeatNarrationChanged(beat, plan)

                var waitedMs = 0L
                val minBeatMs = beat.durationMs.coerceIn(2200L, 10000L)
                while (waitedMs < minBeatMs && isActive) {
                    delay(120L)
                    waitedMs += 120L
                }
                if (isAssistantSpeaking && i < plan.beats.lastIndex) {
                    var graceMs = 0L
                    while (isAssistantSpeaking && graceMs < 1800L && isActive) {
                        delay(120L)
                        graceMs += 120L
                    }
                }
            }
        }
    }

    private fun ensureInkCanvasAttached() {
        if (inkView != null) return
        val view = JarvisInkCanvasView(appContext)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        try {
            view.alpha = 0f
            windowManager.addView(view, params)
            inkView = view
            view.animate().cancel()
            view.animate()
                .alpha(1f)
                .setDuration(200L)
                .setInterpolator(enterInterpolator)
                .start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed attaching JarvisInkCanvasView", e)
        }
    }

    private fun ensureDockAttached(minimized: Boolean) {
        val geom = PrecisionCoordinateMapper.currentDisplayGeometry(appContext)
        val density = appContext.resources.displayMetrics.density
        val widthPx = if (minimized) (86f * density).toInt() else (262f * density).toInt().coerceAtMost(geom.widthPx - (24f * density).toInt())
        val heightPx = if (minimized) (40f * density).toInt() else (46f * density).toInt()

        val existing = dockView
        val existingParams = dockParams
        if (existing != null && existingParams != null) {
            val targetX = existingParams.x.coerceIn(0, (geom.widthPx - widthPx).coerceAtLeast(0))
            val targetY = existingParams.y.coerceIn((24f * density).toInt(), (geom.heightPx - heightPx).coerceAtLeast(0))
            dockResizeAnimator?.cancel()
            dockResizeAnimator = animateWindowBounds(
                view = existing,
                params = existingParams,
                targetX = targetX,
                targetY = targetY,
                targetW = widthPx,
                targetH = heightPx,
            )
            return
        }

        val view = LavaFloatingDockView(
            context = appContext,
            onDragBy = { dx, dy -> dragWindow(dockView, dockParams, dx, dy) },
            onExplainScreen = { onRequestExplainScreen() },
            onTapGuide = { onRequestTapGuide() },
            onTogglePause = { togglePauseResume() },
            onToggleMinimize = { toggleMinimize() },
            onClose = { closeOverlay() },
        )
        val layout = OverlayLayoutSolver.solve(geom.widthPx, geom.heightPx, density, null, false, false, false)
        val params = createInteractiveWindowParams(
            x = if (minimized) geom.widthPx - widthPx - (12f * density).toInt() else layout.dockPlacement.xPx,
            y = layout.dockPlacement.yPx,
            width = widthPx,
            height = heightPx,
        )
        try {
            windowManager.addView(view, params)
            dockView = view
            dockParams = params
            animateWindowIn(view)
        } catch (e: Exception) {
            Log.e(TAG, "Failed attaching LavaFloatingDockView", e)
        }
    }

    private fun attachOrUpdate3DViewport(scene: Scene3DSpec, placement: OverlayWindowPlacement) {
        val existing = viewport3DView
        val existingParams = viewport3DParams
        if (existing != null && existingParams != null) {
            existing.setScene(scene)
            existing.setExpandedState(is3DExpanded)
            viewport3DResizeAnimator?.cancel()
            viewport3DResizeAnimator = animateWindowBounds(
                view = existing,
                params = existingParams,
                targetX = placement.xPx,
                targetY = placement.yPx,
                targetW = placement.widthPx,
                targetH = placement.heightPx,
            )
            return
        }

        val view = Lava3DViewportView(
            context = appContext,
            onDragWindowBy = { dx, dy -> dragWindow(viewport3DView, viewport3DParams, dx, dy) },
            onToggleExpand = {
                is3DExpanded = !is3DExpanded
                recomputeWindowSizes()
            },
            onClose3D = {
                is3DDismissed = true
                detach3DViewport(animated = true)
            },
        )
        view.setScene(scene)
        view.setExpandedState(is3DExpanded)
        val params = createInteractiveWindowParams(
            x = placement.xPx,
            y = placement.yPx,
            width = placement.widthPx,
            height = placement.heightPx,
        )
        try {
            windowManager.addView(view, params)
            viewport3DView = view
            viewport3DParams = params
            animateWindowIn(view)
        } catch (e: Exception) {
            Log.e(TAG, "Failed attaching Lava3DViewportView", e)
        }
    }

    private fun attachOrUpdatePanelWindow(
        spec: FloatingPanelSpec,
        idx: Int,
        total: Int,
        placement: OverlayWindowPlacement,
    ) {
        val existing = panelView
        val existingParams = panelParams
        if (existing != null && existingParams != null) {
            existing.setPanel(spec, idx, total)
            existing.setExpandedState(isPanelExpanded)
            return
        }

        val view = LavaFloatingPanelView(
            context = appContext,
            onDragWindowBy = { dx, dy -> dragWindow(panelView, panelParams, dx, dy) },
            onToggleExpand = {
                isPanelExpanded = !isPanelExpanded
                recomputeWindowSizes()
            },
            onPrevCard = {
                if (displayedPanels.isNotEmpty()) {
                    displayedPanelIdx = (displayedPanelIdx - 1 + displayedPanels.size) % displayedPanels.size
                    panelView?.setPanel(displayedPanels[displayedPanelIdx], displayedPanelIdx, displayedPanels.size)
                }
            },
            onNextCard = {
                if (displayedPanels.isNotEmpty()) {
                    displayedPanelIdx = (displayedPanelIdx + 1) % displayedPanels.size
                    panelView?.setPanel(displayedPanels[displayedPanelIdx], displayedPanelIdx, displayedPanels.size)
                }
            },
            onClosePanel = {
                isPanelDismissed = true
                detachPanelWindow(animated = true)
            },
        )
        view.setPanel(spec, idx, total)
        view.setExpandedState(isPanelExpanded)
        val params = createInteractiveWindowParams(
            x = placement.xPx,
            y = placement.yPx,
            width = placement.widthPx,
            height = placement.heightPx,
        )
        try {
            windowManager.addView(view, params)
            panelView = view
            panelParams = params
            animateWindowIn(view)
        } catch (e: Exception) {
            Log.e(TAG, "Failed attaching LavaFloatingPanelView", e)
        }
    }

    private fun recomputeWindowSizes() {
        val plan = _state.value.activePlan ?: return
        val geom = PrecisionCoordinateMapper.currentDisplayGeometry(appContext)
        val density = appContext.resources.displayMetrics.density
        val layout = OverlayLayoutSolver.solve(
            screenWidthPx = geom.widthPx,
            screenHeightPx = geom.heightPx,
            density = density,
            subjectBounds = plan.subjectBounds,
            has3DScene = plan.scene3d != null && !is3DDismissed,
            is3DExpanded = is3DExpanded,
            isPanelExpanded = isPanelExpanded,
        )

        viewport3DView?.let { v ->
            viewport3DParams?.let { p ->
                v.setExpandedState(is3DExpanded)
                viewport3DResizeAnimator?.cancel()
                viewport3DResizeAnimator = animateWindowBounds(
                    view = v,
                    params = p,
                    targetX = layout.viewport3DPlacement.xPx,
                    targetY = layout.viewport3DPlacement.yPx,
                    targetW = layout.viewport3DPlacement.widthPx,
                    targetH = layout.viewport3DPlacement.heightPx,
                )
            }
        }
        panelView?.let { v ->
            panelParams?.let { p ->
                v.setExpandedState(isPanelExpanded)
                panelResizeAnimator?.cancel()
                panelResizeAnimator = animateWindowBounds(
                    view = v,
                    params = p,
                    targetX = layout.panelPlacement.xPx,
                    targetY = layout.panelPlacement.yPx,
                    targetW = layout.panelPlacement.widthPx,
                    targetH = layout.panelPlacement.heightPx,
                )
            }
        }
    }

    private fun dragWindow(view: View?, params: WindowManager.LayoutParams?, dx: Int, dy: Int) {
        if (view == null || params == null) return
        val geom = PrecisionCoordinateMapper.currentDisplayGeometry(appContext)
        params.x = (params.x + dx).coerceIn(0, (geom.widthPx - params.width).coerceAtLeast(0))
        params.y = (params.y + dy).coerceIn(0, (geom.heightPx - params.height).coerceAtLeast(0))
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }

    private fun animateWindowIn(view: View) {
        view.animate().cancel()
        view.alpha = 0f
        view.scaleX = 0.92f
        view.scaleY = 0.92f
        view.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(220L)
            .setInterpolator(enterInterpolator)
            .start()
    }

    private fun animateWindowOutAndRemove(view: View, scaleDown: Boolean) {
        view.animate().cancel()
        val animator = view.animate()
            .alpha(0f)
            .setDuration(170L)
            .setInterpolator(exitInterpolator)
            .withEndAction {
                runCatching { windowManager.removeView(view) }
            }
        if (scaleDown) {
            animator.scaleX(0.92f).scaleY(0.92f)
        }
        animator.start()
    }

    private fun animateWindowBounds(
        view: View,
        params: WindowManager.LayoutParams,
        targetX: Int,
        targetY: Int,
        targetW: Int,
        targetH: Int,
    ): ValueAnimator {
        val startX = params.x
        val startY = params.y
        val startW = params.width
        val startH = params.height
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = morphInterpolator
            addUpdateListener { anim ->
                if (!view.isAttachedToWindow) {
                    anim.cancel()
                    return@addUpdateListener
                }
                val f = anim.animatedValue as Float
                params.x = (startX + (targetX - startX) * f).toInt()
                params.y = (startY + (targetY - startY) * f).toInt()
                params.width = (startW + (targetW - startW) * f).toInt()
                params.height = (startH + (targetH - startH) * f).toInt()
                runCatching { windowManager.updateViewLayout(view, params) }
            }
            start()
        }
    }

    private fun createInteractiveWindowParams(
        x: Int,
        y: Int,
        width: Int,
        height: Int,
    ): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            width,
            height,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
    }

    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun detachInkCanvas(animated: Boolean = false) {
        val view = inkView ?: return
        inkView = null
        if (animated && view.isAttachedToWindow) {
            animateWindowOutAndRemove(view, scaleDown = false)
        } else {
            view.animate().cancel()
            runCatching { windowManager.removeView(view) }
        }
    }

    private fun detachDock(animated: Boolean = false) {
        dockResizeAnimator?.cancel()
        dockResizeAnimator = null
        val view = dockView ?: return
        dockView = null
        dockParams = null
        if (animated && view.isAttachedToWindow) {
            animateWindowOutAndRemove(view, scaleDown = true)
        } else {
            view.animate().cancel()
            runCatching { windowManager.removeView(view) }
        }
    }

    private fun detach3DViewport(animated: Boolean = false) {
        viewport3DResizeAnimator?.cancel()
        viewport3DResizeAnimator = null
        val view = viewport3DView ?: return
        viewport3DView = null
        viewport3DParams = null
        if (animated && view.isAttachedToWindow) {
            animateWindowOutAndRemove(view, scaleDown = true)
        } else {
            view.animate().cancel()
            runCatching { windowManager.removeView(view) }
        }
    }

    private fun detachPanelWindow(animated: Boolean = false) {
        panelResizeAnimator?.cancel()
        panelResizeAnimator = null
        val view = panelView ?: return
        panelView = null
        panelParams = null
        if (animated && view.isAttachedToWindow) {
            animateWindowOutAndRemove(view, scaleDown = true)
        } else {
            view.animate().cancel()
            runCatching { windowManager.removeView(view) }
        }
    }

    private fun ensureSideStepsAttached(expanded: Boolean) {
        val geom = PrecisionCoordinateMapper.currentDisplayGeometry(appContext)
        val density = appContext.resources.displayMetrics.density
        val existing = stepsView
        if (existing != null && stepsParams != null) {
            existing.setExpanded(expanded)
            existing.updateState(latestStepsState)
            morphSideStepsWindow(expanded)
            return
        }

        val view = LavaExecutionStepsOverlayView(
            context = appContext,
            onDragWindowBy = { dx, dy -> dragWindow(stepsView, stepsParams, dx, dy) },
            onToggleExpanded = {
                isStepsExpanded = !isStepsExpanded
                stepsView?.setExpanded(isStepsExpanded)
                morphSideStepsWindow(isStepsExpanded)
            },
            onStopRequested = { onStopStepsRequested() },
            onCloseRequested = {
                isStepsExpanded = false
                detachStepsOverlay(animated = true)
            },
        )
        view.setExpanded(expanded)
        view.updateState(latestStepsState)

        val (targetX, targetY, targetW, targetH) = computeSideStepsBounds(
            expanded = expanded,
            geomWidthPx = geom.widthPx,
            geomHeightPx = geom.heightPx,
            density = density,
            currentY = (geom.heightPx * 0.34f).toInt(),
        )
        val params = createInteractiveWindowParams(
            x = targetX,
            y = targetY,
            width = targetW,
            height = targetH,
        )
        try {
            windowManager.addView(view, params)
            stepsView = view
            stepsParams = params
            animateWindowIn(view)
        } catch (e: Exception) {
            Log.e(TAG, "Failed attaching LavaExecutionStepsOverlayView", e)
        }
    }

    private fun morphSideStepsWindow(expanded: Boolean) {
        val view = stepsView ?: return
        val params = stepsParams ?: return
        val geom = PrecisionCoordinateMapper.currentDisplayGeometry(appContext)
        val density = appContext.resources.displayMetrics.density
        val (targetX, targetY, targetW, targetH) = computeSideStepsBounds(
            expanded = expanded,
            geomWidthPx = geom.widthPx,
            geomHeightPx = geom.heightPx,
            density = density,
            currentY = params.y,
        )
        stepsResizeAnimator?.cancel()
        stepsResizeAnimator = animateWindowBounds(
            view = view,
            params = params,
            targetX = targetX,
            targetY = targetY,
            targetW = targetW,
            targetH = targetH,
        )
    }

    private fun computeSideStepsBounds(
        expanded: Boolean,
        geomWidthPx: Int,
        geomHeightPx: Int,
        density: Float,
        currentY: Int,
    ): QuadBounds {
        val topSafe = (88f * density).toInt()
        val bottomSafe = (24f * density).toInt()
        return if (!expanded) {
            val w = (48f * density).toInt()
            val h = (68f * density).toInt()
            val x = (geomWidthPx - w).coerceAtLeast(0)
            val y = currentY.coerceIn(topSafe, (geomHeightPx - h - bottomSafe).coerceAtLeast(topSafe))
            QuadBounds(x, y, w, h)
        } else {
            val w = (284f * density).toInt().coerceAtMost((geomWidthPx - (20f * density).toInt()).coerceAtLeast((200f * density).toInt()))
            val h = LavaExecutionStepsOverlayView.computeExpandedHeightPx(
                stepCount = latestStepsState.steps.size,
                density = density,
                screenHeightPx = geomHeightPx,
            )
            val x = (geomWidthPx - w - (10f * density).toInt()).coerceAtLeast((10f * density).toInt())
            val y = currentY.coerceIn(topSafe, (geomHeightPx - h - bottomSafe).coerceAtLeast(topSafe))
            QuadBounds(x, y, w, h)
        }
    }

    private data class QuadBounds(val x: Int, val y: Int, val w: Int, val h: Int)

    private fun detachStepsOverlay(animated: Boolean = false) {
        stepsResizeAnimator?.cancel()
        stepsResizeAnimator = null
        val view = stepsView ?: return
        stepsView = null
        stepsParams = null
        if (animated && view.isAttachedToWindow) {
            animateWindowOutAndRemove(view, scaleDown = true)
        } else {
            view.animate().cancel()
            runCatching { windowManager.removeView(view) }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
