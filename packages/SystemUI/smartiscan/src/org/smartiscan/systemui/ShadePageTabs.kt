package org.smartiscan.systemui

import android.content.Context
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** Native-like checked state, theme-provided art; no calls into settings or the theme service. */
class ShadePageTabs(context: Context, style: ShadeStyle) : LinearLayout(context) {
    var onPageSelected: ((Boolean) -> Unit)? = null
    private val buttons = mutableListOf<PageButton>()

    init {
        orientation = HORIZONTAL
        val chinese = resources.configuration.locales[0].language == "zh"
        for ((index, page) in listOf("notifications", "switches").withIndex()) {
            val label = if (chinese) listOf("通知", "开关")[index]
                else listOf("Notifications", "Switches")[index]
            val button = PageButton(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
                background = style.artwork.getValue("system.shade.tab.$page.background")
                    .newDrawable(resources).mutate()
                setPadding(0, 0, 0, 0)
                contentDescription = label
                isClickable = true
                isFocusable = true
                setOnClickListener { onPageSelected?.invoke(index == 1) }
                addView(ImageView(context).apply {
                    setImageDrawable(style.artwork.getValue("system.shade.tab.$page.icon")
                        .newDrawable(resources).mutate())
                    isDuplicateParentStateEnabled = true
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LayoutParams((40 * style.scale).roundToInt(), (40 * style.scale).roundToInt()).apply {
                    marginEnd = (20 * style.scale).roundToInt()
                })
                addView(TextView(context).apply {
                    text = label
                    typeface = style.textFont
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 35f * style.scale)
                    setTextColor(style.tabColor)
                }, LayoutParams(-2, -2))
            }
            buttons += button
            addView(button, LayoutParams(0, -1, 1f))
        }
    }

    fun select(qs: Boolean) {
        buttons.forEachIndexed { index, button ->
            button.isSelected = (index == 1) == qs
            button.isActivated = button.isSelected
            button.refreshDrawableState()
        }
    }

    private class PageButton(context: Context) : LinearLayout(context) {
        override fun onCreateDrawableState(extraSpace: Int): IntArray {
            val result = super.onCreateDrawableState(extraSpace + 1)
            if (isSelected) mergeDrawableStates(result, intArrayOf(android.R.attr.state_checked))
            return result
        }
    }
}
