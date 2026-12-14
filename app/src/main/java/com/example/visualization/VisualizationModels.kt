package com.example.visualization

import kotlin.math.max
import kotlin.math.min

/**
 * Mode for Lava's Jarvis-style live on-screen visual explanation overlay.
 */
enum class VisualizationMode {
    EXPLAIN_SCREEN,
    TAP_GUIDE,
}

/**
 * Overlay visibility state directly over the user's current foreground app.
 */
enum class OverlayPresentationState {
    HIDDEN,
    FLOATING_DOCK_READY,
    ANALYZING,
    ACTIVE_EXPLAINING,
    PAUSED,
    MINIMIZED,
}

/**
 * Lava-consistent visual tone tokens mapped to molten-orange and semantic hologram accents.
 */
enum class LavaVisualTone {
    MOLTEN_ORANGE,
    MAGMA_AMBER,
    EMBER_GOLD,
    PLASMA_WHITE,
    SPECTRUM_CYAN,
    CRIMSON_CORE,
    LIME_SIGNAL,
}

/**
 * Screen-anchored Jarvis ink mark kinds drawn progressively by the animated orange cursor.
 * All screen coordinates strictly use Kavya's normalized [0.0..1.0] space.
 */
enum class ScreenMarkKind {
    ARROW,
    RING,
    FRAME,
    HIGHLIGHT,
    UNDERLINE,
    CONNECT,
    LABEL,
    SPOTLIGHT,
    TAP_TARGET,
    TRACE,
}

/**
 * Normalized point in [0.0..1.0] screen coordinates (0,0 top-left -> 1,1 bottom-right).
 */
data class NormPoint(
    val x: Float,
    val y: Float,
) {
    fun clamped(): NormPoint = NormPoint(x.coerceIn(0.01f, 0.99f), y.coerceIn(0.01f, 0.99f))
}

/**
 * Normalized rectangle in [0.0..1.0] screen coordinates.
 */
data class NormRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f

    fun isValid(): Boolean =
        left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
            right > left && bottom > top &&
            left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f

    fun clamped(): NormRect {
        val l = min(left, right).coerceIn(0f, 0.98f)
        val t = min(top, bottom).coerceIn(0f, 0.98f)
        val r = max(left, right).coerceIn(l + 0.02f, 1f)
        val b = max(top, bottom).coerceIn(t + 0.02f, 1f)
        return NormRect(l, t, r, b)
    }

    fun intersectionArea(other: NormRect): Float {
        val ix = (min(right, other.right) - max(left, other.left)).coerceAtLeast(0f)
        val iy = (min(bottom, other.bottom) - max(top, other.top)).coerceAtLeast(0f)
        return ix * iy
    }
}

/**
 * Single animated on-screen ink mark drawn by the Jarvis orange cursor.
 */
data class ScreenMark(
    val id: String,
    val kind: ScreenMarkKind,
    val from: NormPoint? = null,
    val to: NormPoint? = null,
    val bounds: NormRect? = null,
    val path: List<NormPoint> = emptyList(),
    val label: String = "",
    val detail: String = "",
    val tone: LavaVisualTone = LavaVisualTone.MOLTEN_ORANGE,
    val stepNumber: Int? = null,
)

/**
 * Supported floating explanation panel formats rendered over calm screen space.
 */
enum class FloatingPanelKind {
    HEADING,
    NOTE,
    FACTS,
    STEPS,
    FLOWCHART,
    MINDMAP,
    COMPARISON,
    TABLE,
    BAR_CHART,
    LINE_GRAPH,
    TAP_INSTRUCTION,
}

data class FlowNodeSpec(
    val id: String,
    val label: String,
    val tone: LavaVisualTone = LavaVisualTone.MOLTEN_ORANGE,
)

data class FlowLinkSpec(
    val fromId: String,
    val toId: String,
    val label: String = "",
)

data class MindMapBranchSpec(
    val title: String,
    val children: List<String> = emptyList(),
    val tone: LavaVisualTone = LavaVisualTone.MAGMA_AMBER,
)

data class BarDatum(
    val label: String,
    val value: Float,
    val unit: String = "",
    val tone: LavaVisualTone = LavaVisualTone.MOLTEN_ORANGE,
)

data class GraphSeries(
    val label: String,
    val points: List<Pair<Float, Float>>,
    val tone: LavaVisualTone = LavaVisualTone.MOLTEN_ORANGE,
)

/**
 * Compact, intelligent floating explanation card specification.
 */
data class FloatingPanelSpec(
    val id: String,
    val kind: FloatingPanelKind,
    val title: String,
    val subtitle: String = "",
    val body: String = "",
    val items: List<String> = emptyList(),
    val columns: List<String> = emptyList(),
    val rows: List<List<String>> = emptyList(),
    val flowNodes: List<FlowNodeSpec> = emptyList(),
    val flowLinks: List<FlowLinkSpec> = emptyList(),
    val mindMapRoot: String = "",
    val mindMapBranches: List<MindMapBranchSpec> = emptyList(),
    val bars: List<BarDatum> = emptyList(),
    val graphSeries: List<GraphSeries> = emptyList(),
    val actionHint: String = "",
    val outcomeHint: String = "",
    val tone: LavaVisualTone = LavaVisualTone.MOLTEN_ORANGE,
)

/**
 * Dynamic 3D geometric primitive kinds assembled per topic.
 */
enum class Shape3DKind {
    SPHERE,
    TORUS,
    CYLINDER,
    CONE,
    BOX,
    DISK,
    GRAVITY_WELL,
    TERRAIN_GRID,
    BOND_TUBE,
    PARTICLE_STREAM,
    HELIX,
}

enum class Motion3DKind {
    NONE,
    SPIN,
    ORBIT,
    PULSE,
    SLIDE,
    FLOW,
}

data class Vec3(
    val x: Float,
    val y: Float,
    val z: Float,
)

data class PartMotion3D(
    val kind: Motion3DKind = Motion3DKind.NONE,
    val axis: Char = 'y',
    val speed: Float = 1f,
    val radius: Float = 0f,
    val amplitude: Float = 0.15f,
    val around: Vec3 = Vec3(0f, 0f, 0f),
)

/**
 * Single dynamic 3D component inside a topic-specific interactive holographic scene.
 */
data class Model3DPart(
    val id: String,
    val label: String,
    val shape: Shape3DKind,
    val position: Vec3 = Vec3(0f, 0f, 0f),
    val size: Vec3 = Vec3(1f, 1f, 1f),
    val rotationDeg: Vec3 = Vec3(0f, 0f, 0f),
    val tone: LavaVisualTone = LavaVisualTone.MOLTEN_ORANGE,
    val opacity: Float = 0.85f,
    val wireframe: Boolean = false,
    val motion: PartMotion3D = PartMotion3D(),
)

/**
 * Complete dynamic 3D visualization generated for the detected screen topic.
 */
data class Scene3DSpec(
    val title: String,
    val subtitle: String = "",
    val categoryHint: String = "custom",
    val initialYawDeg: Float = 25f,
    val initialPitchDeg: Float = 22f,
    val autoOrbitSpeed: Float = 14f,
    val parts: List<Model3DPart>,
)

/**
 * One synchronized voice + visual animation beat (adapted from EricTechPro/jarvis draw beats).
 */
data class VisualBeat(
    val id: String,
    val index: Int,
    val narration: String,
    val durationMs: Long,
    val highlightPartId: String? = null,
    val marks: List<ScreenMark> = emptyList(),
    val panel: FloatingPanelSpec? = null,
    val awaitUserTap: Boolean = false,
)

/**
 * Complete AI-generated Jarvis explanation plan for the currently visible screen.
 */
data class VisualExplanationPlan(
    val id: String,
    val topic: String,
    val summary: String,
    val mode: VisualizationMode,
    val subjectBounds: NormRect? = null,
    val scene3d: Scene3DSpec? = null,
    val beats: List<VisualBeat>,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * Live playback & overlay state broadcast to UI and overlay views.
 */
data class VisualizationSessionState(
    val presentation: OverlayPresentationState = OverlayPresentationState.HIDDEN,
    val mode: VisualizationMode = VisualizationMode.EXPLAIN_SCREEN,
    val activePlan: VisualExplanationPlan? = null,
    val currentBeatIndex: Int = 0,
    val currentCaption: String = "",
    val activeHighlightPartId: String? = null,
    val isExpanded: Boolean = false,
    val statusMessage: String = "",
    val errorMessage: String? = null,
)

/**
 * Pixel placement calculated for a floating overlay window.
 */
data class OverlayWindowPlacement(
    val xPx: Int,
    val yPx: Int,
    val widthPx: Int,
    val heightPx: Int,
)

/**
 * Intelligent calm-space layout solver that places the floating 3D viewport and floating
 * explanation panel without obstructing the user's primary screen content across compact phones,
 * tall displays, tablets, and landscape orientations.
 */
object OverlayLayoutSolver {

    data class SolvedOverlayLayout(
        val dockPlacement: OverlayWindowPlacement,
        val viewport3DPlacement: OverlayWindowPlacement,
        val panelPlacement: OverlayWindowPlacement,
    )

    fun solve(
        screenWidthPx: Int,
        screenHeightPx: Int,
        density: Float,
        subjectBounds: NormRect?,
        has3DScene: Boolean,
        is3DExpanded: Boolean,
        isPanelExpanded: Boolean,
    ): SolvedOverlayLayout {
        val safeW = screenWidthPx.coerceAtLeast(320)
        val safeH = screenHeightPx.coerceAtLeast(480)
        val d = density.coerceIn(1f, 4.5f)
        val margin = (12f * d).toInt()
        val topSafe = (36f * d).toInt()
        val bottomSafe = (76f * d).toInt()
        val isLandscape = safeW > safeH
        val isTablet = safeW / d >= 600f

        val dockW = (248f * d).toInt().coerceAtMost(safeW - margin * 2)
        val dockH = (48f * d).toInt()
        val dockPlacement = OverlayWindowPlacement(
            xPx = ((safeW - dockW) / 2).coerceAtLeast(margin),
            yPx = topSafe,
            widthPx = dockW,
            heightPx = dockH,
        )

        val contentTop = topSafe + dockH + margin
        val contentBottom = (safeH - bottomSafe).coerceAtLeast(contentTop + (180f * d).toInt())
        val availH = (contentBottom - contentTop).coerceAtLeast((180f * d).toInt())

        val raw3DW = when {
            is3DExpanded && isTablet -> (safeW * 0.48f).toInt()
            is3DExpanded -> (safeW - margin * 2).coerceAtMost((360f * d).toInt())
            isTablet -> (safeW * 0.34f).toInt().coerceIn((220f * d).toInt(), (320f * d).toInt())
            isLandscape -> (safeW * 0.34f).toInt().coerceIn((180f * d).toInt(), (270f * d).toInt())
            else -> (safeW * 0.56f).toInt().coerceIn((184f * d).toInt(), (256f * d).toInt())
        }
        val raw3DH = when {
            is3DExpanded -> (availH * 0.50f).toInt().coerceIn((220f * d).toInt(), (340f * d).toInt())
            isLandscape -> (availH * 0.62f).toInt().coerceIn((150f * d).toInt(), (240f * d).toInt())
            else -> (raw3DW * 0.88f).toInt().coerceIn((168f * d).toInt(), (228f * d).toInt())
        }

        val rawPanelW = when {
            isPanelExpanded && isTablet -> (safeW * 0.44f).toInt()
            isPanelExpanded -> (safeW - margin * 2).coerceAtMost((360f * d).toInt())
            isTablet || isLandscape -> (safeW * 0.36f).toInt().coerceIn((220f * d).toInt(), (320f * d).toInt())
            else -> (safeW * 0.78f).toInt().coerceIn((220f * d).toInt(), (310f * d).toInt())
        }
        val rawPanelH = when {
            isPanelExpanded -> (availH * 0.46f).toInt().coerceIn((190f * d).toInt(), (320f * d).toInt())
            isLandscape -> (availH * 0.56f).toInt().coerceIn((148f * d).toInt(), (230f * d).toInt())
            else -> (availH * 0.30f).toInt().coerceIn((142f * d).toInt(), (215f * d).toInt())
        }

        val avoidRect = subjectBounds?.takeIf { it.isValid() }

        // Candidate slots for 3D viewport: choose calmest corner minimizing overlap with subjectBounds.
        val vpCandidates = listOf(
            OverlayWindowPlacement(safeW - raw3DW - margin, contentTop, raw3DW, raw3DH), // top-right
            OverlayWindowPlacement(margin, contentTop, raw3DW, raw3DH),                  // top-left
            OverlayWindowPlacement(safeW - raw3DW - margin, contentBottom - raw3DH, raw3DW, raw3DH), // bottom-right
            OverlayWindowPlacement(margin, contentBottom - raw3DH, raw3DW, raw3DH),      // bottom-left
        )

        val chosen3D = vpCandidates.minByOrNull { cand ->
            overlapScore(cand, safeW, safeH, avoidRect)
        } ?: vpCandidates.first()

        val chosen3DNorm = if (has3DScene) toNormRect(chosen3D, safeW, safeH) else null

        // Candidate slots for floating explanation panel: minimize overlap with both subjectBounds & 3D window!
        val panelCandidates = listOf(
            OverlayWindowPlacement(margin, contentBottom - rawPanelH, rawPanelW, rawPanelH),
            OverlayWindowPlacement(safeW - rawPanelW - margin, contentBottom - rawPanelH, rawPanelW, rawPanelH),
            OverlayWindowPlacement(margin, contentTop, rawPanelW, rawPanelH),
            OverlayWindowPlacement(safeW - rawPanelW - margin, contentTop, rawPanelW, rawPanelH),
        )

        val chosenPanel = panelCandidates.minByOrNull { cand ->
            val subjectPenalty = overlapScore(cand, safeW, safeH, avoidRect) * 1.0f
            val vpPenalty = if (chosen3DNorm != null) {
                toNormRect(cand, safeW, safeH).intersectionArea(chosen3DNorm) * 4.0f
            } else {
                0f
            }
            subjectPenalty + vpPenalty
        } ?: panelCandidates.first()

        return SolvedOverlayLayout(
            dockPlacement = dockPlacement,
            viewport3DPlacement = chosen3D,
            panelPlacement = chosenPanel,
        )
    }

    private fun overlapScore(
        placement: OverlayWindowPlacement,
        screenW: Int,
        screenH: Int,
        avoid: NormRect?,
    ): Float {
        if (avoid == null) return 0f
        return toNormRect(placement, screenW, screenH).intersectionArea(avoid)
    }

    private fun toNormRect(p: OverlayWindowPlacement, screenW: Int, screenH: Int): NormRect {
        return NormRect(
            left = (p.xPx.toFloat() / screenW).coerceIn(0f, 1f),
            top = (p.yPx.toFloat() / screenH).coerceIn(0f, 1f),
            right = ((p.xPx + p.widthPx).toFloat() / screenW).coerceIn(0f, 1f),
            bottom = ((p.yPx + p.heightPx).toFloat() / screenH).coerceIn(0f, 1f),
        )
    }
}
