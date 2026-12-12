package org.smartiscan.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import kotlin.math.max
import kotlin.math.roundToInt

/** What the charging animation needs from the theme and the system. Main thread. */
interface KeyguardChargeSource {
    /** keyguard.charge.default / keyguard.charge.moon as a blob region; null: no animation. */
    fun openVideo(moon: Boolean): AssetFileDescriptor?
    fun frameCount(): Int
    /** keyguard.charge.moon_frames frame [index]; called on the frame thread. */
    fun frame(index: Int): Drawable?
    /** Integer battery level (BatteryManager.BATTERY_PROPERTY_CAPACITY). */
    fun batteryLevel(): Int
    /** Started with the screen off: the animation puts the device back to sleep at the end (A11 gotoSleep). */
    fun goToSleep()
    fun onStopped()
}

/**
 * A11 ChargeAnimController / VideoChargeView / SimpleVideoChargeView / ComposeChargeView: full-screen black
 * layer with the charging video and the battery level; the moon style adds a screen-wide frame sequence and a
 * black cover that fades. Any touch stops it. Design pixels at 1080 width ([scale]).
 */
class KeyguardChargeView(
    context: Context,
    private val scale: Float,
    private val moon: Boolean,
    private val source: KeyguardChargeSource,
    fonts: (Int) -> Typeface,
) : FrameLayout(context) {
    private val main = Handler(Looper.getMainLooper())
    private val texture = TextureView(context)
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var videoW = 0
    private var videoH = 0
    private val battery = ChargeBatteryText(context, scale, moon, fonts).apply { visibility = GONE }
    private val frameView = ImageView(context)
    private val dimCover = View(context).apply { setBackgroundColor(Color.BLACK) }
    private var frameThread: HandlerThread? = null
    private var frameHandler: Handler? = null
    private var frameAnim: ValueAnimator? = null
    private var completeIndex = -1
    private var dimIn: ValueAnimator? = null
    private var dimOut: ValueAnimator? = null
    private var dimWake: ValueAnimator? = null
    private var dimSleep: ValueAnimator? = null
    private var repeats = 0
    private var screenOnAtStart = true
    private var levelAtStart = 0
    private var currentFrame = -1
    private var frameAnimStarted = false
    private var frameAnimCompleted = false
    var stopping = false
        private set
    var playing = false
        private set

    /** A11 getRepeatTimes: default style twice, moon once. */
    private val repeatTimes = if (moon) 1 else 2

    init {
        setBackgroundColor(Color.BLACK)
        addView(texture, LayoutParams(-1, -1, Gravity.CENTER))
        if (moon) {
            val w = resources.displayMetrics.widthPixels
            addView(frameView, LayoutParams(w, w, Gravity.CENTER))
        }
        addView(battery, LayoutParams(-1, -2).apply {
            // A11 getBatteryViewMargin: 929 (charge_battery_view) / 1812 (charge_battery_view_small)
            topMargin = ((if (moon) 1812f else 929f) * scale).roundToInt()
        })
        if (moon) addView(dimCover, LayoutParams(-1, -1))
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                surface = Surface(st)
                player?.setSurface(surface)
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                player?.setSurface(null)
                surface?.release()
                surface = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    /** VideoView sizing: the video fitted inside the screen, centred. */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (videoW > 0 && videoH > 0) {
            val w = measuredWidth
            val h = measuredHeight
            val f = minOf(w.toFloat() / videoW, h.toFloat() / videoH)
            texture.measure(MeasureSpec.makeMeasureSpec((videoW * f).roundToInt(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec((videoH * f).roundToInt(), MeasureSpec.EXACTLY))
        }
    }

    /** A11 VideoChargeView.startAnim. [screenOn]: KeyguardUpdateMonitor.isScreenOn at the start. */
    fun start(screenOn: Boolean): Boolean {
        val afd = source.openVideo(moon) ?: return false
        playing = true
        stopping = false
        screenOnAtStart = screenOn
        repeats = 0
        visibility = VISIBLE
        val mp = MediaPlayer()
        player = mp
        try {
            afd.use { mp.setDataSource(it) }
        } catch (e: Exception) {
            Log.w(TAG, "charge video: $e")
            stop(false)
            return false
        }
        surface?.let(mp::setSurface)
        mp.setOnVideoSizeChangedListener { _, w, h -> videoW = w; videoH = h; requestLayout() }
        mp.setOnErrorListener { _, _, _ -> stop(false); true }
        mp.setOnCompletionListener { p ->
            p.start()
            if (++repeats >= repeatTimes) onRepeatedCompleted()
        }
        mp.setOnPreparedListener { p ->
            if (!playing || stopping) return@setOnPreparedListener
            p.start()
            if (moon) post { if (playing && !stopping) startFrameAnim() }
        }
        mp.prepareAsync()
        if (screenOn) startDimIn() else alpha = 1f
        if (moon) {
            dimCover.alpha = 1f
            if (!screenOn) startDimWake()
        }
        battery.visibility = GONE
        return true
    }

    /** First battery update (A11 QuickChargedEvent) shows the level; [decimal] 0..99. */
    fun setBattery(level: Int, decimal: Int) {
        if (!playing) return
        battery.visibility = VISIBLE
        battery.set(level, decimal)
        if (moon && level == 100 && levelAtStart != 100 && !frameAnimCompleted && frameAnimStarted &&
                frameAnim?.isRunning != true) startCompleteFrames()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (playing && !stopping) stop(true)
        return true
    }

    /** A11 stopAnim(withDim): 200 ms fade, or at once. */
    fun stop(withDim: Boolean) {
        if (!playing || stopping) return
        dimWake?.cancel(); frameAnim?.cancel(); dimSleep?.cancel()
        if (withDim) {
            stopping = true
            dimIn?.cancel()
            dimOut = ValueAnimator.ofFloat(alpha, 0f).apply {
                duration = 200
                addUpdateListener { alpha = it.animatedValue as Float }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) { finish() }
                })
                start()
            }
        } else {
            stopping = true
            finish()
        }
    }

    private fun finish() {
        player?.let { p -> p.setOnCompletionListener(null); try { p.stop() } catch (_: IllegalStateException) {}; p.release() }
        player = null
        frameThread?.quitSafely()
        frameThread = null
        frameHandler = null
        frameView.setImageDrawable(null)
        completeIndex = -1
        visibility = GONE
        playing = false
        stopping = false
        source.onStopped()
    }

    private fun startDimIn() {
        alpha = 0f
        dimIn = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200
            addUpdateListener { alpha = it.animatedValue as Float }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    // ComposeChargeView.onDimInAnimEnd: the cover fades after the fade in
                    if (!cancelled && moon && screenOnAtStart) startDimWake()
                }
            })
            start()
        }
    }

    private val coverCurve = PathInterpolator(0.33f, 0f, 0.66f, 1f)

    /** ComposeChargeView.startDimWakeAnim: black cover 1 -> 0 in 1500 ms. */
    private fun startDimWake() {
        dimWake = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 1500
            interpolator = coverCurve
            addUpdateListener { dimCover.alpha = it.animatedValue as Float }
            start()
        }
    }

    /** A11 onVideoRepeatedCompleted. */
    private fun onRepeatedCompleted() {
        if (dimOut?.isRunning == true) return
        if (!screenOnAtStart) {
            if (moon) {
                // ComposeChargeView.startDimSleepAnim: cover 0 -> 1 in 1000 ms, then sleep
                dimSleep = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 1000
                    interpolator = coverCurve
                    addUpdateListener { dimCover.alpha = it.animatedValue as Float }
                    addListener(object : AnimatorListenerAdapter() {
                        private var cancelled = false
                        override fun onAnimationCancel(animation: Animator) { cancelled = true }
                        override fun onAnimationEnd(animation: Animator) {
                            if (cancelled) return
                            source.goToSleep(); stop(false)
                        }
                    })
                    start()
                }
            } else {
                source.goToSleep()
                stop(true)
            }
        } else {
            stop(true)
        }
    }

    // --- moon frames ---------------------------------------------------------------------------------------

    private fun frameWorker(): Handler {
        frameHandler?.let { return it }
        val t = HandlerThread("SmartiscanKgCharge").apply { start() }
        frameThread = t
        return Handler(t.looper).also { frameHandler = it }
    }

    /** Frames are decoded one at a time off the main thread (146 screen-wide frames do not fit in memory). */
    private fun showFrame(index: Int) {
        val h = frameWorker()
        h.removeCallbacksAndMessages(null)
        h.post {
            val d = source.frame(index) ?: return@post
            main.post { if (playing) frameView.setImageDrawable(d) }
        }
    }

    /**
     * ComposeChargeView.startFrameAnim: 0..1 over level / 100 * 2300 + 1000 ms, PathInterpolator(0.28, 0.2,
     * 0.75, 1); frame round((level == 100 ? count - 1 : level + 30) * progress).
     */
    private fun startFrameAnim() {
        val count = source.frameCount()
        if (count == 0) return
        currentFrame = -1
        levelAtStart = source.batteryLevel()
        frameAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ((levelAtStart / 100f) * 2300f + 1000f).toLong()
            interpolator = PathInterpolator(0.28f, 0.2f, 0.75f, 1f)
            addUpdateListener {
                val last = if (levelAtStart == 100) count - 1 else minOf(levelAtStart + 30, count - 1)
                val f = (last * (it.animatedValue as Float)).roundToInt()
                if (f != currentFrame) { currentFrame = f; showFrame(f) }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled && levelAtStart != 100 && battery.level == 100 && !frameAnimCompleted) startCompleteFrames()
                }
            })
            start()
        }
        frameAnimStarted = true
    }

    /** ComposeChargeView.startCompleteFrameAnim: the remaining frames at 33 ms each, once. */
    private fun startCompleteFrames() {
        if (frameAnimCompleted) return
        frameAnimCompleted = true
        val count = source.frameCount()
        completeIndex = currentFrame + 1
        val step = object : Runnable {
            override fun run() {
                if (!playing || completeIndex !in 0 until count) return
                showFrame(completeIndex)
                completeIndex++
                main.postDelayed(this, 33)
            }
        }
        main.post(step)
    }

    private companion object {
        const val TAG = "SmartiscanKgCharge"
    }
}

/**
 * A11 charge_battery_view (180 / 48 / 72 px, weights 500 / 700 / 900) and charge_battery_view_small (144 / 36 /
 * 54 px): integer centred, ".xx" right of it on its baseline, "%" right of it above the decimals (bottom 10).
 */
private class ChargeBatteryText(context: Context, private val scale: Float, small: Boolean, fonts: (Int) -> Typeface) :
    ViewGroup(context) {
    var level = 0
        private set
    private val integer = text(if (small) 144f else 180f, Color.WHITE, fonts(500))
    private val decimal = text(if (small) 36f else 48f, 0x4DFFFFFF, fonts(700))
    private val percent = text(if (small) 54f else 72f, Color.WHITE, fonts(900)).apply { text = "%" }

    private fun text(px: Float, color: Int, tf: Typeface) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, px * scale)
        setTextColor(color)
        typeface = tf
        includeFontPadding = false
        maxLines = 1
    }

    init { addView(integer); addView(decimal); addView(percent) }

    /** A11 getIntegerStr / getDecimalStr. */
    fun set(level: Int, dec: Int) {
        this.level = level
        integer.text = level.toString()
        decimal.text = "." + when {
            dec <= 0 -> "00"
            dec < 10 -> "0$dec"
            else -> dec.toString().take(2)
        }
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val u = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        for (v in listOf(integer, decimal, percent)) v.measure(u, u)
        // RelativeLayout wrap_content: the integer row decides the height; % may rise above it
        setMeasuredDimension(w, integer.measuredHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val il = (w - integer.measuredWidth) / 2
        integer.layout(il, 0, il + integer.measuredWidth, integer.measuredHeight)
        val x = il + integer.measuredWidth
        // alignBaseline integer
        val dt = integer.baseline - decimal.baseline
        decimal.layout(x, dt, x + decimal.measuredWidth, dt + decimal.measuredHeight)
        // layout_above decimal, marginBottom 10
        val pb = dt - (10f * scale).roundToInt()
        percent.layout(x, pb - percent.measuredHeight, x + percent.measuredWidth, pb)
    }
}

/**
 * Decimals of the charging level. A11 TPageBatteryHelper reads the BMS capacity_raw (0.01 %), which A16 has
 * no public interface for: here the time of the last whole percent step is extrapolated (00 until one step
 * has been seen), capped at 99.
 */
class ChargeDecimals {
    private var lastLevel = -1
    private var lastChange = 0L
    private var period = 0L

    fun update(level: Int, now: Long): Int {
        if (level != lastLevel) {
            if (lastLevel >= 0 && level == lastLevel + 1 && lastChange > 0) period = now - lastChange
            lastChange = if (lastLevel >= 0) now else 0L
            lastLevel = level
        }
        if (period <= 0 || lastChange == 0L || level >= 100) return 0
        return max(0, minOf(99, ((now - lastChange) * 100 / period).toInt()))
    }
}
