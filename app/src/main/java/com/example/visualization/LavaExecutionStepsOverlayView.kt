package com.example.visualization

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.example.execution.ExecutionStep
import com.example.execution.StepExecutionMode
import com.example.execution.StepExecutionOverlayState
import com.example.execution.StepStatus
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Compact side-edge floating popup ("Display over other apps") that expands on tap into a
 * scrollable live step-by-step execution tracker over whatever app the user is currently using.
 *
 * Designed specifically to live alongside LAVA's top floating Screen Explanation dock without
 * cluttering the Home UI or Hamburger drawer.
 */
class LavaExecutionStepsOverlayView(
    context: Context,
    private val onDragWindowBy: (dx: Int, dy: Int) -> Unit,
    private val onToggleExpanded: () -> Unit,
    private val onStopRequested: () -> Unit,
    private val onCloseRequested: () -> Unit,
) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private var state: StepExecutionOverlayState = StepExecutionOverlayState()
    private var expanded: Boolean = false

    private var scrollOffsetY: Float = 0f
    private var maxScrollY: Float = 0f

    private var touchMode = TouchMode.NONE
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var moved = false
    private var pressedTarget = PressedTarget.NONE

    private val cardRect = RectF()
    private val headerRect = RectF()
    private val listRect = RectF()
    private val btnStopRect = RectF()
    private val btnCollapseRect = RectF()
    private val btnCloseRect = RectF()
    private val scratchRect = RectF()

    private enum class TouchMode { NONE, DRAG_WINDOW, SCROLL_LIST }
    private enum class PressedTarget { NONE, COLLAPSED_PILL, STOP, COLLAPSE, CLOSE }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(240, 14, 11, 10)
    }
    private val headerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(232, 26, 19, 16)
    }
    private val rowBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = Color.parseColor("#FFFF5A1F")
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val monoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFF823A")
        textSize = dp(9.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFF8F4F0")
        textSize = dp(12f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFB9ACA3")
        textSize = dp(10.2f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFF8F4F0")
        textSize = dp(8.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun updateState(newState: StepExecutionOverlayState) {
        val prevActiveIdx = state.activeStepIndex
        state = newState
        // Auto-scroll smoothly toward the active step when running
        val activeIdx = newState.activeStepIndex
        if (expanded && activeIdx >= 0 && activeIdx != prevActiveIdx) {
            val rowStride = dp(52f)
            val targetTop = (activeIdx * rowStride) - dp(24f)
            scrollOffsetY = targetTop.coerceIn(0f, maxScrollY.coerceAtLeast(0f))
        }
        postInvalidateOnAnimation()
    }

    fun setExpanded(isExpanded: Boolean) {
        expanded = isExpanded
        if (!isExpanded) {
            scrollOffsetY = 0f
        }
        postInvalidateOnAnimation()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                moved = false
                if (!expanded) {
                    touchMode = TouchMode.DRAG_WINDOW
                    pressedTarget = PressedTarget.COLLAPSED_PILL
                } else {
                    pressedTarget = when {
                        btnCloseRect.contains(event.x, event.y) -> PressedTarget.CLOSE
                        btnCollapseRect.contains(event.x, event.y) -> PressedTarget.COLLAPSE
                        state.isRunning && btnStopRect.contains(event.x, event.y) -> PressedTarget.STOP
                        else -> PressedTarget.NONE
                    }
                    touchMode = if (listRect.contains(event.x, event.y) && maxScrollY > 0f && pressedTarget == PressedTarget.NONE) {
                        TouchMode.SCROLL_LIST
                    } else {
                        TouchMode.DRAG_WINDOW
                    }
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - lastRawX
                val dy = event.rawY - lastRawY
                if (abs(event.rawX - downRawX) > dp(6f) || abs(event.rawY - downRawY) > dp(6f)) {
                    moved = true
                    pressedTarget = PressedTarget.NONE
                }
                if (moved) {
                    when (touchMode) {
                        TouchMode.DRAG_WINDOW -> {
                            val intDx = if (expanded) dx.toInt() else 0 // Keep side pill docked cleanly on the right edge while dragging vertically
                            val intDy = dy.toInt()
                            if (intDx != 0 || intDy != 0) {
                                onDragWindowBy(intDx, intDy)
                                lastRawX = event.rawX
                                lastRawY = event.rawY
                            }
                        }
                        TouchMode.SCROLL_LIST -> {
                            scrollOffsetY = (scrollOffsetY - dy).coerceIn(0f, maxScrollY)
                            lastRawX = event.rawX
                            lastRawY = event.rawY
                            invalidate()
                        }
                        TouchMode.NONE -> Unit
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val target = pressedTarget
                pressedTarget = PressedTarget.NONE
                touchMode = TouchMode.NONE
                invalidate()
                if (!moved) {
                    if (!expanded) {
                        onToggleExpanded()
                    } else {
                        when {
                            target == PressedTarget.CLOSE || btnCloseRect.contains(event.x, event.y) -> onCloseRequested()
                            target == PressedTarget.COLLAPSE || btnCollapseRect.contains(event.x, event.y) -> onToggleExpanded()
                            state.isRunning && (target == PressedTarget.STOP || btnStopRect.contains(event.x, event.y)) -> onStopRequested()
                            headerRect.contains(event.x, event.y) -> onToggleExpanded()
                        }
                    }
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                pressedTarget = PressedTarget.NONE
                touchMode = TouchMode.NONE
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
        val pulse = (0.76f + 0.24f * sin(now * 0.007)).toFloat()

        if (!expanded) {
            drawCollapsedSideTab(canvas, w, h, pulse)
            if (state.isRunning) {
                postInvalidateOnAnimation()
            }
            return
        }

        drawExpandedStepsCard(canvas, w, h, now, pulse)
        if (state.isRunning) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawCollapsedSideTab(canvas: Canvas, w: Float, h: Float, pulse: Float) {
        val accent = statusAccentColor()
        canvas.save()
        if (pressedTarget == PressedTarget.COLLAPSED_PILL) {
            canvas.scale(0.94f, 0.94f, w * 0.5f, h * 0.5f)
        }
        // Rounded edge-docked tab (flat slightly on right edge, pill-rounded on left edge)
        cardRect.set(dp(2f), dp(2f), w + dp(12f), h - dp(2f))
        canvas.drawRoundRect(cardRect, dp(18f), dp(18f), bgPaint)

        borderPaint.color = Color.argb(
            if (state.isRunning) (255 * pulse).toInt() else 215,
            Color.red(accent),
            Color.green(accent),
            Color.blue(accent),
        )
        canvas.drawRoundRect(cardRect, dp(18f), dp(18f), borderPaint)

        // Pulsing live status orb at top of side tab
        val cx = w * 0.52f
        val dotY = dp(18f)
        if (state.isRunning) {
            fillPaint.color = Color.argb((85 * pulse).toInt(), Color.red(accent), Color.green(accent), Color.blue(accent))
            canvas.drawCircle(cx, dotY, dp(10.5f) * pulse, fillPaint)
        }
        fillPaint.color = accent
        canvas.drawCircle(cx, dotY, dp(5.8f), fillPaint)

        // Counter or "STEPS"
        val label = if (state.totalCount > 0) {
            "${state.completedCount}/${state.totalCount}"
        } else {
            "STEP"
        }
        monoPaint.color = Color.parseColor("#FFF8F4F0")
        monoPaint.textSize = dp(9.5f)
        val tw = monoPaint.measureText(label)
        canvas.drawText(label, cx - tw * 0.5f, dp(38f), monoPaint)

        // Subtle expand chevron
        monoPaint.color = accent
        monoPaint.textSize = dp(11f)
        val chev = "‹"
        val cw = monoPaint.measureText(chev)
        canvas.drawText(chev, cx - cw * 0.5f, h - dp(10f), monoPaint)

        canvas.restore()
    }

    private fun drawExpandedStepsCard(canvas: Canvas, w: Float, h: Float, now: Long, pulse: Float) {
        val accent = statusAccentColor()
        val headerH = dp(40f)
        val subHeaderH = dp(34f)

        cardRect.set(dp(1.5f), dp(1.5f), w - dp(1.5f), h - dp(1.5f))
        canvas.drawRoundRect(cardRect, dp(18f), dp(18f), bgPaint)

        headerRect.set(dp(1.5f), dp(1.5f), w - dp(1.5f), headerH)
        canvas.drawRoundRect(headerRect, dp(18f), dp(18f), headerBgPaint)
        canvas.drawRect(dp(1.5f), headerH * 0.5f, w - dp(1.5f), headerH, headerBgPaint)

        borderPaint.color = Color.argb(215, Color.red(accent), Color.green(accent), Color.blue(accent))
        canvas.drawRoundRect(cardRect, dp(18f), dp(18f), borderPaint)

        // Header left: pulsing status dot + title + count pill
        val dotX = dp(15f)
        val dotY = headerH * 0.5f
        if (state.isRunning) {
            fillPaint.color = Color.argb((80 * pulse).toInt(), Color.red(accent), Color.green(accent), Color.blue(accent))
            canvas.drawCircle(dotX, dotY, dp(9f) * pulse, fillPaint)
        }
        fillPaint.color = accent
        canvas.drawCircle(dotX, dotY, dp(4.5f), fillPaint)

        monoPaint.color = Color.parseColor("#FFF8F4F0")
        monoPaint.textSize = dp(10.5f)
        val headerLabel = if (state.totalCount > 0) {
            "STEPS ${state.completedCount}/${state.totalCount}"
        } else {
            "LAVA STEPS"
        }
        canvas.drawText(headerLabel, dp(26f), headerH * 0.62f, monoPaint)

        // Header right buttons
        val btnSz = dp(26f)
        val btnTop = (headerH - btnSz) * 0.5f
        btnCloseRect.set(w - dp(8f) - btnSz, btnTop, w - dp(8f), btnTop + btnSz)
        btnCollapseRect.set(btnCloseRect.left - dp(5f) - btnSz, btnTop, btnCloseRect.left - dp(5f), btnTop + btnSz)
        drawChipButton(canvas, btnCloseRect, "✕", accentColor = null, pressed = pressedTarget == PressedTarget.CLOSE)
        drawChipButton(canvas, btnCollapseRect, "›", accentColor = null, pressed = pressedTarget == PressedTarget.COLLAPSE)

        if (state.isRunning) {
            val stopW = dp(44f)
            btnStopRect.set(btnCollapseRect.left - dp(5f) - stopW, btnTop, btnCollapseRect.left - dp(5f), btnTop + btnSz)
            drawChipButton(canvas, btnStopRect, "STOP", accentColor = Color.parseColor("#FFEF4444"), pressed = pressedTarget == PressedTarget.STOP)
        } else {
            btnStopRect.setEmpty()
        }

        // Command + live status sub-header
        val subTop = headerH + dp(4f)
        titlePaint.color = Color.parseColor("#FFF8F4F0")
        titlePaint.textSize = dp(11.5f)
        val cmdLine = ellipsize(state.commandText.ifBlank { "Ready for step-by-step commands" }, titlePaint, w - dp(24f))
        canvas.drawText(cmdLine, dp(12f), subTop + dp(12f), titlePaint)

        subtitlePaint.color = accent
        subtitlePaint.textSize = dp(9.8f)
        val statusLine = ellipsize(
            state.statusHeadline.ifBlank { "Tap side pill anytime to view live steps" },
            subtitlePaint,
            w - dp(24f),
        )
        canvas.drawText(statusLine, dp(12f), subTop + dp(25f), subtitlePaint)

        // Divider
        strokePaint.color = Color.argb(65, 255, 130, 58)
        strokePaint.strokeWidth = dp(1f)
        val listTop = headerH + subHeaderH + dp(4f)
        canvas.drawLine(dp(10f), listTop, w - dp(10f), listTop, strokePaint)

        // Scrollable steps list area
        listRect.set(dp(8f), listTop + dp(6f), w - dp(8f), h - dp(10f))
        canvas.save()
        canvas.clipRect(listRect)

        if (state.steps.isEmpty()) {
            maxScrollY = 0f
            drawEmptyState(canvas, listRect)
        } else {
            val rowH = dp(46f)
            val rowGap = dp(6f)
            val totalContentH = state.steps.size * (rowH + rowGap)
            maxScrollY = max(0f, totalContentH - listRect.height())
            scrollOffsetY = scrollOffsetY.coerceIn(0f, maxScrollY)

            var y = listRect.top - scrollOffsetY
            state.steps.forEach { step ->
                if (y + rowH >= listRect.top - dp(4f) && y <= listRect.bottom + dp(4f)) {
                    drawStepRow(canvas, step, listRect.left, y, listRect.width(), rowH, now, pulse)
                }
                y += rowH + rowGap
            }
        }
        canvas.restore()

        // Scrollbar thumb when scrollable (supports unlimited steps cleanly)
        if (maxScrollY > 0f) {
            val trackH = listRect.height()
            val thumbH = max(dp(24f), trackH * (trackH / (trackH + maxScrollY)))
            val thumbY = listRect.top + (scrollOffsetY / maxScrollY) * (trackH - thumbH)
            fillPaint.color = Color.argb(135, 255, 130, 58)
            scratchRect.set(w - dp(5.5f), thumbY, w - dp(2.5f), thumbY + thumbH)
            canvas.drawRoundRect(scratchRect, dp(2f), dp(2f), fillPaint)
        }
    }

    private fun drawEmptyState(canvas: Canvas, area: RectF) {
        subtitlePaint.color = Color.parseColor("#FFB9ACA3")
        subtitlePaint.textSize = dp(11f)
        val lines = listOf(
            "No active command running.",
            "Give any action command (voice or text):",
            "• \"WhatsApp par Rahul ko Hi bhej do\"",
            "• \"Open YouTube and search music\"",
        )
        var y = area.top + dp(18f)
        lines.forEach { line ->
            canvas.drawText(ellipsize(line, subtitlePaint, area.width() - dp(8f)), area.left + dp(4f), y, subtitlePaint)
            y += dp(17f)
        }
    }

    private fun drawStepRow(
        canvas: Canvas,
        step: ExecutionStep,
        left: Float,
        top: Float,
        rowW: Float,
        rowH: Float,
        now: Long,
        pulse: Float,
    ) {
        scratchRect.set(left, top, left + rowW, top + rowH)
        rowBgPaint.color = when (step.status) {
            StepStatus.RUNNING, StepStatus.VERIFYING -> Color.argb(225, 44, 24, 16)
            StepStatus.WAITING -> Color.argb(215, 22, 30, 44)
            StepStatus.COMPLETED -> Color.argb(190, 18, 28, 23)
            StepStatus.FAILED, StepStatus.BLOCKED -> Color.argb(205, 42, 18, 20)
            StepStatus.SKIPPED, StepStatus.CANCELLED -> Color.argb(145, 24, 21, 20)
            StepStatus.PENDING, StepStatus.READY -> Color.argb(175, 22, 18, 16)
        }
        canvas.drawRoundRect(scratchRect, dp(12f), dp(12f), rowBgPaint)

        if (step.status == StepStatus.RUNNING || step.status == StepStatus.VERIFYING || step.status == StepStatus.WAITING) {
            strokePaint.color = if (step.status == StepStatus.WAITING) {
                Color.argb((190 * pulse).toInt(), 56, 189, 248)
            } else {
                Color.argb((210 * pulse).toInt(), 255, 90, 31)
            }
            strokePaint.strokeWidth = dp(1.2f)
            canvas.drawRoundRect(scratchRect, dp(12f), dp(12f), strokePaint)
        }

        // Left status indicator
        val iconCx = left + dp(18f)
        val iconCy = top + rowH * 0.5f
        val r = dp(10f)
        when (step.status) {
            StepStatus.COMPLETED -> {
                fillPaint.color = Color.parseColor("#FF22C55E")
                canvas.drawCircle(iconCx, iconCy, r, fillPaint)
                badgePaint.color = Color.parseColor("#FF0B0807")
                badgePaint.textSize = dp(10.5f)
                val check = "✓"
                canvas.drawText(check, iconCx - badgePaint.measureText(check) * 0.5f, iconCy + dp(3.8f), badgePaint)
            }
            StepStatus.RUNNING, StepStatus.VERIFYING, StepStatus.WAITING -> {
                val activeHex = if (step.status == StepStatus.WAITING) "#FF38BDF8" else "#FFFF5A1F"
                fillPaint.color = Color.argb((60 * pulse).toInt(), 255, 90, 31)
                canvas.drawCircle(iconCx, iconCy, r + dp(2.5f), fillPaint)
                strokePaint.color = Color.parseColor(activeHex)
                strokePaint.strokeWidth = dp(2.2f)
                val sweepStart = ((now / 4L) % 360L).toFloat()
                val arcRect = RectF(iconCx - r, iconCy - r, iconCx + r, iconCy + r)
                canvas.drawArc(arcRect, sweepStart, 235f, false, strokePaint)
                fillPaint.color = Color.parseColor("#FFFFB067")
                canvas.drawCircle(iconCx, iconCy, dp(3.2f), fillPaint)
            }
            StepStatus.FAILED, StepStatus.BLOCKED -> {
                fillPaint.color = Color.parseColor("#FFEF4444")
                canvas.drawCircle(iconCx, iconCy, r, fillPaint)
                badgePaint.color = Color.WHITE
                badgePaint.textSize = dp(9.5f)
                val x = "✕"
                canvas.drawText(x, iconCx - badgePaint.measureText(x) * 0.5f, iconCy + dp(3.5f), badgePaint)
            }
            StepStatus.SKIPPED, StepStatus.CANCELLED -> {
                strokePaint.color = Color.parseColor("#FF8C7E76")
                strokePaint.strokeWidth = dp(1.3f)
                canvas.drawCircle(iconCx, iconCy, r, strokePaint)
                badgePaint.color = Color.parseColor("#FFB9ACA3")
                badgePaint.textSize = dp(9f)
                val skip = if (step.status == StepStatus.CANCELLED) "⊘" else "↷"
                canvas.drawText(skip, iconCx - badgePaint.measureText(skip) * 0.5f, iconCy + dp(3.2f), badgePaint)
            }
            StepStatus.PENDING, StepStatus.READY -> {
                fillPaint.color = Color.argb(210, 40, 32, 28)
                canvas.drawCircle(iconCx, iconCy, r, fillPaint)
                badgePaint.color = Color.parseColor("#FFD2C5BC")
                badgePaint.textSize = dp(9.5f)
                val num = "${step.index}"
                canvas.drawText(num, iconCx - badgePaint.measureText(num) * 0.5f, iconCy + dp(3.4f), badgePaint)
            }
        }

        // Right mode pill (DIRECT / UI / LIVE)
        val modeTag = when (step.mode) {
            StepExecutionMode.DIRECT -> "DIRECT"
            StepExecutionMode.ACCESSIBILITY_UI -> "UI"
            StepExecutionMode.LIVE_TOOL -> "LIVE"
        }
        badgePaint.textSize = dp(7.8f)
        val modeW = badgePaint.measureText(modeTag) + dp(10f)
        val modeLeft = left + rowW - dp(8f) - modeW
        val modeTop = top + dp(7f)
        val modeRect = RectF(modeLeft, modeTop, left + rowW - dp(8f), modeTop + dp(14f))
        fillPaint.color = when (step.mode) {
            StepExecutionMode.DIRECT -> Color.argb(70, 251, 191, 36)
            StepExecutionMode.ACCESSIBILITY_UI -> Color.argb(75, 255, 90, 31)
            StepExecutionMode.LIVE_TOOL -> Color.argb(70, 56, 189, 248)
        }
        canvas.drawRoundRect(modeRect, dp(6f), dp(6f), fillPaint)
        badgePaint.color = when (step.mode) {
            StepExecutionMode.DIRECT -> Color.parseColor("#FFFDE68A")
            StepExecutionMode.ACCESSIBILITY_UI -> Color.parseColor("#FFFFB088")
            StepExecutionMode.LIVE_TOOL -> Color.parseColor("#FF7DD3FC")
        }
        canvas.drawText(
            modeTag,
            modeRect.centerX() - badgePaint.measureText(modeTag) * 0.5f,
            modeRect.centerY() + dp(2.8f),
            badgePaint,
        )

        // Step Title & Detail
        val textLeft = left + dp(36f)
        val titleMaxW = (modeLeft - textLeft - dp(6f)).coerceAtLeast(dp(40f))
        titlePaint.color = when (step.status) {
            StepStatus.SKIPPED, StepStatus.CANCELLED -> Color.parseColor("#FF9E9188")
            else -> Color.parseColor("#FFF8F4F0")
        }
        titlePaint.textSize = dp(11.2f)
        canvas.drawText(ellipsize(step.title, titlePaint, titleMaxW), textLeft, top + dp(18.5f), titlePaint)

        val detailStr = step.detail.ifBlank {
            when (step.status) {
                StepStatus.PENDING -> "Pending…"
                StepStatus.READY -> "Ready…"
                StepStatus.WAITING -> "Waiting…"
                StepStatus.RUNNING -> "Executing now…"
                StepStatus.VERIFYING -> "Verifying…"
                StepStatus.COMPLETED -> "Done"
                StepStatus.FAILED -> "Failed"
                StepStatus.BLOCKED -> "Blocked"
                StepStatus.SKIPPED -> "Skipped"
                StepStatus.CANCELLED -> "Cancelled"
            }
        }
        subtitlePaint.color = when (step.status) {
            StepStatus.FAILED, StepStatus.BLOCKED -> Color.parseColor("#FFFCA5A5")
            StepStatus.COMPLETED -> Color.parseColor("#FF86EFAC")
            StepStatus.RUNNING, StepStatus.VERIFYING -> Color.parseColor("#FFFFB088")
            StepStatus.WAITING -> Color.parseColor("#FF7DD3FC")
            else -> Color.parseColor("#FF9E9188")
        }
        subtitlePaint.textSize = dp(9.5f)
        val detailMaxW = (left + rowW - textLeft - dp(10f)).coerceAtLeast(dp(60f))
        canvas.drawText(ellipsize(detailStr, subtitlePaint, detailMaxW), textLeft, top + dp(34.5f), subtitlePaint)
    }

    private fun drawChipButton(
        canvas: Canvas,
        rect: RectF,
        label: String,
        accentColor: Int?,
        pressed: Boolean,
    ) {
        canvas.save()
        if (pressed) {
            canvas.scale(0.92f, 0.92f, rect.centerX(), rect.centerY())
        }
        fillPaint.color = when {
            accentColor != null -> accentColor
            pressed -> Color.argb(230, 68, 46, 36)
            else -> Color.argb(210, 38, 28, 24)
        }
        canvas.drawRoundRect(rect, dp(8f), dp(8f), fillPaint)
        strokePaint.color = accentColor ?: Color.argb(145, 255, 130, 58)
        strokePaint.strokeWidth = dp(1f)
        canvas.drawRoundRect(rect, dp(8f), dp(8f), strokePaint)
        monoPaint.color = Color.parseColor("#FFF8F4F0")
        monoPaint.textSize = if (label.length > 2) dp(8.8f) else dp(11f)
        val tw = monoPaint.measureText(label)
        canvas.drawText(label, rect.centerX() - tw * 0.5f, rect.centerY() + dp(3.5f), monoPaint)
        canvas.restore()
    }

    private fun statusAccentColor(): Int = when {
        state.isRunning -> Color.parseColor("#FFFF5A1F")
        state.hasFailure -> Color.parseColor("#FFEF4444")
        state.isCompleted -> Color.parseColor("#FF22C55E")
        else -> Color.parseColor("#FFFF823A")
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxWidth) {
            end--
        }
        return text.substring(0, max(1, end)) + "…"
    }

    companion object {
        fun computeExpandedHeightPx(stepCount: Int, density: Float, screenHeightPx: Int): Int {
            val basePx = (96f * density).toInt()
            val perRowPx = (52f * density).toInt()
            val desired = if (stepCount <= 0) (176f * density).toInt() else basePx + stepCount * perRowPx
            val minH = (170f * density).toInt()
            val maxH = min((370f * density).toInt(), (screenHeightPx * 0.56f).toInt())
            return desired.coerceIn(minH, maxH.coerceAtLeast(minH))
        }
    }
}
