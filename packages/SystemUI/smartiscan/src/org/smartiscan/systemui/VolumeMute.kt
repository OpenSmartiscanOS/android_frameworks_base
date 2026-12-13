package org.smartiscan.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.LinearInterpolator
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The 180 wide mute card content (A11 fl_mute: iv_mute bell, VCountDownTimerView + VTickMarkView, tv_mute, the
 * bottom cancel button iv_cancel_mute). Height follows the card (90 not muted, 594 muted). [muteFraction] cross-fades
 * the bell and the timer while the card moves (A11 AutoTransition). Design pixels x scale.
 */
internal class VolumeMuteView(
    context: Context,
    private val style: VolumeStyle,
    private val art: VolumeArt,
    private val labels: Array<String>,
    private val textAlways: String,
    private val textCancel: String,
) : View(context) {

    interface Listener {
        /** Finger released on the picker: start the mute for [seconds] (0 = until cancelled). */
        fun onPickerStart(seconds: Long)

        /** Cancel button released. */
        fun onCancelClicked()
    }

    var listener: Listener? = null
    private val s = style.scale

    /** 0 = bell card, 1 = timer card. */
    var muteFraction = 0f
        set(v) { if (field != v) { field = v; invalidate() } }

    // timer state
    private var muted = false
    private var counting = false
    private var countEnd = 0L
    private var countTotalMs = 0L
    private var countIndex = 0
    private var maxMode = true
    private var thumbY = 0f
    private var lastThumbY = 0f
    private var downY = 0f
    private var focus = 0
    private var pressed = false
    private var area = AREA_NONE
    private var cancelDown = false

    // exit-mute animation (A11 doCancelAnim)
    private var muteAlpha = 1f
    private var cancelFrac = 0f
    private var cancelAnim: ValueAnimator? = null
    private var closeText = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val clip = Path()
    private val tick = Runnable { onTick() }

    init {
        isClickable = false
    }

    private fun px(v: Float) = v * s

    /** True while the timer card accepts touches. */
    private val interactive get() = muted && muteFraction >= 0.99f && !closeText

    /** Whether a finger is down on the picker. */
    val isPressedNow get() = pressed

    /**
     * Apply the system mute state. [endMillis] 0 = until cancelled. While the finger is on the picker the picker keeps
     * its own state; on release it adopts whatever the host reports.
     */
    fun setMuteState(isMuted: Boolean, endMillis: Long) {
        if (!isMuted) {
            muted = false
            counting = false
            removeCallbacks(tick)
            return
        }
        if (closeText) {
            cancelAnim?.cancel()
        }
        muted = true
        if (pressed) return
        if (endMillis <= 0L) {
            counting = false
            maxMode = true
            thumbY = 0f
            removeCallbacks(tick)
        } else {
            val remain = max(0L, endMillis - System.currentTimeMillis())
            // keep the local start unless the host moved the end by more than 2 s
            if (!counting || kotlin.math.abs(endMillis - countEnd) > 2000) {
                val idx = indexForTotal(remain)
                countIndex = idx
                countTotalMs = MUTE_STEPS_SEC[idx] * 1000L
                countEnd = endMillis
            }
            counting = true
            maxMode = false
            updateThumbFromClock()
            scheduleTick()
        }
        invalidate()
    }

    private fun indexForTotal(remainMs: Long): Int {
        for (i in MUTE_STEPS_SEC.indices) if (MUTE_STEPS_SEC[i] * 1000L + 1500 >= remainMs) return i
        return MUTE_STEPS_SEC.size - 1
    }

    private fun markerY(i: Int) = TICK_TOP + (11 - i) * TICK_STEP

    private fun updateThumbFromClock() {
        val now = System.currentTimeMillis()
        val elapsed = (countTotalMs - (countEnd - now)).coerceIn(0L, countTotalMs)
        val m = markerY(countIndex)
        thumbY = if (countTotalMs <= 0) PICKER_H else m + (PICKER_H - m) * (elapsed.toFloat() / countTotalMs)
    }

    private fun scheduleTick() {
        removeCallbacks(tick)
        if (counting && isAttachedToWindow) postDelayed(tick, 1000)
    }

    private fun onTick() {
        if (!counting) return
        updateThumbFromClock()
        invalidate()
        if (countEnd - System.currentTimeMillis() > 0) scheduleTick()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (counting) {
            updateThumbFromClock()
            scheduleTick()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(tick)
        cancelAnim?.cancel()
    }

    /** Exit-mute animation (A11 doCancelAnim, 150 ms linear); [done] runs when finished. */
    fun playCancelAnim(done: () -> Unit) {
        cancelAnim?.cancel()
        pressed = false
        counting = false
        removeCallbacks(tick)
        closeText = true
        val anim = ValueAnimator.ofFloat(0f, 1f)
        cancelAnim = anim
        anim.duration = 150
        anim.interpolator = LinearInterpolator()
        anim.addUpdateListener {
            val v = it.animatedValue as Float
            muteAlpha = 1f - v
            cancelFrac = v
            invalidate()
        }
        var cancelled = false
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(a: Animator) { cancelled = true }
            override fun onAnimationEnd(a: Animator) {
                closeText = false
                muteAlpha = 1f
                cancelFrac = 0f
                muted = false
                invalidate()
                if (!cancelled) done()
            }
        })
        anim.start()
    }

    // ---- touch ----

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!interactive) return false
        val y = ev.y / s
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                if (y < PICKER_H) {
                    area = AREA_PICKER
                    pressed = true
                    if (counting) {
                        updateThumbFromClock()
                        counting = false
                        removeCallbacks(tick)
                        maxMode = false
                    } else if (maxMode) {
                        thumbY = 0f
                    }
                    cancelFrac = 0f
                    lastThumbY = thumbY
                    downY = y
                    focus = focusFor(thumbY)
                    invalidate()
                } else {
                    area = AREA_CANCEL
                    cancelDown = true
                }
            }
            MotionEvent.ACTION_MOVE -> if (area == AREA_PICKER) {
                thumbY = lastThumbY + (y - downY)
                maxMode = thumbY <= MAX_MODE_Y
                focus = focusFor(thumbY)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                if (area == AREA_PICKER) {
                    pressed = false
                    if (maxMode) {
                        thumbY = 0f
                        counting = false
                        listener?.onPickerStart(0)
                    } else {
                        startLocalCount(focus)
                        listener?.onPickerStart(MUTE_STEPS_SEC[focus])
                    }
                    invalidate()
                } else if (area == AREA_CANCEL && cancelDown && ev.x in 0f..width.toFloat() && y >= PICKER_H) {
                    listener?.onCancelClicked()
                }
                area = AREA_NONE
                cancelDown = false
            }
            MotionEvent.ACTION_CANCEL -> {
                if (area == AREA_PICKER) {
                    pressed = false
                    if (!maxMode) startLocalCount(focus) else thumbY = 0f
                    invalidate()
                }
                area = AREA_NONE
                cancelDown = false
            }
        }
        return true
    }

    private fun focusFor(y: Float): Int {
        val steps = (max(y - TICK_TOP, 0f) / TICK_STEP).roundToInt()
        return max(0, 11 - steps).coerceAtMost(11)
    }

    private fun startLocalCount(index: Int) {
        countIndex = index
        countTotalMs = MUTE_STEPS_SEC[index] * 1000L
        countEnd = System.currentTimeMillis() + countTotalMs
        counting = true
        maxMode = false
        thumbY = markerY(index)
        scheduleTick()
    }

    // ---- drawing ----

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val m = muteFraction
        if (m < 1f) drawBell(c, w, 1f - m)
        if (m > 0f) {
            val save = if (m < 1f) c.saveLayerAlpha(0f, 0f, w, h, (m * 255).roundToInt()) else c.save()
            clip.reset()
            rect.set(0f, 0f, w, h)
            clip.addRoundRect(rect, px(24f), px(24f), Path.Direction.CW)
            c.clipPath(clip)
            drawTimer(c, w)
            drawCancelButton(c, w)
            drawText(c, w)
            c.restoreToCount(save)
        }
    }

    private fun drawBell(c: Canvas, w: Float, alpha: Float) {
        val d = art.get("mute_close")
        val half = px(45f)
        if (d != null) {
            d.setBounds((w / 2f - half).roundToInt(), 0, (w / 2f + half).roundToInt(), (half * 2).roundToInt())
            d.alpha = (alpha * 255).roundToInt()
            d.draw(c)
            d.alpha = 255
        } else {
            paint.reset()
            paint.isAntiAlias = true
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = px(4f)
            paint.color = (0x80000000.toInt() and 0x00FFFFFF) or ((alpha * 0x80).roundToInt() shl 24)
            c.drawCircle(w / 2f, half, px(22f), paint)
        }
    }

    private fun drawBar(c: Canvas, w: Float, top: Float, alpha: Float) {
        val topPx = px(top)
        val bottom = px(PICKER_H)
        val d = art.get(if (top <= 0f) "mute_timer_progress_full_bridge" else "mute_timer_progress_bridge")
            ?: art.get("mute_timer_progress_full_bridge")
        if (d != null) {
            d.setBounds(0, topPx.roundToInt(), w.roundToInt(), bottom.roundToInt())
            d.alpha = (alpha * 255).roundToInt()
            d.draw(c)
            d.alpha = 255
        } else {
            paint.reset()
            paint.color = (0x003D7FF2) or ((alpha * 255).roundToInt() shl 24)
            c.drawRect(0f, topPx, w, bottom, paint)
        }
    }

    private fun drawDot(c: Canvas, w: Float, y: Float, name: String, alpha: Float) {
        val d = art.get(name)
        val half = px(4.5f)
        if (d != null) {
            d.setBounds((w / 2f - half).roundToInt(), (px(y) - half).roundToInt(), (w / 2f + half).roundToInt(), (px(y) + half).roundToInt())
            d.alpha = (alpha * 255).roundToInt()
            d.draw(c)
            d.alpha = 255
        } else {
            paint.reset()
            paint.isAntiAlias = true
            paint.color = (if (name.endsWith("gray")) 0x00808080 else 0x003D7FF2) or ((alpha * 0x66).roundToInt() shl 24)
            c.drawCircle(w / 2f, px(y), half, paint)
        }
    }

    private fun drawTimer(c: Canvas, w: Float) {
        when {
            closeText -> {
                drawBar(c, w, 0f, muteAlpha)
                for (k in 0 until 3) drawDot(c, w, MUTE_BG_TOP + k * MUTE_BG_STEP, "mute_time_tick_mark_track_gray", 1f - muteAlpha)
            }
            pressed -> {
                drawBar(c, w, if (thumbY <= 0f) 0f else min(thumbY, PICKER_H), 1f)
                for (i in 0..11) drawDot(c, w, markerY(i), "mute_time_tick_mark_track_blue", 1f)
            }
            counting -> drawBar(c, w, min(max(thumbY, 0f), PICKER_H), 1f)
            else -> {
                drawBar(c, w, 0f, 1f)
                for (k in 0 until 3) drawDot(c, w, MUTE_BG_TOP + k * MUTE_BG_STEP, "mute_time_tick_mark_track_blue", 1f)
                paint.reset()
                paint.isAntiAlias = true
                paint.typeface = style.bold
                paint.textSize = px(24f)
                paint.textAlign = Paint.Align.CENTER
                paint.color = LABEL_BG
                val fm = paint.fontMetrics
                val idx = intArrayOf(9, 5, 1)
                for (k in 0 until 3) {
                    val y = MUTE_BG_LABEL_TOP + k * MUTE_BG_STEP
                    // A11 VTickMarkView: baseline = y + text height / 3
                    c.drawText(labels[idx[k]], w / 2f, px(y) + (fm.descent - fm.ascent) / 3f, paint)
                }
            }
        }
    }

    private fun drawCancelButton(c: Canvas, w: Float) {
        val top = px(PICKER_H)
        val bottom = px(MUTE_H)
        val half = px(45f)
        val cy = (top + bottom) / 2f
        val bgN = art.get("mute_time_btn_bg")
        val bgC = art.get("mute_time_btn_bg_close")
        if (bgN == null && bgC == null) {
            paint.reset()
            paint.color = 0x26000000
            c.drawRect(0f, top, w, top + max(1f, px(2f)), paint)
        }
        bgN?.let {
            it.setBounds(0, top.roundToInt(), w.roundToInt(), bottom.roundToInt())
            it.alpha = ((1f - cancelFrac) * 255).roundToInt()
            it.draw(c)
            it.alpha = 255
        }
        bgC?.let {
            if (cancelFrac > 0f) {
                it.setBounds(0, top.roundToInt(), w.roundToInt(), bottom.roundToInt())
                it.alpha = (cancelFrac * 255).roundToInt()
                it.draw(c)
                it.alpha = 255
            }
        }
        val iN = art.get("mute_active")
        val iC = art.get("mute_close")
        fun icon(d: Drawable?, a: Float) {
            if (d == null || a <= 0f) return
            d.setBounds((w / 2f - half).roundToInt(), (cy - half).roundToInt(), (w / 2f + half).roundToInt(), (cy + half).roundToInt())
            d.alpha = (a * 255).roundToInt()
            d.draw(c)
            d.alpha = 255
        }
        icon(iN, 1f - cancelFrac)
        icon(iC, cancelFrac)
        if (iN == null && iC == null) {
            paint.reset()
            paint.isAntiAlias = true
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = px(4f)
            paint.color = if (cancelFrac > 0.5f) VolumeColumnView.COLOR_OFF else VolumeColumnView.COLOR_ACTIVE
            c.drawCircle(w / 2f, cy, px(22f), paint)
        }
    }

    private fun drawText(c: Canvas, w: Float) {
        val text: String
        val color: Int
        when {
            closeText -> { text = textCancel; color = VolumeColumnView.COLOR_OFF }
            pressed -> { text = if (maxMode) textAlways else labels[focus]; color = VolumeColumnView.COLOR_ACTIVE }
            counting -> { text = formatRemaining(); color = VolumeColumnView.COLOR_ACTIVE }
            else -> { text = textAlways; color = VolumeColumnView.COLOR_ACTIVE }
        }
        paint.reset()
        paint.isAntiAlias = true
        paint.typeface = style.bold
        paint.textSize = px(30f)
        paint.textAlign = Paint.Align.CENTER
        paint.color = color
        val fm = paint.fontMetrics
        c.drawText(text, w / 2f, px(75f) - (fm.ascent + fm.descent) / 2f, paint)
    }

    private fun formatRemaining(): String {
        val sec = max(0L, (countEnd - System.currentTimeMillis() + 999) / 1000)
        return String.format(Locale.ROOT, "%d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60)
    }

    /** The countdown text now shown (empty unless counting), for accessibility and tests. */
    fun countdownText(): String = if (counting) formatRemaining() else ""

    init {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, px(24f))
            }
        }
    }

    companion object {
        /** A11 mute durations in seconds, picker index 0 (bottom) .. 11 (top). */
        val MUTE_STEPS_SEC = longArrayOf(900, 1800, 2700, 3600, 5400, 7200, 10800, 14400, 18000, 21600, 25200, 28800)
        const val PICKER_H = 468f
        const val MUTE_H = 594f
        const val TICK_TOP = 129f
        const val TICK_STEP = 28.909f
        const val MAX_MODE_Y = 100f
        const val MUTE_BG_TOP = 129f
        const val MUTE_BG_LABEL_TOP = 189.6f
        const val MUTE_BG_STEP = 121.2f
        const val LABEL_BG = 0x4D3D7FF2
        private const val AREA_NONE = 0
        private const val AREA_PICKER = 1
        private const val AREA_CANCEL = 2
    }
}
