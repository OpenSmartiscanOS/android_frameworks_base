package org.smartiscan.systemui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pre-blurred wallpaper levels for the A11 BlurView (built on a worker, read by [KeyguardBlurView]).
 * A11: the centre-cropped wallpaper scaled to 1/8, StackBlur radius int(25 * min(progress, 0.4) / 0.4), at least 1.
 * [levels][r - 1] is the 1/8 thumbnail blurred with radius r (1..25).
 */
class KeyguardBlurLevels(val levels: List<Bitmap>) {
    companion object {
        const val MAX_RADIUS = 25

        /** Worker only. [wallpaper] is centre-cropped to [width] x [height] first. */
        fun build(wallpaper: Bitmap, width: Int, height: Int): KeyguardBlurLevels? {
            if (width <= 0 || height <= 0) return null
            val w = maxOf(1, width / 8)
            val h = maxOf(1, height / 8)
            val thumb = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val viewRatio = width.toFloat() / height
            val src = if (wallpaper.width.toFloat() / wallpaper.height > viewRatio) {
                val cw = (wallpaper.height * viewRatio).roundToInt()
                Rect((wallpaper.width - cw) / 2, 0, (wallpaper.width + cw) / 2, wallpaper.height)
            } else {
                val ch = (wallpaper.width / viewRatio).roundToInt()
                Rect(0, (wallpaper.height - ch) / 2, wallpaper.width, (wallpaper.height + ch) / 2)
            }
            Canvas(thumb).drawBitmap(wallpaper, src, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
            val pixels = IntArray(w * h)
            thumb.getPixels(pixels, 0, w, 0, 0, w, h)
            val out = ArrayList<Bitmap>(MAX_RADIUS)
            for (r in 1..MAX_RADIUS) {
                val copy = pixels.copyOf()
                stackBlur(copy, w, h, r)
                out.add(Bitmap.createBitmap(copy, w, h, Bitmap.Config.ARGB_8888))
            }
            thumb.recycle()
            return KeyguardBlurLevels(out)
        }

        /** Stack blur (Mario Klingemann's algorithm), in place, opaque ARGB. */
        fun stackBlur(pix: IntArray, w: Int, h: Int, radius: Int) {
            if (radius < 1) return
            val wm = w - 1
            val hm = h - 1
            val wh = w * h
            val div = radius + radius + 1
            val r = IntArray(wh); val g = IntArray(wh); val b = IntArray(wh)
            val vmin = IntArray(maxOf(w, h))
            var divsum = (div + 1) shr 1
            divsum *= divsum
            val dv = IntArray(256 * divsum) { it / divsum }
            val stack = Array(div) { IntArray(3) }
            val r1 = radius + 1
            var yw = 0
            var yi = 0
            for (y in 0 until h) {
                var rin = 0; var gin = 0; var bin = 0; var rout = 0; var gout = 0; var bout = 0
                var rsum = 0; var gsum = 0; var bsum = 0
                for (i in -radius..radius) {
                    val p = pix[yi + min(wm, maxOf(i, 0))]
                    val sir = stack[i + radius]
                    sir[0] = (p shr 16) and 0xff; sir[1] = (p shr 8) and 0xff; sir[2] = p and 0xff
                    val rbs = r1 - abs(i)
                    rsum += sir[0] * rbs; gsum += sir[1] * rbs; bsum += sir[2] * rbs
                    if (i > 0) { rin += sir[0]; gin += sir[1]; bin += sir[2] } else { rout += sir[0]; gout += sir[1]; bout += sir[2] }
                }
                var stackpointer = radius
                for (x in 0 until w) {
                    r[yi] = dv[rsum]; g[yi] = dv[gsum]; b[yi] = dv[bsum]
                    rsum -= rout; gsum -= gout; bsum -= bout
                    var sir = stack[(stackpointer - radius + div) % div]
                    rout -= sir[0]; gout -= sir[1]; bout -= sir[2]
                    if (y == 0) vmin[x] = min(x + radius + 1, wm)
                    val p = pix[yw + vmin[x]]
                    sir[0] = (p shr 16) and 0xff; sir[1] = (p shr 8) and 0xff; sir[2] = p and 0xff
                    rin += sir[0]; gin += sir[1]; bin += sir[2]
                    rsum += rin; gsum += gin; bsum += bin
                    stackpointer = (stackpointer + 1) % div
                    sir = stack[stackpointer % div]
                    rout += sir[0]; gout += sir[1]; bout += sir[2]
                    rin -= sir[0]; gin -= sir[1]; bin -= sir[2]
                    yi++
                }
                yw += w
            }
            for (x in 0 until w) {
                var rin = 0; var gin = 0; var bin = 0; var rout = 0; var gout = 0; var bout = 0
                var rsum = 0; var gsum = 0; var bsum = 0
                var yp = -radius * w
                for (i in -radius..radius) {
                    yi = maxOf(0, yp) + x
                    val sir = stack[i + radius]
                    sir[0] = r[yi]; sir[1] = g[yi]; sir[2] = b[yi]
                    val rbs = r1 - abs(i)
                    rsum += r[yi] * rbs; gsum += g[yi] * rbs; bsum += b[yi] * rbs
                    if (i > 0) { rin += sir[0]; gin += sir[1]; bin += sir[2] } else { rout += sir[0]; gout += sir[1]; bout += sir[2] }
                    if (i < hm) yp += w
                }
                yi = x
                var stackpointer = radius
                for (y in 0 until h) {
                    pix[yi] = (0xff000000.toInt()) or (dv[rsum] shl 16) or (dv[gsum] shl 8) or dv[bsum]
                    rsum -= rout; gsum -= gout; bsum -= bout
                    var sir = stack[(stackpointer - radius + div) % div]
                    rout -= sir[0]; gout -= sir[1]; bout -= sir[2]
                    if (x == 0) vmin[y] = min(y + r1, hm) * w
                    val p = x + vmin[y]
                    sir[0] = r[p]; sir[1] = g[p]; sir[2] = b[p]
                    rin += sir[0]; gin += sir[1]; bin += sir[2]
                    rsum += rin; gsum += gin; bsum += bin
                    stackpointer = (stackpointer + 1) % div
                    sir = stack[stackpointer]
                    rout += sir[0]; gout += sir[1]; bout += sir[2]
                    rin -= sir[0]; gin -= sir[1]; bin -= sir[2]
                    yi += w
                }
            }
        }
    }
}

/**
 * A11 BlurView.onDraw: blurred thumbnail stretched to the view, the sharp wallpaper over it while progress < 0.08
 * (alpha 1 - progress / 0.08), then black at 76.5 * min(3 * progress, 1) (30 % at most). The radius is the mean of
 * the last five requested radii (StackBlur smoothing). Draws only cached bitmaps.
 */
class KeyguardBlurView(context: Context) : View(context) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = Rect()
    private val src = Rect()
    private val recent = IntArray(5)
    private var recentCount = 0
    private var recentIndex = 0
    var levels: KeyguardBlurLevels? = null
        set(value) { field = value; invalidate() }
    var wallpaper: Bitmap? = null
        set(value) { field = value; invalidate() }
    var progress = 0f
        private set

    fun setProgress(value: Float) {
        val p = abs(value).let { if (it < 0.01f) 0f else min(it, 1f) }
        if (p == progress) return
        progress = p
        if (p > 0f) {
            val radius = maxOf(1, (MAX_RADIUS * min(p, 0.4f) / 0.4f).toInt())
            recent[recentIndex] = radius
            recentIndex = (recentIndex + 1) % recent.size
            if (recentCount < recent.size) recentCount++
        }
        visibility = if (p > 0f) VISIBLE else INVISIBLE
        invalidate()
    }

    /** A11 clearCachedBlurProgress (screen on) and setBackgroundBlur(0) (screen off). */
    fun reset() {
        recentCount = 0
        recentIndex = 0
        progress = 0f
        visibility = INVISIBLE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val list = levels?.levels ?: return
        if (progress <= 0f || recentCount == 0) return
        var sum = 0
        for (i in 0 until recentCount) sum += recent[i]
        val radius = (sum / recentCount).coerceIn(1, list.size)
        dst.set(0, 0, width, height)
        canvas.drawBitmap(list[radius - 1], null, dst, paint)
        if (progress < 0.08f) {
            wallpaper?.let { b ->
                centerCrop(b)
                paint.alpha = ((1f - progress / 0.08f) * 255).roundToInt()
                canvas.drawBitmap(b, src, dst, paint)
                paint.alpha = 255
            }
        }
        canvas.drawColor(Color.argb((76.5f * min(3f * progress, 1f)).roundToInt(), 0, 0, 0))
    }

    private fun centerCrop(b: Bitmap) {
        val viewRatio = width.toFloat() / height
        if (b.width.toFloat() / b.height > viewRatio) {
            val w = (b.height * viewRatio).roundToInt()
            src.set((b.width - w) / 2, 0, (b.width + w) / 2, b.height)
        } else {
            val h = (b.width / viewRatio).roundToInt()
            src.set(0, (b.height - h) / 2, b.width, (b.height + h) / 2)
        }
    }

    private companion object { const val MAX_RADIUS = 25 }
}
