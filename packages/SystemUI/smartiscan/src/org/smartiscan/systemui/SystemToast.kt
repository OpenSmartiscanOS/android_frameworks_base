package org.smartiscan.systemui

import android.animation.Animator
import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView

data class ToastStyle(
    val background: Drawable.ConstantState,
    val textColor: Int,
    val font: Typeface,
    val textSizePx: Float,
    val horizontalMarginPx: Int,
    val verticalMarginPx: Int,
    val bottomOffsetPx: Int,
)

/** P0.5 standard Toast geometry. No theme lookup during show. */
class SystemToast(private val context: Context, text: CharSequence, style: ToastStyle) {
    val view: View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = style.background.newDrawable(context.resources).mutate()
        val label = TextView(context).apply {
            id = android.R.id.message
            setTextSize(TypedValue.COMPLEX_UNIT_PX, style.textSizePx)
            typeface = style.font
            setTextColor(style.textColor)
            gravity = Gravity.CENTER
            this.text = text
        }
        addView(label, LinearLayout.LayoutParams(-2, -2, 1f).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setMargins(style.horizontalMarginPx, style.verticalMarginPx,
                style.horizontalMarginPx, style.verticalMarginPx)
        })
    }
    val gravity: Int get() = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
    val yOffset: Int = style.bottomOffsetPx
    fun enter(): Animator = ObjectAnimator.ofFloat(view, View.ALPHA, 0f, 1f).apply {
        duration = 500
        interpolator = DecelerateInterpolator(1.5f)
    }
    fun exit(): Animator = ObjectAnimator.ofFloat(view, View.ALPHA, 1f, 0f).apply {
        duration = 500
        interpolator = AccelerateInterpolator(1.5f)
    }
}
