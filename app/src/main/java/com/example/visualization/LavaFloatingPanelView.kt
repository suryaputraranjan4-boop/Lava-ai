package com.example.visualization

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Draggable, collapsible Lava-orange floating explanation panel rendered directly over the
 * user's active screen in calm space with smooth staggered text/chart/mindmap/flowchart reveals.
 */
class LavaFloatingPanelView(
    context: Context,
    private val onDragWindowBy: (dx: Int, dy: Int) -> Unit,
    private val onToggleExpand: () -> Unit,
    private val onPrevCard: () -> Unit,
    private val onNextCard: () -> Unit,
    private val onClosePanel: () -> Unit,
) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private var panel: FloatingPanelSpec? = null
    private var cardIndex = 0
    private var cardTotal = 1
    private var isExpanded = false
    private var revealStartedMs = SystemClock.uptimeMillis()

    private var dragging = false
    private var lastRawX = 0f
    private var lastRawY = 0f

    private val headerH = dp(34f)
    private val btnPrevRect = RectF()
    private val btnNextRect = RectF()
    private val btnExpandRect = RectF()
    private val btnCloseRect = RectF()
    private val cardRect = RectF()
    private val scratchRect = RectF()
    private val scratchPath = Path()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(232, 14, 11, 10)
    }

    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(226, 26, 19, 16)
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = Color.argb(200, 255, 90, 31)
    }

    private val accentFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val accentStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val kindTagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFF823A")
        textSize = dp(9.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFF8F4F0")
        textSize = dp(13f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFE8DDD5")
        textSize = dp(11.5f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    private val monoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFD580")
        textSize = dp(10.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun setPanel(spec: FloatingPanelSpec?, index: Int, total: Int) {
        panel = spec
        cardIndex = index
        cardTotal = total.coerceAtLeast(1)
        revealStartedMs = SystemClock.uptimeMillis()
        postInvalidateOnAnimation()
    }

    fun setExpandedState(expanded: Boolean) {
        isExpanded = expanded
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastRawX = event.rawX
                lastRawY = event.rawY
                if (btnCloseRect.contains(event.x, event.y)) {
                    onClosePanel()
                    return true
                }
                if (btnExpandRect.contains(event.x, event.y)) {
                    onToggleExpand()
                    return true
                }
                if (cardTotal > 1 && btnPrevRect.contains(event.x, event.y)) {
                    onPrevCard()
                    return true
                }
                if (cardTotal > 1 && btnNextRect.contains(event.x, event.y)) {
                    onNextCard()
                    return true
                }
                dragging = true
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    val dx = (event.rawX - lastRawX).toInt()
                    val dy = (event.rawY - lastRawY).toInt()
                    if (dx != 0 || dy != 0) {
                        onDragWindowBy(dx, dy)
                        lastRawX = event.rawX
                        lastRawY = event.rawY
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val spec = panel ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        val revealRaw = ((now - revealStartedMs).coerceAtLeast(0L).toFloat() / REVEAL_DURATION_MS).coerceIn(0f, 1f)
        val revealEased = easeOutCubic(revealRaw)
        val accent = JarvisInkCanvasView.toneToColor(spec.tone)

        cardRect.set(dp(1f), dp(1f), w - dp(1f), h - dp(1f))
        canvas.drawRoundRect(cardRect, dp(16f), dp(16f), bgPaint)

        scratchRect.set(dp(1f), dp(1f), w - dp(1f), headerH)
        canvas.drawRoundRect(scratchRect, dp(16f), dp(16f), headerPaint)
        canvas.drawRect(dp(1f), headerH * 0.5f, w - dp(1f), headerH, headerPaint)

        accentStrokePaint.color = Color.argb((190 * revealEased).toInt(), 255, 213, 128)
        accentStrokePaint.strokeWidth = dp(1.4f)
        val glintEnd = dp(18f) + (min(w * 0.48f, dp(110f)) - dp(18f)) * revealEased
        canvas.drawLine(dp(18f), dp(2f), glintEnd, dp(2f), accentStrokePaint)

        borderPaint.color = Color.argb(205, Color.red(accent), Color.green(accent), Color.blue(accent))
        canvas.drawRoundRect(cardRect, dp(16f), dp(16f), borderPaint)

        val btnSz = dp(24f)
        val btnTop = (headerH - btnSz) * 0.5f
        btnCloseRect.set(w - dp(6f) - btnSz, btnTop, w - dp(6f), btnTop + btnSz)
        btnExpandRect.set(btnCloseRect.left - dp(4f) - btnSz, btnTop, btnCloseRect.left - dp(4f), btnTop + btnSz)
        btnNextRect.set(btnExpandRect.left - dp(4f) - btnSz, btnTop, btnExpandRect.left - dp(4f), btnTop + btnSz)
        btnPrevRect.set(btnNextRect.left - dp(4f) - btnSz, btnTop, btnNextRect.left - dp(4f), btnTop + btnSz)

        val kindLabel = "${spec.kind.name.replace('_', ' ')} • ${cardIndex + 1}/$cardTotal"
        kindTagPaint.alpha = 255
        canvas.drawText(kindLabel, dp(11f), headerH * 0.64f, kindTagPaint)

        if (cardTotal > 1) {
            drawHeaderChip(canvas, btnPrevRect, "‹")
            drawHeaderChip(canvas, btnNextRect, "›")
        }
        drawHeaderChip(canvas, btnExpandRect, if (isExpanded) "−" else "⤢")
        drawHeaderChip(canvas, btnCloseRect, "✕")

        val contentLeft = dp(12f)
        val contentRight = w - dp(12f)
        val contentTop = headerH + dp(10f)
        val contentBottom = h - dp(10f)
        val contentW = (contentRight - contentLeft).coerceAtLeast(dp(80f))

        canvas.save()
        canvas.clipRect(dp(4f), headerH + dp(2f), w - dp(4f), h - dp(4f))

        val titlePhase = staggeredProgress(revealRaw, delay = 0.0f, span = 0.42f)
        val titleSlideY = (1f - titlePhase) * dp(6f)
        var curY = contentTop + dp(13f)
        val titleLines = wrapText(spec.title, titlePaint, contentW).take(2)
        titlePaint.alpha = (255 * titlePhase).toInt().coerceIn(0, 255)
        titleLines.forEach { line ->
            canvas.drawText(line, contentLeft, curY + titleSlideY, titlePaint)
            curY += dp(16f)
        }
        titlePaint.alpha = 255

        if (spec.subtitle.isNotBlank()) {
            val subPhase = staggeredProgress(revealRaw, delay = 0.08f, span = 0.44f)
            kindTagPaint.alpha = (255 * subPhase).toInt().coerceIn(0, 255)
            canvas.drawText(spec.subtitle.take(48), contentLeft, curY + (1f - subPhase) * dp(5f), kindTagPaint)
            kindTagPaint.alpha = 255
            curY += dp(13f)
        }

        val bodyRect = RectF(contentLeft, curY, contentRight, contentBottom)
        var keepAnimating = revealRaw < 1f

        when (spec.kind) {
            FloatingPanelKind.FLOWCHART -> {
                drawFlowchart(canvas, spec, bodyRect, accent, now, revealRaw)
                keepAnimating = true
            }
            FloatingPanelKind.MINDMAP -> drawMindMap(canvas, spec, bodyRect, accent, revealRaw)
            FloatingPanelKind.TABLE, FloatingPanelKind.COMPARISON -> drawTable(canvas, spec, bodyRect, accent, revealRaw)
            FloatingPanelKind.BAR_CHART -> drawBarChart(canvas, spec, bodyRect, accent, revealRaw)
            FloatingPanelKind.LINE_GRAPH -> drawLineGraph(canvas, spec, bodyRect, accent, revealRaw)
            FloatingPanelKind.TAP_INSTRUCTION -> {
                drawTapInstruction(canvas, spec, bodyRect, accent, now, revealRaw)
                keepAnimating = true
            }
            FloatingPanelKind.STEPS -> drawListItems(canvas, spec.items, bodyRect, numbered = true, accent = accent, revealRaw = revealRaw)
            FloatingPanelKind.FACTS -> drawListItems(
                canvas,
                spec.items.ifEmpty { listOfNotNull(spec.body.takeIf { it.isNotBlank() }) },
                bodyRect,
                numbered = false,
                accent = accent,
                revealRaw = revealRaw,
            )
            FloatingPanelKind.HEADING, FloatingPanelKind.NOTE -> drawParagraphAndBullets(canvas, spec, bodyRect, accent, revealRaw)
        }

        canvas.restore()

        if (keepAnimating) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawHeaderChip(canvas: Canvas, rect: RectF, text: String) {
        accentFillPaint.color = Color.argb(190, 38, 28, 24)
        canvas.drawRoundRect(rect, dp(7f), dp(7f), accentFillPaint)
        accentStrokePaint.color = Color.argb(145, 255, 130, 58)
        accentStrokePaint.strokeWidth = dp(1f)
        canvas.drawRoundRect(rect, dp(7f), dp(7f), accentStrokePaint)
        monoPaint.alpha = 255
        val tw = monoPaint.measureText(text)
        canvas.drawText(text, rect.centerX() - tw * 0.5f, rect.centerY() + dp(3.5f), monoPaint)
    }

    private fun drawParagraphAndBullets(
        canvas: Canvas,
        spec: FloatingPanelSpec,
        area: RectF,
        accent: Int,
        revealRaw: Float,
    ) {
        var y = area.top + dp(12f)
        if (spec.body.isNotBlank()) {
            val lines = wrapText(spec.body, bodyPaint, area.width())
            lines.forEachIndexed { idx, line ->
                if (y > area.bottom) return@forEachIndexed
                val linePhase = staggeredProgress(revealRaw, delay = 0.08f + idx * 0.07f, span = 0.42f)
                if (linePhase > 0.01f) {
                    bodyPaint.alpha = (255 * linePhase).toInt().coerceIn(0, 255)
                    canvas.drawText(line, area.left, y + (1f - linePhase) * dp(5f), bodyPaint)
                }
                y += dp(15.5f)
            }
            bodyPaint.alpha = 255
        }
        if (spec.items.isNotEmpty() && y < area.bottom - dp(10f)) {
            y += dp(4f)
            drawListItems(
                canvas,
                spec.items,
                RectF(area.left, y - dp(10f), area.right, area.bottom),
                numbered = false,
                accent = accent,
                revealRaw = revealRaw,
                baseDelay = 0.22f,
            )
        }
    }

    private fun drawListItems(
        canvas: Canvas,
        items: List<String>,
        area: RectF,
        numbered: Boolean,
        accent: Int,
        revealRaw: Float,
        baseDelay: Float = 0.10f,
    ) {
        var y = area.top + dp(12f)
        items.forEachIndexed { idx, raw ->
            if (y > area.bottom) return
            val itemPhase = staggeredProgress(revealRaw, delay = (baseDelay + idx * 0.09f).coerceAtMost(0.58f), span = 0.42f)
            val slideY = (1f - itemPhase) * dp(6f)
            val drawY = y + slideY

            if (itemPhase > 0.01f) {
                val badge = if (numbered) "${idx + 1}" else "•"
                accentFillPaint.color = Color.argb((220 * itemPhase).toInt(), Color.red(accent), Color.green(accent), Color.blue(accent))
                if (numbered) {
                    canvas.drawCircle(area.left + dp(7f), drawY - dp(4f), dp(7.5f) * lerp(0.75f, 1f, itemPhase), accentFillPaint)
                    val bw = kindTagPaint.measureText(badge)
                    val savedColor = kindTagPaint.color
                    kindTagPaint.color = Color.argb((255 * itemPhase).toInt(), 10, 8, 7)
                    canvas.drawText(badge, area.left + dp(7f) - bw * 0.5f, drawY - dp(1f), kindTagPaint)
                    kindTagPaint.color = savedColor
                } else {
                    canvas.drawCircle(area.left + dp(4f), drawY - dp(4f), dp(2.8f) * lerp(0.6f, 1f, itemPhase), accentFillPaint)
                }

                val textStart = area.left + dp(if (numbered) 20f else 12f)
                val lines = wrapText(raw, bodyPaint, (area.right - textStart).coerceAtLeast(dp(60f))).take(2)
                bodyPaint.alpha = (255 * itemPhase).toInt().coerceIn(0, 255)
                lines.forEach { line ->
                    if (y <= area.bottom) {
                        canvas.drawText(line, textStart, y + slideY, bodyPaint)
                        y += dp(14.5f)
                    }
                }
                bodyPaint.alpha = 255
            } else {
                val textStart = area.left + dp(if (numbered) 20f else 12f)
                val lineCount = wrapText(raw, bodyPaint, (area.right - textStart).coerceAtLeast(dp(60f))).take(2).size
                y += lineCount * dp(14.5f)
            }
            y += dp(3f)
        }
    }

    private fun drawTapInstruction(
        canvas: Canvas,
        spec: FloatingPanelSpec,
        area: RectF,
        accent: Int,
        nowMs: Long,
        revealRaw: Float,
    ) {
        val pillPhase = staggeredProgress(revealRaw, delay = 0.05f, span = 0.45f)
        val pulse = (0.76f + 0.24f * sin(nowMs * 0.007)).toFloat()
        val pillH = dp(26f)
        scratchRect.set(area.left, area.top + dp(4f), min(area.right, area.left + dp(142f)), area.top + dp(4f) + pillH)

        canvas.save()
        val pillScale = lerp(0.92f, 1.0f, easeOutBack(pillPhase))
        canvas.scale(pillScale, pillScale, scratchRect.centerX(), scratchRect.centerY())
        accentFillPaint.color = Color.argb((225 * pulse * pillPhase).toInt().coerceIn(0, 255), Color.red(accent), Color.green(accent), Color.blue(accent))
        canvas.drawRoundRect(scratchRect, dp(13f), dp(13f), accentFillPaint)

        val actionText = "▶ ${spec.actionHint.ifBlank { "Tap here" }}".take(20)
        val saved = monoPaint.color
        monoPaint.color = Color.argb((255 * pillPhase).toInt(), 11, 8, 7)
        canvas.drawText(actionText, scratchRect.left + dp(10f), scratchRect.centerY() + dp(3.5f), monoPaint)
        monoPaint.color = saved
        canvas.restore()

        var y = scratchRect.bottom + dp(16f)
        val outcome = spec.outcomeHint.ifBlank { spec.body }
        if (outcome.isNotBlank()) {
            val textPhase = staggeredProgress(revealRaw, delay = 0.16f, span = 0.48f)
            kindTagPaint.alpha = (255 * textPhase).toInt()
            canvas.drawText("WHAT HAPPENS NEXT:", area.left, y + (1f - textPhase) * dp(5f), kindTagPaint)
            kindTagPaint.alpha = 255
            y += dp(14f)
            bodyPaint.alpha = (255 * textPhase).toInt()
            wrapText(outcome, bodyPaint, area.width()).take(3).forEach { line ->
                if (y <= area.bottom) {
                    canvas.drawText(line, area.left, y + (1f - textPhase) * dp(5f), bodyPaint)
                    y += dp(14.5f)
                }
            }
            bodyPaint.alpha = 255
        }
    }

    private fun drawFlowchart(
        canvas: Canvas,
        spec: FloatingPanelSpec,
        area: RectF,
        accent: Int,
        nowMs: Long,
        revealRaw: Float,
    ) {
        val nodes = spec.flowNodes.ifEmpty {
            spec.items.mapIndexed { idx, s -> FlowNodeSpec("n$idx", s) }
        }.take(4)
        if (nodes.isEmpty()) {
            drawParagraphAndBullets(canvas, spec, area, accent, revealRaw)
            return
        }

        val count = nodes.size
        val gap = dp(18f)
        val boxW = ((area.width() - gap * (count - 1)) / count).coerceIn(dp(56f), dp(115f))
        val boxH = dp(40f).coerceAtMost(area.height() * 0.58f)
        val startX = area.left + max(0f, (area.width() - (boxW * count + gap * (count - 1))) * 0.5f)
        val boxY = area.centerY() - boxH * 0.5f

        val rects = nodes.mapIndexed { i, _ ->
            val x = startX + i * (boxW + gap)
            RectF(x, boxY, x + boxW, boxY + boxH)
        }

        val flowRaw = ((nowMs % 1400L) / 1400f)
        val flowPhase = easeInOutSine(flowRaw)
        for (i in 0 until rects.size - 1) {
            val linkPhase = staggeredProgress(revealRaw, delay = 0.12f + i * 0.12f, span = 0.36f)
            if (linkPhase <= 0.01f) continue
            val from = rects[i]
            val to = rects[i + 1]
            val ay = to.centerY()
            val endX = lerp(from.right, to.left - dp(3f), linkPhase)

            accentStrokePaint.color = Color.argb((255 * linkPhase).toInt(), Color.red(accent), Color.green(accent), Color.blue(accent))
            accentStrokePaint.strokeWidth = dp(1.8f)
            canvas.drawLine(from.right, ay, endX, ay, accentStrokePaint)

            if (linkPhase > 0.72f) {
                val headAlpha = (((linkPhase - 0.72f) / 0.28f) * 255).toInt().coerceIn(0, 255)
                accentStrokePaint.color = Color.argb(headAlpha, Color.red(accent), Color.green(accent), Color.blue(accent))
                val ax = to.left - dp(2f)
                canvas.drawLine(ax, ay, ax - dp(5f), ay - dp(4f), accentStrokePaint)
                canvas.drawLine(ax, ay, ax - dp(5f), ay + dp(4f), accentStrokePaint)
            }

            if (linkPhase >= 0.99f) {
                val dotX = lerp(from.right, to.left - dp(3f), flowPhase)
                accentFillPaint.color = Color.argb(90, 255, 213, 128)
                canvas.drawCircle(dotX, ay, dp(4.8f), accentFillPaint)
                accentFillPaint.color = Color.parseColor("#FFFFD580")
                canvas.drawCircle(dotX, ay, dp(2.4f), accentFillPaint)
            }
        }

        nodes.forEachIndexed { i, node ->
            val nodePhase = staggeredProgress(revealRaw, delay = 0.04f + i * 0.11f, span = 0.40f)
            if (nodePhase <= 0.01f) return@forEachIndexed
            val r = rects[i]
            val c = JarvisInkCanvasView.toneToColor(node.tone)
            val nodeScale = lerp(0.88f, 1.0f, easeOutBack(nodePhase))

            canvas.save()
            canvas.scale(nodeScale, nodeScale, r.centerX(), r.centerY())
            accentFillPaint.color = Color.argb((220 * nodePhase).toInt(), 28, 21, 18)
            canvas.drawRoundRect(r, dp(10f), dp(10f), accentFillPaint)
            accentStrokePaint.color = Color.argb((255 * nodePhase).toInt(), Color.red(c), Color.green(c), Color.blue(c))
            accentStrokePaint.strokeWidth = dp(1.4f)
            canvas.drawRoundRect(r, dp(10f), dp(10f), accentStrokePaint)

            bodyPaint.alpha = (255 * nodePhase).toInt()
            val lines = wrapText(node.label, bodyPaint, r.width() - dp(8f)).take(2)
            var ty = r.centerY() - (lines.size - 1) * dp(6.5f) + dp(3.5f)
            lines.forEach { line ->
                val lw = bodyPaint.measureText(line)
                canvas.drawText(line, r.centerX() - lw * 0.5f, ty, bodyPaint)
                ty += dp(13f)
            }
            bodyPaint.alpha = 255
            canvas.restore()
        }
    }

    private fun drawMindMap(
        canvas: Canvas,
        spec: FloatingPanelSpec,
        area: RectF,
        accent: Int,
        revealRaw: Float,
    ) {
        val branches = spec.mindMapBranches.take(5)
        if (branches.isEmpty()) {
            drawParagraphAndBullets(canvas, spec, area, accent, revealRaw)
            return
        }
        val cx = area.centerX()
        val cy = area.centerY()
        val maxRx = area.width() * 0.34f
        val maxRy = area.height() * 0.34f

        branches.forEachIndexed { idx, branch ->
            val bPhase = staggeredProgress(revealRaw, delay = 0.08f + idx * 0.08f, span = 0.48f)
            if (bPhase <= 0.01f) return@forEachIndexed
            val reach = easeOutBack(bPhase).coerceIn(0f, 1.06f)
            val angle = -PI * 0.5 + (2.0 * PI * idx / branches.size)
            val bx = cx + (cos(angle) * maxRx * reach).toFloat()
            val by = cy + (sin(angle) * maxRy * reach).toFloat()
            val c = JarvisInkCanvasView.toneToColor(branch.tone)

            accentStrokePaint.color = Color.argb((185 * bPhase).toInt(), Color.red(c), Color.green(c), Color.blue(c))
            accentStrokePaint.strokeWidth = dp(1.5f)
            canvas.drawLine(cx, cy, bx, by, accentStrokePaint)

            val label = branch.title.take(16)
            val tw = kindTagPaint.measureText(label) + dp(10f)
            val th = dp(20f)
            scratchRect.set(
                (bx - tw * 0.5f).coerceIn(area.left, area.right - tw),
                (by - th * 0.5f).coerceIn(area.top, area.bottom - th),
                (bx + tw * 0.5f).coerceIn(area.left + tw, area.right),
                (by + th * 0.5f).coerceIn(area.top + th, area.bottom),
            )
            accentFillPaint.color = Color.argb((232 * bPhase).toInt(), 24, 18, 16)
            canvas.drawRoundRect(scratchRect, dp(8f), dp(8f), accentFillPaint)
            canvas.drawRoundRect(scratchRect, dp(8f), dp(8f), accentStrokePaint)
            kindTagPaint.alpha = (255 * bPhase).toInt()
            canvas.drawText(label, scratchRect.left + dp(5f), scratchRect.centerY() + dp(3.5f), kindTagPaint)
            kindTagPaint.alpha = 255
        }

        val hubPhase = staggeredProgress(revealRaw, delay = 0.0f, span = 0.42f)
        val hubScale = lerp(0.75f, 1.0f, easeOutBack(hubPhase))
        val rootText = spec.mindMapRoot.ifBlank { spec.title }.take(14)
        val rw = monoPaint.measureText(rootText) + dp(14f)
        val rh = dp(24f)
        scratchRect.set(cx - rw * 0.5f, cy - rh * 0.5f, cx + rw * 0.5f, cy + rh * 0.5f)

        canvas.save()
        canvas.scale(hubScale, hubScale, cx, cy)
        accentFillPaint.color = Color.argb((255 * hubPhase).toInt(), Color.red(accent), Color.green(accent), Color.blue(accent))
        canvas.drawRoundRect(scratchRect, dp(12f), dp(12f), accentFillPaint)
        val saved = monoPaint.color
        monoPaint.color = Color.argb((255 * hubPhase).toInt(), 11, 8, 7)
        canvas.drawText(rootText, scratchRect.left + dp(7f), scratchRect.centerY() + dp(3.5f), monoPaint)
        monoPaint.color = saved
        canvas.restore()
    }

    private fun drawTable(canvas: Canvas, spec: FloatingPanelSpec, area: RectF, accent: Int, revealRaw: Float) {
        val cols = spec.columns.ifEmpty { listOf("Aspect", "Detail") }.take(3)
        val rows = spec.rows.take(4)
        if (rows.isEmpty()) {
            drawParagraphAndBullets(canvas, spec, area, accent, revealRaw)
            return
        }

        val colW = area.width() / cols.size
        val rowH = dp(22f)
        var y = area.top + dp(2f)

        val headPhase = staggeredProgress(revealRaw, delay = 0.04f, span = 0.38f)
        scratchRect.set(area.left, y, area.right, y + rowH)
        accentFillPaint.color = Color.argb((72 * headPhase).toInt(), Color.red(accent), Color.green(accent), Color.blue(accent))
        canvas.drawRoundRect(scratchRect, dp(6f), dp(6f), accentFillPaint)
        monoPaint.alpha = (255 * headPhase).toInt()
        cols.forEachIndexed { cIdx, header ->
            canvas.drawText(header.take(14), area.left + cIdx * colW + dp(6f), y + dp(14.5f), monoPaint)
        }
        monoPaint.alpha = 255
        y += rowH + dp(2f)

        rows.forEachIndexed { rIdx, row ->
            if (y + rowH > area.bottom) return@forEachIndexed
            val rowPhase = staggeredProgress(revealRaw, delay = 0.10f + rIdx * 0.09f, span = 0.42f)
            if (rowPhase > 0.01f) {
                val slideY = (1f - rowPhase) * dp(5f)
                accentStrokePaint.color = Color.argb((70 * rowPhase).toInt(), 255, 130, 58)
                accentStrokePaint.strokeWidth = dp(0.8f)
                canvas.drawLine(area.left, y + rowH, area.right, y + rowH, accentStrokePaint)
                bodyPaint.alpha = (255 * rowPhase).toInt()
                cols.indices.forEach { cIdx ->
                    val cell = row.getOrNull(cIdx).orEmpty().take(16)
                    canvas.drawText(cell, area.left + cIdx * colW + dp(6f), y + dp(14.5f) + slideY, bodyPaint)
                }
                bodyPaint.alpha = 255
            }
            y += rowH
        }
    }

    private fun drawBarChart(
        canvas: Canvas,
        spec: FloatingPanelSpec,
        area: RectF,
        accent: Int,
        revealRaw: Float,
    ) {
        val bars = spec.bars.take(5)
        if (bars.isEmpty()) {
            drawParagraphAndBullets(canvas, spec, area, accent, revealRaw)
            return
        }
        val maxVal = bars.maxOf { it.value }.coerceAtLeast(1f)
        val rowH = ((area.height() - dp(4f)) / bars.size).coerceIn(dp(18f), dp(28f))
        val labelW = area.width() * 0.34f
        val trackW = (area.width() - labelW - dp(38f)).coerceAtLeast(dp(40f))
        var y = area.top + dp(4f)

        bars.forEachIndexed { idx, bar ->
            val barPhase = staggeredProgress(revealRaw, delay = 0.06f + idx * 0.08f, span = 0.50f)
            val frac = (bar.value / maxVal).coerceIn(0.05f, 1f) * barPhase

            bodyPaint.alpha = (255 * barPhase).toInt()
            canvas.drawText(bar.label.take(12), area.left, y + rowH * 0.62f, bodyPaint)
            bodyPaint.alpha = 255

            val trackLeft = area.left + labelW
            val barTop = y + rowH * 0.22f
            val barBot = y + rowH * 0.76f
            scratchRect.set(trackLeft, barTop, trackLeft + trackW, barBot)
            accentFillPaint.color = Color.argb((95 * barPhase).toInt(), 58, 45, 38)
            canvas.drawRoundRect(scratchRect, dp(5f), dp(5f), accentFillPaint)

            if (frac > 0.005f) {
                val barColor = JarvisInkCanvasView.toneToColor(bar.tone)
                val fillRight = (trackLeft + trackW * frac).coerceAtLeast(trackLeft + dp(2f))
                scratchRect.set(trackLeft, barTop, fillRight, barBot)
                accentFillPaint.shader = LinearGradient(
                    trackLeft, barTop, fillRight, barBot,
                    barColor, Color.parseColor("#FFFFD580"), Shader.TileMode.CLAMP,
                )
                canvas.drawRoundRect(scratchRect, dp(5f), dp(5f), accentFillPaint)
                accentFillPaint.shader = null
            }

            monoPaint.alpha = (255 * barPhase).toInt()
            val valStr = "${bar.value.toInt()}${bar.unit}".take(8)
            canvas.drawText(valStr, trackLeft + trackW + dp(6f), y + rowH * 0.64f, monoPaint)
            monoPaint.alpha = 255
            y += rowH
        }
    }

    private fun drawLineGraph(
        canvas: Canvas,
        spec: FloatingPanelSpec,
        area: RectF,
        accent: Int,
        revealRaw: Float,
    ) {
        val seriesList = spec.graphSeries.take(2)
        if (seriesList.isEmpty()) {
            drawParagraphAndBullets(canvas, spec, area, accent, revealRaw)
            return
        }
        val allPts = seriesList.flatMap { it.points }
        val minX = allPts.minOf { it.first }
        val maxX = allPts.maxOf { it.first }.let { if (it <= minX) minX + 1f else it }
        val minY = allPts.minOf { it.second }
        val maxY = allPts.maxOf { it.second }.let { if (it <= minY) minY + 1f else it }

        val gx0 = area.left + dp(8f)
        val gx1 = area.right - dp(8f)
        val gy0 = area.top + dp(10f)
        val gy1 = area.bottom - dp(12f)

        val axisPhase = staggeredProgress(revealRaw, delay = 0.0f, span = 0.35f)
        accentStrokePaint.color = Color.argb((120 * axisPhase).toInt(), 255, 179, 71)
        accentStrokePaint.strokeWidth = dp(1f)
        canvas.drawLine(gx0, gy1, gx0, lerp(gy1, gy0, axisPhase), accentStrokePaint)
        canvas.drawLine(gx0, gy1, lerp(gx0, gx1, axisPhase), gy1, accentStrokePaint)

        val linePhase = easeInOutSine(staggeredProgress(revealRaw, delay = 0.10f, span = 0.78f))
        seriesList.forEach { series ->
            val pts = series.points
            if (pts.isEmpty()) return@forEach
            val color = JarvisInkCanvasView.toneToColor(series.tone)

            fun screenX(px: Float) = gx0 + ((px - minX) / (maxX - minX)) * (gx1 - gx0)
            fun screenY(py: Float) = gy1 - ((py - minY) / (maxY - minY)) * (gy1 - gy0)

            scratchPath.reset()
            val x0 = screenX(pts[0].first)
            val y0 = screenY(pts[0].second)
            scratchPath.moveTo(x0, y0)
            accentFillPaint.color = color
            canvas.drawCircle(x0, y0, dp(2.8f) * axisPhase, accentFillPaint)

            if (pts.size >= 2 && linePhase > 0f) {
                val exactSeg = linePhase * (pts.size - 1)
                val fullIdx = exactSeg.toInt().coerceIn(0, pts.size - 1)
                for (i in 1..fullIdx) {
                    val sx = screenX(pts[i].first)
                    val sy = screenY(pts[i].second)
                    scratchPath.lineTo(sx, sy)
                    canvas.drawCircle(sx, sy, dp(2.8f), accentFillPaint)
                }
                if (fullIdx < pts.size - 1) {
                    val frac = exactSeg - fullIdx
                    val tx = lerp(screenX(pts[fullIdx].first), screenX(pts[fullIdx + 1].first), frac)
                    val ty = lerp(screenY(pts[fullIdx].second), screenY(pts[fullIdx + 1].second), frac)
                    scratchPath.lineTo(tx, ty)
                    accentFillPaint.color = Color.parseColor("#FFFFD580")
                    canvas.drawCircle(tx, ty, dp(3.4f), accentFillPaint)
                }
            }
            accentStrokePaint.color = color
            accentStrokePaint.strokeWidth = dp(2.2f)
            canvas.drawPath(scratchPath, accentStrokePaint)
        }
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
        private const val REVEAL_DURATION_MS = 520f

        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

        private fun easeOutCubic(t: Float): Float {
            val c = t.coerceIn(0f, 1f)
            return 1f - (1f - c) * (1f - c) * (1f - c)
        }

        private fun easeInOutSine(t: Float): Float {
            val c = t.coerceIn(0f, 1f)
            return (-(cos(PI * c) - 1.0) / 2.0).toFloat()
        }

        private fun easeOutBack(t: Float): Float {
            val c = t.coerceIn(0f, 1f)
            val c1 = 1.45f
            val c3 = c1 + 1f
            val x = c - 1f
            return 1f + c3 * x * x * x + c1 * x * x
        }

        private fun staggeredProgress(raw: Float, delay: Float, span: Float): Float {
            val local = ((raw - delay) / span.coerceAtLeast(0.05f)).coerceIn(0f, 1f)
            return easeOutCubic(local)
        }
    }
}

/**
 * Compact draggable floating Lava Visualization Control Dock (and Minimized Orb Bubble).
 */
class LavaFloatingDockView(
    context: Context,
    private val onDragBy: (dx: Int, dy: Int) -> Unit,
    private val onExplainScreen: () -> Unit,
    private val onTapGuide: () -> Unit,
    private val onTogglePause: () -> Unit,
    private val onToggleMinimize: () -> Unit,
    private val onClose: () -> Unit,
) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private var presentation = OverlayPresentationState.FLOATING_DOCK_READY
    private var dragging = false
    private var moved = false
    private var pressedIndex = -1
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f

    private val btnExplainRect = RectF()
    private val btnGuideRect = RectF()
    private val btnPauseRect = RectF()
    private val btnMinRect = RectF()
    private val btnCloseRect = RectF()
    private val pillRect = RectF()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(236, 14, 11, 10)
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = Color.parseColor("#FFFF5A1F")
    }

    private val chipBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFF8F4F0")
        textSize = dp(11f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun setPresentation(state: OverlayPresentationState) {
        presentation = state
        postInvalidateOnAnimation()
    }

    private fun hitButtonIndex(x: Float, y: Float): Int = when {
        btnExplainRect.contains(x, y) -> 0
        btnGuideRect.contains(x, y) -> 1
        btnPauseRect.contains(x, y) -> 2
        btnMinRect.contains(x, y) -> 3
        btnCloseRect.contains(x, y) -> 4
        else -> -1
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                dragging = true
                moved = false
                pressedIndex = if (presentation == OverlayPresentationState.MINIMIZED) 99 else hitButtonIndex(event.x, event.y)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    val dx = (event.rawX - lastRawX).toInt()
                    val dy = (event.rawY - lastRawY).toInt()
                    if (kotlin.math.abs(event.rawX - downRawX) > dp(6f) ||
                        kotlin.math.abs(event.rawY - downRawY) > dp(6f)
                    ) {
                        if (!moved) {
                            moved = true
                            pressedIndex = -1
                            invalidate()
                        }
                    }
                    if (moved && (dx != 0 || dy != 0)) {
                        onDragBy(dx, dy)
                        lastRawX = event.rawX
                        lastRawY = event.rawY
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                dragging = false
                pressedIndex = -1
                invalidate()
                if (!moved) {
                    if (presentation == OverlayPresentationState.MINIMIZED) {
                        onToggleMinimize()
                    } else {
                        when {
                            btnExplainRect.contains(event.x, event.y) -> onExplainScreen()
                            btnGuideRect.contains(event.x, event.y) -> onTapGuide()
                            btnPauseRect.contains(event.x, event.y) -> onTogglePause()
                            btnMinRect.contains(event.x, event.y) -> onToggleMinimize()
                            btnCloseRect.contains(event.x, event.y) -> onClose()
                        }
                    }
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                pressedIndex = -1
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        val pulse = (0.78f + 0.22f * sin(now * 0.0065)).toFloat()

        pillRect.set(dp(1.5f), dp(1.5f), w - dp(1.5f), h - dp(1.5f))
        canvas.drawRoundRect(pillRect, h * 0.5f, h * 0.5f, bgPaint)
        borderPaint.alpha = if (presentation == OverlayPresentationState.ANALYZING) (255 * pulse).toInt() else 225
        canvas.drawRoundRect(pillRect, h * 0.5f, h * 0.5f, borderPaint)

        if (presentation == OverlayPresentationState.MINIMIZED) {
            val scale = if (pressedIndex == 99) 0.94f else 1f
            canvas.save()
            canvas.scale(scale, scale, w * 0.5f, h * 0.5f)
            chipBgPaint.color = Color.argb((80 * pulse).toInt(), 255, 90, 31)
            canvas.drawCircle(dp(18f), h * 0.5f, dp(10.5f) * pulse, chipBgPaint)
            chipBgPaint.color = Color.argb((240 * pulse).toInt(), 255, 90, 31)
            canvas.drawCircle(dp(18f), h * 0.5f, dp(6.8f), chipBgPaint)
            canvas.drawText("LAVA", dp(30f), h * 0.5f + dp(4f), textPaint)
            canvas.restore()
            postInvalidateOnAnimation()
            return
        }

        val pad = dp(5f)
        val gap = dp(4f)
        val top = dp(6f)
        val bot = h - dp(6f)
        val smallW = dp(30f)

        btnCloseRect.set(w - pad - smallW, top, w - pad, bot)
        btnMinRect.set(btnCloseRect.left - gap - smallW, top, btnCloseRect.left - gap, bot)
        btnPauseRect.set(btnMinRect.left - gap - smallW, top, btnMinRect.left - gap, bot)

        val leftAvail = (btnPauseRect.left - pad - gap * 2f).coerceAtLeast(dp(80f))
        val explainW = leftAvail * 0.56f
        val guideW = leftAvail * 0.44f
        btnExplainRect.set(pad, top, pad + explainW, bot)
        btnGuideRect.set(btnExplainRect.right + gap, top, btnExplainRect.right + gap + guideW, bot)

        val explainActive = presentation == OverlayPresentationState.ANALYZING ||
            presentation == OverlayPresentationState.ACTIVE_EXPLAINING
        drawDockButton(
            canvas,
            btnExplainRect,
            if (presentation == OverlayPresentationState.ANALYZING) "SCAN..." else "EXPLAIN",
            highlighted = explainActive,
            pressed = pressedIndex == 0,
        )
        drawDockButton(canvas, btnGuideRect, "GUIDE", highlighted = false, pressed = pressedIndex == 1)
        drawDockButton(
            canvas,
            btnPauseRect,
            if (presentation == OverlayPresentationState.PAUSED) "▶" else "❚❚",
            highlighted = presentation == OverlayPresentationState.PAUSED,
            pressed = pressedIndex == 2,
        )
        drawDockButton(canvas, btnMinRect, "—", highlighted = false, pressed = pressedIndex == 3)
        drawDockButton(canvas, btnCloseRect, "✕", highlighted = false, pressed = pressedIndex == 4)

        if (presentation == OverlayPresentationState.ANALYZING) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawDockButton(
        canvas: Canvas,
        rect: RectF,
        label: String,
        highlighted: Boolean,
        pressed: Boolean,
    ) {
        canvas.save()
        if (pressed) {
            canvas.scale(0.93f, 0.93f, rect.centerX(), rect.centerY())
        }
        chipBgPaint.color = when {
            highlighted -> Color.parseColor("#FFFF5A1F")
            pressed -> Color.argb(235, 62, 42, 32)
            else -> Color.argb(215, 34, 26, 22)
        }
        canvas.drawRoundRect(rect, dp(14f), dp(14f), chipBgPaint)

        val savedColor = textPaint.color
        textPaint.color = if (highlighted) Color.parseColor("#FF0B0807") else Color.parseColor("#FFF8F4F0")
        val tw = textPaint.measureText(label)
        canvas.drawText(label, rect.centerX() - tw * 0.5f, rect.centerY() + dp(4f), textPaint)
        textPaint.color = savedColor
        canvas.restore()
    }
}
