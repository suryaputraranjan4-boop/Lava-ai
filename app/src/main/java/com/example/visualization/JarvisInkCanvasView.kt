package com.example.visualization

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Full-screen transparent, non-touchable Jarvis-style drawing overlay inspired by
 * EricTechPro/jarvis (`showcase/jarvis/ink.js`), styled in LAVA's molten-orange identity.
 *
 * Key visual behaviors:
 * - Animated molten-orange drawing cursor with curved Bezier flight, natural acceleration &
 *   deceleration, critically-damped heading rotation, and velocity-tapered comet trail.
 * - Organic hand-drawn strokes parameterized by cumulative arc length for uniform drawing
 *   velocity, rendered with a dark obsidian rim + glowing orange core so marks stay crisp
 *   over both light Wikipedia pages and dark apps.
 * - Progressive stroke construction led directly by the cursor tip, paced to voice beats,
 *   with smooth fade-out transitions for aging marks and spring-eased label chips.
 * - Pulsing tap-guidance rings ("Tap here") + directional arrows without auto-tapping.
 * - Sleek bottom translucent voice-synced caption strip with smooth crossfade transitions.
 */
class JarvisInkCanvasView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private data class TrailSample(val x: Float, val y: Float, val bornMs: Long)
    private data class LandingBurst(val x: Float, val y: Float, val bornMs: Long, val color: Int, val big: Boolean)

    private class ArcSubPath(val points: List<PointF>) {
        val cumLengths: FloatArray = FloatArray(points.size)
        val totalLength: Float

        init {
            var acc = 0f
            for (i in 1 until points.size) {
                acc += hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y)
                cumLengths[i] = acc
            }
            totalLength = acc.coerceAtLeast(0.001f)
        }
    }

    private data class AnimatedStroke(
        val id: String,
        val mark: ScreenMark,
        val subPaths: List<ArcSubPath>,
        val totalArcLength: Float,
        val startedAtMs: Long,
        val flightDurationMs: Long,
        val drawDurationMs: Long,
        val startCursorX: Float,
        val startCursorY: Float,
        val flightCtrlX: Float,
        val flightCtrlY: Float,
        val color: Int,
        var burstEmitted: Boolean = false,
        var fadeOutStartMs: Long = -1L,
    )

    private val activeStrokes = mutableListOf<AnimatedStroke>()
    private val trail = ArrayDeque<TrailSample>()
    private val bursts = mutableListOf<LandingBurst>()

    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorVisible = false
    private var cursorAlpha = 0f
    private var cursorAngleDeg = -35f
    private var cursorAuraBlend = 0f
    private var captionText = ""
    private var topicBadge = ""
    private var captionRevealStartMs = 0L
    private var isPaused = false
    private var pausedAtMs = 0L
    private var pausedAccumMs = 0L
    private var lastFrameRawMs = 0L
    private var isAnimating = false

    // Paints (pre-allocated — zero Paint/Path/Shader allocations inside onDraw)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.argb(185, 10, 7, 6)
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val highlightFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val spotlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(115, 6, 5, 5)
    }

    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(232, 16, 13, 12)
    }

    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
    }

    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFF8F4F0")
        textSize = dp(12f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    private val detailTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFB347")
        textSize = dp(10.5f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    private val captionTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFF8F4F0")
        textSize = dp(13f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    private val cursorFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val cursorStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.8f)
        color = Color.parseColor("#FFFFF3E6")
    }

    private val dashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(5f)), 0f)
    }

    private val scratchPath = Path()
    private val scratchRect = RectF()
    private val scratchTip = PointF()
    private val pointerPath = Path().apply {
        moveTo(0f, 0f)
        lineTo(dp(20f), dp(7f))
        lineTo(dp(12.5f), dp(12.5f))
        lineTo(dp(7f), dp(20f))
        close()
    }

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.TRANSPARENT)
    }

    private fun currentAnimMs(): Long {
        val raw = SystemClock.uptimeMillis()
        return if (isPaused) pausedAtMs - pausedAccumMs else raw - pausedAccumMs
    }

    fun setPaused(paused: Boolean) {
        if (isPaused == paused) return
        val now = SystemClock.uptimeMillis()
        if (paused) {
            isPaused = true
            pausedAtMs = now
        } else {
            pausedAccumMs += (now - pausedAtMs).coerceAtLeast(0L)
            lastFrameRawMs = now
            isPaused = false
            ensureLoopRunning()
        }
        invalidate()
    }

    fun setCaption(topic: String, caption: String) {
        if (topicBadge != topic || captionText != caption) {
            topicBadge = topic
            captionText = caption
            captionRevealStartMs = currentAnimMs()
            ensureLoopRunning()
            invalidate()
        }
    }

    fun clearAllMarks() {
        activeStrokes.clear()
        trail.clear()
        bursts.clear()
        cursorVisible = false
        cursorAlpha = 0f
        captionText = ""
        isAnimating = false
        invalidate()
    }

    fun playBeatMarks(marks: List<ScreenMark>, clearPreviousMarks: Boolean = false) {
        val w = width.takeIf { it > 0 }?.toFloat() ?: resources.displayMetrics.widthPixels.toFloat()
        val h = height.takeIf { it > 0 }?.toFloat() ?: resources.displayMetrics.heightPixels.toFloat()
        val baseTime = currentAnimMs()

        if (clearPreviousMarks) {
            activeStrokes.forEach { stroke ->
                if (stroke.fadeOutStartMs < 0L) stroke.fadeOutStartMs = baseTime
            }
        } else {
            val liveCount = activeStrokes.count { it.fadeOutStartMs < 0L }
            if (liveCount > 9) {
                var toFade = liveCount - 7
                for (stroke in activeStrokes) {
                    if (toFade <= 0) break
                    if (stroke.fadeOutStartMs < 0L) {
                        stroke.fadeOutStartMs = baseTime
                        toFade--
                    }
                }
            }
        }

        if (marks.isEmpty()) {
            ensureLoopRunning()
            invalidate()
            return
        }

        var scheduleMs = baseTime
        var prevX = if (cursorVisible) cursorX else w * 0.82f
        var prevY = if (cursorVisible) cursorY else h * 0.18f

        marks.forEachIndexed { idx, mark ->
            val rawSubPaths = buildMarkGeometry(mark, w, h)
            val arcSubPaths = rawSubPaths.filter { it.size >= 2 }.map { ArcSubPath(it) }
            val firstPt = arcSubPaths.firstOrNull()?.points?.firstOrNull() ?: PointF(w * 0.5f, h * 0.5f)
            val lastPt = arcSubPaths.lastOrNull()?.points?.lastOrNull() ?: firstPt

            val flightDist = hypot(firstPt.x - prevX, firstPt.y - prevY)
            val flightMs = (flightDist / dp(1.35f)).toLong().coerceIn(240L, 620L)

            val midX = (prevX + firstPt.x) * 0.5f
            val midY = (prevY + firstPt.y) * 0.5f
            val arcSign = if ((mark.id.hashCode() + idx) % 2 == 0) 1f else -1f
            val arcBend = (flightDist * 0.14f).coerceAtMost(dp(44f)) * arcSign
            val invD = if (flightDist > 1f) 1f / flightDist else 0f
            val ctrlX = (midX - (firstPt.y - prevY) * invD * arcBend).coerceIn(dp(16f), w - dp(16f))
            val ctrlY = (midY + (firstPt.x - prevX) * invD * arcBend).coerceIn(dp(48f), h - dp(48f))

            val totalArcLen = arcSubPaths.sumOf { it.totalLength.toDouble() }.toFloat().coerceAtLeast(1f)
            val drawMs = (totalArcLen / dp(0.82f)).toLong().coerceIn(360L, 1120L)

            activeStrokes.add(
                AnimatedStroke(
                    id = mark.id,
                    mark = mark,
                    subPaths = arcSubPaths,
                    totalArcLength = totalArcLen,
                    startedAtMs = scheduleMs,
                    flightDurationMs = flightMs,
                    drawDurationMs = drawMs,
                    startCursorX = prevX,
                    startCursorY = prevY,
                    flightCtrlX = ctrlX,
                    flightCtrlY = ctrlY,
                    color = toneToColor(mark.tone),
                )
            )

            scheduleMs += flightMs + drawMs + 130L
            prevX = lastPt.x
            prevY = lastPt.y
        }

        cursorVisible = true
        lastFrameRawMs = SystemClock.uptimeMillis()
        ensureLoopRunning()
        invalidate()
    }

    private fun ensureLoopRunning() {
        if (!isAnimating) {
            isAnimating = true
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val rawNow = SystemClock.uptimeMillis()
        val dtSec = if (lastFrameRawMs == 0L || isPaused) {
            0.016f
        } else {
            ((rawNow - lastFrameRawMs).coerceIn(1L, 33L)) / 1000f
        }
        lastFrameRawMs = rawNow

        val nowMs = currentAnimMs()
        var needsNextFrame = false

        activeStrokes.removeAll { it.fadeOutStartMs >= 0L && nowMs - it.fadeOutStartMs >= STROKE_FADE_OUT_MS }

        // 1. Optional spotlight scrim from the latest live spotlight mark
        activeStrokes.lastOrNull { it.mark.kind == ScreenMarkKind.SPOTLIGHT && it.mark.bounds != null }?.let { spot ->
            val fadeIn = easeOutCubic(((nowMs - spot.startedAtMs).coerceAtLeast(0L).toFloat() / 460f).coerceIn(0f, 1f))
            val fadeOut = strokeFadeOutMultiplier(spot, nowMs)
            val alphaFrac = fadeIn * fadeOut
            if (alphaFrac > 0.01f) {
                drawSpotlightScrim(canvas, spot.mark.bounds!!, w, h, alphaFrac)
            }
            if (fadeIn < 1f || spot.fadeOutStartMs >= 0L) needsNextFrame = true
        }

        // 2. Render each progressive mark and update cursor position
        var activeTipX = cursorX
        var activeTipY = cursorY
        var activeStrokeFound = false
        var activeCursorColor = Color.parseColor("#FFFF5A1F")

        for (stroke in activeStrokes) {
            val fadeMul = strokeFadeOutMultiplier(stroke, nowMs)
            if (fadeMul <= 0.005f) continue
            if (stroke.fadeOutStartMs >= 0L) needsNextFrame = true

            val elapsed = nowMs - stroke.startedAtMs
            if (elapsed < 0L) {
                needsNextFrame = true
                continue
            }

            if (elapsed < stroke.flightDurationMs) {
                val tRaw = (elapsed.toFloat() / stroke.flightDurationMs.toFloat()).coerceIn(0f, 1f)
                val u = easeInOutQuint(tRaw)
                val dest = stroke.subPaths.firstOrNull()?.points?.firstOrNull()
                if (dest != null) {
                    val invU = 1f - u
                    val nx = invU * invU * stroke.startCursorX + 2f * invU * u * stroke.flightCtrlX + u * u * dest.x
                    val ny = invU * invU * stroke.startCursorY + 2f * invU * u * stroke.flightCtrlY + u * u * dest.y
                    updateCursorHeading(nx - activeTipX, ny - activeTipY, dtSec)
                    activeTipX = nx
                    activeTipY = ny
                    activeCursorColor = stroke.color
                    activeStrokeFound = true
                    pushTrail(nx, ny, nowMs)
                }
                needsNextFrame = true
                continue
            }

            val drawElapsed = elapsed - stroke.flightDurationMs
            val drawU = (drawElapsed.toFloat() / stroke.drawDurationMs.toFloat()).coerceIn(0f, 1f)
            val easedDrawU = easeInOutSine(drawU)

            if (stroke.mark.kind == ScreenMarkKind.HIGHLIGHT && stroke.mark.bounds != null) {
                drawHighlightFill(canvas, stroke.mark.bounds, w, h, stroke.color, easedDrawU, fadeMul)
            }

            val hasTip = drawProgressiveSubPaths(
                canvas = canvas,
                stroke = stroke,
                progress = easedDrawU,
                color = stroke.color,
                kind = stroke.mark.kind,
                fadeMul = fadeMul,
                outTip = scratchTip,
            )

            if (drawU < 1f) {
                if (hasTip) {
                    updateCursorHeading(scratchTip.x - activeTipX, scratchTip.y - activeTipY, dtSec)
                    activeTipX = scratchTip.x
                    activeTipY = scratchTip.y
                    activeCursorColor = stroke.color
                    activeStrokeFound = true
                    pushTrail(scratchTip.x, scratchTip.y, nowMs)
                }
                needsNextFrame = true
            } else {
                if (!stroke.burstEmitted && hasTip) {
                    stroke.burstEmitted = true
                    bursts.add(
                        LandingBurst(
                            x = scratchTip.x,
                            y = scratchTip.y,
                            bornMs = nowMs,
                            color = stroke.color,
                            big = stroke.mark.kind == ScreenMarkKind.TAP_TARGET,
                        )
                    )
                }
                if (stroke.mark.kind == ScreenMarkKind.TAP_TARGET) {
                    drawTapTargetPulse(canvas, stroke.mark, w, h, nowMs, stroke.color, fadeMul)
                    needsNextFrame = true
                }
                if (stroke.mark.label.isNotBlank()) {
                    val labelRaw = ((drawElapsed - stroke.drawDurationMs).toFloat() / 280f).coerceIn(0f, 1f)
                    drawMarkLabelChip(canvas, stroke.mark, w, h, stroke.color, labelRaw, fadeMul)
                    if (labelRaw < 1f) needsNextFrame = true
                }
                if (!activeStrokeFound && hasTip && stroke.fadeOutStartMs < 0L) {
                    activeTipX = scratchTip.x
                    activeTipY = scratchTip.y
                    activeCursorColor = stroke.color
                }
            }
        }

        // 3. Draw glowing molten-orange comet pen trail behind cursor
        val trailAlive = drawCometTrail(canvas, nowMs)
        if (trailAlive) needsNextFrame = true

        // 4. Draw landing ripple bursts
        val burstsAlive = drawBursts(canvas, nowMs)
        if (burstsAlive) needsNextFrame = true

        // 5. Draw animated Jarvis orange cursor pointer with smooth damped motion
        if (cursorVisible) {
            val posFollow = 1f - exp(-28f * dtSec)
            if (cursorAlpha < 0.05f) {
                cursorX = activeTipX
                cursorY = activeTipY
            } else {
                cursorX = lerp(cursorX, activeTipX, posFollow)
                cursorY = lerp(cursorY, activeTipY, posFollow)
            }
            cursorAlpha = (cursorAlpha + dtSec * 4.5f).coerceIn(0f, 1f)
            val targetAura = if (activeStrokeFound) 1f else 0f
            cursorAuraBlend = lerp(cursorAuraBlend, targetAura, 1f - exp(-9f * dtSec))

            drawJarvisCursor(
                canvas = canvas,
                x = cursorX,
                y = cursorY,
                color = activeCursorColor,
                nowMs = nowMs,
                auraBlend = cursorAuraBlend,
                alpha = easeOutCubic(cursorAlpha),
            )
            needsNextFrame = true
        }

        // 6. Draw synchronized bottom caption strip with smooth entrance crossfade
        if (captionText.isNotBlank()) {
            val capProgress = ((nowMs - captionRevealStartMs).coerceAtLeast(0L).toFloat() / 260f).coerceIn(0f, 1f)
            drawBottomCaption(canvas, w, h, easeOutCubic(capProgress))
            if (capProgress < 1f) needsNextFrame = true
        }

        if (needsNextFrame && !isPaused) {
            postInvalidateOnAnimation()
        } else {
            isAnimating = false
        }
    }

    private fun strokeFadeOutMultiplier(stroke: AnimatedStroke, nowMs: Long): Float {
        if (stroke.fadeOutStartMs < 0L) return 1f
        val u = ((nowMs - stroke.fadeOutStartMs).toFloat() / STROKE_FADE_OUT_MS.toFloat()).coerceIn(0f, 1f)
        return 1f - easeOutCubic(u)
    }

    private fun drawSpotlightScrim(canvas: Canvas, bounds: NormRect, w: Float, h: Float, alphaFrac: Float) {
        val left = (bounds.left * w - dp(8f)).coerceAtLeast(0f)
        val top = (bounds.top * h - dp(8f)).coerceAtLeast(0f)
        val right = (bounds.right * w + dp(8f)).coerceAtMost(w)
        val bottom = (bounds.bottom * h + dp(8f)).coerceAtMost(h)

        spotlightPaint.alpha = (105 * alphaFrac).toInt().coerceIn(0, 255)
        canvas.drawRect(0f, 0f, w, top, spotlightPaint)
        canvas.drawRect(0f, bottom, w, h, spotlightPaint)
        canvas.drawRect(0f, top, left, bottom, spotlightPaint)
        canvas.drawRect(right, top, w, bottom, spotlightPaint)

        dashedPaint.color = Color.argb((195 * alphaFrac).toInt().coerceIn(0, 255), 255, 130, 58)
        scratchRect.set(left, top, right, bottom)
        canvas.drawRoundRect(scratchRect, dp(12f), dp(12f), dashedPaint)
    }

    private fun drawHighlightFill(
        canvas: Canvas,
        bounds: NormRect,
        w: Float,
        h: Float,
        color: Int,
        progress: Float,
        fadeMul: Float,
    ) {
        val left = bounds.left * w
        val top = bounds.top * h
        val right = lerp(left, bounds.right * w, progress)
        val bottom = bounds.bottom * h
        val alpha = (56 * easeOutCubic(progress) * fadeMul).toInt().coerceIn(0, 255)
        highlightFillPaint.color = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
        scratchRect.set(left, top, right, bottom)
        canvas.drawRoundRect(scratchRect, dp(8f), dp(8f), highlightFillPaint)
    }

    private fun drawProgressiveSubPaths(
        canvas: Canvas,
        stroke: AnimatedStroke,
        progress: Float,
        color: Int,
        kind: ScreenMarkKind,
        fadeMul: Float,
        outTip: PointF,
    ): Boolean {
        val targetDist = progress * stroke.totalArcLength
        var consumedDist = 0f
        var hasTip = false

        val strokeWidth = when (kind) {
            ScreenMarkKind.TAP_TARGET -> dp(3.4f)
            ScreenMarkKind.ARROW, ScreenMarkKind.CONNECT -> dp(3.0f)
            ScreenMarkKind.UNDERLINE -> dp(3.2f)
            else -> dp(2.7f)
        }

        val rimAlpha = (185 * fadeMul).toInt().coerceIn(0, 255)
        val glowAlpha = (98 * fadeMul).toInt().coerceIn(0, 255)
        val coreAlpha = (255 * fadeMul).toInt().coerceIn(0, 255)
        val filamentAlpha = (215 * fadeMul).toInt().coerceIn(0, 255)

        for (sub in stroke.subPaths) {
            val pts = sub.points
            if (pts.size < 2) continue

            val remainingForSub = targetDist - consumedDist
            if (remainingForSub <= 0f) break

            val localDist = remainingForSub.coerceAtMost(sub.totalLength)
            val localProg = (localDist / sub.totalLength).coerceIn(0f, 1f)
            consumedDist += sub.totalLength

            scratchPath.reset()
            scratchPath.moveTo(pts[0].x, pts[0].y)

            if (localDist >= sub.totalLength - 0.001f) {
                for (i in 1 until pts.size) {
                    scratchPath.lineTo(pts[i].x, pts[i].y)
                }
                val last = pts.last()
                outTip.set(last.x, last.y)
                hasTip = true
            } else {
                var lo = 0
                var hi = pts.size - 1
                while (lo + 1 < hi) {
                    val mid = (lo + hi) ushr 1
                    if (sub.cumLengths[mid] <= localDist) lo = mid else hi = mid
                }
                for (i in 1..lo) {
                    scratchPath.lineTo(pts[i].x, pts[i].y)
                }
                val segLen = (sub.cumLengths[lo + 1] - sub.cumLengths[lo]).coerceAtLeast(0.0001f)
                val segFrac = ((localDist - sub.cumLengths[lo]) / segLen).coerceIn(0f, 1f)
                val tx = lerp(pts[lo].x, pts[lo + 1].x, segFrac)
                val ty = lerp(pts[lo].y, pts[lo + 1].y, segFrac)
                scratchPath.lineTo(tx, ty)
                outTip.set(tx, ty)
                hasTip = true
            }

            rimPaint.alpha = rimAlpha
            rimPaint.strokeWidth = strokeWidth + dp(3.4f)
            canvas.drawPath(scratchPath, rimPaint)

            glowPaint.color = Color.argb(glowAlpha, Color.red(color), Color.green(color), Color.blue(color))
            glowPaint.strokeWidth = strokeWidth + dp(6.2f)
            canvas.drawPath(scratchPath, glowPaint)

            corePaint.color = Color.argb(coreAlpha, Color.red(color), Color.green(color), Color.blue(color))
            corePaint.strokeWidth = strokeWidth
            canvas.drawPath(scratchPath, corePaint)

            if (localProg < 0.995f) {
                corePaint.color = Color.argb(filamentAlpha, 255, 240, 224)
                corePaint.strokeWidth = strokeWidth * 0.42f
                canvas.drawPath(scratchPath, corePaint)
            }
        }
        return hasTip
    }

    private fun drawTapTargetPulse(
        canvas: Canvas,
        mark: ScreenMark,
        w: Float,
        h: Float,
        nowMs: Long,
        color: Int,
        fadeMul: Float,
    ) {
        val cx = (mark.bounds?.centerX ?: mark.to?.x ?: mark.from?.x ?: 0.5f) * w
        val cy = (mark.bounds?.centerY ?: mark.to?.y ?: mark.from?.y ?: 0.5f) * h
        val baseR = mark.bounds?.let {
            max(it.width * w, it.height * h) * 0.52f
        }?.coerceIn(dp(22f), dp(64f)) ?: dp(28f)

        for (wave in 0..1) {
            val rawCycle = (((nowMs + wave * 750L) % 1500L) / 1500f)
            val easedCycle = easeOutCubic(rawCycle)
            val r = baseR + easedCycle * dp(20f)
            val alpha = ((1f - rawCycle) * (1f - rawCycle) * 205 * fadeMul).toInt().coerceIn(0, 255)
            glowPaint.color = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
            glowPaint.strokeWidth = dp(2.3f * (1f - rawCycle * 0.45f))
            canvas.drawCircle(cx, cy, r, glowPaint)
        }

        val breath = (0.5f + 0.5f * sin(nowMs * 0.0065)).toFloat()
        val pulseAlpha = ((135 + 100 * breath) * fadeMul).toInt().coerceIn(0, 255)
        cursorFillPaint.color = Color.argb(pulseAlpha, 255, 213, 128)
        canvas.drawCircle(cx, cy, dp(4.8f + breath * 1.4f), cursorFillPaint)
    }

    private fun drawMarkLabelChip(
        canvas: Canvas,
        mark: ScreenMark,
        w: Float,
        h: Float,
        color: Int,
        rawProgress: Float,
        fadeMul: Float,
    ) {
        val alphaFrac = easeOutCubic(rawProgress) * fadeMul
        if (alphaFrac <= 0.01f) return
        val springScale = lerp(0.88f, 1.0f, easeOutBack(rawProgress))
        val slideOffsetY = (1f - easeOutCubic(rawProgress)) * dp(7f)

        val anchorX = (mark.to?.x ?: mark.bounds?.centerX ?: mark.from?.x ?: 0.5f) * w
        val anchorY = (mark.bounds?.top ?: mark.to?.y ?: mark.from?.y ?: 0.5f) * h

        val prefix = mark.stepNumber?.let { "$it. " }.orEmpty()
        val mainText = (prefix + mark.label).take(38)
        val subText = mark.detail.take(44)

        val padH = dp(10f)
        val padV = dp(6f)
        val mainW = pillTextPaint.measureText(mainText)
        val subW = if (subText.isNotBlank()) detailTextPaint.measureText(subText) else 0f
        val boxW = max(mainW, subW) + padH * 2f
        val boxH = if (subText.isNotBlank()) dp(38f) else dp(26f)

        val x = (anchorX - boxW * 0.5f).coerceIn(dp(10f), w - boxW - dp(10f))
        val preferredY = anchorY - boxH - dp(12f)
        val y = (if (preferredY > dp(64f)) preferredY else (anchorY + dp(20f)).coerceAtMost(h - boxH - dp(92f))) + slideOffsetY

        canvas.save()
        canvas.scale(springScale, springScale, x + boxW * 0.5f, y + boxH * 0.5f)

        scratchRect.set(x, y, x + boxW, y + boxH)
        pillBgPaint.alpha = (232 * alphaFrac).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(scratchRect, dp(10f), dp(10f), pillBgPaint)

        pillBorderPaint.color = Color.argb((225 * alphaFrac).toInt().coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawRoundRect(scratchRect, dp(10f), dp(10f), pillBorderPaint)

        pillTextPaint.alpha = (255 * alphaFrac).toInt().coerceIn(0, 255)
        canvas.drawText(mainText, x + padH, y + padV + dp(11f), pillTextPaint)

        if (subText.isNotBlank()) {
            detailTextPaint.alpha = (235 * alphaFrac).toInt().coerceIn(0, 255)
            canvas.drawText(subText, x + padH, y + padV + dp(24.5f), detailTextPaint)
        }
        canvas.restore()
    }

    private fun pushTrail(x: Float, y: Float, nowMs: Long) {
        val last = trail.lastOrNull()
        if (last == null || hypot(x - last.x, y - last.y) >= dp(2.0f)) {
            trail.addLast(TrailSample(x, y, nowMs))
            while (trail.size > 34) trail.removeFirst()
        }
    }

    private fun drawCometTrail(canvas: Canvas, nowMs: Long): Boolean {
        while (trail.isNotEmpty() && nowMs - trail.first().bornMs > 520L) {
            trail.removeFirst()
        }
        val count = trail.size
        if (count < 2) return false

        for (i in 1 until count) {
            val a = trail[i - 1]
            val b = trail[i]
            val age = ((nowMs - b.bornMs).toFloat() / 520f).coerceIn(0f, 1f)
            val life = (1f - easeOutQuad(age)) * (i.toFloat() / count)
            if (life <= 0.01f) continue
            glowPaint.color = Color.argb((life * 175).toInt().coerceIn(0, 255), 255, 118, 48)
            glowPaint.strokeWidth = dp(1.2f + life * 5.4f)
            canvas.drawLine(a.x, a.y, b.x, b.y, glowPaint)
        }
        return true
    }

    private fun drawBursts(canvas: Canvas, nowMs: Long): Boolean {
        val iter = bursts.iterator()
        var any = false
        while (iter.hasNext()) {
            val b = iter.next()
            val dur = if (b.big) 560f else 420f
            val u = (nowMs - b.bornMs).toFloat() / dur
            if (u >= 1f) {
                iter.remove()
                continue
            }
            any = true
            val eased = easeOutCubic(u)
            val fade = (1f - u) * (1f - u)
            val radius = dp(if (b.big) 14f else 7f) + eased * dp(if (b.big) 34f else 20f)
            val alpha = (fade * 225).toInt().coerceIn(0, 255)
            glowPaint.color = Color.argb(alpha, Color.red(b.color), Color.green(b.color), Color.blue(b.color))
            glowPaint.strokeWidth = dp(2.3f * (1f - eased * 0.55f))
            canvas.drawCircle(b.x, b.y, radius, glowPaint)

            if (u < 0.78f) {
                val innerR = radius * 0.62f
                val innerAlpha = (fade * 145).toInt().coerceIn(0, 255)
                glowPaint.color = Color.argb(innerAlpha, 255, 224, 166)
                glowPaint.strokeWidth = dp(1.2f)
                canvas.drawCircle(b.x, b.y, innerR, glowPaint)
            }
        }
        return any
    }

    private fun drawJarvisCursor(
        canvas: Canvas,
        x: Float,
        y: Float,
        color: Int,
        nowMs: Long,
        auraBlend: Float,
        alpha: Float,
    ) {
        if (alpha <= 0.01f) return
        val pulse = 1f + 0.10f * sin(nowMs * 0.0085).toFloat()
        val auraRadius = dp(lerp(17f, 24f, auraBlend)) * pulse

        cursorFillPaint.color = Color.argb((44 * alpha).toInt().coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawCircle(x, y, auraRadius, cursorFillPaint)
        cursorFillPaint.color = Color.argb((92 * alpha).toInt().coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawCircle(x, y, auraRadius * 0.62f, cursorFillPaint)
        cursorFillPaint.color = Color.argb((165 * alpha).toInt().coerceIn(0, 255), 255, 214, 148)
        canvas.drawCircle(x, y, auraRadius * 0.30f, cursorFillPaint)

        canvas.save()
        canvas.translate(x, y)
        canvas.rotate(cursorAngleDeg)
        val pointerScale = lerp(0.94f, 1.04f, auraBlend)
        canvas.scale(pointerScale, pointerScale)

        cursorFillPaint.color = Color.argb((255 * alpha).toInt().coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawPath(pointerPath, cursorFillPaint)
        cursorStrokePaint.alpha = (255 * alpha).toInt().coerceIn(0, 255)
        canvas.drawPath(pointerPath, cursorStrokePaint)

        cursorFillPaint.color = Color.argb((255 * alpha).toInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawCircle(0f, 0f, dp(3.0f), cursorFillPaint)
        canvas.restore()
    }

    private fun drawBottomCaption(canvas: Canvas, w: Float, h: Float, revealAlpha: Float) {
        val maxTextW = (w - dp(48f)).coerceAtLeast(dp(160f))
        val lines = wrapText(captionText, captionTextPaint, maxTextW).take(2)
        if (lines.isEmpty()) return

        val lineH = dp(18f)
        val headerH = if (topicBadge.isNotBlank()) dp(16f) else 0f
        val boxH = headerH + lines.size * lineH + dp(18f)
        val widest = lines.maxOf { captionTextPaint.measureText(it) }
        val badgeW = if (topicBadge.isNotBlank()) detailTextPaint.measureText("LAVA • ${topicBadge.uppercase()}") else 0f
        val boxW = (max(widest, badgeW) + dp(28f)).coerceIn(dp(180f), w - dp(24f))

        val slideY = (1f - revealAlpha) * dp(8f)
        val x = (w - boxW) * 0.5f
        val y = h - boxH - dp(24f) + slideY

        scratchRect.set(x, y, x + boxW, y + boxH)
        pillBgPaint.alpha = (225 * revealAlpha).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(scratchRect, dp(16f), dp(16f), pillBgPaint)
        pillBorderPaint.color = Color.argb((185 * revealAlpha).toInt().coerceIn(0, 255), 255, 90, 31)
        canvas.drawRoundRect(scratchRect, dp(16f), dp(16f), pillBorderPaint)

        var textY = y + dp(16f)
        if (topicBadge.isNotBlank()) {
            detailTextPaint.alpha = (235 * revealAlpha).toInt().coerceIn(0, 255)
            canvas.drawText("LAVA • ${topicBadge.uppercase().take(30)}", x + dp(14f), textY, detailTextPaint)
            textY += dp(17f)
        }
        captionTextPaint.alpha = (248 * revealAlpha).toInt().coerceIn(0, 255)
        lines.forEach { line ->
            canvas.drawText(line, x + dp(14f), textY, captionTextPaint)
            textY += lineH
        }
    }

    private fun updateCursorHeading(dx: Float, dy: Float, dtSec: Float) {
        if (hypot(dx, dy) > 1.0f) {
            val targetDeg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat() - 135f
            val smoothFactor = 1f - exp(-14f * dtSec)
            cursorAngleDeg = lerpAngleDeg(cursorAngleDeg, targetDeg, smoothFactor)
        }
    }

    private fun buildMarkGeometry(mark: ScreenMark, w: Float, h: Float): List<List<PointF>> {
        val seed = mark.id.hashCode()
        return when (mark.kind) {
            ScreenMarkKind.ARROW, ScreenMarkKind.CONNECT -> {
                val pTo = mark.to?.let { PointF(it.x * w, it.y * h) }
                    ?: mark.bounds?.let { PointF(it.centerX * w, it.centerY * h) }
                    ?: PointF(w * 0.5f, h * 0.5f)
                val pFrom = mark.from?.let { PointF(it.x * w, it.y * h) }
                    ?.takeIf { hypot(it.x - pTo.x, it.y - pTo.y) > dp(24f) }
                    ?: PointF(
                        (pTo.x + if (pTo.x > w * 0.5f) -dp(82f) else dp(82f)).coerceIn(dp(20f), w - dp(20f)),
                        (pTo.y - dp(68f)).coerceIn(dp(64f), h - dp(80f)),
                    )
                buildHandArrow(pFrom, pTo, seed)
            }

            ScreenMarkKind.RING, ScreenMarkKind.TAP_TARGET -> {
                val bounds = mark.bounds
                val cx = (bounds?.centerX ?: mark.to?.x ?: mark.from?.x ?: 0.5f) * w
                val cy = (bounds?.centerY ?: mark.to?.y ?: mark.from?.y ?: 0.5f) * h
                val rx = bounds?.let { (it.width * w * 0.58f).coerceIn(dp(22f), w * 0.42f) } ?: dp(32f)
                val ry = bounds?.let { (it.height * h * 0.62f).coerceIn(dp(20f), h * 0.26f) } ?: dp(32f)
                val loop = buildHandLoop(cx, cy, rx, ry, seed)
                if (mark.kind == ScreenMarkKind.TAP_TARGET) {
                    val arrowStart = PointF(
                        (cx + if (cx > w * 0.5f) -rx - dp(58f) else rx + dp(58f)).coerceIn(dp(20f), w - dp(20f)),
                        (cy - ry - dp(52f)).coerceIn(dp(64f), h - dp(80f)),
                    )
                    val arrowEnd = PointF(
                        cx + if (arrowStart.x < cx) -rx * 0.78f else rx * 0.78f,
                        cy - ry * 0.78f,
                    )
                    buildHandArrow(arrowStart, arrowEnd, seed + 17) + listOf(loop)
                } else {
                    listOf(loop)
                }
            }

            ScreenMarkKind.FRAME, ScreenMarkKind.HIGHLIGHT, ScreenMarkKind.SPOTLIGHT -> {
                val rect = mark.bounds ?: NormRect(
                    ((mark.to?.x ?: 0.5f) - 0.18f).coerceAtLeast(0.04f),
                    ((mark.to?.y ?: 0.4f) - 0.06f).coerceAtLeast(0.06f),
                    ((mark.to?.x ?: 0.5f) + 0.18f).coerceAtMost(0.96f),
                    ((mark.to?.y ?: 0.4f) + 0.06f).coerceAtMost(0.92f),
                )
                listOf(buildHandRect(rect.left * w, rect.top * h, rect.right * w, rect.bottom * h, seed))
            }

            ScreenMarkKind.UNDERLINE -> {
                val rect = mark.bounds
                val x0 = (rect?.left ?: ((mark.from?.x ?: 0.2f) - 0.12f)) * w
                val x1 = (rect?.right ?: ((mark.to?.x ?: 0.8f) + 0.12f)) * w
                val y = (rect?.bottom ?: (mark.to?.y ?: mark.from?.y ?: 0.4f)) * h + dp(4f)
                listOf(buildHandLine(PointF(x0, y), PointF(x1, y), bow = 0.014f, seed = seed))
            }

            ScreenMarkKind.TRACE -> {
                val pts = if (mark.path.size >= 2) {
                    mark.path.map { PointF(it.x * w, it.y * h) }
                } else {
                    val a = mark.from?.let { PointF(it.x * w, it.y * h) } ?: PointF(w * 0.25f, h * 0.4f)
                    val b = mark.to?.let { PointF(it.x * w, it.y * h) } ?: PointF(w * 0.75f, h * 0.4f)
                    listOf(a, b)
                }
                listOf(densifyHandPath(pts, seed))
            }

            ScreenMarkKind.LABEL -> {
                val pt = mark.to?.let { PointF(it.x * w, it.y * h) }
                    ?: mark.from?.let { PointF(it.x * w, it.y * h) }
                    ?: PointF(w * 0.5f, h * 0.45f)
                listOf(buildHandLoop(pt.x, pt.y, dp(9f), dp(9f), seed))
            }
        }
    }

    private fun buildHandLine(a: PointF, b: PointF, bow: Float, seed: Int): List<PointF> {
        val d = hypot(b.x - a.x, b.y - a.y).coerceAtLeast(1f)
        val nx = -(b.y - a.y) / d
        val ny = (b.x - a.x) / d
        val steps = (d / dp(4.5f)).toInt().coerceIn(12, 54)
        val phase1 = (seed and 0xFF) * 0.05f
        val phase2 = ((seed shr 8) and 0xFF) * 0.07f
        val amp = min(dp(1.6f), d * 0.011f)
        return List(steps + 1) { k ->
            val u = k.toFloat() / steps
            val wobble = (sin(u * 2f * PI + phase1) * 0.6 + sin(u * 5f * PI + phase2) * 0.4).toFloat() * amp
            val offset = sin(u * PI).toFloat() * (bow * d) + wobble
            PointF(lerp(a.x, b.x, u) + nx * offset, lerp(a.y, b.y, u) + ny * offset)
        }
    }

    private fun buildHandArrow(a: PointF, b: PointF, seed: Int): List<List<PointF>> {
        val shaft = buildHandLine(a, b, bow = if (seed % 2 == 0) 0.07f else -0.07f, seed = seed)
        val tail = shaft[max(0, shaft.size - 3)]
        val angle = atan2((b.y - tail.y).toDouble(), (b.x - tail.x).toDouble())
        val headLen = dp(15f)
        val wing1 = PointF(
            b.x - (cos(angle - 0.52) * headLen).toFloat(),
            b.y - (sin(angle - 0.52) * headLen).toFloat(),
        )
        val wing2 = PointF(
            b.x - (cos(angle + 0.52) * headLen).toFloat(),
            b.y - (sin(angle + 0.52) * headLen).toFloat(),
        )
        val fin1 = buildHandLine(b, wing1, bow = 0.01f, seed = seed + 3)
        val fin2 = buildHandLine(b, wing2, bow = -0.01f, seed = seed + 7)
        return listOf(shaft, fin1, fin2)
    }

    private fun buildHandLoop(cx: Float, cy: Float, rx: Float, ry: Float, seed: Int): List<PointF> {
        val steps = 52
        val startAngle = -PI * 0.65
        val sweep = PI * 2.09
        val phase = (seed and 0xFF) * 0.04
        return List(steps + 1) { k ->
            val u = k.toFloat() / steps
            val theta = startAngle + sweep * u
            val wob = (sin(u * 6.0 * PI + phase) * 0.022 + cos(u * 4.0 * PI) * 0.016).toFloat()
            val drift = if (u > 0.8f) ((u - 0.8f) / 0.2f) * dp(3.2f) else 0f
            PointF(
                cx + cos(theta).toFloat() * rx * (1f + wob) + drift * 0.5f,
                cy + sin(theta).toFloat() * ry * (1f - wob) + drift,
            )
        }
    }

    private fun buildHandRect(l: Float, t: Float, r: Float, b: Float, seed: Int): List<PointF> {
        val p1 = PointF(l, t)
        val p2 = PointF(r, t)
        val p3 = PointF(r, b)
        val p4 = PointF(l, b)
        return buildHandLine(p1, p2, 0.012f, seed) +
            buildHandLine(p2, p3, 0.012f, seed + 1).drop(1) +
            buildHandLine(p3, p4, -0.012f, seed + 2).drop(1) +
            buildHandLine(p4, p1, 0.012f, seed + 3).drop(1)
    }

    private fun densifyHandPath(raw: List<PointF>, seed: Int): List<PointF> {
        val out = mutableListOf<PointF>()
        for (i in 1 until raw.size) {
            val seg = buildHandLine(raw[i - 1], raw[i], bow = 0.02f, seed = seed + i * 5)
            if (out.isEmpty()) out.addAll(seg) else out.addAll(seg.drop(1))
        }
        return out
    }

    private fun wrapText(text: String, paint: Paint, maxW: Float): List<String> {
        val words = text.trim().split(Regex("\\s+"))
        val lines = mutableListOf<String>()
        var current = StringBuilder()
        for (word in words) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (paint.measureText(candidate) <= maxW || current.isEmpty()) {
                current = StringBuilder(candidate)
            } else {
                lines.add(current.toString())
                current = StringBuilder(word)
            }
        }
        if (current.isNotEmpty()) lines.add(current.toString())
        return lines
    }

    companion object {
        private const val STROKE_FADE_OUT_MS = 260L

        fun toneToColor(tone: LavaVisualTone): Int = when (tone) {
            LavaVisualTone.MOLTEN_ORANGE -> Color.parseColor("#FFFF5A1F")
            LavaVisualTone.MAGMA_AMBER -> Color.parseColor("#FFFFB347")
            LavaVisualTone.EMBER_GOLD -> Color.parseColor("#FFFFD580")
            LavaVisualTone.PLASMA_WHITE -> Color.parseColor("#FFF8F4F0")
            LavaVisualTone.SPECTRUM_CYAN -> Color.parseColor("#FF4DD0E1")
            LavaVisualTone.CRIMSON_CORE -> Color.parseColor("#FFFF455B")
            LavaVisualTone.LIME_SIGNAL -> Color.parseColor("#FF2EE59D")
        }

        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

        private fun easeInOutQuint(t: Float): Float =
            if (t < 0.5f) 16f * t * t * t * t * t else 1f - (-2f * t + 2f).pow(5) / 2f

        private fun easeInOutSine(t: Float): Float =
            (-(cos(PI * t) - 1.0) / 2.0).toFloat()

        private fun easeOutCubic(t: Float): Float =
            1f - (1f - t) * (1f - t) * (1f - t)

        private fun easeOutQuad(t: Float): Float = 1f - (1f - t) * (1f - t)

        private fun easeOutBack(t: Float): Float {
            val c1 = 1.45f
            val c3 = c1 + 1f
            val x = t - 1f
            return 1f + c3 * x * x * x + c1 * x * x
        }

        private fun lerpAngleDeg(from: Float, to: Float, f: Float): Float {
            var diff = (to - from) % 360f
            if (diff > 180f) diff -= 360f
            if (diff < -180f) diff += 360f
            return from + diff * f
        }
    }
}
