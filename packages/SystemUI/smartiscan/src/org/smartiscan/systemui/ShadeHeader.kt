package org.smartiscan.systemui

import android.content.Context
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** A11 header geometry; formatting and navigation are supplied by the adapter. */
class ShadeHeader(context: Context, private val style: ShadeStyle) : FrameLayout(context) {
    var onSearch: (() -> Unit)? = null
    var onWeather: (() -> Unit)? = null
    var onClockLongPress: (() -> Unit)? = null
    private val statusEdge = art("system.shade.status.background")
    private val clock = TextView(context)
    private val day = TextView(context)
    private val date = TextView(context)
    private val amPm = TextView(context)
    private val chinese = resources.configuration.locales[0].language == "zh"
    private fun px(value: Float) = (value * style.scale).roundToInt()
    private fun art(key: String) = style.artwork.getValue(key).newDrawable(resources).mutate()

    init {
        clipChildren = false
        clipToPadding = false
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = art("system.shade.header.background")
        }
        addView(row, LayoutParams(-1, px(177.5f)))
        clock.apply {
            typeface = style.clockFont
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 100f * style.scale)
            setTextColor(style.clockColor)
            gravity = Gravity.CENTER
            setPadding(px(50f), px(10f), 0, 0)
            setOnLongClickListener { onClockLongPress?.invoke(); true }
        }
        row.addView(clock, LinearLayout.LayoutParams(-2, -1))
        val details = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(27.5f), px(10f), 0, 0)
        }
        for (label in listOf(amPm, day, date)) {
            label.typeface = style.textFont
            label.setTextSize(TypedValue.COMPLEX_UNIT_PX, 30f * style.scale)
            label.setTextColor(style.dateColor)

        }
        details.addView(amPm, LinearLayout.LayoutParams(-2, -2))
        val dateRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        dateRow.addView(day, LinearLayout.LayoutParams(-2, -2))
        dateRow.addView(date, LinearLayout.LayoutParams(-2, -2).apply { marginStart = px(20f) })
        details.addView(dateRow, LinearLayout.LayoutParams(-2, -2))
        details.addView(TextView(context).apply {
            typeface = style.textFont
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 30f * style.scale)
            setTextColor(style.dateColor)
            setPadding(0, px(5f), 0, 0)
            text = if (chinese) "天气待实现" else "Weather pending"
            isFocusable = true
            setOnClickListener { onWeather?.invoke() }
        }, LinearLayout.LayoutParams(-1, -2))
        row.addView(details, LinearLayout.LayoutParams(0, -1, 1f))
        row.addView(View(context).apply {
            background = art("system.shade.header.divider")
        }, LinearLayout.LayoutParams(px(5f), px(75f)))
        row.addView(ImageView(context).apply {
            background = art("system.shade.header.search")
            contentDescription = if (chinese) "搜索（待实现）" else "Search (pending)"
            isFocusable = true
            setOnClickListener { onSearch?.invoke() }
        }, LinearLayout.LayoutParams(px(120f), px(75f)))
        addView(View(context).apply {
            background = art("system.shade.header.shadow")
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(-1, -2).apply { topMargin = px(177.5f) })
    }

    override fun dispatchDraw(canvas: android.graphics.Canvas) {
        super.dispatchDraw(canvas)
        // A11's opaque status artwork supplies the inverse lower corners, 25 design pixels.
        val edge = px(25f)
        canvas.save()
        canvas.clipRect(0, 0, width, edge)
        statusEdge.setBounds(0, -px(120f), width, edge)
        statusEdge.draw(canvas)
        canvas.restore()
    }

    fun updateText(value: ShadeHeaderText) {
        clock.text = value.clock
        day.text = value.day
        date.text = value.date
        amPm.text = value.amPm
        amPm.visibility = if (value.amPm == null) GONE else VISIBLE
    }
}
