package org.smartiscan.systemui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A11 KeyguardLockPatternView (3 x 3): 1080 x 1080 design px area with padding 121, background art with the
 * idle dots, selected dot art 237 x 271 drawn at 131 + 292 i (centre 249.5 + 292 i), path 23 px round in white
 * or #ae0400 at alpha 128 from the drawn centres. Hit test on the (size - 2 * 121) / 3 grid, 0.6 of a cell,
 * which A11 does not centre on the drawn dots (11..14 px apart). Cells are row * 3 + column.
 */
class KeyguardPatternGrid(context: Context, private val style: KeyguardSecurityStyle) : View(context) {
    interface Listener {
        fun onPatternStart()
        fun onCellAdded(cells: List<Int>)
        fun onPatternDetected(cells: List<Int>)
    }

    enum class Mode { DRAWING, CORRECT, WRONG }

    var listener: Listener? = null
    var stealth = false
    private var enabledInput = true
    private val cells = ArrayList<Int>()
    private var mode = Mode.DRAWING
    private var inProgress = false
    private var touchX = 0f
    private var touchY = 0f
    private val background = style.artwork["keyguard.pattern.bg"]?.newDrawable(resources)
    private val dotOn = style.artwork["keyguard.pattern.dot_on"]?.newDrawable(resources)
    private val dotWrong = style.artwork["keyguard.pattern.dot_wrong"]?.newDrawable(resources)
    private val pathPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val path = Path()

    private fun s(v: Float) = v * style.scale
    private fun drawCenter(i: Int) = s(249.5f + 292f * i)
    private val cell get() = (width - 2 * s(121f)) / 3f
    private fun hitCenter(i: Int) = s(121f) + cell / 2f + cell * i

    fun setInputEnabled(enabled: Boolean) { enabledInput = enabled }

    fun setMode(m: Mode) { mode = m; invalidate() }

    fun clear() {
        cells.clear()
        mode = Mode.DRAWING
        inProgress = false
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = s(1080f).roundToInt()
        setMeasuredDimension(size, size)
    }

    private fun hit(x: Float, y: Float): Int {
        val half = cell * 0.6f / 2f
        var row = -1
        var col = -1
        for (i in 0..2) {
            if (abs(y - hitCenter(i)) <= half) row = i
            if (abs(x - hitCenter(i)) <= half) col = i
        }
        if (row < 0 || col < 0) return -1
        val c = row * 3 + col
        return if (c in cells) -1 else c
    }

    private fun add(c: Int) {
        // AOSP: crossing the middle cell of a line also selects it.
        if (cells.isNotEmpty()) {
            val last = cells.last()
            val dr = c / 3 - last / 3
            val dc = c % 3 - last % 3
            if ((abs(dr) == 2 && abs(dc) != 1) || (abs(dc) == 2 && abs(dr) != 1)) {
                val mid = (last / 3 + (if (abs(dr) == 2) dr / 2 else 0)) * 3 + (last % 3 + (if (abs(dc) == 2) dc / 2 else 0))
                if (mid !in cells) cells.add(mid)
            }
        }
        cells.add(c)
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        announceForAccessibility((c + 1).toString())
        listener?.onCellAdded(cells.toList())
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!enabledInput || !isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                clear()
                touchX = e.x; touchY = e.y
                val c = hit(e.x, e.y)
                if (c >= 0) { inProgress = true; listener?.onPatternStart(); add(c) }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                touchX = e.x; touchY = e.y
                val c = hit(e.x, e.y)
                if (c >= 0) {
                    if (!inProgress) { inProgress = true; listener?.onPatternStart() }
                    add(c)
                }
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                if (cells.isNotEmpty()) {
                    inProgress = false
                    listener?.onPatternDetected(cells.toList())
                }
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> clear()
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        background?.let {
            val l = (width - it.intrinsicWidth) / 2
            it.setBounds(l, 0, l + it.intrinsicWidth, it.intrinsicHeight)
            it.draw(canvas)
        }
        val wrong = mode == Mode.WRONG
        // Stealth (invisible pattern): nothing drawn while drawing or correct; wrong still shows.
        if (stealth && !wrong) return
        if (cells.isNotEmpty()) {
            path.reset()
            cells.forEachIndexed { i, c ->
                val x = drawCenter(c % 3); val y = drawCenter(c / 3)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            if (inProgress) path.lineTo(touchX, touchY)
            pathPaint.strokeWidth = s(23f)
            pathPaint.color = if (wrong) 0xFFAE0400.toInt() else 0xFFFFFFFF.toInt()
            pathPaint.alpha = 128
            canvas.drawPath(path, pathPaint)
            val dot = if (wrong) dotWrong else dotOn
            dot?.let { d ->
                for (c in cells) {
                    val l = (s(131f) + s(292f) * (c % 3)).roundToInt()
                    val t = (s(131f) + s(292f) * (c / 3)).roundToInt()
                    d.setBounds(l, t, l + d.intrinsicWidth, t + d.intrinsicHeight)
                    d.draw(canvas)
                }
            }
        }
    }
}

/**
 * A11 keyguard_pattern_view: tip at y 588 (48 px bold, wrong #d44d44), pattern area 1080 x 1080 369 px above
 * the bottom, emergency call (left, adapter supplied) and cancel (right) text buttons 312 x 198, 87 px from the
 * sides and 159 px from the bottom, 42 px bold white.
 */
class KeyguardPatternPage(context: Context, private val style: KeyguardSecurityStyle) : FrameLayout(context) {
    private fun px(v: Float) = (v * style.scale).roundToInt()
    val grid = KeyguardPatternGrid(context, style)
    private val tip = TextView(context).apply {
        typeface = style.boldFont
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 48f * style.scale)
        setTextColor(KeyguardSecurityStyle.TIP_COLOR)
        gravity = Gravity.CENTER
    }
    private val rebootTip = TextView(context).apply {
        typeface = style.regularFont
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 42f * style.scale)
        setTextColor(KeyguardSecurityStyle.REBOOT_TIP_COLOR)
        gravity = Gravity.CENTER
        visibility = GONE
    }
    val emergencySlot = FrameLayout(context)
    val cancel = TextView(context).apply {
        typeface = style.boldFont
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 42f * style.scale)
        setTextColor(KeyguardSecurityStyle.KEY_TEXT_COLOR)
        gravity = Gravity.CENTER
        text = context.getString(R.string.smartiscan_kg_cancel)
    }

    init {
        val tips = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        tips.addView(tip, LinearLayout.LayoutParams(-1, -2))
        tips.addView(rebootTip, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(30f) })
        addView(tips, LayoutParams(-1, -2).apply { topMargin = px(588f) })
        addView(grid, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = px(369f)
        })
        addView(emergencySlot, LayoutParams(px(312f), px(198f), Gravity.BOTTOM or Gravity.LEFT).apply {
            leftMargin = px(87f); bottomMargin = px(159f)
        })
        addView(cancel, LayoutParams(px(312f), px(198f), Gravity.BOTTOM or Gravity.RIGHT).apply {
            rightMargin = px(87f); bottomMargin = px(159f)
        })
    }

    /** Native EmergencyButton as the A11 text button (no background). */
    fun styleEmergencyButton(button: TextView) {
        button.background = null
        button.typeface = style.boldFont
        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, 42f * style.scale)
        button.setTextColor(KeyguardSecurityStyle.KEY_TEXT_COLOR)
        button.gravity = Gravity.CENTER
        button.isAllCaps = false
        button.setPadding(0, 0, 0, 0)
        button.minHeight = 0; button.minWidth = 0
        button.stateListAnimator = null
        emergencySlot.removeAllViews()
        (button.parent as? ViewGroup)?.removeView(button)
        emergencySlot.addView(button, LayoutParams(-1, -1))
    }

    fun setTip(text: CharSequence, wrong: Boolean) {
        tip.text = text
        tip.setTextColor(if (wrong) KeyguardSecurityStyle.TIP_COLOR_WRONG else KeyguardSecurityStyle.TIP_COLOR)
    }

    fun setRebootTip(text: CharSequence?) {
        rebootTip.text = text ?: ""
        rebootTip.visibility = if (text.isNullOrEmpty()) GONE else VISIBLE
    }

    /** A11 playShakeAnimation on tv_info, 400 ms. */
    fun shakeTip(end: () -> Unit) {
        shakeAnimator(tip, style.scale).apply {
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { end() }
            })
            start()
        }
    }
}
