package org.smartiscan.systemui

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

/** Minimal mounting probe; final themed tab artwork is bound in the styling stage. */
class ShadePageTabs(context: Context, scale: Float, font: Typeface?) : LinearLayout(context) {
    var onPageSelected: ((Boolean) -> Unit)? = null
    private val buttons = listOf(TextView(context), TextView(context))
    init {
        orientation = HORIZONTAL
        val chinese = context.resources.configuration.locales[0].language == "zh"
        val labels = if (chinese) listOf("通知", "开关") else listOf("Notifications", "Switches")
        buttons.forEachIndexed { index, button ->
            button.text = labels[index]
            button.contentDescription = labels[index]
            button.gravity = Gravity.CENTER
            button.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 35f * scale)
            button.typeface = font
            button.isClickable = true
            button.isFocusable = true
            button.setOnClickListener { onPageSelected?.invoke(index == 1) }
            addView(button, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        }
        select(false)
    }
    fun select(qs: Boolean) {
        buttons.forEachIndexed { index, button ->
            button.isSelected = (index == 1) == qs
            button.setTextColor(if (button.isSelected) 0xff1a1a1a.toInt() else 0xff666666.toInt())
            button.setBackgroundColor(if (button.isSelected) 0xffeeeeee.toInt() else 0xffcccccc.toInt())
        }
    }
}
