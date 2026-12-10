package org.smartiscan.systemui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.widget.FrameLayout
import kotlin.math.cos
import kotlin.math.roundToInt

/** A11 CloseDragHandle panel over the ordinary SHADE scrim. Cached colors only. */
class ShadeBackdrop(context: Context, style: ShadeStyle) : FrameLayout(context) {
    private val panel = Paint().apply { color = style.panelColor }
    private val scrim = Paint().apply { color = android.graphics.Color.BLACK }
    var expansion = 0f
        set(value) {
            if (field == value) return
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    init { setWillNotDraw(false) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // A11 ScrimController normal-shade opacity: delayed cosine ramp to 0.62.
        val progress = ((expansion - 1f / 6f) * 1.2f).coerceIn(0f, 1f)
        val remaining = 1f - progress
        val opacity = (1.0 + cos(Math.PI * remaining * remaining)) * .5
        scrim.alpha = (255 * .62 * opacity).roundToInt()
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrim)
        canvas.drawRect(0f, 0f, width.toFloat(), height * expansion, panel)
    }
}
