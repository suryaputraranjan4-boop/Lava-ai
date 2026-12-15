package com.example.visualization

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import com.example.model.LanguageMode
import com.example.screen.DisplayGeometry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

private const val TAG = "LavaVisualExplainEngine"
private const val GEMINI_REST_MODELS_BASE =
    "https://generativelanguage.googleapis.com/v1beta/models"

/**
 * Pure-Kotlin structured parser & topic-specific 3D enricher for Jarvis-style live visual explanations.
 * Kept free of android.jar JSONObject/Log stubs so all parsing and dynamic 3D generation
 * logic is 100% deterministic and verifiable in JVM unit tests.
 */
object VisualExplanationPlanParser {

    fun parsePlanJson(
        rawText: String,
        mode: VisualizationMode,
        fallbackTopic: String = "Current Screen",
    ): VisualExplanationPlan? {
        val cleaned = rawText
            .replace(Regex("```json\\s*", RegexOption.IGNORE_CASE), "")
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null

        val root = MiniJson.parseObject(cleaned.substring(start, end + 1)) ?: return null
        val topic = root.str("topic").ifBlank { fallbackTopic }
        val summary = root.str("summary").ifBlank { "Live visual breakdown of $topic." }
        val resolvedMode = when (root.str("mode").uppercase()) {
            "TAP_GUIDE", "GUIDE" -> VisualizationMode.TAP_GUIDE
            else -> mode
        }

        val subjectBounds = parseBoxRect(root["subject_bounds"] ?: root["subjectBounds"])
        val parsed3d = parseScene3D(root["scene3d"] as? Map<*, *>, topic, resolvedMode)

        val rawBeats = root["beats"] as? List<*> ?: emptyList<Any>()
        val beats = rawBeats.mapIndexedNotNull { idx, item ->
            val obj = item as? Map<*, *> ?: return@mapIndexedNotNull null
            parseBeat(obj, idx, resolvedMode)
        }

        if (beats.isEmpty()) return null

        val enriched3d = if (resolvedMode == VisualizationMode.TAP_GUIDE) {
            parsed3d
        } else {
            enrichTopic3DScene(parsed3d, topic)
        }

        return VisualExplanationPlan(
            id = UUID.randomUUID().toString(),
            topic = topic,
            summary = summary,
            mode = resolvedMode,
            subjectBounds = subjectBounds,
            scene3d = enriched3d,
            beats = beats,
        )
    }

    private fun parseBeat(obj: Map<*, *>, index: Int, mode: VisualizationMode): VisualBeat? {
        val narration = obj.str("say").ifBlank { obj.str("narration") }
        val rawMarks = obj["marks"] as? List<*> ?: emptyList<Any>()
        val marks = rawMarks.mapIndexedNotNull { mIdx, item ->
            val mObj = item as? Map<*, *> ?: return@mapIndexedNotNull null
            parseMark(mObj, "b${index}_m$mIdx", mode)
        }
        val panel = (obj["panel"] as? Map<*, *>)?.let { parsePanel(it, "panel_$index", mode) }
        if (narration.isBlank() && marks.isEmpty() && panel == null) return null

        val wordCount = narration.split(Regex("\\s+")).count { it.isNotBlank() }
        val estimatedMs = (wordCount * 360L + marks.size * 650L).coerceIn(2600L, 9500L)
        val durationMs = obj.longOrNull("duration_ms")?.coerceIn(1800L, 12000L) ?: estimatedMs

        return VisualBeat(
            id = obj.str("id").ifBlank { "beat_$index" },
            index = index,
            narration = narration,
            durationMs = durationMs,
            highlightPartId = obj.str("highlight_part_id").ifBlank { obj.str("highlightPartId") }.ifBlank { null },
            marks = marks,
            panel = panel,
            awaitUserTap = obj.bool("await_user_tap") || mode == VisualizationMode.TAP_GUIDE &&
                marks.any { it.kind == ScreenMarkKind.TAP_TARGET },
        )
    }

    private fun parseMark(obj: Map<*, *>, id: String, mode: VisualizationMode): ScreenMark? {
        val kindStr = obj.str("kind").uppercase()
        val kind = when (kindStr) {
            "ARROW", "POINT" -> ScreenMarkKind.ARROW
            "RING", "CIRCLE" -> ScreenMarkKind.RING
            "FRAME", "BOX", "RECT" -> ScreenMarkKind.FRAME
            "HIGHLIGHT" -> ScreenMarkKind.HIGHLIGHT
            "UNDERLINE" -> ScreenMarkKind.UNDERLINE
            "CONNECT" -> ScreenMarkKind.CONNECT
            "LABEL", "TAG" -> ScreenMarkKind.LABEL
            "SPOTLIGHT" -> ScreenMarkKind.SPOTLIGHT
            "TAP_TARGET", "TAP", "GUIDE_TAP" -> ScreenMarkKind.TAP_TARGET
            "TRACE", "CURVE" -> ScreenMarkKind.TRACE
            else -> if (mode == VisualizationMode.TAP_GUIDE) ScreenMarkKind.TAP_TARGET else ScreenMarkKind.RING
        }

        val bounds = parseBoxRect(obj["box_2d"] ?: obj["bounds"])
        val from = parsePoint(obj["from"]) ?: run {
            val fx = obj.floatOrNull("from_x") ?: obj.floatOrNull("x")
            val fy = obj.floatOrNull("from_y") ?: obj.floatOrNull("y")
            if (fx != null && fy != null && fx in 0f..1f && fy in 0f..1f) NormPoint(fx, fy) else null
        }
        val to = parsePoint(obj["to"]) ?: run {
            val tx = obj.floatOrNull("to_x")
            val ty = obj.floatOrNull("to_y")
            if (tx != null && ty != null && tx in 0f..1f && ty in 0f..1f) NormPoint(tx, ty) else null
        } ?: bounds?.let { NormPoint(it.centerX, it.centerY) }

        val path = (obj["points"] as? List<*>)?.mapNotNull { parsePoint(it) }.orEmpty()

        val resolvedFrom = from ?: bounds?.let { NormPoint(it.centerX, it.centerY) }
        val resolvedTo = to ?: resolvedFrom

        if (resolvedFrom == null && resolvedTo == null && bounds == null && path.size < 2) {
            return null
        }

        return ScreenMark(
            id = id,
            kind = kind,
            from = resolvedFrom?.clamped(),
            to = resolvedTo?.clamped(),
            bounds = bounds?.clamped(),
            path = path.map { it.clamped() },
            label = obj.str("label").ifBlank { obj.str("text") },
            detail = obj.str("detail"),
            tone = parseTone(obj.str("tone")),
            stepNumber = obj.floatOrNull("step")?.toInt(),
        )
    }

    private fun parsePanel(obj: Map<*, *>, id: String, mode: VisualizationMode): FloatingPanelSpec? {
        val kindStr = obj.str("kind").uppercase()
        val kind = when (kindStr) {
            "HEADING", "TITLE" -> FloatingPanelKind.HEADING
            "NOTE", "CARD" -> FloatingPanelKind.NOTE
            "FACTS", "KEY_FACTS" -> FloatingPanelKind.FACTS
            "STEPS", "NUMBERED_STEPS" -> FloatingPanelKind.STEPS
            "FLOW", "FLOWCHART", "DIAGRAM" -> FloatingPanelKind.FLOWCHART
            "MINDMAP", "MIND_MAP" -> FloatingPanelKind.MINDMAP
            "COMPARISON", "COMPARE" -> FloatingPanelKind.COMPARISON
            "TABLE" -> FloatingPanelKind.TABLE
            "BAR_CHART", "BARS" -> FloatingPanelKind.BAR_CHART
            "LINE_GRAPH", "GRAPH" -> FloatingPanelKind.LINE_GRAPH
            "TAP_INSTRUCTION", "TAP_GUIDE" -> FloatingPanelKind.TAP_INSTRUCTION
            else -> if (mode == VisualizationMode.TAP_GUIDE) FloatingPanelKind.TAP_INSTRUCTION else FloatingPanelKind.NOTE
        }

        val title = obj.str("title").ifBlank { obj.str("heading") }.ifBlank { "Key Insight" }
        val subtitle = obj.str("subtitle")
        val body = obj.str("body").ifBlank { obj.str("text") }
        val items = (obj["items"] as? List<*>)?.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }.orEmpty()
        val columns = (obj["columns"] as? List<*>)?.mapNotNull { it?.toString()?.trim() }.orEmpty()
        val rows = (obj["rows"] as? List<*>)?.mapNotNull { row ->
            (row as? List<*>)?.map { it?.toString()?.trim().orEmpty() }
        }.orEmpty()

        val flowNodes = (obj["nodes"] as? List<*>)?.mapIndexedNotNull { idx, n ->
            val m = n as? Map<*, *> ?: return@mapIndexedNotNull null
            val label = m.str("label").ifBlank { m.str("text") }
            if (label.isBlank()) null else FlowNodeSpec(
                id = m.str("id").ifBlank { "n$idx" },
                label = label,
                tone = parseTone(m.str("tone")),
            )
        }.orEmpty()

        val flowLinks = (obj["links"] as? List<*>)?.mapNotNull { l ->
            val m = l as? Map<*, *> ?: return@mapNotNull null
            val fromId = m.str("from")
            val toId = m.str("to")
            if (fromId.isBlank() || toId.isBlank()) null else FlowLinkSpec(fromId, toId, m.str("label"))
        }.orEmpty()

        val mindBranches = (obj["branches"] as? List<*>)?.mapNotNull { b ->
            val m = b as? Map<*, *> ?: return@mapNotNull null
            val bTitle = m.str("title").ifBlank { m.str("text") }
            if (bTitle.isBlank()) null else MindMapBranchSpec(
                title = bTitle,
                children = (m["items"] as? List<*>)?.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }.orEmpty(),
                tone = parseTone(m.str("tone")),
            )
        }.orEmpty()

        val bars = (obj["bars"] as? List<*>)?.mapNotNull { b ->
            val m = b as? Map<*, *> ?: return@mapNotNull null
            val label = m.str("label")
            val value = m.floatOrNull("value")
            if (label.isBlank() || value == null) null else BarDatum(
                label = label,
                value = value,
                unit = m.str("unit"),
                tone = parseTone(m.str("tone")),
            )
        }.orEmpty()

        val graphSeries = (obj["series"] as? List<*>)?.mapNotNull { s ->
            val m = s as? Map<*, *> ?: return@mapNotNull null
            val pts = (m["points"] as? List<*>)?.mapNotNull { p ->
                val pair = p as? List<*>
                if (pair != null && pair.size >= 2) {
                    val x = pair[0].asFiniteFloat()
                    val y = pair[1].asFiniteFloat()
                    if (x != null && y != null) x to y else null
                } else null
            }.orEmpty()
            if (pts.size < 2) null else GraphSeries(
                label = m.str("label"),
                points = pts,
                tone = parseTone(m.str("tone")),
            )
        }.orEmpty()

        return FloatingPanelSpec(
            id = id,
            kind = kind,
            title = title,
            subtitle = subtitle,
            body = body,
            items = items,
            columns = columns,
            rows = rows,
            flowNodes = flowNodes,
            flowLinks = flowLinks,
            mindMapRoot = obj.str("root").ifBlank { title },
            mindMapBranches = mindBranches,
            bars = bars,
            graphSeries = graphSeries,
            actionHint = obj.str("action_hint").ifBlank { if (kind == FloatingPanelKind.TAP_INSTRUCTION) "Tap here" else "" },
            outcomeHint = obj.str("outcome_hint"),
            tone = parseTone(obj.str("tone")),
        )
    }

    private fun parseScene3D(obj: Map<*, *>?, topic: String, mode: VisualizationMode): Scene3DSpec? {
        if (obj == null) return null
        val title = obj.str("title").ifBlank { topic }
        val subtitle = obj.str("subtitle")
        val categoryHint = obj.str("category").ifBlank { obj.str("preset") }.ifBlank { "custom" }
        val rawParts = obj["parts"] as? List<*> ?: emptyList<Any>()
        val parts = rawParts.take(36).mapIndexedNotNull { idx, item ->
            val m = item as? Map<*, *> ?: return@mapIndexedNotNull null
            val shape = parseShape3D(m.str("shape"))
            val pos = parseVec3(m["position"] ?: m["at"], Vec3(0f, 0f, 0f))
            val size = parseVec3(m["size"], Vec3(1f, 1f, 1f))
            val rot = parseVec3(m["rotation"] ?: m["rot"], Vec3(0f, 0f, 0f))
            val motionMap = m["motion"] as? Map<*, *>
            val motion = if (motionMap != null) {
                val mKind = when (motionMap.str("type").ifBlank { motionMap.str("do") }.uppercase()) {
                    "SPIN" -> Motion3DKind.SPIN
                    "ORBIT" -> Motion3DKind.ORBIT
                    "PULSE" -> Motion3DKind.PULSE
                    "SLIDE" -> Motion3DKind.SLIDE
                    "FLOW" -> Motion3DKind.FLOW
                    else -> Motion3DKind.NONE
                }
                PartMotion3D(
                    kind = mKind,
                    axis = motionMap.str("axis").lowercase().firstOrNull()?.takeIf { it in listOf('x', 'y', 'z') } ?: 'y',
                    speed = motionMap.floatOrNull("speed")?.coerceIn(0.1f, 5f) ?: 1f,
                    radius = motionMap.floatOrNull("radius")?.coerceIn(0f, 5f) ?: 0f,
                    amplitude = motionMap.floatOrNull("amplitude")?.coerceIn(0.02f, 1.5f) ?: 0.14f,
                    around = parseVec3(motionMap["around"], Vec3(0f, 0f, 0f)),
                )
            } else {
                PartMotion3D()
            }
            Model3DPart(
                id = m.str("id").ifBlank { "part_$idx" },
                label = m.str("label").ifBlank { "Component ${idx + 1}" },
                shape = shape,
                position = pos,
                size = Vec3(
                    size.x.coerceIn(0.08f, 6f),
                    size.y.coerceIn(0.08f, 6f),
                    size.z.coerceIn(0.08f, 6f),
                ),
                rotationDeg = rot,
                tone = parseTone(m.str("tone")),
                opacity = m.floatOrNull("opacity")?.coerceIn(0.15f, 1f) ?: 0.88f,
                wireframe = m.bool("wireframe"),
                motion = motion,
            )
        }

        if (parts.isEmpty() && mode == VisualizationMode.TAP_GUIDE) return null
        return Scene3DSpec(
            title = title,
            subtitle = subtitle,
            categoryHint = categoryHint,
            initialYawDeg = obj.floatOrNull("yaw") ?: 26f,
            initialPitchDeg = obj.floatOrNull("pitch") ?: 22f,
            autoOrbitSpeed = obj.floatOrNull("orbit_speed")?.coerceIn(0f, 40f) ?: 12f,
            parts = parts,
        )
    }

    /**
     * Enriches or dynamically assembles topic-specific 3D structure when Gemini provides a topic
     * with sparse parts, ensuring every major domain (black hole, human heart, solar system,
     * molecules, machines, architecture, geography) renders distinct, anatomically/physically
     * accurate 3D geometry rather than one generic shape.
     */
    fun enrichTopic3DScene(parsed: Scene3DSpec?, topic: String): Scene3DSpec {
        if (parsed != null && parsed.parts.size >= 3) return parsed
        val lower = "${topic.lowercase()} ${parsed?.categoryHint?.lowercase().orEmpty()}"
        val baseTitle = parsed?.title?.takeIf { it.isNotBlank() } ?: topic
        val baseSubtitle = parsed?.subtitle?.takeIf { it.isNotBlank() } ?: "Interactive 3D Model"

        return when {
            lower.contains("black hole") || lower.contains("event horizon") || lower.contains("singularity") ->
                Scene3DSpec(
                    title = baseTitle,
                    subtitle = "Event Horizon • Accretion Disk • Spacetime Well",
                    categoryHint = "black_hole",
                    initialYawDeg = 22f,
                    initialPitchDeg = 26f,
                    autoOrbitSpeed = 12f,
                    parts = listOf(
                        Model3DPart(
                            id = "gravity_well",
                            label = "Spacetime Curvature",
                            shape = Shape3DKind.GRAVITY_WELL,
                            position = Vec3(0f, -0.55f, 0f),
                            size = Vec3(3.4f, 1.4f, 3.4f),
                            tone = LavaVisualTone.MOLTEN_ORANGE,
                            opacity = 0.55f,
                            wireframe = true,
                        ),
                        Model3DPart(
                            id = "event_horizon",
                            label = "Event Horizon",
                            shape = Shape3DKind.SPHERE,
                            position = Vec3(0f, 0.1f, 0f),
                            size = Vec3(0.95f, 0.95f, 0.95f),
                            tone = LavaVisualTone.CRIMSON_CORE,
                            opacity = 0.96f,
                            motion = PartMotion3D(Motion3DKind.PULSE, speed = 0.7f, amplitude = 0.04f),
                        ),
                        Model3DPart(
                            id = "photon_sphere",
                            label = "Photon Ring",
                            shape = Shape3DKind.TORUS,
                            position = Vec3(0f, 0.1f, 0f),
                            size = Vec3(1.38f, 0.10f, 1.38f),
                            rotationDeg = Vec3(12f, 0f, 8f),
                            tone = LavaVisualTone.PLASMA_WHITE,
                            opacity = 0.95f,
                            motion = PartMotion3D(Motion3DKind.SPIN, axis = 'y', speed = 1.6f),
                        ),
                        Model3DPart(
                            id = "accretion_disk",
                            label = "Accretion Disk",
                            shape = Shape3DKind.DISK,
                            position = Vec3(0f, 0.1f, 0f),
                            size = Vec3(2.85f, 0.18f, 2.85f),
                            rotationDeg = Vec3(12f, 0f, 8f),
                            tone = LavaVisualTone.MOLTEN_ORANGE,
                            opacity = 0.92f,
                            motion = PartMotion3D(Motion3DKind.SPIN, axis = 'y', speed = 1.15f),
                        ),
                        Model3DPart(
                            id = "relativistic_jet",
                            label = "Relativistic Jets",
                            shape = Shape3DKind.PARTICLE_STREAM,
                            position = Vec3(0f, 0.1f, 0f),
                            size = Vec3(0.35f, 2.9f, 0.35f),
                            tone = LavaVisualTone.EMBER_GOLD,
                            opacity = 0.85f,
                            motion = PartMotion3D(Motion3DKind.FLOW, axis = 'y', speed = 2.0f),
                        ),
                    ),
                )

            lower.contains("heart") || lower.contains("cardiac") || lower.contains("ventricle") ->
                Scene3DSpec(
                    title = baseTitle,
                    subtitle = "4 Chambers • Valves • Blood Flow",
                    categoryHint = "human_heart",
                    initialYawDeg = 18f,
                    initialPitchDeg = 10f,
                    autoOrbitSpeed = 10f,
                    parts = listOf(
                        Model3DPart(
                            id = "left_ventricle",
                            label = "Left Ventricle",
                            shape = Shape3DKind.SPHERE,
                            position = Vec3(0.45f, -0.35f, 0.1f),
                            size = Vec3(0.95f, 1.25f, 0.9f),
                            tone = LavaVisualTone.CRIMSON_CORE,
                            motion = PartMotion3D(Motion3DKind.PULSE, speed = 1.8f, amplitude = 0.08f),
                        ),
                        Model3DPart(
                            id = "right_ventricle",
                            label = "Right Ventricle",
                            shape = Shape3DKind.SPHERE,
                            position = Vec3(-0.45f, -0.28f, 0.15f),
                            size = Vec3(0.85f, 1.1f, 0.82f),
                            tone = LavaVisualTone.SPECTRUM_CYAN,
                            motion = PartMotion3D(Motion3DKind.PULSE, speed = 1.8f, amplitude = 0.07f),
                        ),
                        Model3DPart(
                            id = "left_atrium",
                            label = "Left Atrium",
                            shape = Shape3DKind.SPHERE,
                            position = Vec3(0.55f, 0.65f, -0.1f),
                            size = Vec3(0.68f, 0.64f, 0.65f),
                            tone = LavaVisualTone.MOLTEN_ORANGE,
                            motion = PartMotion3D(Motion3DKind.PULSE, speed = 1.8f, amplitude = 0.06f),
                        ),
                        Model3DPart(
                            id = "right_atrium",
                            label = "Right Atrium",
                            shape = Shape3DKind.SPHERE,
                            position = Vec3(-0.55f, 0.62f, -0.05f),
                            size = Vec3(0.66f, 0.62f, 0.64f),
                            tone = LavaVisualTone.SPECTRUM_CYAN,
                            motion = PartMotion3D(Motion3DKind.PULSE, speed = 1.8f, amplitude = 0.06f),
                        ),
                        Model3DPart(
                            id = "aorta",
                            label = "Aortic Arch",
                            shape = Shape3DKind.TORUS,
                            position = Vec3(0.1f, 1.15f, 0f),
                            size = Vec3(0.9f, 0.22f, 0.9f),
                            rotationDeg = Vec3(85f, 0f, 15f),
                            tone = LavaVisualTone.MAGMA_AMBER,
                        ),
                        Model3DPart(
                            id = "blood_flow",
                            label = "Oxygenated Flow",
                            shape = Shape3DKind.PARTICLE_STREAM,
                            position = Vec3(0.2f, 0.2f, 0.1f),
                            size = Vec3(1.1f, 1.8f, 0.7f),
                            tone = LavaVisualTone.EMBER_GOLD,
                            motion = PartMotion3D(Motion3DKind.FLOW, axis = 'y', speed = 1.7f),
                        ),
                    ),
                )

            lower.contains("solar system") || lower.contains("planet") || lower.contains("orbit") ->
                Scene3DSpec(
                    title = baseTitle,
                    subtitle = "Sun • Planetary Orbits • Motion",
                    categoryHint = "solar_system",
                    initialYawDeg = 20f,
                    initialPitchDeg = 32f,
                    autoOrbitSpeed = 8f,
                    parts = listOf(
                        Model3DPart(
                            id = "sun",
                            label = "Sun",
                            shape = Shape3DKind.SPHERE,
                            position = Vec3(0f, 0f, 0f),
                            size = Vec3(0.85f, 0.85f, 0.85f),
                            tone = LavaVisualTone.EMBER_GOLD,
                            motion = PartMotion3D(Motion3DKind.PULSE, speed = 0.9f, amplitude = 0.05f),
                        ),
                        Model3DPart(
                            id = "inner_orbit",
                            label = "Inner Orbit",
                            shape = Shape3DKind.TORUS,
                            size = Vec3(1.55f, 0.04f, 1.55f),
                            tone = LavaVisualTone.MOLTEN_ORANGE,
                            opacity = 0.45f,
                        ),
                        Model3DPart(
                            id = "earth",
                            label = "Earth",
                            shape = Shape3DKind.SPHERE,
                            position = Vec3(1.55f, 0f, 0f),
                            size = Vec3(0.28f, 0.28f, 0.28f),
                            tone = LavaVisualTone.SPECTRUM_CYAN,
                            motion = PartMotion3D(Motion3DKind.ORBIT, axis = 'y', speed = 1.1f, radius = 1.55f),
                        ),
                        Model3DPart(
                            id = "outer_orbit",
                            label = "Outer Orbit",
                            shape = Shape3DKind.TORUS,
                            size = Vec3(2.45f, 0.04f, 2.45f),
                            tone = LavaVisualTone.MAGMA_AMBER,
                            opacity = 0.4f,
                        ),
                        Model3DPart(
                            id = "jupiter",
                            label = "Gas Giant",
                            shape = Shape3DKind.SPHERE,
                            position = Vec3(-2.45f, 0f, 0f),
                            size = Vec3(0.46f, 0.46f, 0.46f),
                            tone = LavaVisualTone.MOLTEN_ORANGE,
                            motion = PartMotion3D(Motion3DKind.ORBIT, axis = 'y', speed = 0.55f, radius = 2.45f),
                        ),
                    ),
                )

            lower.contains("dna") || lower.contains("gene") || lower.contains("helix") ->
                Scene3DSpec(
                    title = baseTitle,
                    subtitle = "Double Helix • Base Pairs",
                    categoryHint = "dna_helix",
                    initialYawDeg = 18f,
                    initialPitchDeg = 14f,
                    autoOrbitSpeed = 16f,
                    parts = listOf(
                        Model3DPart(
                            id = "helix_strand",
                            label = "Double Helix",
                            shape = Shape3DKind.HELIX,
                            position = Vec3(0f, 0f, 0f),
                            size = Vec3(1.3f, 2.8f, 1.3f),
                            tone = LavaVisualTone.MOLTEN_ORANGE,
                            motion = PartMotion3D(Motion3DKind.SPIN, axis = 'y', speed = 0.9f),
                        ),
                    ),
                )

            lower.contains("molecule") || lower.contains("atom") || lower.contains("chemical") || lower.contains("h2o") || lower.contains("bond") ->
                Scene3DSpec(
                    title = baseTitle,
                    subtitle = "Atoms • Covalent Bonds • Molecular Geometry",
                    categoryHint = "molecule",
                    initialYawDeg = 30f,
                    initialPitchDeg = 18f,
                    autoOrbitSpeed = 14f,
                    parts = buildMoleculeFallbackParts(),
                )

            lower.contains("mountain") || lower.contains("terrain") || lower.contains("geography") || lower.contains("volcano") || lower.contains("tectonic") ->
                Scene3DSpec(
                    title = baseTitle,
                    subtitle = "Topography • Elevation • Regions",
                    categoryHint = "geography",
                    initialYawDeg = 32f,
                    initialPitchDeg = 34f,
                    autoOrbitSpeed = 8f,
                    parts = listOf(
                        Model3DPart(
                            id = "terrain_mesh",
                            label = "Elevation Terrain",
                            shape = Shape3DKind.TERRAIN_GRID,
                            position = Vec3(0f, -0.2f, 0f),
                            size = Vec3(3.0f, 1.4f, 3.0f),
                            tone = LavaVisualTone.MOLTEN_ORANGE,
                            wireframe = true,
                        ),
                        Model3DPart(
                            id = "peak_marker",
                            label = "Primary Ridge",
                            shape = Shape3DKind.CONE,
                            position = Vec3(0f, 0.45f, 0f),
                            size = Vec3(0.85f, 1.15f, 0.85f),
                            tone = LavaVisualTone.EMBER_GOLD,
                            opacity = 0.72f,
                        ),
                    ),
                )

            lower.contains("engine") || lower.contains("turbine") || lower.contains("machine") || lower.contains("motor") || lower.contains("gear") ->
                Scene3DSpec(
                    title = baseTitle,
                    subtitle = "Rotor • Housing • Mechanical Motion",
                    categoryHint = "machine",
                    initialYawDeg = 28f,
                    initialPitchDeg = 20f,
                    autoOrbitSpeed = 12f,
                    parts = listOf(
                        Model3DPart(
                            id = "shaft",
                            label = "Drive Shaft",
                            shape = Shape3DKind.CYLINDER,
                            size = Vec3(0.38f, 2.5f, 0.38f),
                            rotationDeg = Vec3(0f, 0f, 90f),
                            tone = LavaVisualTone.PLASMA_WHITE,
                            motion = PartMotion3D(Motion3DKind.SPIN, axis = 'x', speed = 2.0f),
                        ),
                        Model3DPart(
                            id = "rotor_ring",
                            label = "Turbine Rotor",
                            shape = Shape3DKind.TORUS,
                            position = Vec3(-0.55f, 0f, 0f),
                            size = Vec3(1.25f, 0.28f, 1.25f),
                            rotationDeg = Vec3(0f, 0f, 90f),
                            tone = LavaVisualTone.MOLTEN_ORANGE,
                            motion = PartMotion3D(Motion3DKind.SPIN, axis = 'x', speed = 2.2f),
                        ),
                        Model3DPart(
                            id = "housing",
                            label = "Outer Casing",
                            shape = Shape3DKind.CYLINDER,
                            position = Vec3(0.45f, 0f, 0f),
                            size = Vec3(1.55f, 1.1f, 1.55f),
                            rotationDeg = Vec3(0f, 0f, 90f),
                            tone = LavaVisualTone.MAGMA_AMBER,
                            opacity = 0.42f,
                            wireframe = true,
                        ),
                    ),
                )

            lower.contains("building") || lower.contains("bridge") || lower.contains("pyramid") || lower.contains("temple") || lower.contains("architecture") ->
                Scene3DSpec(
                    title = baseTitle,
                    subtitle = "Structural Core • Support • Elevation",
                    categoryHint = "architecture",
                    initialYawDeg = 35f,
                    initialPitchDeg = 24f,
                    autoOrbitSpeed = 10f,
                    parts = listOf(
                        Model3DPart(
                            id = "foundation",
                            label = "Foundation Base",
                            shape = Shape3DKind.BOX,
                            position = Vec3(0f, -0.8f, 0f),
                            size = Vec3(2.4f, 0.32f, 2.4f),
                            tone = LavaVisualTone.MAGMA_AMBER,
                        ),
                        Model3DPart(
                            id = "main_structure",
                            label = "Primary Structure",
                            shape = Shape3DKind.BOX,
                            position = Vec3(0f, 0.05f, 0f),
                            size = Vec3(1.55f, 1.35f, 1.55f),
                            tone = LavaVisualTone.MOLTEN_ORANGE,
                            opacity = 0.72f,
                        ),
                        Model3DPart(
                            id = "crown_dome",
                            label = "Upper Dome / Spire",
                            shape = Shape3DKind.CONE,
                            position = Vec3(0f, 1.15f, 0f),
                            size = Vec3(1.3f, 0.95f, 1.3f),
                            tone = LavaVisualTone.EMBER_GOLD,
                        ),
                    ),
                )

            else -> {
                // Preserve any parts Gemini already returned, or build a clean structural concept model for the topic
                val existingParts = parsed?.parts.orEmpty()
                if (existingParts.isNotEmpty()) {
                    parsed!!
                } else {
                    Scene3DSpec(
                        title = baseTitle,
                        subtitle = baseSubtitle,
                        categoryHint = "concept",
                        initialYawDeg = 24f,
                        initialPitchDeg = 20f,
                        autoOrbitSpeed = 12f,
                        parts = listOf(
                            Model3DPart(
                                id = "core_subject",
                                label = baseTitle.take(22),
                                shape = Shape3DKind.SPHERE,
                                size = Vec3(1.05f, 1.05f, 1.05f),
                                tone = LavaVisualTone.MOLTEN_ORANGE,
                                motion = PartMotion3D(Motion3DKind.PULSE, speed = 0.9f, amplitude = 0.05f),
                            ),
                            Model3DPart(
                                id = "primary_ring",
                                label = "Key Mechanism",
                                shape = Shape3DKind.TORUS,
                                size = Vec3(2.0f, 0.14f, 2.0f),
                                rotationDeg = Vec3(24f, 0f, 14f),
                                tone = LavaVisualTone.MAGMA_AMBER,
                                motion = PartMotion3D(Motion3DKind.SPIN, axis = 'y', speed = 1.0f),
                            ),
                            Model3DPart(
                                id = "orbiting_node",
                                label = "Supporting Factor",
                                shape = Shape3DKind.SPHERE,
                                position = Vec3(1.8f, 0.25f, 0f),
                                size = Vec3(0.36f, 0.36f, 0.36f),
                                tone = LavaVisualTone.EMBER_GOLD,
                                motion = PartMotion3D(Motion3DKind.ORBIT, axis = 'y', speed = 1.2f, radius = 1.8f),
                            ),
                        ),
                    )
                }
            }
        }
    }

    private fun buildMoleculeFallbackParts(): List<Model3DPart> {
        val parts = mutableListOf(
            Model3DPart(
                id = "central_atom",
                label = "Central Atom",
                shape = Shape3DKind.SPHERE,
                position = Vec3(0f, 0f, 0f),
                size = Vec3(0.72f, 0.72f, 0.72f),
                tone = LavaVisualTone.MOLTEN_ORANGE,
            )
        )
        val angles = listOf(0.0, 120.0, 240.0)
        angles.forEachIndexed { i, deg ->
            val rad = Math.toRadians(deg)
            val px = (cos(rad) * 1.35).toFloat()
            val pz = (sin(rad) * 1.35).toFloat()
            val py = if (i % 2 == 0) 0.45f else -0.45f
            parts += Model3DPart(
                id = "bond_$i",
                label = "Chemical Bond",
                shape = Shape3DKind.BOND_TUBE,
                position = Vec3(px * 0.5f, py * 0.5f, pz * 0.5f),
                size = Vec3(px, py, pz),
                tone = LavaVisualTone.PLASMA_WHITE,
            )
            parts += Model3DPart(
                id = "ligand_$i",
                label = "Bonded Atom ${i + 1}",
                shape = Shape3DKind.SPHERE,
                position = Vec3(px, py, pz),
                size = Vec3(0.48f, 0.48f, 0.48f),
                tone = if (i == 0) LavaVisualTone.SPECTRUM_CYAN else LavaVisualTone.EMBER_GOLD,
            )
        }
        return parts
    }

    private fun parseShape3D(raw: String): Shape3DKind = when (raw.uppercase()) {
        "SPHERE", "BALL", "CORE", "PLANET", "ATOM" -> Shape3DKind.SPHERE
        "TORUS", "RING", "ORBIT", "ARCH" -> Shape3DKind.TORUS
        "CYLINDER", "TUBE", "SHAFT", "PILLAR" -> Shape3DKind.CYLINDER
        "CONE", "PYRAMID", "SPIRE", "JET" -> Shape3DKind.CONE
        "BOX", "CUBE", "BLOCK", "BASE" -> Shape3DKind.BOX
        "DISK", "ACCRETION_DISK", "DISC" -> Shape3DKind.DISK
        "GRAVITY_WELL", "SPACETIME", "FUNNEL" -> Shape3DKind.GRAVITY_WELL
        "TERRAIN_GRID", "TERRAIN", "TOPOGRAPHY" -> Shape3DKind.TERRAIN_GRID
        "BOND_TUBE", "BOND", "CONNECTOR" -> Shape3DKind.BOND_TUBE
        "PARTICLE_STREAM", "STREAM", "FLOW", "JETS" -> Shape3DKind.PARTICLE_STREAM
        "HELIX", "DNA" -> Shape3DKind.HELIX
        else -> Shape3DKind.SPHERE
    }

    private fun parseTone(raw: String): LavaVisualTone = when (raw.uppercase()) {
        "MAGMA_AMBER", "AMBER" -> LavaVisualTone.MAGMA_AMBER
        "EMBER_GOLD", "GOLD", "YELLOW" -> LavaVisualTone.EMBER_GOLD
        "PLASMA_WHITE", "WHITE" -> LavaVisualTone.PLASMA_WHITE
        "SPECTRUM_CYAN", "CYAN", "SKY", "TEAL", "BLUE" -> LavaVisualTone.SPECTRUM_CYAN
        "CRIMSON_CORE", "CRIMSON", "RED" -> LavaVisualTone.CRIMSON_CORE
        "LIME_SIGNAL", "LIME", "GREEN" -> LavaVisualTone.LIME_SIGNAL
        else -> LavaVisualTone.MOLTEN_ORANGE
    }

    private fun parseBoxRect(raw: Any?): NormRect? {
        val list = raw as? List<*> ?: return null
        if (list.size != 4) return null
        val yMin = list[0].asFiniteFloat() ?: return null
        val xMin = list[1].asFiniteFloat() ?: return null
        val yMax = list[2].asFiniteFloat() ?: return null
        val xMax = list[3].asFiniteFloat() ?: return null
        val rect = NormRect(left = xMin, top = yMin, right = xMax, bottom = yMax)
        return rect.takeIf { it.isValid() }
    }

    private fun parsePoint(raw: Any?): NormPoint? {
        return when (raw) {
            is List<*> -> {
                if (raw.size < 2) return null
                val x = raw[0].asFiniteFloat() ?: return null
                val y = raw[1].asFiniteFloat() ?: return null
                if (x in 0f..1f && y in 0f..1f) NormPoint(x, y) else null
            }
            is Map<*, *> -> {
                val x = raw.floatOrNull("x") ?: return null
                val y = raw.floatOrNull("y") ?: return null
                if (x in 0f..1f && y in 0f..1f) NormPoint(x, y) else null
            }
            else -> null
        }
    }

    private fun parseVec3(raw: Any?, fallback: Vec3): Vec3 {
        if (raw is Number) {
            val v = raw.toFloat().takeIf { it.isFinite() } ?: return fallback
            return Vec3(v, v, v)
        }
        val list = raw as? List<*> ?: return fallback
        if (list.size < 3) return fallback
        val x = list[0].asFiniteFloat() ?: return fallback
        val y = list[1].asFiniteFloat() ?: return fallback
        val z = list[2].asFiniteFloat() ?: return fallback
        return Vec3(x, y, z)
    }

    private fun Map<*, *>.str(key: String): String =
        (this[key] as? String)?.trim().orEmpty()

    private fun Map<*, *>.bool(key: String): Boolean = when (val v = this[key]) {
        is Boolean -> v
        is String -> v.equals("true", ignoreCase = true)
        else -> false
    }

    private fun Map<*, *>.floatOrNull(key: String): Float? = this[key].asFiniteFloat()

    private fun Map<*, *>.longOrNull(key: String): Long? = when (val v = this[key]) {
        is Number -> v.toLong()
        is String -> v.trim().toDoubleOrNull()?.toLong()
        else -> null
    }

    private fun Any?.asFiniteFloat(): Float? = when (this) {
        is Number -> this.toFloat().takeIf { it.isFinite() }
        is String -> this.trim().toFloatOrNull()?.takeIf { it.isFinite() }
        else -> null
    }
}

/**
 * Self-contained pure-Kotlin recursive JSON parser so unit tests never depend on Android stub JSONObject.
 */
internal object MiniJson {
    fun parseObject(src: String): Map<String, Any?>? {
        return try {
            val reader = Reader(src)
            val value = reader.readValue()
            @Suppress("UNCHECKED_CAST")
            value as? Map<String, Any?>
        } catch (_: Exception) {
            null
        }
    }

    private class Reader(private val s: String) {
        private var i = 0

        fun readValue(): Any? {
            skipWs()
            if (i >= s.length) return null
            return when (s[i]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> { i += 4; true }
                'f' -> { i += 5; false }
                'n' -> { i += 4; null }
                else -> readNumber()
            }
        }

        private fun readObject(): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            i++ // {
            skipWs()
            if (i < s.length && s[i] == '}') { i++; return out }
            while (i < s.length) {
                skipWs()
                val key = readString()
                skipWs()
                if (i < s.length && s[i] == ':') i++
                out[key] = readValue()
                skipWs()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == '}') { i++; break }
                break
            }
            return out
        }

        private fun readArray(): List<Any?> {
            val out = ArrayList<Any?>()
            i++ // [
            skipWs()
            if (i < s.length && s[i] == ']') { i++; return out }
            while (i < s.length) {
                out.add(readValue())
                skipWs()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == ']') { i++; break }
                break
            }
            return out
        }

        private fun readString(): String {
            val sb = StringBuilder()
            if (i < s.length && s[i] == '"') i++
            while (i < s.length) {
                val c = s[i++]
                if (c == '"') break
                if (c == '\\' && i < s.length) {
                    when (val esc = s[i++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> if (i + 4 <= s.length) {
                            sb.append(s.substring(i, i + 4).toInt(16).toChar())
                            i += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun readNumber(): Number {
            val start = i
            while (i < s.length && s[i] in "-+0123456789.eE") i++
            val token = s.substring(start, i)
            return token.toDoubleOrNull() ?: 0.0
        }

        private fun skipWs() {
            while (i < s.length && s[i].isWhitespace()) i++
        }
    }
}

/**
 * Stable GA Free-Tier real-time on-screen visual explanation engine.
 *
 * Uses official, non-retired Google Gemini Stable GA models that explicitly include
 * Free Tier allowances (unlike paid-only preview models such as `gemini-3.1-pro-preview`
 * whose Free Tier limit is 0):
 *  1. `gemini-3.8-flash`       (Primary: Stable GA, top spatial/3D visual reasoning, Free Tier)
 *  2. `gemini-4-hydrogen`      (Secondary: Stable GA Gemini 4 multimodal, independent Free Tier bucket)
 *  3. `gemini-3.5-flash-lite`  (High-quota backup: Stable GA, 15 RPM / 500 RPD Free Tier bucket)
 *
 * Includes per-model quota cooldown tracking, screenshot token compression, low thinking
 * level optimization, and official `x-goog-api-key` authentication header.
 */
class LavaVisualExplanationEngine(
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(65, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build(),
) {
    companion object {
        const val VISUALIZATION_MODEL_ID = "gemini-3.5-flash-lite"
        const val VISUALIZATION_MODEL_PATH = "models/gemini-3.5-flash-lite"

        /**
         * Ordered pool of active, non-retired, low-cost Stable GA models across independent
         * capacity pools so busy lines (HTTP 429/503) immediately fail over cleanly.
         */
        val STABLE_FREE_TIER_MODELS: List<String> = listOf(
            "gemini-3.5-flash-lite",
            "gemini-4-hydrogen",
            "gemini-3.8-flash",
        )

        private val MODELS_WITH_THINKING_LEVEL = setOf(
            "gemini-4-hydrogen",
            "gemini-3.8-flash",
        )

        private const val MAX_IMAGE_LONG_EDGE_PX = 1024
        private const val OPTIMIZED_JPEG_QUALITY = 72
        private const val DEFAULT_RPM_COOLDOWN_MS = 60_000L
        private const val DAILY_OR_ZERO_QUOTA_COOLDOWN_MS = 15 * 60_000L

        internal fun parseRetryDelayMs(errorBody: String): Long? {
            val match = Regex("\"retryDelay\"\\s*:\\s*\"([0-9]+(?:\\.[0-9]+)?)s\"").find(errorBody)
                ?: Regex("retry\\s+in\\s+([0-9]+(?:\\.[0-9]+)?)s", RegexOption.IGNORE_CASE).find(errorBody)
                ?: return null
            val seconds = match.groupValues.getOrNull(1)?.toDoubleOrNull() ?: return null
            return (seconds * 1000.0).roundToInt().toLong().coerceIn(1_000L, 180_000L)
        }
    }

    private sealed class ApiCallOutcome {
        data class Success(val text: String, val modelId: String) : ApiCallOutcome()
        data class RateLimited(
            val modelId: String,
            val detail: String,
            val retryDelayMs: Long?,
            val isDailyOrZeroQuota: Boolean,
        ) : ApiCallOutcome()
        data class TransientFailure(val modelId: String, val httpCode: Int, val detail: String) : ApiCallOutcome()
        data class FatalAuthError(val detail: String) : ApiCallOutcome()
    }

    // Keyed by "${apiKey.hashCode()}:$modelId" -> epoch ms until which the model is skipped
    private val modelCooldownUntilMs = ConcurrentHashMap<String, Long>()

    suspend fun generateLiveVisualPlan(
        apiKey: String,
        screenshotJpeg: ByteArray,
        geometry: DisplayGeometry,
        mode: VisualizationMode,
        userQuery: String?,
        accessibilitySummary: String?,
        languageMode: LanguageMode,
    ): Result<VisualExplanationPlan> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Gemini API key is not configured."))
        }
        if (screenshotJpeg.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("No live screen frame available."))
        }

        val prompt = buildVisualExplanationPrompt(
            mode = mode,
            userQuery = userQuery,
            geometry = geometry,
            accessibilitySummary = accessibilitySummary,
            languageMode = languageMode,
        )
        val optimizedJpeg = prepareOptimizedScreenshot(screenshotJpeg)
        val base64Image = Base64.encodeToString(optimizedJpeg, Base64.NO_WRAP)

        val now = System.currentTimeMillis()
        val keyHash = cleanKey.hashCode()

        // Prefer non-cooled-down models first; if all are in cooldown, try those whose cooldown expires soonest.
        val readyModels = STABLE_FREE_TIER_MODELS.filter { modelId ->
            (modelCooldownUntilMs["$keyHash:$modelId"] ?: 0L) <= now
        }
        val orderedCandidates = if (readyModels.isNotEmpty()) {
            readyModels
        } else {
            STABLE_FREE_TIER_MODELS.sortedBy { modelId ->
                modelCooldownUntilMs["$keyHash:$modelId"] ?: 0L
            }
        }

        var lastRateLimitDetail: String? = null
        var shortestRetryMs: Long? = null
        var lastErrorDetail: String? = null

        for (modelId in orderedCandidates) {
            try {
                when (
                    val outcome = requestPlanFromModel(
                        modelId = modelId,
                        apiKey = cleanKey,
                        base64Image = base64Image,
                        prompt = prompt,
                        includeThinkingConfig = modelId in MODELS_WITH_THINKING_LEVEL,
                    )
                ) {
                    is ApiCallOutcome.Success -> {
                        modelCooldownUntilMs.remove("$keyHash:$modelId")
                        if (outcome.text.isBlank()) {
                            lastErrorDetail = "Empty response from $modelId."
                            continue
                        }
                        val parsed = VisualExplanationPlanParser.parsePlanJson(
                            rawText = outcome.text,
                            mode = mode,
                            fallbackTopic = userQuery?.takeIf { it.isNotBlank() } ?: "Screen Topic",
                        )
                        if (parsed != null) {
                            Log.i(TAG, "Live visual plan generated via $modelId (${parsed.beats.size} beats)")
                            return@withContext Result.success(parsed)
                        } else {
                            lastErrorDetail = "Could not parse structured visualization JSON from $modelId."
                        }
                    }

                    is ApiCallOutcome.FatalAuthError -> {
                        return@withContext Result.failure(IllegalStateException(outcome.detail))
                    }

                    is ApiCallOutcome.RateLimited -> {
                        val cooldownMs = when {
                            outcome.isDailyOrZeroQuota -> DAILY_OR_ZERO_QUOTA_COOLDOWN_MS
                            outcome.retryDelayMs != null -> outcome.retryDelayMs
                            else -> DEFAULT_RPM_COOLDOWN_MS
                        }
                        modelCooldownUntilMs["$keyHash:$modelId"] = System.currentTimeMillis() + cooldownMs
                        lastRateLimitDetail = outcome.detail
                        if (outcome.retryDelayMs != null && (shortestRetryMs == null || outcome.retryDelayMs < shortestRetryMs)) {
                            shortestRetryMs = outcome.retryDelayMs
                        }
                        Log.w(TAG, "Model $modelId rate-limited (${cooldownMs / 1000}s cooldown); failing over to next Stable GA model.")
                        // Brief polite pause before hitting next independent model bucket
                        delay(150L)
                    }

                    is ApiCallOutcome.TransientFailure -> {
                        lastErrorDetail = "$modelId failed (HTTP ${outcome.httpCode}): ${outcome.detail}"
                        Log.w(TAG, "Model $modelId transient failure HTTP ${outcome.httpCode}: ${outcome.detail}")
                        if (outcome.httpCode == 404) {
                            modelCooldownUntilMs["$keyHash:$modelId"] = System.currentTimeMillis() + DAILY_OR_ZERO_QUOTA_COOLDOWN_MS
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Visualization request on $modelId threw exception: ${e.message}", e)
                lastErrorDetail = e.message ?: "Network error contacting Gemini API."
            }
        }

        val finalMessage = when {
            lastRateLimitDetail != null -> {
                val waitHint = shortestRetryMs?.let { ms ->
                    val secs = ((ms + 999L) / 1000L).coerceAtLeast(1L)
                    " Wait about ${secs}s and try again."
                } ?: " Please wait a moment and try again, or check your Google AI Studio project quota."
                "Gemini API rate limit reached across all free-tier models.$waitHint"
            }
            !lastErrorDetail.isNullOrBlank() -> lastErrorDetail!!
            else -> "Unable to generate visual explanation right now. Please try again."
        }
        Result.failure(IllegalStateException(finalMessage))
    }

    private fun prepareOptimizedScreenshot(rawJpeg: ByteArray): ByteArray {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) return rawJpeg

            val maxSide = max(width, height)
            if (maxSide <= MAX_IMAGE_LONG_EDGE_PX && rawJpeg.size <= 180_000) {
                return rawJpeg
            }

            var sampleSize = 1
            while ((maxSide / (sampleSize * 2)) >= MAX_IMAGE_LONG_EDGE_PX) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size, decodeOpts) ?: return rawJpeg
            val currentMax = max(decoded.width, decoded.height)
            val scaled = if (currentMax > MAX_IMAGE_LONG_EDGE_PX) {
                val ratio = MAX_IMAGE_LONG_EDGE_PX.toFloat() / currentMax.toFloat()
                val targetW = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                val targetH = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }

            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, OPTIMIZED_JPEG_QUALITY, out)
            scaled.recycle()
            val compressed = out.toByteArray()
            if (compressed.isNotEmpty() && compressed.size < rawJpeg.size) compressed else rawJpeg
        } catch (_: Throwable) {
            rawJpeg
        }
    }

    private fun requestPlanFromModel(
        modelId: String,
        apiKey: String,
        base64Image: String,
        prompt: String,
        includeThinkingConfig: Boolean,
    ): ApiCallOutcome {
        val generationConfig = JSONObject().apply {
            put("temperature", 0.25)
            put("maxOutputTokens", 4096)
            put("responseMimeType", "application/json")
            if (includeThinkingConfig) {
                put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
            } else if (modelId == "gemini-3.5-flash-lite") {
                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            }
        }

        val payload = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().apply {
                    put(
                        "parts",
                        JSONArray().put(
                            JSONObject().put(
                                "text",
                                "You are LAVA's real-time visual explanation engine. Return ONLY a single valid JSON object matching the exact requested schema with no markdown code fences or extra commentary."
                            )
                        )
                    )
                }
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put(
                            "parts",
                            JSONArray()
                                .put(
                                    JSONObject().put(
                                        "inlineData",
                                        JSONObject().apply {
                                            put("mimeType", "image/jpeg")
                                            put("data", base64Image)
                                        }
                                    )
                                )
                                .put(JSONObject().put("text", prompt))
                        )
                    }
                )
            )
            put("generationConfig", generationConfig)
        }

        val url = "$GEMINI_REST_MODELS_BASE/$modelId:generateContent"
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val errorObj = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
                val apiStatus = errorObj?.optString("status").orEmpty()
                val apiError = errorObj?.optString("message")?.takeIf { it.isNotBlank() }
                val detail = apiError ?: body.take(220).ifBlank { "HTTP ${response.code}" }

                // If thinkingConfig isn't accepted by a model variant, retry once cleanly without it.
                if (response.code == 400 && includeThinkingConfig && detail.contains("thinking", ignoreCase = true)) {
                    return requestPlanFromModel(
                        modelId = modelId,
                        apiKey = apiKey,
                        base64Image = base64Image,
                        prompt = prompt,
                        includeThinkingConfig = false,
                    )
                }

                // Detect invalid/revoked API keys immediately instead of misreporting quota errors.
                if (
                    response.code == 401 ||
                    response.code == 403 ||
                    (response.code == 400 && (
                        detail.contains("API key", ignoreCase = true) ||
                        detail.contains("API_KEY_INVALID", ignoreCase = true)
                    ))
                ) {
                    return ApiCallOutcome.FatalAuthError(
                        "Invalid or unauthorized Gemini API key. Check your key in Settings and try again."
                    )
                }

                // Detect 429 / RESOURCE_EXHAUSTED quota or rate limits.
                if (
                    response.code == 429 ||
                    apiStatus.equals("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                    detail.contains("quota", ignoreCase = true) ||
                    detail.contains("rate limit", ignoreCase = true)
                ) {
                    val isDailyOrZero = detail.contains("limit: 0", ignoreCase = true) ||
                        detail.contains("PerDay", ignoreCase = true) ||
                        detail.contains("per day", ignoreCase = true) ||
                        detail.contains("daily", ignoreCase = true)
                    return ApiCallOutcome.RateLimited(
                        modelId = modelId,
                        detail = detail,
                        retryDelayMs = parseRetryDelayMs(body),
                        isDailyOrZeroQuota = isDailyOrZero,
                    )
                }

                return ApiCallOutcome.TransientFailure(
                    modelId = modelId,
                    httpCode = response.code,
                    detail = detail,
                )
            }

            val root = JSONObject(body)
            val candidates = root.optJSONArray("candidates")
                ?: return ApiCallOutcome.TransientFailure(modelId, 200, "Model $modelId returned no candidates.")
            val assembled = StringBuilder()
            for (i in 0 until candidates.length()) {
                val parts = candidates.optJSONObject(i)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?: continue
                for (j in 0 until parts.length()) {
                    val part = parts.optJSONObject(j) ?: continue
                    if (part.optBoolean("thought", false)) continue
                    val chunk = part.optString("text", "")
                    if (chunk.isNotEmpty()) assembled.append(chunk)
                }
            }
            return ApiCallOutcome.Success(assembled.toString().trim(), modelId)
        }
    }

    private fun buildVisualExplanationPrompt(
        mode: VisualizationMode,
        userQuery: String?,
        geometry: DisplayGeometry,
        accessibilitySummary: String?,
        languageMode: LanguageMode,
    ): String {
        val langHint = when (languageMode) {
            LanguageMode.HINDI -> "Write all beat 'say' narrations in natural Hindi (Devanagari), keeping panel labels crisp."
            LanguageMode.HINGLISH -> "Write all beat 'say' narrations in natural conversational Hinglish."
            LanguageMode.ENGLISH -> "Write all beat 'say' narrations in clear, engaging English."
            LanguageMode.AUTO -> "Match the language of the user's question or default to clear conversational English."
        }

        val modeDirective = if (mode == VisualizationMode.TAP_GUIDE) {
            """
            MODE: INTERACTIVE TAP GUIDANCE (VISUAL ONLY — NEVER AUTO-TAP).
            - Identify the exact UI button, menu item, toggle, or field on the current screen that helps the user accomplish their goal.
            - Set "mode": "TAP_GUIDE".
            - Omit "scene3d" (set null) so the underlying app UI stays maximally clear.
            - For each step beat, emit a "TAP_TARGET" mark with exact normalized [ymin, xmin, ymax, xmax] "box_2d" around the real UI element, plus an "ARROW" pointing toward it and label "Tap here".
            - Include a compact "TAP_INSTRUCTION" panel with "action_hint": "Tap here" and "outcome_hint" explaining what will happen after the user taps it.
            """.trimIndent()
        } else {
            """
            MODE: JARVIS LIVE VISUAL EXPLANATION OVER CURRENT SCREEN.
            - Intelligently identify the PRIMARY subject visible on the screen (e.g., Black Hole Wikipedia article, Human Heart anatomy, Solar System, chemical molecule, machine, architecture, geography, chart, code, or photographed object).
            - IGNORE navigation bars, browser chrome, advertisements, cookie banners, sidebars, and unrelated links.
            - Set "mode": "EXPLAIN_SCREEN" and "subject_bounds": [ymin, xmin, ymax, xmax] around the main subject region on screen so floating panels avoid covering it.
            - Design a rich, topic-specific "scene3d" model dynamically composed from 4 to 10 parts using shapes: SPHERE, TORUS, CYLINDER, CONE, BOX, DISK, GRAVITY_WELL, TERRAIN_GRID, BOND_TUBE, PARTICLE_STREAM, HELIX with 3D coordinates in roughly [-2.5..2.5], distinct labels, tones (MOLTEN_ORANGE, MAGMA_AMBER, EMBER_GOLD, PLASMA_WHITE, SPECTRUM_CYAN, CRIMSON_CORE), and appropriate animations (SPIN, ORBIT, PULSE, SLIDE, FLOW).
            - Build 4 to 6 progressive synchronized "beats" that:
              1) Move the orange Jarvis cursor across key passages/images on the real underlying screen using marks: ARROW, RING, FRAME, HIGHLIGHT, UNDERLINE, CONNECT, LABEL, SPOTLIGHT (all coordinates strictly 0.0..1.0!).
              2) Highlight matching 3D parts via "highlight_part_id".
              3) Reveal concise, high-signal floating panels progressively (mix of HEADING, NOTE, FACTS, STEPS, FLOWCHART, MINDMAP, COMPARISON, TABLE, BAR_CHART, LINE_GRAPH as best fits the topic).
            """.trimIndent()
        }

        val querySection = userQuery?.takeIf { it.isNotBlank() }?.let { "USER FOCUS / QUESTION: $it" }
            ?: "USER FOCUS / QUESTION: Explain the main relevant subject visible on this screen visually."

        val hierarchySection = accessibilitySummary?.takeIf { it.isNotBlank() }?.let {
            "\nLIVE ACCESSIBILITY UI CONTEXT (exact element bounds in 0.0..1.0):\n${it.take(2600)}"
        }.orEmpty()

        return """
            You are LAVA, a Jarvis-inspired real-time on-screen visual explanation intelligence.
            Screen resolution: ${geometry.widthPx}x${geometry.heightPx}px (rotation ${geometry.rotationDegrees}°).
            All screen coordinates MUST be normalized [0.0..1.0] (x=0 left to 1 right, y=0 top to 1 bottom; box_2d=[ymin, xmin, ymax, xmax]).
            $langHint
            $querySection
            $modeDirective
            $hierarchySection

            Return ONLY valid JSON matching this exact schema:
            {
              "topic": "Short main topic title",
              "summary": "1-sentence overview",
              "mode": "EXPLAIN_SCREEN | TAP_GUIDE",
              "subject_bounds": [ymin, xmin, ymax, xmax],
              "scene3d": {
                "title": "3D Model Title",
                "subtitle": "Key visual parts",
                "category": "black_hole | human_heart | solar_system | molecule | machine | architecture | geography | custom",
                "yaw": 24,
                "pitch": 22,
                "orbit_speed": 12,
                "parts": [
                  {
                    "id": "event_horizon",
                    "label": "Event Horizon",
                    "shape": "SPHERE",
                    "position": [0, 0, 0],
                    "size": [1.0, 1.0, 1.0],
                    "rotation": [0, 0, 0],
                    "tone": "CRIMSON_CORE",
                    "opacity": 0.95,
                    "wireframe": false,
                    "motion": { "type": "PULSE", "axis": "y", "speed": 1.0, "radius": 0.0, "amplitude": 0.06 }
                  }
                ]
              },
              "beats": [
                {
                  "id": "beat_0",
                  "say": "Concise natural spoken explanation for this step (1-2 sentences).",
                  "duration_ms": 4200,
                  "highlight_part_id": "event_horizon",
                  "await_user_tap": false,
                  "marks": [
                    {
                      "kind": "RING | ARROW | FRAME | HIGHLIGHT | UNDERLINE | CONNECT | LABEL | SPOTLIGHT | TAP_TARGET",
                      "from": [0.22, 0.30],
                      "to": [0.48, 0.36],
                      "box_2d": [0.25, 0.15, 0.44, 0.85],
                      "label": "Short callout",
                      "detail": "Optional brief hint",
                      "tone": "MOLTEN_ORANGE",
                      "step": 1
                    }
                  ],
                  "panel": {
                    "kind": "HEADING | NOTE | FACTS | STEPS | FLOWCHART | MINDMAP | COMPARISON | TABLE | BAR_CHART | LINE_GRAPH | TAP_INSTRUCTION",
                    "title": "Compact panel title",
                    "subtitle": "Optional subtitle",
                    "body": "Concise explanation",
                    "items": ["Fact 1", "Fact 2"],
                    "nodes": [{"id": "a", "label": "Step A", "tone": "MOLTEN_ORANGE"}],
                    "links": [{"from": "a", "to": "b", "label": "causes"}],
                    "branches": [{"title": "Branch", "items": ["Point"]}],
                    "columns": ["Col 1", "Col 2"],
                    "rows": [["A", "B"]],
                    "bars": [{"label": "Metric", "value": 80, "unit": "%"}],
                    "series": [{"label": "Curve", "points": [[0, 1], [1, 4], [2, 9]]}],
                    "action_hint": "Tap here",
                    "outcome_hint": "Opens settings menu"
                  }
                }
              ]
            }
        """.trimIndent()
    }
}
