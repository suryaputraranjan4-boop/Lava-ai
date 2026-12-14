package com.example.visualization

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Interactive real-time native Android 3D holographic viewport for Lava AI's live overlay.
 *
 * Renders topic-specific 3D scenes with Z-sorted painter rendering, frame-rate-independent
 * camera damping, inertial drag-to-orbit rotation, smooth pinch/button zoom, blended
 * active-beat component highlighting, and exponentially damped callout labels.
 */
class Lava3DViewportView(
    context: Context,
    private val onDragWindowBy: (dx: Int, dy: Int) -> Unit,
    private val onToggleExpand: () -> Unit,
    private val onClose3D: () -> Unit,
) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private var scene: Scene3DSpec? = null
    private var highlightedPartId: String? = null
    private var isExpanded = false
    private var isPaused = false

    private var yawDeg = 24f
    private var targetYawDeg = 24f
    private var pitchDeg = 22f
    private var targetPitchDeg = 22f
    private var zoomScale = 1.0f
    private var targetZoomScale = 1.0f
    private var yawVelocityDeg = 0f
    private var pitchVelocityDeg = 0f

    private var animTimeSec = 0f
    private var lastFrameMs = SystemClock.uptimeMillis()
    private var sceneRevealStartMs = SystemClock.uptimeMillis()

    private val partHighlightBlend = mutableMapOf<String, Float>()
    private val labelSmoothedPos = mutableMapOf<String, PointF>()

    private var cachedGlowShader: RadialGradient? = null
    private var cachedGlowW = -1
    private var cachedGlowH = -1

    private enum class DragMode { NONE, MOVE_WINDOW, ORBIT_3D }
    private var dragMode = DragMode.NONE
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var lastLocalX = 0f
    private var lastLocalY = 0f
    private var lastMoveMs = 0L

    private val headerHeightPx = dp(34f)
    private val btnExpandRect = RectF()
    private val btnZoomInRect = RectF()
    private val btnZoomOutRect = RectF()
    private val btnCloseRect = RectF()

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                targetZoomScale = (targetZoomScale * detector.scaleFactor).coerceIn(0.55f, 2.2f)
                postInvalidateOnAnimation()
                return true
            }
        }
    )

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(226, 12, 10, 9)
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = Color.argb(185, 255, 90, 31)
    }

    private val headerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(220, 24, 18, 15)
    }

    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFF8F4F0")
        textSize = dp(11.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFB347")
        textSize = dp(9.5f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    private val wirePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(218, 15, 12, 11)
    }

    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFF8F4F0")
        textSize = dp(9.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    private val cardRect = RectF()
    private val scratchRect = RectF()
    private val scratchPath = Path()

    private data class ProjectedDrawOp(
        val depth: Float,
        val draw: (Canvas) -> Unit,
    )

    private data class ProjectedLabel(
        val partId: String,
        val text: String,
        val sx: Float,
        val sy: Float,
        val depth: Float,
        val color: Int,
        val highlightWeight: Float,
    )

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun setScene(newScene: Scene3DSpec?) {
        val isNewScene = scene?.title != newScene?.title || scene?.parts?.size != newScene?.parts?.size
        scene = newScene
        if (newScene != null) {
            if (isNewScene) {
                yawDeg = newScene.initialYawDeg - 14f
                targetYawDeg = newScene.initialYawDeg
                pitchDeg = newScene.initialPitchDeg
                targetPitchDeg = newScene.initialPitchDeg
                zoomScale = 0.88f
                targetZoomScale = 1.0f
                yawVelocityDeg = 0f
                pitchVelocityDeg = 0f
                partHighlightBlend.clear()
                labelSmoothedPos.clear()
                sceneRevealStartMs = SystemClock.uptimeMillis()
            }
            lastFrameMs = SystemClock.uptimeMillis()
            postInvalidateOnAnimation()
        } else {
            invalidate()
        }
    }

    fun setHighlightedPart(partId: String?) {
        highlightedPartId = partId
        postInvalidateOnAnimation()
    }

    fun setExpandedState(expanded: Boolean) {
        isExpanded = expanded
        invalidate()
    }

    fun setPaused(paused: Boolean) {
        isPaused = paused
        lastFrameMs = SystemClock.uptimeMillis()
        if (!paused) postInvalidateOnAnimation()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastRawX = event.rawX
                lastRawY = event.rawY
                lastLocalX = event.x
                lastLocalY = event.y
                lastMoveMs = SystemClock.uptimeMillis()
                yawVelocityDeg = 0f
                pitchVelocityDeg = 0f

                if (btnCloseRect.contains(event.x, event.y)) {
                    onClose3D()
                    return true
                }
                if (btnExpandRect.contains(event.x, event.y)) {
                    onToggleExpand()
                    return true
                }
                if (btnZoomInRect.contains(event.x, event.y)) {
                    targetZoomScale = (targetZoomScale + 0.22f).coerceAtMost(2.2f)
                    postInvalidateOnAnimation()
                    return true
                }
                if (btnZoomOutRect.contains(event.x, event.y)) {
                    targetZoomScale = (targetZoomScale - 0.22f).coerceAtLeast(0.55f)
                    postInvalidateOnAnimation()
                    return true
                }

                dragMode = if (event.y <= headerHeightPx) DragMode.MOVE_WINDOW else DragMode.ORBIT_3D
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (scaleDetector.isInProgress) return true
                when (dragMode) {
                    DragMode.MOVE_WINDOW -> {
                        val dx = (event.rawX - lastRawX).toInt()
                        val dy = (event.rawY - lastRawY).toInt()
                        if (dx != 0 || dy != 0) {
                            onDragWindowBy(dx, dy)
                            lastRawX = event.rawX
                            lastRawY = event.rawY
                        }
                    }
                    DragMode.ORBIT_3D -> {
                        val now = SystemClock.uptimeMillis()
                        val dt = ((now - lastMoveMs).coerceIn(8L, 64L)) / 1000f
                        val dx = event.x - lastLocalX
                        val dy = event.y - lastLocalY
                        val dYaw = dx * 0.55f
                        val dPitch = dy * 0.45f
                        targetYawDeg += dYaw
                        targetPitchDeg = (targetPitchDeg + dPitch).coerceIn(-75f, 75f)
                        yawVelocityDeg = (dYaw / dt).coerceIn(-220f, 220f)
                        pitchVelocityDeg = (dPitch / dt).coerceIn(-160f, 160f)
                        lastLocalX = event.x
                        lastLocalY = event.y
                        lastMoveMs = now
                        postInvalidateOnAnimation()
                    }
                    DragMode.NONE -> Unit
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragMode = DragMode.NONE
                postInvalidateOnAnimation()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val activeScene = scene ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        val dtSec = ((now - lastFrameMs).coerceIn(1L, 33L)) / 1000f
        lastFrameMs = now

        val revealRaw = ((now - sceneRevealStartMs).coerceAtLeast(0L).toFloat() / 420f).coerceIn(0f, 1f)
        val revealEased = easeOutCubic(revealRaw)

        if (!isPaused) {
            animTimeSec += dtSec
            if (dragMode != DragMode.ORBIT_3D) {
                targetYawDeg += (yawVelocityDeg + activeScene.autoOrbitSpeed) * dtSec
                targetPitchDeg = (targetPitchDeg + pitchVelocityDeg * dtSec).coerceIn(-75f, 75f)
                val inertiaDecay = exp(-4.8f * dtSec)
                yawVelocityDeg *= inertiaDecay
                pitchVelocityDeg *= inertiaDecay
            }
        }

        val camFollow = 1f - exp(-12f * dtSec)
        yawDeg += (targetYawDeg - yawDeg) * camFollow
        pitchDeg += (targetPitchDeg - pitchDeg) * camFollow
        zoomScale += (targetZoomScale - zoomScale) * camFollow

        cardRect.set(dp(1f), dp(1f), w - dp(1f), h - dp(1f))
        canvas.drawRoundRect(cardRect, dp(16f), dp(16f), bgPaint)

        val stageCenterX = w * 0.5f
        val stageCenterY = headerHeightPx + (h - headerHeightPx) * 0.52f
        val glowRadius = min(w, h - headerHeightPx) * 0.52f
        if (cachedGlowShader == null || cachedGlowW != width || cachedGlowH != height) {
            cachedGlowW = width
            cachedGlowH = height
            cachedGlowShader = RadialGradient(
                stageCenterX,
                stageCenterY,
                glowRadius.coerceAtLeast(10f),
                intArrayOf(Color.argb(56, 255, 90, 31), Color.TRANSPARENT),
                null,
                Shader.TileMode.CLAMP,
            )
        }
        fillPaint.shader = cachedGlowShader
        canvas.drawCircle(stageCenterX, stageCenterY, glowRadius, fillPaint)
        fillPaint.shader = null

        canvas.save()
        canvas.clipRect(dp(2f), headerHeightPx, w - dp(2f), h - dp(2f))
        drawHologramGridFloor(canvas, stageCenterX, stageCenterY, glowRadius, revealEased)
        val stageScale = min(w, h - headerHeightPx) * 0.34f * zoomScale * lerp(0.86f, 1.0f, revealEased)
        renderScene3D(canvas, activeScene, stageCenterX, stageCenterY, stageScale, dtSec, revealEased)
        canvas.restore()

        scratchRect.set(dp(1f), dp(1f), w - dp(1f), headerHeightPx)
        canvas.drawRoundRect(scratchRect, dp(16f), dp(16f), headerBgPaint)
        canvas.drawRect(dp(1f), headerHeightPx * 0.5f, w - dp(1f), headerHeightPx, headerBgPaint)
        canvas.drawRoundRect(cardRect, dp(16f), dp(16f), borderPaint)

        val btnSize = dp(24f)
        val btnTop = (headerHeightPx - btnSize) * 0.5f
        btnCloseRect.set(w - dp(6f) - btnSize, btnTop, w - dp(6f), btnTop + btnSize)
        btnExpandRect.set(btnCloseRect.left - dp(4f) - btnSize, btnTop, btnCloseRect.left - dp(4f), btnTop + btnSize)
        btnZoomInRect.set(w - dp(8f) - btnSize, h - dp(8f) - btnSize, w - dp(8f), h - dp(8f))
        btnZoomOutRect.set(btnZoomInRect.left - dp(6f) - btnSize, h - dp(8f) - btnSize, btnZoomInRect.left - dp(6f), h - dp(8f))

        val titleMaxChars = ((btnExpandRect.left - dp(16f)) / dp(6.8f)).toInt().coerceAtLeast(8)
        canvas.drawText(
            "3D • ${activeScene.title}".take(titleMaxChars),
            dp(10f),
            headerHeightPx * 0.65f,
            titlePaint,
        )

        drawTinyPillButton(canvas, btnExpandRect, if (isExpanded) "−" else "⤢")
        drawTinyPillButton(canvas, btnCloseRect, "✕")
        drawTinyPillButton(canvas, btnZoomOutRect, "-")
        drawTinyPillButton(canvas, btnZoomInRect, "+")

        canvas.drawText(
            activeScene.subtitle.ifBlank { "Drag to orbit • Pinch to zoom" }.take(28),
            dp(10f),
            h - dp(12f),
            subPaint,
        )

        val stillSettling = !isPaused ||
            revealRaw < 1f ||
            kotlin.math.abs(targetYawDeg - yawDeg) > 0.05f ||
            kotlin.math.abs(targetPitchDeg - pitchDeg) > 0.05f ||
            kotlin.math.abs(targetZoomScale - zoomScale) > 0.002f
        if (stillSettling) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawTinyPillButton(canvas: Canvas, rect: RectF, symbol: String) {
        labelBgPaint.alpha = 210
        canvas.drawRoundRect(rect, dp(7f), dp(7f), labelBgPaint)
        wirePaint.color = Color.argb(150, 255, 130, 58)
        wirePaint.strokeWidth = dp(1f)
        canvas.drawRoundRect(rect, dp(7f), dp(7f), wirePaint)
        val tw = titlePaint.measureText(symbol)
        canvas.drawText(symbol, rect.centerX() - tw * 0.5f, rect.centerY() + dp(4f), titlePaint)
    }

    private fun drawHologramGridFloor(canvas: Canvas, cx: Float, cy: Float, radius: Float, alphaMul: Float) {
        wirePaint.color = Color.argb((34 * alphaMul).toInt().coerceIn(0, 255), 255, 130, 58)
        wirePaint.strokeWidth = dp(0.9f)
        canvas.drawCircle(cx, cy, radius * 0.85f, wirePaint)
        canvas.drawCircle(cx, cy, radius * 0.52f, wirePaint)
        canvas.drawLine(cx - radius, cy, cx + radius, cy, wirePaint)
        canvas.drawLine(cx, cy - radius * 0.85f, cx, cy + radius * 0.85f, wirePaint)
    }

    private fun renderScene3D(
        canvas: Canvas,
        activeScene: Scene3DSpec,
        cx: Float,
        cy: Float,
        scale: Float,
        dtSec: Float,
        revealAlpha: Float,
    ) {
        val yawRad = Math.toRadians(yawDeg.toDouble()).toFloat()
        val pitchRad = Math.toRadians(pitchDeg.toDouble()).toFloat()
        val cosY = cos(yawRad)
        val sinY = sin(yawRad)
        val cosP = cos(pitchRad)
        val sinP = sin(pitchRad)

        val camDist = 6.2f
        val highlightFollow = 1f - exp(-9f * dtSec)
        val hotGoldColor = Color.parseColor("#FFFFD580")

        fun project(wx: Float, wy: Float, wz: Float): Triple<Float, Float, Float> {
            val rx = wx * cosY - wz * sinY
            val rz = wx * sinY + wz * cosY
            val ry = wy * cosP - rz * sinP
            val fz = wy * sinP + rz * cosP
            val persp = camDist / (camDist - fz).coerceAtLeast(1.2f)
            return Triple(cx + rx * scale * persp, cy - ry * scale * persp, fz)
        }

        val ops = mutableListOf<ProjectedDrawOp>()
        val labels = mutableListOf<ProjectedLabel>()

        for (part in activeScene.parts) {
            val isHotTarget = highlightedPartId != null &&
                (part.id.equals(highlightedPartId, ignoreCase = true) ||
                    part.label.contains(highlightedPartId!!, ignoreCase = true))
            val prevBlend = partHighlightBlend[part.id] ?: if (isHotTarget) 1f else 0f
            val hotWeight = lerp(prevBlend, if (isHotTarget) 1f else 0f, highlightFollow)
            partHighlightBlend[part.id] = hotWeight

            val toneColor = JarvisInkCanvasView.toneToColor(part.tone)
            val baseColor = blendColor(toneColor, hotGoldColor, hotWeight)
            val center = animatedPartPosition(part, animTimeSec)
            val pulseMul = if (part.motion.kind == Motion3DKind.PULSE) {
                1f + sin(animTimeSec * part.motion.speed * 3.0f) * part.motion.amplitude
            } else {
                1f
            }
            val highlightScale = 1f + hotWeight * (0.06f + 0.025f * sin(animTimeSec * 4.5f))
            val spinAngle = if (part.motion.kind == Motion3DKind.SPIN) {
                animTimeSec * part.motion.speed * 1.35f
            } else {
                0f
            }

            val sx = part.size.x * pulseMul * highlightScale
            val sy = part.size.y * pulseMul * highlightScale
            val sz = part.size.z * pulseMul * highlightScale

            val (pcx, pcy, pDepth) = project(center.x, center.y, center.z)
            if (part.label.isNotBlank()) {
                labels.add(ProjectedLabel(part.id, part.label, pcx, pcy, pDepth, baseColor, hotWeight))
            }

            when (part.shape) {
                Shape3DKind.SPHERE -> {
                    val radiusPx = (max(sx, sy) * 0.5f * scale * (camDist / (camDist - pDepth).coerceAtLeast(1.2f)))
                        .coerceIn(dp(6f), dp(82f))
                    ops.add(
                        ProjectedDrawOp(pDepth) { c ->
                            val isBlackCore = part.id.contains("horizon", ignoreCase = true) ||
                                part.id.contains("black", ignoreCase = true)
                            fillPaint.shader = RadialGradient(
                                pcx - radiusPx * 0.28f,
                                pcy - radiusPx * 0.28f,
                                radiusPx * 1.15f,
                                if (isBlackCore) {
                                    intArrayOf(
                                        Color.argb((255 * revealAlpha).toInt(), 8, 5, 5),
                                        Color.argb((255 * revealAlpha).toInt(), 18, 8, 6),
                                        Color.argb((235 * revealAlpha).toInt(), 255, 110, 40),
                                    )
                                } else {
                                    intArrayOf(
                                        Color.argb((part.opacity * 235 * revealAlpha).toInt(), 255, 232, 200),
                                        Color.argb((part.opacity * 210 * revealAlpha).toInt(), Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor)),
                                        Color.argb((part.opacity * 170 * revealAlpha).toInt(), 30, 12, 8),
                                    )
                                },
                                floatArrayOf(0f, 0.62f, 1f),
                                Shader.TileMode.CLAMP,
                            )
                            c.drawCircle(pcx, pcy, radiusPx, fillPaint)
                            fillPaint.shader = null

                            val ribAlpha = (lerp(135f, 245f, hotWeight) * revealAlpha).toInt().coerceIn(0, 255)
                            wirePaint.color = Color.argb(ribAlpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                            wirePaint.strokeWidth = dp(lerp(1.1f, 2.0f, hotWeight))
                            c.drawCircle(pcx, pcy, radiusPx, wirePaint)
                            scratchRect.set(pcx - radiusPx, pcy - radiusPx * 0.36f, pcx + radiusPx, pcy + radiusPx * 0.36f)
                            c.drawOval(scratchRect, wirePaint)
                        }
                    )
                }

                Shape3DKind.TORUS, Shape3DKind.DISK -> {
                    val rings = if (part.shape == Shape3DKind.DISK) 5 else 2
                    val tiltX = Math.toRadians(part.rotationDeg.x.toDouble()).toFloat()
                    val tiltZ = Math.toRadians(part.rotationDeg.z.toDouble()).toFloat()
                    for (rIdx in 0 until rings) {
                        val frac = if (rings == 1) 1f else 0.42f + (rIdx.toFloat() / (rings - 1)) * 0.58f
                        val rad = sx * 0.5f * frac
                        val segs = 36
                        val pts = List(segs + 1) { k ->
                            val a = (k.toFloat() / segs) * (2f * PI.toFloat()) + spinAngle * (1.2f - frac * 0.4f)
                            val lx = cos(a) * rad
                            val lz = sin(a) * rad
                            val (tx, ty, tz) = rotateLocal(lx, 0f, lz, tiltX, tiltZ)
                            project(center.x + tx, center.y + ty, center.z + tz)
                        }
                        val avgDepth = pts.map { it.third }.average().toFloat()
                        ops.add(
                            ProjectedDrawOp(avgDepth) { c ->
                                scratchPath.reset()
                                scratchPath.moveTo(pts[0].first, pts[0].second)
                                for (k in 1 until pts.size) scratchPath.lineTo(pts[k].first, pts[k].second)
                                val alpha = ((part.opacity * (1f - rIdx * 0.12f)) * 240 * revealAlpha).toInt().coerceIn(0, 255)
                                wirePaint.color = Color.argb(alpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                                val baseW = if (part.shape == Shape3DKind.DISK) 2.5f else 2.0f
                                wirePaint.strokeWidth = dp(lerp(baseW, 3.1f, hotWeight))
                                c.drawPath(scratchPath, wirePaint)
                            }
                        )
                    }
                }

                Shape3DKind.GRAVITY_WELL -> {
                    val gridN = 6
                    val half = sx * 0.5f
                    val funnelDepth = sy
                    fun wellY(gx: Float, gz: Float): Float {
                        val r = hypot(gx, gz).coerceAtLeast(0.28f)
                        return center.y - (funnelDepth * 0.55f) / (r + 0.35f)
                    }
                    for (i in -gridN..gridN step 2) {
                        val u = i.toFloat() / gridN * half
                        val rowPts = (-gridN..gridN).map { j ->
                            val v = j.toFloat() / gridN * half
                            project(center.x + u, wellY(u, v), center.z + v)
                        }
                        val colPts = (-gridN..gridN).map { j ->
                            val v = j.toFloat() / gridN * half
                            project(center.x + v, wellY(v, u), center.z + u)
                        }
                        listOf(rowPts, colPts).forEach { line ->
                            val avgZ = line.map { it.third }.average().toFloat()
                            ops.add(
                                ProjectedDrawOp(avgZ - 0.5f) { c ->
                                    scratchPath.reset()
                                    scratchPath.moveTo(line[0].first, line[0].second)
                                    for (k in 1 until line.size) scratchPath.lineTo(line[k].first, line[k].second)
                                    val alpha = (lerp(115f, 215f, hotWeight) * revealAlpha).toInt().coerceIn(0, 255)
                                    wirePaint.color = Color.argb(alpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                                    wirePaint.strokeWidth = dp(lerp(1.1f, 1.6f, hotWeight))
                                    c.drawPath(scratchPath, wirePaint)
                                }
                            )
                        }
                    }
                }

                Shape3DKind.TERRAIN_GRID -> {
                    val gridN = 5
                    val half = sx * 0.5f
                    fun elev(gx: Float, gz: Float): Float {
                        return center.y + (sin(gx * 1.9f) * cos(gz * 1.7f) * 0.45f +
                            cos(hypot(gx, gz) * 1.8f) * 0.35f) * sy * 0.5f
                    }
                    for (i in -gridN..gridN step 2) {
                        val u = i.toFloat() / gridN * half
                        val rowPts = (-gridN..gridN).map { j ->
                            val v = j.toFloat() / gridN * half
                            project(center.x + u, elev(u, v), center.z + v)
                        }
                        val avgZ = rowPts.map { it.third }.average().toFloat()
                        ops.add(
                            ProjectedDrawOp(avgZ) { c ->
                                scratchPath.reset()
                                scratchPath.moveTo(rowPts[0].first, rowPts[0].second)
                                for (k in 1 until rowPts.size) scratchPath.lineTo(rowPts[k].first, rowPts[k].second)
                                wirePaint.color = Color.argb((175 * revealAlpha).toInt(), Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                                wirePaint.strokeWidth = dp(1.4f)
                                c.drawPath(scratchPath, wirePaint)
                            }
                        )
                    }
                }

                Shape3DKind.PARTICLE_STREAM -> {
                    val count = 18
                    for (i in 0 until count) {
                        val phase = ((animTimeSec * part.motion.speed * 0.7f + i.toFloat() / count) % 1f)
                        val signed = (phase - 0.5f) * 2f
                        val px = center.x + sin(phase * 6.28f + i) * sx * 0.28f
                        val py = center.y + signed * sy * 0.5f
                        val pz = center.z + cos(phase * 6.28f + i) * sz * 0.28f
                        val (sx2, sy2, dz) = project(px, py, pz)
                        val alpha = ((1f - kotlin.math.abs(signed)) * 240 * revealAlpha).toInt().coerceIn(0, 255)
                        ops.add(
                            ProjectedDrawOp(dz) { c ->
                                fillPaint.color = Color.argb(alpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                                c.drawCircle(sx2, sy2, dp(lerp(2.5f, 3.5f, hotWeight)), fillPaint)
                            }
                        )
                    }
                }

                Shape3DKind.HELIX -> {
                    val steps = 36
                    val strandA = mutableListOf<Triple<Float, Float, Float>>()
                    val strandB = mutableListOf<Triple<Float, Float, Float>>()
                    for (k in 0..steps) {
                        val u = k.toFloat() / steps
                        val angle = u * 4f * PI.toFloat() + spinAngle
                        val wy = center.y + (u - 0.5f) * sy
                        val rad = sx * 0.45f
                        strandA.add(project(center.x + cos(angle) * rad, wy, center.z + sin(angle) * rad))
                        strandB.add(project(center.x - cos(angle) * rad, wy, center.z - sin(angle) * rad))
                    }
                    ops.add(
                        ProjectedDrawOp(pDepth) { c ->
                            wirePaint.strokeWidth = dp(lerp(2.2f, 2.8f, hotWeight))
                            wirePaint.color = Color.argb((255 * revealAlpha).toInt(), Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                            drawTriplePath(c, strandA)
                            wirePaint.color = Color.argb((255 * revealAlpha).toInt(), 77, 208, 225)
                            drawTriplePath(c, strandB)
                            wirePaint.strokeWidth = dp(1.2f)
                            wirePaint.color = Color.argb((170 * revealAlpha).toInt(), 255, 213, 128)
                            for (k in 0..steps step 3) {
                                c.drawLine(strandA[k].first, strandA[k].second, strandB[k].first, strandB[k].second, wirePaint)
                            }
                        }
                    )
                }

                Shape3DKind.BOND_TUBE -> {
                    val pA = project(center.x - sx * 0.5f, center.y - sy * 0.5f, center.z - sz * 0.5f)
                    val pB = project(center.x + sx * 0.5f, center.y + sy * 0.5f, center.z + sz * 0.5f)
                    ops.add(
                        ProjectedDrawOp((pA.third + pB.third) * 0.5f) { c ->
                            wirePaint.color = Color.argb((255 * revealAlpha).toInt(), Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                            wirePaint.strokeWidth = dp(lerp(2.8f, 3.6f, hotWeight))
                            c.drawLine(pA.first, pA.second, pB.first, pB.second, wirePaint)
                        }
                    )
                }

                Shape3DKind.BOX -> {
                    val hx = sx * 0.5f
                    val hy = sy * 0.5f
                    val hz = sz * 0.5f
                    val corners = listOf(
                        project(center.x - hx, center.y - hy, center.z - hz),
                        project(center.x + hx, center.y - hy, center.z - hz),
                        project(center.x + hx, center.y + hy, center.z - hz),
                        project(center.x - hx, center.y + hy, center.z - hz),
                        project(center.x - hx, center.y - hy, center.z + hz),
                        project(center.x + hx, center.y - hy, center.z + hz),
                        project(center.x + hx, center.y + hy, center.z + hz),
                        project(center.x - hx, center.y + hy, center.z + hz),
                    )
                    val edges = listOf(
                        0 to 1, 1 to 2, 2 to 3, 3 to 0,
                        4 to 5, 5 to 6, 6 to 7, 7 to 4,
                        0 to 4, 1 to 5, 2 to 6, 3 to 7,
                    )
                    ops.add(
                        ProjectedDrawOp(pDepth) { c ->
                            wirePaint.color = Color.argb((255 * revealAlpha).toInt(), Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                            wirePaint.strokeWidth = dp(lerp(1.5f, 2.3f, hotWeight))
                            edges.forEach { (i, j) ->
                                c.drawLine(corners[i].first, corners[i].second, corners[j].first, corners[j].second, wirePaint)
                            }
                        }
                    )
                }

                Shape3DKind.CYLINDER, Shape3DKind.CONE -> {
                    val segs = 18
                    val topR = if (part.shape == Shape3DKind.CONE) 0.02f else sx * 0.45f
                    val botR = sx * 0.45f
                    val hy = sy * 0.5f
                    val tiltZ = Math.toRadians(part.rotationDeg.z.toDouble()).toFloat()
                    val topPts = List(segs + 1) { k ->
                        val a = k.toFloat() / segs * 2f * PI.toFloat() + spinAngle
                        val (tx, ty, tz) = rotateLocal(cos(a) * topR, hy, sin(a) * topR, 0f, tiltZ)
                        project(center.x + tx, center.y + ty, center.z + tz)
                    }
                    val botPts = List(segs + 1) { k ->
                        val a = k.toFloat() / segs * 2f * PI.toFloat() + spinAngle
                        val (tx, ty, tz) = rotateLocal(cos(a) * botR, -hy, sin(a) * botR, 0f, tiltZ)
                        project(center.x + tx, center.y + ty, center.z + tz)
                    }
                    ops.add(
                        ProjectedDrawOp(pDepth) { c ->
                            wirePaint.color = Color.argb((255 * revealAlpha).toInt(), Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
                            wirePaint.strokeWidth = dp(lerp(1.4f, 2.2f, hotWeight))
                            drawTriplePath(c, topPts)
                            drawTriplePath(c, botPts)
                            for (k in 0 until segs step 4) {
                                c.drawLine(topPts[k].first, topPts[k].second, botPts[k].first, botPts[k].second, wirePaint)
                            }
                        }
                    )
                }
            }
        }

        ops.sortBy { it.depth }
        ops.forEach { it.draw(canvas) }

        val placedBoxes = mutableListOf<RectF>()
        val sortedLabels = labels
            .distinctBy { it.text }
            .sortedWith(compareByDescending<ProjectedLabel> { it.highlightWeight > 0.3f }.thenByDescending { it.depth })
            .take(4)

        val labelFollow = 1f - exp(-11f * dtSec)
        val normalTextCol = Color.parseColor("#FFF8F4F0")

        for (lbl in sortedLabels) {
            val txt = lbl.text.take(18)
            val tw = labelTextPaint.measureText(txt) + dp(10f)
            val th = dp(17f)
            val targetLx = (lbl.sx + dp(10f)).coerceIn(dp(6f), width - tw - dp(6f))
            var targetLy = (lbl.sy - th * 0.5f).coerceIn(headerHeightPx + dp(4f), height - dp(38f))

            val candidate = RectF(targetLx, targetLy, targetLx + tw, targetLy + th)
            var tries = 0
            while (placedBoxes.any { RectF.intersects(it, candidate) } && tries < 4) {
                targetLy += th + dp(4f)
                candidate.set(targetLx, targetLy, targetLx + tw, targetLy + th)
                tries++
            }
            if (candidate.bottom > height - dp(26f)) continue

            val smoothPos = labelSmoothedPos.getOrPut(lbl.partId) { PointF(candidate.left, candidate.top) }
            smoothPos.x = lerp(smoothPos.x, candidate.left, labelFollow)
            smoothPos.y = lerp(smoothPos.y, candidate.top, labelFollow)
            val drawBox = RectF(smoothPos.x, smoothPos.y, smoothPos.x + tw, smoothPos.y + th)
            placedBoxes.add(candidate)

            val lineAlpha = (lerp(140f, 240f, lbl.highlightWeight) * revealAlpha).toInt().coerceIn(0, 255)
            wirePaint.color = Color.argb(lineAlpha, Color.red(lbl.color), Color.green(lbl.color), Color.blue(lbl.color))
            wirePaint.strokeWidth = dp(lerp(1.1f, 1.5f, lbl.highlightWeight))
            canvas.drawLine(lbl.sx, lbl.sy, drawBox.left, drawBox.centerY(), wirePaint)

            labelBgPaint.alpha = (lerp(200f, 242f, lbl.highlightWeight) * revealAlpha).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(drawBox, dp(6f), dp(6f), labelBgPaint)
            canvas.drawRoundRect(drawBox, dp(6f), dp(6f), wirePaint)

            val textCol = blendColor(normalTextCol, hotGoldColor, lbl.highlightWeight)
            labelTextPaint.color = Color.argb((255 * revealAlpha).toInt().coerceIn(0, 255), Color.red(textCol), Color.green(textCol), Color.blue(textCol))
            canvas.drawText(txt, drawBox.left + dp(5f), drawBox.bottom - dp(5f), labelTextPaint)
        }
    }

    private fun drawTriplePath(canvas: Canvas, pts: List<Triple<Float, Float, Float>>) {
        if (pts.size < 2) return
        scratchPath.reset()
        scratchPath.moveTo(pts[0].first, pts[0].second)
        for (i in 1 until pts.size) scratchPath.lineTo(pts[i].first, pts[i].second)
        canvas.drawPath(scratchPath, wirePaint)
    }

    private fun animatedPartPosition(part: Model3DPart, tSec: Float): Vec3 {
        val m = part.motion
        return when (m.kind) {
            Motion3DKind.ORBIT -> {
                val r = if (m.radius > 0.05f) m.radius else hypot(part.position.x, part.position.z).coerceAtLeast(1.0f)
                val baseAngle = kotlin.math.atan2(part.position.z, part.position.x)
                val a = baseAngle + tSec * m.speed * 0.9f
                Vec3(
                    m.around.x + cos(a) * r,
                    part.position.y,
                    m.around.z + sin(a) * r,
                )
            }
            Motion3DKind.SLIDE -> {
                val offset = sin(tSec * m.speed * 2.2f) * m.amplitude
                when (m.axis) {
                    'x' -> part.position.copy(x = part.position.x + offset)
                    'z' -> part.position.copy(z = part.position.z + offset)
                    else -> part.position.copy(y = part.position.y + offset)
                }
            }
            else -> part.position
        }
    }

    private fun rotateLocal(x: Float, y: Float, z: Float, rx: Float, rz: Float): Triple<Float, Float, Float> {
        val y1 = y * cos(rx) - z * sin(rx)
        val z1 = y * sin(rx) + z * cos(rx)
        val x2 = x * cos(rz) - y1 * sin(rz)
        val y2 = x * sin(rz) + y1 * cos(rz)
        return Triple(x2, y2, z1)
    }

    companion object {
        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

        private fun easeOutCubic(t: Float): Float = 1f - (1f - t) * (1f - t) * (1f - t)

        private fun blendColor(from: Int, to: Int, t: Float): Int {
            val f = t.coerceIn(0f, 1f)
            val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * f).toInt()
            val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * f).toInt()
            val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * f).toInt()
            return Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
        }
    }
}
