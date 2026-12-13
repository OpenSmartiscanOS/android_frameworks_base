package org.smartiscan.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * One 180 x 594 stream column of the A11 volume panel (smartisan_volume_adjust_item.xml): 150 px name, the 16 segment
 * vertical bar (VerticalSeekBar, 318 px) and a 126 px icon area. Draws everything itself and takes the whole column
 * as the touch area (A11 SeekBarLinearLayout forwards every touch to the bar). Relative drag, no haptics.
 */
internal class VolumeColumnView(
    context: Context,
    private val style: VolumeStyle,
    private val art: VolumeArt,
    /** 0 = brightness, 1 = ring / alarm / call, 2 = media. */
    val slot: Int,
) : View(context) {

    interface Listener {
        /** Finger down on the column (A11 onStartTrackingTouch). */
        fun onTrackStart(col: VolumeColumnView)

        /** The rounded bar progress changed because of the finger. */
        fun onTrackChange(col: VolumeColumnView, progress: Int)

        /** Finger up or cancelled; [progress] is the last bar value. */
        fun onTrackStop(col: VolumeColumnView, progress: Int)
    }

    var listener: Listener? = null
    private val s = style.scale

    /** Stream bound to the column. */
    var stream = VolumeStreams.RING
        private set

    /** Bar progress (streams: level x 10, brightness 0..1000). */
    var progress = 0
        private set

    /** Bar lower bound in progress units. */
    var minProgress = 0
        private set

    /** Bar upper bound in progress units. */
    var maxProgress = 160
        private set

    /** True while the bar is drawn blue and the name is blue. */
    var isOn = false
        private set

    /** True while a finger drags the bar. */
    var dragging = false
        private set

    /** Last user level pushed to the host (streams), to suppress repeated calls. */
    var lastSentLevel = Int.MIN_VALUE

    private var dimmed = false
    private var iconCode = VolumeIcons.AUTO
    private var label = ""
    private var iconName = ""
    private var oldIconName: String? = null
    private var iconKind = 0
    private var iconScale = 1f
    private var iconT = 1f
    private var iconAnim: ValueAnimator? = null

    private var segWidth = SEG_W
    private var segAnim: ValueAnimator? = null

    private var waveAnim: ValueAnimator? = null
    private var waveStep = -1
    private var waveFromTop = false
    private var waveOldP = 0
    private var waveOldOn = false
    private var waveRequestFromTop: Boolean? = null
    private var waveRequestUntil = 0L

    private var downPx = 0f
    private var downY = 0f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    init {
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    private fun px(v: Float) = v * s

    /** Ask for the segment wave (A11 3.3) on the next visible change; [fromTop] when entering the system mute. */
    fun requestWave(fromTop: Boolean) {
        waveRequestFromTop = fromTop
        waveRequestUntil = System.currentTimeMillis() + 700
    }

    /**
     * Set the column data. While the finger is on the bar the bar value, range and level stay under the finger;
     * name, icon family and style flags still update.
     */
    fun bind(
        stream: Int, label: String, progress: Int, minP: Int, maxP: Int, iconCode: Int, dimmed: Boolean,
        animate: Boolean,
    ) {
        this.stream = stream
        this.label = label
        this.iconCode = iconCode
        this.dimmed = dimmed
        val oldP = this.progress
        val oldOn = isOn
        if (!dragging) {
            maxProgress = max(1, maxP)
            minProgress = minP.coerceIn(0, maxProgress)
            this.progress = progress.coerceIn(minProgress, maxProgress)
        }
        refresh(animate, oldP, oldOn)
    }

    private fun refresh(animate: Boolean, oldP: Int, oldOn: Boolean) {
        isOn = stream == VolumeStreams.BRIGHTNESS || (progress > 0 && !dimmed)
        val name = VolumeIcons.resolve(iconCode, stream, progress, maxProgress, dimmed)
        if (name != iconName) {
            if (animate && iconName.isNotEmpty()) startIconAnim(iconName, name)
            iconName = name
        }
        val req = waveRequestFromTop
        if (req != null && animate && System.currentTimeMillis() <= waveRequestUntil &&
            (isOn != oldOn || progress != oldP)
        ) {
            waveRequestFromTop = null
            startWave(oldP, oldOn, req)
        }
        contentDescription = label
        invalidate()
    }

    private fun kindOf(name: String) = when {
        name.contains("brightness") -> 2
        name.contains("_ring_") || name.contains("vibrate") || name.contains("ringtone_mute") ||
            name.contains("media_") || name.contains("headset") -> 1
        else -> 0
    }

    private fun startIconAnim(from: String, to: String) {
        iconAnim?.cancel()
        val kind = kindOf(to)
        if (kind == 0 || kindOf(from) != kind) {
            oldIconName = null
            return
        }
        if (kind == 2) {
            if (from.endsWith("_close") || to.endsWith("_close")) {
                oldIconName = null
                return
            }
            val down = to.endsWith("_small") && from.endsWith("_hight")
            iconScale = if (down) 0.7f else 1.4285715f
        }
        oldIconName = from
        iconKind = kind
        iconT = 0f
        iconAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 150
            interpolator = DecelerateInterpolator(1.5f)
            addUpdateListener { iconT = it.animatedValue as Float; invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) {
                    oldIconName = null
                    iconT = 1f
                    invalidate()
                }
            })
            start()
        }
    }

    private fun startWave(oldP: Int, oldOn: Boolean, fromTop: Boolean) {
        waveAnim?.cancel()
        waveOldP = oldP
        waveOldOn = oldOn
        waveFromTop = fromTop
        waveStep = 0
        waveAnim = ValueAnimator.ofInt(0, SEGMENTS).apply {
            duration = SEGMENTS * 6L
            interpolator = LinearInterpolator()
            addUpdateListener { waveStep = it.animatedValue as Int; invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) {
                    waveStep = -1
                    invalidate()
                }
            })
            start()
        }
    }

    /** Abort running animations (hide, detach). */
    fun stopAnimations() {
        iconAnim?.cancel()
        waveAnim?.cancel()
        segAnim?.cancel()
        waveStep = -1
        oldIconName = null
        segWidth = SEG_W
    }

    /** End a drag in progress (panel hidden under the finger): reports [Listener.onTrackStop] once. */
    fun cancelDrag() {
        if (!dragging) return
        dragging = false
        animateSegWidth(SEG_W)
        listener?.onTrackStop(this, progress)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopAnimations()
    }

    private fun animateSegWidth(to: Float) {
        segAnim?.cancel()
        segAnim = ValueAnimator.ofFloat(segWidth, to).apply {
            duration = 150
            interpolator = DecelerateInterpolator(1f)
            addUpdateListener { segWidth = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    // ---- touch (A11 VerticalSeekBar, touch-to-seek with a relative thumb) ----

    private val barHeight get() = px(BAR_H)

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true
                val range = (maxProgress - minProgress).coerceAtLeast(1)
                downPx = (maxProgress - progress) * barHeight / range
                downY = ev.y
                lastSentLevel = Int.MIN_VALUE
                animateSegWidth(SEG_W_PRESSED)
                listener?.onTrackStart(this)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                val range = (maxProgress - minProgress).coerceAtLeast(1)
                val thumb = (downPx + (ev.y - downY)).coerceIn(0f, barHeight)
                val p = (maxProgress - thumb * range / barHeight).roundToInt().coerceIn(minProgress, maxProgress)
                if (p != progress) {
                    val oldP = progress
                    val oldOn = isOn
                    progress = p
                    refresh(true, oldP, oldOn)
                    listener?.onTrackChange(this, p)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                animateSegWidth(SEG_W)
                listener?.onTrackStop(this, progress)
                invalidate()
            }
        }
        return true
    }

    /** After the finger left: put the bar on [p] (A11 RefineSeekbarProgress), without animation. */
    fun snapTo(p: Int) {
        val oldP = progress
        val oldOn = isOn
        progress = p.coerceIn(minProgress, maxProgress)
        refresh(false, oldP, oldOn)
    }

    // ---- accessibility (enhancement over A11, spec 6.6) ----

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, minProgress.toFloat(), maxProgress.toFloat(), progress.toFloat(),
        )
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val step = if (stream == VolumeStreams.BRIGHTNESS) 50 else 10
        val delta = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> step
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -step
            else -> return super.performAccessibilityAction(action, arguments)
        }
        val p = (progress + delta).coerceIn(minProgress, maxProgress)
        if (p != progress) {
            val oldP = progress
            val oldOn = isOn
            progress = p
            refresh(true, oldP, oldOn)
            listener?.onTrackStart(this)
            listener?.onTrackChange(this, p)
            listener?.onTrackStop(this, p)
        }
        return true
    }

    // ---- drawing ----

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        drawLabel(c, w)
        drawBar(c, w)
        drawIcon(c, w)
    }

    private fun drawLabel(c: Canvas, w: Float) {
        paint.reset()
        paint.isAntiAlias = true
        paint.typeface = style.bold
        paint.textSize = px(TEXT_SIZE)
        paint.textAlign = Paint.Align.CENTER
        paint.color = if (isOn) COLOR_ACTIVE else COLOR_OFF
        val fm = paint.fontMetrics
        c.drawText(label, w / 2f, px(75f) - (fm.ascent + fm.descent) / 2f, paint)
    }

    private fun segmentArt(on: Boolean, lit: Boolean): Drawable? = art.get(
        (if (on) "ic_smartisan_volume_panel_open_blue_mark" else "ic_smartisan_volume_panel_close_mark") +
            (if (lit) "" else "_normal"),
    )

    private fun drawBar(c: Canvas, w: Float) {
        val barTop = px(BAR_TOP)
        val step = px(STEP)
        val segH = px(SEG_H)
        val sw = px(segWidth)
        for (i in 0 until SEGMENTS) {
            val useNew = waveStep < 0 || waveStep >= SEGMENTS ||
                (if (waveFromTop) i <= waveStep else i >= SEGMENTS - waveStep)
            val p = if (useNew) progress else waveOldP
            val on = if (useNew) isOn else waveOldOn
            val lit = i >= SEGMENTS - litCount(p)
            val top = barTop + i * step
            val d = segmentArt(on, lit)
            if (d != null) {
                d.setBounds((w / 2f - sw / 2f).roundToInt(), top.roundToInt(), (w / 2f + sw / 2f).roundToInt(), (top + segH).roundToInt())
                d.draw(c)
            } else {
                paint.reset()
                paint.isAntiAlias = true
                paint.color = if (on) (if (lit) 0xFF2D8AFB.toInt() else 0x331C81FA) else (if (lit) 0x4D000000 else 0x17000000)
                val pw = sw * 20f / 24f
                rect.set(w / 2f - pw / 2f, top + px(6f), w / 2f + pw / 2f, top + px(15f))
                c.drawRoundRect(rect, px(4.5f), px(4.5f), paint)
            }
        }
    }

    /** A11 VerticalSeekBar: lit segments = ceil(progress x N / max). */
    private fun litCount(p: Int): Int =
        if (p <= 0) 0 else ceil(p.toDouble() * SEGMENTS / maxProgress).toInt().coerceIn(0, SEGMENTS)

    private fun drawIcon(c: Canvas, w: Float) {
        val cx = w / 2f
        val cy = px(531f)
        val half = px(45f)
        val cur = art.get(iconName)
        val old = oldIconName?.let { art.get(it) }
        if (old != null && iconT < 1f) {
            c.save()
            if (iconKind == 2) {
                val sc = 1f + (iconScale - 1f) * iconT
                c.scale(sc, sc, cx, cy)
            }
            old.setBounds((cx - half).roundToInt(), (cy - half).roundToInt(), (cx + half).roundToInt(), (cy + half).roundToInt())
            old.alpha = ((1f - iconT) * 255).roundToInt()
            old.draw(c)
            old.alpha = 255
            c.restore()
        }
        if (cur != null) {
            cur.setBounds((cx - half).roundToInt(), (cy - half).roundToInt(), (cx + half).roundToInt(), (cy + half).roundToInt())
            cur.alpha = if (old != null && iconT < 1f && iconKind == 1) (iconT * 255).roundToInt() else 255
            cur.draw(c)
            cur.alpha = 255
        } else {
            paint.reset()
            paint.isAntiAlias = true
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = px(4f)
            paint.color = if (isOn) COLOR_ACTIVE else COLOR_OFF
            c.drawCircle(cx, cy, px(24f), paint)
        }
    }

    companion object {
        /** A11 volume_panel_seek_bar_text_active_color. */
        const val COLOR_ACTIVE = 0xFF3D7FF2.toInt()

        /** A11 volume_panel_seek_bar_text_color. */
        const val COLOR_OFF = 0x80000000.toInt()
        const val SEGMENTS = 16
        const val TEXT_SIZE = 30f
        const val BAR_TOP = 150f
        const val BAR_H = 318f
        const val SEG_H = 21f
        const val SEG_W = 24f
        const val SEG_W_PRESSED = 54f

        /** (318 - 21 x 16) / 15 = -1.2 overlap: step 19.8. */
        const val STEP = (BAR_H - SEG_H) / (SEGMENTS - 1)
        const val WIDTH = 180f
        const val HEIGHT = 594f
    }
}
