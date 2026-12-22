package org.smartiscan.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.Interpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** android.widget.Scroller's default ViscousFluid curve (A11 snaps use Scroller without an interpolator). */
object ViscousFluidInterpolator : Interpolator {
    private const val SCALE = 8f
    private val NORMALIZE = 1f / fluid(1f)
    private val OFFSET = 1f - NORMALIZE * fluid(1f)

    private fun fluid(input: Float): Float {
        var x = input * SCALE
        x = if (x < 1f) x - (1f - exp(-x)) else {
            val start = 0.36787944f
            start + (1f - exp(1f - x)) * (1f - start)
        }
        return x
    }

    override fun getInterpolation(input: Float): Float {
        val i = NORMALIZE * fluid(input)
        return if (i > 0) i + OFFSET else i
    }
}

/** What the A11 lockscreen asks of the native keyguard (adapter). Main thread, cached state only. */
interface KeyguardHostCallbacks {
    /** KeyguardStateController.isMethodSecure (cached). */
    fun isSecure(): Boolean
    /** Secure swipe: show the unlock page at [progress] 0..1 (A11 min(3 * offset / H, 1)). */
    fun onUnlockPageProgress(progress: Float)
    /** Secure swipe finished: the unlock page stays ([shown]) or is hidden again. */
    fun onUnlockPageSettled(shown: Boolean)
    /** Non-secure swipe started: show what is behind the keyguard (A11 shows the desktop). */
    fun onSlideStart()
    /** Non-secure swipe sprang back. */
    fun onSlideCancelled()
    /** Non-secure swipe finished off screen: dismiss the keyguard. */
    fun onUnlock()
    /**
     * The lockscreen started its final slide off screen (non-secure snapToTop, or the verified
     * slideOut): A11 posts action_keyguard_to_dismiss now so the desktop rises mid-slide.
     */
    fun onUnlockSlideStart()
    fun onLaunchCamera()
    /** Wallpaper-only mode (A11 hides the status bar). */
    fun onPureWallpaper(pure: Boolean)
}

/**
 * A11 KeyguardHostView touch handling and TPageMgr pages: swipe up to unlock, right to the widget page, left
 * to the camera. Moves the external wallpaper, blur and black layers in the shade window. Design pixels scale
 * with [KeyguardStyle.scale].
 */
class KeyguardHostLayout(
    context: Context,
    private val style: KeyguardStyle,
    private val callbacks: KeyguardHostCallbacks,
    widgetCallbacks: KeyguardWidgetCallbacks,
) : FrameLayout(context) {
    val main = KeyguardMainView(context, style)
    /** widget_container: weather, music, recorder and torch (KeyguardWidgetPage). */
    val widgetPage = KeyguardWidgetPage(context, style, widgetCallbacks).apply { alpha = 0f }
    private val music = KeyguardMusicSource(context, widgetPage.music, widgetCallbacks)
    private val weather = KeyguardWeatherSource(context, widgetPage.weather)
    private val cameraSplash = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY }
    private val cameraPage = FrameLayout(context).apply {
        setBackgroundColor(Color.BLACK)
        addView(cameraSplash, LayoutParams(-1, -1))
        visibility = INVISIBLE
    }

    /** Layers below the shade panel: wallpaper and blur move with the page; [blackLayer] is alpha_layer. */
    var wallpaperLayer: View? = null
    var blurLayer: KeyguardBlurView? = null
    var blackLayer: View? = null

    private fun px(v: Float) = v * style.scale
    private val deadX get() = px(30f)
    private val deadY get() = px(60f)
    private val snapVelocity get() = px(700f)

    private enum class Page { MAIN, WIDGET, CAMERA }
    private var page = Page.MAIN
    private var state = 0 // A11: 0 idle, 1 down, 2 vertical, 6 horizontal
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var horizontalDead = -1f
    private var slideOffset = 0f
    private var pageOffset = 0f
    private var velocity: VelocityTracker? = null
    private var animator: ValueAnimator? = null
    private var pageAnimator: ValueAnimator? = null
    private var secureSlide = false
    private var pure = false
    private var lastClick = 0L
    /** The DOWN reached this view: no button below took it (A11 KeyguardHostView.onTouchEvent). */
    private var selfDown = false

    init {
        addView(cameraPage, LayoutParams(-1, -1))
        addView(widgetPage, LayoutParams(-1, -1))
        addView(main, LayoutParams(-1, -1))
        main.widgetButton.setOnClickListener { if (calm()) switchTo(Page.WIDGET, 0f) }
        main.cameraButton.setOnClickListener { if (calm()) switchTo(Page.CAMERA, 0f) }
        widgetPage.music.controls = music
        applyPages()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        music.start()
        weather.start()
    }

    override fun onDetachedFromWindow() {
        music.stop()
        weather.stop()
        super.onDetachedFromWindow()
    }

    fun setCameraSplash(d: Drawable?) { cameraSplash.setImageDrawable(d) }

    /**
     * The camera curtain lives in [layer] (shade window, outside KeyguardRootView) so that it stays on screen
     * while the native occlusion transition fades the lockscreen, as A11 keeps camera_splash until the camera
     * shows. The adapter hides [layer] once the camera occludes the keyguard.
     */
    fun attachCameraLayer(layer: FrameLayout) {
        (cameraPage.parent as? android.view.ViewGroup)?.removeView(cameraPage)
        layer.addView(cameraPage, LayoutParams(-1, -1))
    }

    private fun calm(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastClick < 200) return false
        lastClick = now
        return animator?.isRunning != true && pageAnimator?.isRunning != true
    }

    val busy: Boolean get() = state != 0 || animator?.isRunning == true || pageAnimator?.isRunning == true

    /** A11 slideDownAndLock(false) + resetTPageToMain + setBackgroundBlur(0), screen off / keyguard shown again. */
    fun reset() {
        animator?.cancel(); pageAnimator?.cancel()
        state = 0
        slideOffset = 0f
        page = Page.MAIN
        pageOffset = 0f
        secureSlide = false
        moveSlide(0f)
        applyPages()
        blurLayer?.reset()
        main.showTime(false)
        setPure(false, false)
    }

    // --- touch ---------------------------------------------------------------------------------------------

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        // Buttons keep their clicks; any slide beyond the dead zones belongs to the host.
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) { selfDown = false; track(ev); return false }
        track(ev)
        return state == 2 || state == 6
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked != MotionEvent.ACTION_DOWN) track(ev)
        else {
            selfDown = true
            if (page == Page.WIDGET && state == 1) widgetPage.onTouchDown(ev)
        }
        return true
    }

    private fun track(ev: MotionEvent) {
        if (velocity == null) velocity = VelocityTracker.obtain()
        velocity?.addMovement(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (animator?.isRunning == true || pageAnimator?.isRunning == true) { state = 0; return }
                state = 1
                downX = ev.x; downY = ev.y; downTime = ev.eventTime
                horizontalDead = -1f
                if (page == Page.MAIN && !pure) main.pressZoom(true)
            }
            MotionEvent.ACTION_MOVE -> move(ev)
            MotionEvent.ACTION_UP -> { up(ev); recycle() }
            MotionEvent.ACTION_CANCEL -> {
                if (state != 0) release(0f, 0f)
                state = 0; main.pressZoom(false); widgetPage.onTouchUp(); recycle()
            }
        }
    }

    private fun recycle() { velocity?.recycle(); velocity = null }

    private fun move(ev: MotionEvent) {
        if (state == 0) return
        val offY = (downY - ev.y) - deadY
        var offX = downX - ev.x
        if (state == 1) {
            if (offY > 0 && page != Page.CAMERA) {
                state = 2
                secureSlide = callbacks.isSecure()
                if (!secureSlide) callbacks.onSlideStart()
                main.pressZoom(false)
                widgetPage.onTouchUp()
            } else if (abs(offX) > deadX && !main.rebootLocked && dock == null) {
                state = 6
                horizontalDead = deadX
                main.pressZoom(false)
                widgetPage.onTouchUp()
            } else return
        }
        if (state == 2) {
            slide(maxOf(offY, 0f))
        } else if (state == 6) {
            // Dead-zone fade: 30 px eaten over about 20 events instead of a jump.
            offX = if (offX > 0) offX - maxOf(horizontalDead, 0f) else offX + maxOf(horizontalDead, 0f)
            if (horizontalDead >= 0f) horizontalDead -= deadX / 20f
            setPageOffset(offX)
        }
    }

    private fun up(ev: MotionEvent) {
        main.pressZoom(false)
        val vt = velocity
        vt?.computeCurrentVelocity(1000)
        val vx = vt?.xVelocity ?: 0f
        val vy = vt?.yVelocity ?: 0f
        widgetPage.onTouchUp()
        if (state == 1 && page == Page.WIDGET) {
            // A11 TPageMgr.onClick: a short tap (< 200 ms, < 25 px, contact size < 0.7) on a widget container.
            if (selfDown && ev.eventTime - downTime < 200 && abs(ev.x - downX) < px(25f) &&
                    abs(ev.y - downY) < px(25f) && ev.size < 0.7f) widgetPage.onClick(ev)
            state = 0
            return
        }
        if (state == 1) {
            val dt = ev.eventTime - downTime
            // A button below took the DOWN (its own click): not a tap on the wallpaper.
            if (selfDown && dt < 200 && abs(ev.x - downX) < px(25f) && abs(ev.y - downY) < px(25f) && page == Page.MAIN &&
                    !main.rebootLocked && dock == null) {
                setPure(!pure, true)
            } else if (pure) {
                setPure(false, true)
            }
            state = 0
            return
        }
        release(vx, vy)
        state = 0
    }

    private fun release(vx: Float, vy: Float) {
        if (state == 2) releaseSlide(vy) else if (state == 6) releasePage(vx)
    }

    // --- vertical: unlock ----------------------------------------------------------------------------------

    private val screenH get() = height.toFloat()

    private fun slide(offset: Float) {
        slideOffset = offset
        if (secureSlide) {
            val p = min(3f * offset / screenH, 1f)
            callbacks.onUnlockPageProgress(p)
            blurLayer?.setProgress(p)
            main.setShowTimeProgress(p)
            // A11: sliding up on the widget page returns to the main page.
            if (page == Page.WIDGET) { pageOffset = -width * (1f - p); applyPages() }
        } else {
            moveSlide(offset)
        }
    }

    /** A11 slideLockScreen: page, wallpaper, blur and widget page 1:1; alpha_layer 255 - offset / 2160 * 255. */
    private fun moveSlide(offset: Float) {
        val t = -offset
        main.translationY = t
        dock?.translationY = t
        widgetPage.translationY = t
        wallpaperLayer?.translationY = t
        blurLayer?.translationY = t
        blackLayer?.let {
            val length = px(2160f)
            val a = if (offset <= 0f) 0f else maxOf(1f / 255f, 1f - offset / length)
            it.alpha = a
            it.visibility = if (offset > 0f) VISIBLE else INVISIBLE
        }
    }

    private fun releaseSlide(vy: Float) {
        val offset = slideOffset
        val h = screenH
        val currentY = h - offset
        val toTop = px(-200f)
        when {
            vy > snapVelocity -> {
                val d = min(sqrt(abs(offset * 500f)), min(300f, abs(offset * 1500f / vy)))
                animateSlide(offset, 0f, d.toLong(), AccelerateInterpolator(1f), false)
            }
            vy < -snapVelocity && offset > px(100f) -> snapToTop(currentY, toTop, vy)
            offset < h / 4f -> {
                val d = min(300f, offset.toDouble().pow(0.25).toFloat() * 79.77f)
                animateSlide(offset, 0f, d.toLong(), ViscousFluidInterpolator, false)
            }
            else -> snapToTop(currentY, toTop, (px(-158f) - currentY) * 2f)
        }
    }

    private fun snapToTop(currentY: Float, toTop: Float, vy: Float) {
        val from = slideOffset
        val to = screenH - toTop
        val d = if (secureSlide) (abs((toTop - currentY) * 1200f / vy)).coerceIn(250f, 600f) else 300f
        if (!secureSlide) callbacks.onUnlockSlideStart()
        animateSlide(from, to, d.toLong(), ViscousFluidInterpolator, true)
    }

    private fun animateSlide(from: Float, to: Float, duration: Long, interpolator: Interpolator, unlock: Boolean) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(from, to).apply {
            this.duration = duration
            this.interpolator = interpolator
            addUpdateListener { slide(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    if (secureSlide) {
                        callbacks.onUnlockPageSettled(unlock)
                        if (!unlock) { blurLayer?.setProgress(0f); main.setShowTimeProgress(0f) }
                    } else if (unlock) {
                        callbacks.onUnlock()
                    } else {
                        callbacks.onSlideCancelled()
                    }
                }
            })
            start()
        }
    }

    /**
     * A11 snapToTopDismiss after the unlock page verified: the whole lockscreen (page, wallpaper, blur) slides
     * up off the screen with the unlock page, [duration] ms ViscousFluid.
     */
    fun slideOut(duration: Long) {
        animator?.cancel()
        callbacks.onUnlockSlideStart()
        val from = slideOffset
        animator = ValueAnimator.ofFloat(from, screenH + px(200f)).apply {
            this.duration = duration
            interpolator = ViscousFluidInterpolator
            addUpdateListener { moveSlide(it.animatedValue as Float); slideOffset = it.animatedValue as Float }
            start()
        }
    }

    /**
     * A11 shakeWithFingerprint (main page fingerprint failure): the page, wallpaper and blur go up 150 px in
     * 120 ms (quad ease out) and fall back in 550 ms (bounce ease out).
     */
    fun shakeForFingerprint() {
        if (busy || page != Page.MAIN) return
        animator?.cancel()
        val up = px(150f)
        val quadOut = Interpolator { t -> -t * (t - 2f) }
        val bounceOut = Interpolator { t ->
            when {
                t < 0.3636f -> 7.5625f * t * t
                t < 0.7272f -> { val x = t - 0.5455f; 7.5625f * x * x + 0.75f }
                t < 0.9091f -> { val x = t - 0.8182f; 7.5625f * x * x + 0.9375f }
                else -> { val x = t - 0.9545f; 7.5625f * x * x + 0.984375f }
            }
        }
        val rise = ValueAnimator.ofFloat(0f, up).apply { duration = 120; interpolator = quadOut }
        val fall = ValueAnimator.ofFloat(up, 0f).apply { duration = 550; interpolator = bounceOut }
        for (a in listOf(rise, fall)) a.addUpdateListener { v ->
            val t = -(v.animatedValue as Float)
            main.translationY = t; wallpaperLayer?.translationY = t; blurLayer?.translationY = t
        }
        rise.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) { fall.start() }
        })
        rise.start()
    }

    // --- horizontal: pages (TPageMgr) ----------------------------------------------------------------------

    /**
     * [pageOffset] is TPageMgr offset minus mGlobalOffsetX: MAIN 0, WIDGET -W, CAMERA +W (finger left positive);
     * main raw position = -pageOffset.
     */
    private fun setPageOffset(off: Float) {
        val w = width.toFloat()
        pageOffset = (targetOffset(page) + off).coerceIn(-w, w)
        applyPages()
    }

    private fun applyPages() {
        val w = width.toFloat().takeIf { it > 0f } ?: return
        val off = pageOffset
        val mainRaw = -off
        val p = mainRaw / w
        main.translationX = 0.6f * p * w
        main.alpha = if (abs(p) < 0.1f) 1f - 10f * abs(p) else 0f
        main.visibility = if (main.alpha > 0f && dock == null) VISIBLE else INVISIBLE
        val wRaw = -w - off
        val wp = wRaw / w
        if (abs(wp) > 0.9f) { widgetPage.alpha = 0f; widgetPage.translationX = wRaw }
        else { widgetPage.translationX = 0.6f * wp * w; widgetPage.alpha = 1f - abs(wp) * 10f / 9f }
        widgetPage.visibility = if (widgetPage.alpha > 0f) VISIBLE else INVISIBLE
        val o = w - off
        if (o > 0f && o < w) {
            val pre = 1f - o / w
            cameraPage.visibility = VISIBLE
            cameraPage.translationX = o
            cameraSplash.translationX = -o
            val s = 0.92f + 0.08f * pre
            cameraSplash.scaleX = s; cameraSplash.scaleY = s
            cameraPage.alpha = pre
        } else if (o <= 0f) {
            cameraPage.visibility = VISIBLE; cameraPage.translationX = 0f; cameraSplash.translationX = 0f
            cameraSplash.scaleX = 1f; cameraSplash.scaleY = 1f; cameraPage.alpha = 1f
        } else cameraPage.visibility = INVISIBLE
        if (!secureSlide || state != 2) blurLayer?.setProgress(abs(mainRaw) / w)
    }

    private fun releasePage(vx: Float) {
        val off = pageOffset - targetOffset(page)
        val target = when (page) {
            Page.MAIN -> when { off > 400f * style.scale -> Page.CAMERA; off < -200f * style.scale -> Page.WIDGET; else -> Page.MAIN }
            Page.WIDGET -> if (off > 200f * style.scale) Page.MAIN else Page.WIDGET
            Page.CAMERA -> Page.CAMERA
        }
        switchTo(target, vx)
    }

    private fun targetOffset(p: Page): Float = when (p) { Page.MAIN -> 0f; Page.WIDGET -> -width.toFloat(); Page.CAMERA -> width.toFloat() }

    private fun switchTo(target: Page, vx: Float) {
        val from = pageOffset
        val to = targetOffset(target)
        val delta = to - from
        // vx is finger velocity (right positive); offset grows when the finger moves left.
        val v = -vx
        var duration = if (v == 0f || (v > 0) == (delta > 0)) abs(delta).toDouble().pow(0.25).toFloat() * 79.77f
            else abs(delta / v) * 1000f * 0.8f
        duration = min(duration, 200f)
        if (target == Page.CAMERA) callbacks.onLaunchCamera()
        pageAnimator?.cancel()
        pageAnimator = ValueAnimator.ofFloat(from, to).apply {
            this.duration = duration.toLong()
            interpolator = LinearInterpolator()
            addUpdateListener { pageOffset = it.animatedValue as Float; applyPages() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    page = target
                    blurLayer?.setProgress(if (target == Page.MAIN) 0f else 1f)
                }
            })
            start()
        }
    }

    // --- A11 WirelessChargingDisplay (dock clock while charging) -------------------------------------------

    /** The clock page that replaces the main page while charging (A11 keyguard_content GONE). */
    var dock: KeyguardDockView? = null
        private set

    fun showDock(view: KeyguardDockView) {
        dock?.let { removeView(it) }
        dock = view
        addView(view, indexOfChild(main) + 1, LayoutParams(-1, -1))
        view.translationY = main.translationY
        if (page != Page.MAIN) { pageOffset = 0f; page = Page.MAIN; applyPages() }
        main.visibility = INVISIBLE
    }

    fun hideDock() {
        val d = dock ?: return
        removeView(d)
        dock = null
        applyPages()
    }

    // --- toast (A11 ToastKeyguard: shown inside the lockscreen, one at a time) -------------------------------

    private var toast: View? = null

    fun showToast(t: SystemToast, durationMs: Long) {
        toast?.let { removeView(it) }
        val v = t.view
        toast = v
        addView(v, LayoutParams(-2, -2, t.gravity).apply { bottomMargin = t.yOffset })
        t.enter().start()
        v.postDelayed({
            if (toast !== v) return@postDelayed
            t.exit().apply {
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (toast === v) { removeView(v); toast = null }
                    }
                })
                start()
            }
        }, durationMs)
    }

    // --- pure wallpaper ------------------------------------------------------------------------------------

    private fun setPure(value: Boolean, animate: Boolean) {
        if (pure == value) return
        pure = value
        if (value) main.hideTime(animate) else main.showTime(animate)
        callbacks.onPureWallpaper(value)
    }

}
