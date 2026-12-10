package org.smartiscan.systemui

import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

data class QsStyle(
    val scale: Float,
    val artwork: Map<String, Drawable.ConstantState>,
    val font: Typeface,
    val activeColor: Int,
    val airplaneColor: Int,
    val inactiveColor: Int,
)

/** Basic values only; no native tile classes or service lookup in the public SDK module. */
data class QsItem(val key: String, val label: String, val active: Boolean,
    val available: Boolean, val description: String, val pending: Boolean = false)

class QsPage(context: Context, private val style: QsStyle) : FrameLayout(context) {
    var onClickTile: ((String, View) -> Unit)? = null
    var onLongClickTile: ((String, View) -> Unit)? = null
    var onSettings: (() -> Unit)? = null
    val brightness = ShadeBrightness(context, style)
    val scroll = ScrollView(context)
    private val rows = LinearLayout(context)
    private var keys = emptyList<String>()
    private val cells = mutableMapOf<String, Cell>()
    private fun px(v: Float) = (v * style.scale).roundToInt()
    private fun art(key: String) = style.artwork.getValue(key).newDrawable(resources).mutate()

    init {
        clipChildren = true
        rows.orientation = LinearLayout.VERTICAL
        rows.setPadding(px(22.5f), 0, px(22.5f), 0)
        scroll.isFillViewport = false
        scroll.addView(rows, FrameLayout.LayoutParams(-1, -2))
        addView(scroll, LayoutParams(-1, -1).apply { bottomMargin = px(177.5f) })
        addView(ImageView(context).apply {
            setImageDrawable(art("system.qs.settings"))
            contentDescription = if (resources.configuration.locales[0].language == "zh") "设置" else "Settings"
            isFocusable = true
            setOnClickListener { onSettings?.invoke() }
        }, LayoutParams(px(150f), px(150f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = px(27.5f) // A11 207.5 from screen bottom minus the reserved 180 footer.
        })
    }

    fun setTopInset(top: Int) {
        if (paddingTop != top) setPadding(0, top, 0, 0)
    }

    fun update(items: List<QsItem>) {
        if (items.map { it.key } != keys) {
            keys = items.map { it.key }
            cells.clear()
            rows.removeAllViews()
            for (chunk in items.chunked(4)) {
                val row = TileRow()
                rows.addView(row, LinearLayout.LayoutParams(-1, px(289f)))
                for (item in chunk) {
                    val cell = Cell(item.key)
                    cells[item.key] = cell
                    row.addView(cell)
                }
            }
            // A11 brightness follows the fifth row; it scrolls with the complete tile page.
            (brightness.parent as? android.view.ViewGroup)?.removeView(brightness)
            rows.addView(brightness, LinearLayout.LayoutParams(-1, px(138f)).apply { topMargin = px(15f) })

        }
        items.forEach { cells[it.key]?.bind(it) }
    }

    private inner class TileRow : android.view.ViewGroup(context) {
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val w = MeasureSpec.getSize(widthSpec)
            val h = MeasureSpec.getSize(heightSpec)
            val slot = w / 4
            for (i in 0 until childCount) getChildAt(i).measure(
                MeasureSpec.makeMeasureSpec(slot, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
            setMeasuredDimension(w, h)
        }
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val slot = width / 4
            for (i in 0 until childCount) {
                val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - (i + 1) * slot else i * slot
                getChildAt(i).layout(x, 0, x + slot, height)
            }
        }
    }

    private inner class Cell(private val key: String) : LinearLayout(context) {
        private val icon = ImageView(context)
        private val label = TextView(context)
        private var item: QsItem? = null
        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            setOnClickListener { onClickTile?.invoke(key, this) }
            setOnLongClickListener { onLongClickTile?.invoke(key, this); true }
            addView(icon, LinearLayout.LayoutParams(px(72f), px(72f)).apply {
                bottomMargin = px(15f)
            })
            addView(label.apply {
                typeface = style.font
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 30 * style.scale)
                gravity = Gravity.CENTER
                isSingleLine = key != "wifi"
                maxLines = if (key == "wifi") 2 else 1
                if (key == "caption") setAutoSizeTextTypeUniformWithConfiguration(
                    px(24f), px(30f), 1, android.util.TypedValue.COMPLEX_UNIT_PX)
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-2, -2).apply {
                leftMargin = px(20f); rightMargin = px(20f)
            })
            icon.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            label.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        fun bind(value: QsItem) {
            if (value == item) return
            item = value
            background = art("system.qs.tile." + if (value.active && key == "airplane") "airplane"
                else if (value.active) "on" else "off")
            icon.setImageDrawable(art("system.qs.icon.$key." + if (value.active) "on" else "off"))
            label.text = value.label
            label.setTextColor(if (value.active && key == "airplane") style.airplaneColor
                else if (value.active) style.activeColor else style.inactiveColor)
            contentDescription = value.description
            // A11 QSTileView never dims a tile (only disabledByPolicy greys the label); unavailable looks off.
            alpha = 1f
            val zh = resources.configuration.locales[0].language == "zh"
            stateDescription = if (value.pending) { if (zh) "待实现" else "Not implemented yet" }
                else if (!value.available) { if (zh) "不可用" else "Unavailable" }
                else if (value.active) { if (zh) "已开启" else "On" }
                else { if (zh) "已关闭" else "Off" }
        }
        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.widget.Switch"
            info.isCheckable = item?.pending == false
            info.isChecked = item?.active == true
        }
    }
}

/** A11 segmented presentation; the adapter supplies the original BrightnessController values. */
class ShadeBrightness(context: Context, private val style: QsStyle) : View(context) {
    var onValueChanged: ((Boolean, Int, Boolean) -> Unit)? = null
    var maximum = 65535
        set(v) { field = v.coerceAtLeast(1); value = value }
    var value = 0
        set(v) {
            field = v.coerceIn(0, maximum)
            val next = if (field == 0) 0 else if (field * 2 < maximum) 1 else 2
            if (next != iconState) {
                iconAnimation?.cancel()
                val old = iconState
                iconState = next
                if (old > 0 && next > 0 && isAttachedToWindow) {
                    animatedIcon = old
                    iconAnimation = android.animation.ValueAnimator.ofFloat(1f,
                        if (next == 1) .7f else 1.4285715f).apply {
                        duration = 100
                        addUpdateListener { iconScale = it.animatedValue as Float; invalidate() }
                        addListener(object : android.animation.AnimatorListenerAdapter() {
                            override fun onAnimationEnd(animation: android.animation.Animator) {
                                animatedIcon = iconState; iconScale = 1f; invalidate()
                            }
                        })
                        start()
                    }
                } else { animatedIcon = next; iconScale = 1f }
                background = if (next == 0) backgroundZero else backgroundOn
            }
            invalidate()
        }
    private val markOn = style.artwork.getValue("system.qs.brightness.mark.on").newDrawable(resources).mutate()
    private val markOff = style.artwork.getValue("system.qs.brightness.mark.off").newDrawable(resources).mutate()
    private val markZero = style.artwork.getValue("system.qs.brightness.mark.zero").newDrawable(resources).mutate()
    private val icons = listOf("icon.zero", "icon.small", "icon").map {
        style.artwork.getValue("system.qs.brightness.$it").newDrawable(resources).mutate()
    }
    private val backgroundZero = style.artwork.getValue("system.qs.brightness.background.zero").newDrawable(resources).mutate()
    private val backgroundOn = style.artwork.getValue("system.qs.brightness.background").newDrawable(resources).mutate()
    private var iconState = 0
    private var animatedIcon = 0
    private var iconScale = 1f
    private var iconAnimation: android.animation.ValueAnimator? = null
    private var tracking = false
    private fun px(v: Float) = (v * style.scale).roundToInt()
    init {
        background = backgroundZero
        isFocusable = true
        contentDescription = if (resources.configuration.locales[0].language == "zh") "亮度" else "Brightness"
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val mid = height / 2
        val icon = icons[animatedIcon]
        val cx = paddingLeft + px(72f)
        canvas.save()
        canvas.scale(iconScale, iconScale, cx.toFloat(), mid.toFloat())
        icon.setBounds(cx - px(33f), mid - px(33f), cx + px(33f), mid + px(33f))
        icon.draw(canvas)
        canvas.restore()
        val left = paddingLeft + px(138f)
        for (i in 0 until 40) {
            val x = left + (21 * style.scale * i).toInt()
            val mark = if (i < (value.toFloat() / maximum * 40).toInt()) markOn
                else if (value == 0) markZero else markOff
            mark.setBounds(x, mid - px(12f), x + px(21f), mid + px(12f))
            mark.draw(canvas)
        }
    }

    override fun onDetachedFromWindow() {
        iconAnimation?.cancel()
        iconAnimation = null
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { tracking = true; parent.requestDisallowInterceptTouchEvent(true) }
            MotionEvent.ACTION_MOVE -> if (!tracking) return false
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (!tracking) return false
            else -> return true
        }
        val stop = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
        if (event.actionMasked != MotionEvent.ACTION_CANCEL) {
            value = (((event.x - paddingLeft - px(138f)) / px(840f).coerceAtLeast(1)) * maximum).roundToInt()
        }
        if (stop) { tracking = false; parent.requestDisallowInterceptTouchEvent(false) }
        onValueChanged?.invoke(tracking, value, stop)
        if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0f, maximum.toFloat(), value.toFloat())
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }
    override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean {
        if (!isEnabled) return false
        val next = when(action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> value + maximum / 20
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> value - maximum / 20
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id -> args?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)?.roundToInt() ?: return false
            else -> return super.performAccessibilityAction(action, args)
        }
        value = next
        onValueChanged?.invoke(false, value, true)
        return true
    }
}
