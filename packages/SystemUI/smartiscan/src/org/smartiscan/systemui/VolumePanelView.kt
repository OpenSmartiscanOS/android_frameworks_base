package org.smartiscan.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A11 volume panel (SmartisanVolumePanel, smartisan_volume_adjust.xml): mute card, stream card with the brightness /
 * ring / media columns, expand button, the full screen #14000000 layer. All sizes are A11 design pixels at 1080 width
 * times [VolumeStyle.scale]. Added full screen (MATCH_PARENT) by the host into a TYPE_VOLUME_OVERLAY window; touches
 * are swallowed everywhere (a touch that no control takes hides the panel and is eaten, as in A11).
 *
 * Not mirrored in RTL (A11 uses literal right gravity). The panel is portrait positioned at y 441; a window wider
 * than tall (landscape) moves it to y 30.
 */
class VolumePanelView(
    context: Context,
    private val style: VolumeStyle,
    private val host: VolumePanelHost,
) : FrameLayout(context) {

    private val s = style.scale
    private val art = VolumeArt(style, resources)
    private val geoCur = Geo()
    private val geoFrom = Geo()
    private val geoTo = Geo()

    // state
    private var panelVisibleLogic = false
    private var expanded = false
    private var activeStream = VolumeStreams.MUSIC
    private var muted = false
    private var displayMuted = false
    private var accessibility = false
    private var otherAlpha = 0f
    private var dimStrength = 1f
    private var lastExpandClick = 0L

    private var mainUi = VolumeStreamUi(VolumeStreams.MUSIC, 0, 16, VolumeIcons.AUTO, false)
    private var ringUi = VolumeStreamUi(VolumeStreams.RING, 0, 16, VolumeIcons.AUTO, false)
    private var mediaUi = VolumeStreamUi(VolumeStreams.MUSIC, 0, 16, VolumeIcons.AUTO, false)
    private var brightUi = VolumeStreamUi(VolumeStreams.BRIGHTNESS, 0, 1000, VolumeIcons.AUTO, false)

    // animators
    private var geoAnim: ValueAnimator? = null
    private var alphaAnim: ValueAnimator? = null
    private var slideAnim: ValueAnimator? = null
    private var dimAnim: ValueAnimator? = null

    private val argb = ArgbEvaluator()
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dimPaint = Paint()

    // views
    private val columns = Array(3) { VolumeColumnView(context, style, art, it) }
    private val muteView: VolumeMuteView
    private val clickMute = View(context)
    private val expandBtn = ExpandButton(context)
    private val root: PanelRoot

    private val hideRunnable = Runnable { hide(true) }

    init {
        layoutDirection = LAYOUT_DIRECTION_LTR
        clipChildren = false
        isMotionEventSplittingEnabled = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        val labels = context.resources.getStringArray(R.array.smartiscan_vol_mute_time_length)
        val padded = Array(12) { labels.getOrElse(it) { "" } }
        muteView = VolumeMuteView(
            context, style, art, padded,
            context.getString(R.string.smartiscan_vol_mute_text_active),
            context.getString(R.string.smartiscan_vol_mute_text_close),
        )
        muteView.listener = object : VolumeMuteView.Listener {
            override fun onPickerStart(seconds: Long) {
                resetTimeout()
                host.startMute(seconds)
            }

            override fun onCancelClicked() {
                resetTimeout()
                host.cancelMute()
            }
        }
        clickMute.isClickable = true
        clickMute.contentDescription = context.getString(R.string.smartiscan_vol_cd_mute)
        clickMute.setOnClickListener {
            if (!panelVisibleLogic || displayMuted) return@setOnClickListener
            resetTimeout()
            host.startMute(0)
        }
        expandBtn.setOnClickListener { onExpandClicked() }
        val colListener = object : VolumeColumnView.Listener {
            override fun onTrackStart(col: VolumeColumnView) = onColumnStart(col)
            override fun onTrackChange(col: VolumeColumnView, progress: Int) = onColumnChange(col, progress)
            override fun onTrackStop(col: VolumeColumnView, progress: Int) = onColumnStop(col, progress)
        }
        columns.forEach { it.listener = colListener }
        root = PanelRoot(context)
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        root.translationX = px(ENTER_TX)
        root.alpha = 0f
        bindColumns(false)
    }

    private fun px(v: Float) = v * s

    /** True from [show] until [hide] is called (the exit animation counts as hidden). */
    val isPanelShown: Boolean get() = panelVisibleLogic

    // ------------------------------------------------------------------ public API

    /**
     * A11 show / re-show: resets the auto-hide timer. [activeStream] is a [VolumeStreams] value. On a hidden panel the
     * panel appears with the slide-in animation and [expanded] (the host's remembered state) is applied without
     * animation. While shown, a new [activeStream] only reorders the columns (collapsed: the visible column swaps,
     * no animation) and [expanded] is ignored. [fromKey] is for the host's bookkeeping, the view treats both alike.
     */
    @Suppress("UNUSED_PARAMETER")
    fun show(activeStream: Int, expanded: Boolean, fromKey: Boolean) {
        this.activeStream = activeStream
        if (!panelVisibleLogic) {
            panelVisibleLogic = true
            this.expanded = expanded
            otherAlpha = if (expanded) 1f else 0f
            displayMuted = muted
            geoAnim?.cancel()
            alphaAnim?.cancel()
            dimAnim?.cancel()
            dimStrength = 1f
            expandBtn.expanded = expanded
            visibility = VISIBLE
            retarget(false)
            bindColumns(false)
            applyColumnVisibility()
            animateSlide(true)
            announce(R.string.smartiscan_vol_show_tts)
        } else if (!this.expanded) {
            geoAnim?.cancel()
            retarget(false)
            applyColumnVisibility()
        }
        resetTimeout()
    }

    /** Collapse with the exit animation (300 ms) or at once; [VolumePanelHost.onHidden] runs when done. */
    fun hide(animate: Boolean) {
        removeCallbacks(hideRunnable)
        if (!panelVisibleLogic) {
            if (!animate) finishHide()
            return
        }
        columns.forEach { it.cancelDrag() }
        panelVisibleLogic = false
        if (dimStrength < 1f) animateDim(true)
        announce(R.string.smartiscan_vol_dismiss_tts)
        if (animate) animateSlide(false) else finishHide()
    }

    /**
     * Current values of the streams. [main] is the active stream (what [show] was called for); the middle column
     * shows [main] when it is the ring, alarm or call stream, else [ring]. Cheap, call it on every change.
     */
    fun setStreams(main: VolumeStreamUi, ring: VolumeStreamUi, media: VolumeStreamUi, brightness: VolumeStreamUi) {
        val changed = main.level != mainUi.level || ring.level != ringUi.level || media.level != mediaUi.level ||
            brightness.level != brightUi.level
        mainUi = main
        ringUi = ring
        mediaUi = media
        brightUi = brightness
        bindColumns(panelVisibleLogic)
        refreshFill()
        if (changed && panelVisibleLogic) resetTimeout()
    }

    /**
     * System mute state. [endTimeMillis] is the epoch millisecond the mute ends, 0 = until cancelled. Drives the
     * layout shift, the picker and the H:MM:SS countdown. While the panel is shown the change animates.
     */
    fun setMuted(muted: Boolean, endTimeMillis: Long) {
        val changed = muted != this.muted
        this.muted = muted
        muteView.setMuteState(muted, endTimeMillis)
        if (!changed) return
        columns[1].requestWave(muted)
        columns[2].requestWave(muted)
        bindColumns(panelVisibleLogic)
        if (!panelVisibleLogic) {
            displayMuted = muted
            retarget(false)
            return
        }
        postDelayed({
            if (panelVisibleLogic) announce(if (this.muted) R.string.smartiscan_vol_mute_enabled_tts else R.string.smartiscan_vol_mute_disabled_tts)
        }, 300)
        if (muted) {
            displayMuted = true
            retarget(true)
        } else if (displayMuted) {
            muteView.playCancelAnim {
                displayMuted = false
                retarget(true)
            }
        }
        resetTimeout()
    }

    /** True while an accessibility service is on: the panel stays 6.5 s instead of 2.5 / 5 s. */
    fun setAccessibilityActive(active: Boolean) {
        accessibility = active
        if (panelVisibleLogic) resetTimeout()
    }

    // ------------------------------------------------------------------ timeout

    private fun resetTimeout() {
        removeCallbacks(hideRunnable)
        if (!panelVisibleLogic) return
        postDelayed(hideRunnable, if (accessibility) 6500L else if (expanded) 5000L else 2500L)
    }

    // ------------------------------------------------------------------ columns

    private fun slotOf(stream: Int) = when (stream) {
        VolumeStreams.MUSIC -> 2
        VolumeStreams.BRIGHTNESS -> 0
        else -> 1
    }

    private fun midUi(): VolumeStreamUi =
        if (mainUi.stream != VolumeStreams.MUSIC && mainUi.stream != VolumeStreams.BRIGHTNESS) mainUi else ringUi

    private fun isCall(stream: Int) = stream == VolumeStreams.VOICE_CALL || stream == 6

    private fun bindColumns(animate: Boolean) {
        val b = brightUi
        columns[0].bind(
            VolumeStreams.BRIGHTNESS, context.getString(R.string.smartiscan_vol_stream_brightness),
            b.level, b.min, b.max, b.icon, false, animate,
        )
        val m = midUi()
        val midLabel = if (isCall(m.stream)) R.string.smartiscan_vol_stream_voice_call else R.string.smartiscan_vol_stream_ring
        columns[1].bind(
            m.stream, context.getString(midLabel), m.level * 10, m.min * 10, m.max * 10, m.icon,
            m.dimmed || (muted && !isCall(m.stream)), animate,
        )
        val md = mediaUi
        columns[2].bind(
            VolumeStreams.MUSIC, context.getString(R.string.smartiscan_vol_stream_music),
            md.level * 10, md.min * 10, md.max * 10, md.icon, md.dimmed, animate,
        )
    }

    private fun activeColumn() = columns[slotOf(activeStream)]

    /** A11 isShowCloseBg. */
    private fun showCloseBg(): Boolean {
        val headset = mediaUi.icon.let {
            it == VolumeIcons.WIRED_OPEN || it == VolumeIcons.WIRED_CLOSE || it == VolumeIcons.WIRED_AUTO ||
                it == VolumeIcons.BT_OPEN || it == VolumeIcons.BT_CLOSE || it == VolumeIcons.BT_AUTO
        }
        return (muted && !isCall(activeStream) && !headset) || activeColumn().progress == 0
    }

    private fun applyColumnVisibility() {
        val active = slotOf(activeStream)
        for (i in 0..2) {
            val a = if (i == active) 1f else otherAlpha
            columns[i].alpha = a
            columns[i].visibility = if (a <= 0f) INVISIBLE else VISIBLE
            columns[i].isEnabled = a > 0f
        }
    }

    private fun animateOthers(toVisible: Boolean) {
        alphaAnim?.cancel()
        val from = otherAlpha
        val to = if (toVisible) 1f else 0f
        for (i in 0..2) if (i != slotOf(activeStream)) columns[i].visibility = VISIBLE
        val a = ValueAnimator.ofFloat(from, to)
        alphaAnim = a
        a.duration = 100
        a.startDelay = if (toVisible) 200 else 0
        a.interpolator = DecelerateInterpolator(1f)
        a.addUpdateListener {
            otherAlpha = it.animatedValue as Float
            val act = slotOf(activeStream)
            for (i in 0..2) if (i != act) columns[i].alpha = otherAlpha
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(an: Animator) {
                otherAlpha = to
                applyColumnVisibility()
            }
        })
        a.start()
    }

    private fun onColumnStart(col: VolumeColumnView) {
        resetTimeout()
        host.onUserActivity()
        if (col.slot == 0) animateDim(false)
    }

    private fun onColumnChange(col: VolumeColumnView, progress: Int) {
        resetTimeout()
        if (col.slot == 0) {
            host.setBrightness(progress, true)
        } else {
            val level = (progress + 9) / 10
            if (level != col.lastSentLevel) {
                col.lastSentLevel = level
                host.setStreamLevel(col.stream, level)
            }
        }
        if (accessibility) {
            col.sendAccessibilityEvent(AccessibilityEvent.TYPE_TOUCH_INTERACTION_END)
            col.sendAccessibilityEvent(AccessibilityEvent.TYPE_TOUCH_INTERACTION_START)
        }
        refreshFill()
    }

    private fun onColumnStop(col: VolumeColumnView, progress: Int) {
        if (col.slot == 0) {
            host.setBrightness(progress, false)
            animateDim(true)
        } else {
            col.snapTo(((progress + 9) / 10) * 10)
        }
        refreshFill()
        resetTimeout()
    }

    // ------------------------------------------------------------------ expand / geometry

    private fun onExpandClicked() {
        val now = SystemClock.uptimeMillis()
        if (!panelVisibleLogic || now - lastExpandClick < 350) return
        lastExpandClick = now
        expanded = !expanded
        expandBtn.expanded = expanded
        host.onExpandedChanged(expanded)
        animateOthers(expanded)
        retarget(true)
        resetTimeout()
    }

    private fun fillColors(): Pair<Int, Int> =
        if (expanded || showCloseBg()) Pair(CARD_FILL, CARD_STROKE) else Pair(CARD_BLUE_FILL, CARD_BLUE_STROKE)

    private fun refreshFill() {
        val (f, st) = fillColors()
        geoTo.fill = f
        geoTo.stroke = st
        if (geoAnim?.isRunning != true) {
            geoCur.fill = f
            geoCur.stroke = st
            root.invalidate()
        }
    }

    private fun computeGeo(g: Geo) {
        val w = width.toFloat()
        val h = height.toFloat()
        val top0 = px(if (w > h) 30f else 441f)
        val right = w - px(53f)
        val m = if (displayMuted) 1f else 0f
        val cardW = px(180f)
        g.muteFrac = m
        val muteTop = top0 + px(71f) + px(126f) * m
        g.mute.set(right - cardW, muteTop, right, muteTop + px(90f + 504f * m))
        val mainRight = right - px(216f) * m
        val mainW = px(if (expanded) 540f else 180f)
        val mainTop = top0 + px(126f + 71f)
        g.main.set(mainRight - mainW, mainTop, mainRight, mainTop + px(594f))
        val expTop = top0 + px(756f + 71f)
        g.expand.set(right - cardW, expTop, right, expTop + px(90f))
        val grav = IntArray(3)
        if (expanded) {
            for (i in 0..2) grav[i] = i
        } else {
            val act = slotOf(activeStream)
            grav[act] = 2
            var next = 0
            for (i in 0..2) if (i != act) grav[i] = next++
        }
        for (i in 0..2) {
            val x = when (grav[i]) {
                0 -> mainRight - mainW
                1 -> mainRight - mainW + (mainW - cardW) / 2f
                else -> mainRight - cardW
            }
            g.col[i].set(x, mainTop, x + cardW, mainTop + px(594f))
        }
        g.clickTop = top0 + px(69f)
        val (f, st) = fillColors()
        g.fill = f
        g.stroke = st
    }

    /** Move to the geometry of the current state: animated (ChangeBounds, 300 ms Decelerate 1.0) or at once. */
    private fun retarget(animate: Boolean) {
        if (width == 0 || height == 0) return
        val fresh = Geo()
        computeGeo(fresh)
        geoAnim?.cancel()
        if (!animate || !panelVisibleLogic) {
            geoCur.set(fresh)
            geoTo.set(fresh)
            clickMute.visibility = if (displayMuted) GONE else VISIBLE
            root.requestLayout()
            root.invalidate()
            return
        }
        geoFrom.set(geoCur)
        geoTo.set(fresh)
        clickMute.visibility = if (displayMuted) GONE else VISIBLE
        val a = ValueAnimator.ofFloat(0f, 1f)
        geoAnim = a
        a.duration = 300
        a.interpolator = DecelerateInterpolator(1f)
        a.addUpdateListener {
            geoCur.lerp(geoFrom, geoTo, it.animatedValue as Float, argb)
            root.requestLayout()
            root.invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(an: Animator) {
                geoCur.set(geoTo)
                root.requestLayout()
                root.invalidate()
                resetTimeout()
            }
        })
        a.start()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        retarget(false)
    }

    // ------------------------------------------------------------------ show / hide animation

    private fun animateSlide(enter: Boolean) {
        slideAnim?.cancel()
        val tx0 = root.translationX
        val a0 = root.alpha
        val tx1 = if (enter) 0f else px(ENTER_TX)
        val a1 = if (enter) 1f else 0f
        val ipTx = DecelerateInterpolator(if (enter) 2f else 1f)
        val ipA = DecelerateInterpolator(2f)
        val a = ValueAnimator.ofFloat(0f, 1f)
        slideAnim = a
        a.duration = 300
        a.interpolator = LinearInterpolator()
        var cancelled = false
        a.addUpdateListener {
            val t = it.animatedValue as Float
            root.translationX = tx0 + (tx1 - tx0) * ipTx.getInterpolation(t)
            root.alpha = a0 + (a1 - a0) * ipA.getInterpolation(t)
            invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(an: Animator) { cancelled = true }
            override fun onAnimationEnd(an: Animator) {
                if (cancelled) return
                if (enter) keepScreenOn = true else finishHide()
            }
        })
        a.start()
    }

    private fun finishHide() {
        removeCallbacks(hideRunnable)
        slideAnim?.cancel()
        geoAnim?.cancel()
        alphaAnim?.cancel()
        dimAnim?.cancel()
        dimStrength = 1f
        keepScreenOn = false
        root.translationX = px(ENTER_TX)
        root.alpha = 0f
        columns.forEach { it.stopAnimations() }
        if (displayMuted != muted) {
            displayMuted = muted
        }
        invalidate()
        host.onHidden()
    }

    private fun animateDim(show: Boolean) {
        dimAnim?.cancel()
        val to = if (show) 1f else 0f
        val a = ValueAnimator.ofFloat(dimStrength, to)
        dimAnim = a
        a.duration = 300
        a.interpolator = DecelerateInterpolator(2f)
        a.addUpdateListener {
            dimStrength = it.animatedValue as Float
            invalidate()
        }
        a.start()
    }

    override fun dispatchDraw(canvas: Canvas) {
        val a = (DIM_ALPHA * dimStrength * root.alpha).roundToInt()
        if (a > 0) {
            dimPaint.color = a shl 24
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
        }
        super.dispatchDraw(canvas)
    }

    // ------------------------------------------------------------------ touch

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (panelVisibleLogic && (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE)) {
            host.onUserActivity()
            resetTimeout()
        }
        super.dispatchTouchEvent(ev)
        return true
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = !panelVisibleLogic

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && panelVisibleLogic) hide(true)
        return true
    }

    // ------------------------------------------------------------------ accessibility

    private fun announce(resId: Int) {
        val am = context.getSystemService(AccessibilityManager::class.java) ?: return
        if (!am.isEnabled) return
        val e = AccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        e.packageName = context.packageName
        e.className = VolumePanelView::class.java.name
        e.text.add(context.getString(resId))
        am.sendAccessibilityEvent(e)
    }

    override fun dispatchPopulateAccessibilityEvent(event: AccessibilityEvent): Boolean {
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.text.add("")
            return false
        }
        return super.dispatchPopulateAccessibilityEvent(event)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(hideRunnable)
        slideAnim?.cancel()
        geoAnim?.cancel()
        alphaAnim?.cancel()
        dimAnim?.cancel()
    }

    // ------------------------------------------------------------------ inner views

    /** Geometry of all moving parts (A11 ChangeBounds targets). */
    private class Geo {
        val mute = RectF()
        val main = RectF()
        val expand = RectF()
        val col = Array(3) { RectF() }
        var muteFrac = 0f
        var clickTop = 0f
        var fill = CARD_FILL
        var stroke = CARD_STROKE

        fun set(o: Geo) {
            mute.set(o.mute); main.set(o.main); expand.set(o.expand)
            for (i in 0..2) col[i].set(o.col[i])
            muteFrac = o.muteFrac; clickTop = o.clickTop; fill = o.fill; stroke = o.stroke
        }

        fun lerp(a: Geo, b: Geo, t: Float, ev: ArgbEvaluator) {
            lerpRect(mute, a.mute, b.mute, t)
            lerpRect(main, a.main, b.main, t)
            lerpRect(expand, a.expand, b.expand, t)
            for (i in 0..2) lerpRect(col[i], a.col[i], b.col[i], t)
            muteFrac = a.muteFrac + (b.muteFrac - a.muteFrac) * t
            clickTop = b.clickTop
            fill = ev.evaluate(t, a.fill, b.fill) as Int
            stroke = ev.evaluate(t, a.stroke, b.stroke) as Int
        }

        private fun lerpRect(o: RectF, a: RectF, b: RectF, t: Float) {
            o.set(
                a.left + (b.left - a.left) * t, a.top + (b.top - a.top) * t,
                a.right + (b.right - a.right) * t, a.bottom + (b.bottom - a.bottom) * t,
            )
        }
    }

    /** iv_control_volume: the 180 x 162 expand / collapse button. */
    private inner class ExpandButton(context: Context) : View(context) {
        var expanded = false
            set(v) {
                field = v
                contentDescription = context.getString(if (v) R.string.smartiscan_vol_cd_collapse else R.string.smartiscan_vol_cd_expand)
                invalidate()
            }

        init {
            isClickable = true
            contentDescription = context.getString(R.string.smartiscan_vol_cd_expand)
        }

        override fun onDraw(c: Canvas) {
            val d = art.get(if (expanded) "ic_smartisan_volume_new_close" else "ic_smartisan_volume_new_open")
            val half = px(45f)
            val cx = width / 2f
            val cy = height / 2f
            if (d != null) {
                d.setBounds((cx - half).roundToInt(), (cy - half).roundToInt(), (cx + half).roundToInt(), (cy + half).roundToInt())
                d.draw(c)
            } else {
                val p = Paint(Paint.ANTI_ALIAS_FLAG)
                p.style = Paint.Style.STROKE
                p.strokeWidth = px(5f)
                p.strokeCap = Paint.Cap.ROUND
                p.color = 0x80000000.toInt()
                val dx = if (expanded) -px(8f) else px(8f)
                c.drawLine(cx + dx, cy - px(16f), cx - dx, cy, p)
                c.drawLine(cx - dx, cy, cx + dx, cy + px(16f), p)
            }
        }
    }

    /** fl_root: places the cards and controls from [geoCur] and draws the card backgrounds under them. */
    private inner class PanelRoot(context: Context) : ViewGroup(context) {
        init {
            clipChildren = false
            clipToPadding = false
            setWillNotDraw(false)
            addView(muteView)
            addView(clickMute)
            addView(expandBtn)
            columns.forEach { addView(it) }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        }

        private fun place(v: View, l: Float, t: Float, r: Float, b: Float) {
            val li = l.roundToInt()
            val ti = t.roundToInt()
            val ri = max(r.roundToInt(), li)
            val bi = max(b.roundToInt(), ti)
            v.measure(
                MeasureSpec.makeMeasureSpec(ri - li, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(bi - ti, MeasureSpec.EXACTLY),
            )
            v.layout(li, ti, ri, bi)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val g = geoCur
            place(muteView, g.mute.left, g.mute.top, g.mute.right, g.mute.bottom)
            muteView.muteFraction = g.muteFrac
            place(clickMute, g.mute.left, g.clickTop, g.mute.right, g.clickTop + px(126f))
            val cy = (g.expand.top + g.expand.bottom) / 2f
            place(expandBtn, g.expand.left, cy - px(81f), g.expand.right, cy + px(81f))
            for (i in 0..2) place(columns[i], g.col[i].left, g.col[i].top, g.col[i].right, g.col[i].bottom)
        }

        override fun dispatchDraw(canvas: Canvas) {
            drawCard(canvas, geoCur.mute, CARD_FILL, CARD_STROKE)
            drawCard(canvas, geoCur.expand, CARD_FILL, CARD_STROKE)
            drawCard(canvas, geoCur.main, geoCur.fill, geoCur.stroke)
            super.dispatchDraw(canvas)
        }

        private fun drawCard(c: Canvas, r: RectF, fill: Int, stroke: Int) {
            if (r.isEmpty) return
            art.get("ic_smartisan_volume_panel_shadow_bg")?.let {
                it.setBounds(
                    (r.left - px(41f)).roundToInt(), (r.top - px(71f)).roundToInt(),
                    (r.right + px(41f)).roundToInt(), (r.bottom + px(71f)).roundToInt(),
                )
                it.draw(c)
            }
            val rad = px(24f)
            cardPaint.reset()
            cardPaint.isAntiAlias = true
            cardPaint.color = fill
            c.drawRoundRect(r, rad, rad, cardPaint)
            cardPaint.style = Paint.Style.STROKE
            cardPaint.strokeWidth = max(1f, px(1f))
            cardPaint.color = stroke
            val half = cardPaint.strokeWidth / 2f
            c.drawRoundRect(r.left + half, r.top + half, r.right - half, r.bottom - half, rad, rad, cardPaint)
        }
    }

    companion object {
        /** A11 mute durations in seconds, index 0 (15 minutes) .. 11 (8 hours); [VolumePanelHost.startMute] gets one of these or 0. */
        val MUTE_STEPS_SEC: LongArray = VolumeMuteView.MUTE_STEPS_SEC

        private const val ENTER_TX = 144f
        private const val DIM_ALPHA = 0x14
        private const val CARD_FILL = 0xFAFFFFFF.toInt()
        private const val CARD_STROKE = 0x26000000
        private const val CARD_BLUE_FILL = 0xFFE8F2FF.toInt()
        private const val CARD_BLUE_STROKE = 0xFF669ADF.toInt()

        private val ART_NAMES = listOf(
            "ic_smartisan_volume_panel_shadow_bg", "ic_smartisan_volume_new_open", "ic_smartisan_volume_new_close",
            "mute_close", "mute_active", "mute_time_btn_bg", "mute_time_btn_bg_close",
            "mute_timer_progress_full_bridge", "mute_timer_progress_bridge",
            "mute_time_tick_mark_track_blue", "mute_time_tick_mark_track_gray",
            "ic_smartisan_volume_panel_open_blue_mark", "ic_smartisan_volume_panel_open_blue_mark_normal",
            "ic_smartisan_volume_panel_close_mark", "ic_smartisan_volume_panel_close_mark_normal",
            "ic_smartisan_volume_panel_ring_High", "ic_smartisan_volume_panel_ring_middle",
            "ic_smartisan_volume_panel_ring_small", "ic_smartisan_volume_panel_vibrate",
            "ic_smartisan_volume_panel_ringtone_mute", "ic_smartisan_volume_panel_media_open",
            "ic_smartisan_volume_panel_media_close", "headset_active", "headset", "wireless_headset_active",
            "wireless_headset", "ic_smartisan_volume_panel_alarm_open", "ic_smartisan_volume_panel_alarm_close",
            "ic_smartisan_volume_panel_call_open", "ic_smartisan_volume_panel_call_close",
            "ic_smartisan_volume_panel_brightness_hight", "ic_smartisan_volume_panel_brightness_small",
            "ic_smartisan_volume_panel_brightness_close",
        )

        /** Theme keys this view reads (the host loads them into [VolumeStyle.art]): 33 system.volume.* drawables. */
        val THEME_KEYS: List<String> = ART_NAMES.map { VolumeArt.PREFIX + it }
    }
}
