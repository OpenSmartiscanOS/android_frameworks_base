package org.smartiscan.systemui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.PorterDuff
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView

/**
 * A11 battery presentation: level image under a charging fill (500 ms in, 1000 ms out,
 * 1000 ms pause). Host supplies preloaded theme drawables; drawing never performs IPC.
 */
class BatteryView(context: Context) : FrameLayout(context) {
    private val levelImage = ImageView(context)
    private val fillImage = ImageView(context)
    private var charging = false
    private var animator: ValueAnimator? = null

    init {
        for (image in listOf(levelImage, fillImage)) {
            image.scaleType = ImageView.ScaleType.CENTER
            addView(image, LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            image.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        fillImage.alpha = 0f
    }

    fun bind(state: BatteryPresentation, level: Drawable, fill: Drawable, description: String, tint: Int, powerSaveColor: Int?) {
        levelImage.setImageDrawable(level)
        fillImage.setImageDrawable(fill)
        if (state.displayLevel > 10 && state.powerSave && state.showPlug && powerSaveColor != null) {
            levelImage.setColorFilter(powerSaveColor, PorterDuff.Mode.SRC_IN)
            fillImage.setColorFilter(powerSaveColor)
        } else if (!state.powerSave && state.displayLevel > 10) {
            levelImage.setColorFilter(tint, PorterDuff.Mode.SRC_IN)
            fillImage.setColorFilter(tint)
        } else {
            levelImage.clearColorFilter()
            fillImage.clearColorFilter()
        }
        contentDescription = description
        charging = state.charging && state.plugged && !state.full
        updateAnimation()
    }

    private fun updateAnimation() {
        val run = charging && isAttachedToWindow && isShown && windowVisibility == VISIBLE
        if (!run) {
            animator?.cancel()
            animator = null
            fillImage.alpha = 0f
        } else if (animator == null) {
            animator = ValueAnimator.ofFloat(0f, 2500f).apply {
                duration = 2500
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    val t = it.animatedValue as Float
                    fillImage.alpha = when {
                        t < 500f -> ease(t / 500f)
                        t < 1500f -> 1f - ease((t - 500f) / 1000f)
                        else -> 0f
                    }
                }
                start()
            }
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); updateAnimation() }
    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        fillImage.alpha = 0f
        super.onDetachedFromWindow()
    }
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        // A superclass constructor can dispatch this before our children are initialized.
        if (childCount == 2) updateAnimation()
    }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (childCount == 2) updateAnimation()
    }
    private fun ease(t: Float): Float = if (t < .5f) 4f * t * t * t
        else 1f - (-2f * t + 2f).let { it * it * it } / 2f
}
