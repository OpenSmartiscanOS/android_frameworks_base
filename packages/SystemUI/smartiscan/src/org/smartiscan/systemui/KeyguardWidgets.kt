package org.smartiscan.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/** What the widget page asks of the native SystemUI (adapter). Main thread. */
interface KeyguardWidgetCallbacks {
    /** FlashlightController.setFlashlight. */
    fun setTorch(on: Boolean)
    /** Starts [intent] after the keyguard is dismissed (A11 dismissKeyguardOnNextActivity). */
    fun launchDismissingKeyguard(intent: android.content.Intent)
    fun showToast(text: CharSequence)
}

/** One A11 Track as shown on the card. [state] is a PlaybackState state; [maskColor] opaque or 0. */
data class KeyguardTrack(
    val packageName: String?,
    val title: String?,
    val artist: String?,
    val artwork: Bitmap?,
    val maskColor: Int,
    val state: Int,
)

/** A11 WeatherBatteryHelper.WeatherInfo; temperatures already in the user's unit. */
data class KeyguardWeather(val code: Int, val temp: Int, val fahrenheit: Boolean, val aqi: Int, val city: String?)

/**
 * A11 TouchScaleAnimHelper: press feedback of a widget container, [scale] in [duration] ms with a default
 * DecelerateInterpolator, back to 1 on release.
 */
private class TouchScale(private val view: View, private val scale: Float, private val duration: Long) {
    private var down = false
    private var anim: ValueAnimator? = null
    fun down() {
        if (down) return
        down = true
        start(view.scaleX, scale)
    }
    fun up() {
        if (!down) return
        down = false
        if (view.scaleX != 1f) start(view.scaleX, 1f) else anim?.cancel()
    }
    private fun start(from: Float, to: Float) {
        anim?.cancel()
        anim = ValueAnimator.ofFloat(from, to).apply {
            interpolator = DecelerateInterpolator()
            duration = this@TouchScale.duration
            addUpdateListener { val s = it.animatedValue as Float; view.scaleX = s; view.scaleY = s }
            start()
        }
    }
}

/** RoundCornerLayout (tpage_round_corner_mask: quarter circles of 36 px) as an outline clip. */
private class RoundOutline(private val radius: () -> Float) : ViewOutlineProvider() {
    override fun getOutline(view: View, outline: Outline) {
        outline.setRoundRect(0, 0, view.width, view.height, radius())
    }
}

/**
 * A11 widget_container (tpage_widgets_layout): weather and battery, music card, recorder and torch tiles, unlock
 * handle. Positions are the A11 RelativeLayout values in design pixels; the music panel animation
 * (TpageMusicAnimHelper) changes [panelTransY], [tileTop] and [tileHeight] and lays out again each frame.
 */
class KeyguardWidgetPage(
    context: Context,
    private val style: KeyguardStyle,
    private val callbacks: KeyguardWidgetCallbacks,
) : ViewGroup(context) {
    private fun px(v: Float) = (v * style.scale).roundToInt()
    private fun art(key: String) = style.artwork[key]?.newDrawable(resources)?.mutate()

    val weather = KeyguardWeatherView(context, style)
    val music = KeyguardMusicCard(context, style, callbacks)
    /** recorder_container: kept empty and invisible while the system has no recorder service. */
    private val recorder = View(context).apply {
        setBackgroundColor(0x33FFFFFF)
        visibility = INVISIBLE
    }
    private val torchIcon = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY }
    private val torch = FrameLayout(context).apply {
        setBackgroundColor(0x33FFFFFF)
        addView(torchIcon, FrameLayout.LayoutParams(px(138f), px(138f),
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = px(48f) })
    }
    private val handle = ImageView(context)

    private val musicScale = TouchScale(music, 1.03f, 300)
    private val recorderScale = TouchScale(recorder, 1.03f, 300)
    private val torchScale = TouchScale(torch, 1.08f, 200)

    // TpageMusicAnimHelper state (device pixels)
    private var panelTransY = 0
    private var tileTop = px(48f)
    private var tileHeight = px(384f)
    private var musicExtended = false
    private var musicAnim: ValueAnimator? = null

    private var torchOn = false
    private var torchAnim: ValueAnimator? = null
    private var batteryLevel = 100

    init {
        clipChildren = false
        for (v in listOf(music, recorder, torch)) {
            v.outlineProvider = RoundOutline { 36f * style.scale }
            v.clipToOutline = true
        }
        addView(weather)
        addView(music)
        addView(recorder)
        addView(torch)
        addView(handle)
        torchIcon.setImageDrawable(art("keyguard.torch.off"))
        setLightWallpaper(false)
    }

    /** A11 TPageWidgetMgr.updateWallpaperTheme: dark handle on a light wallpaper. */
    fun setLightWallpaper(light: Boolean) {
        handle.setImageDrawable(art(if (light) "keyguard.widget.unlock_handle_dark" else "keyguard.widget.unlock_handle"))
    }

    // --- layout ----------------------------------------------------------------------------------------------

    private val cardLeft get() = px(96f)
    private val cardWidth get() = width - 2 * px(96f)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val cw = w - 2 * px(96f)
        fun exact(v: View, vw: Int, vh: Int) =
            v.measure(MeasureSpec.makeMeasureSpec(vw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(vh, MeasureSpec.EXACTLY))
        exact(weather, cw, px(280f))
        exact(music, cw, cw + panelTransY)
        val rw = px(600f)
        exact(recorder, rw, tileHeight)
        exact(torch, cw - rw - px(48f), tileHeight)
        handle.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val left = cardLeft
        val wTop = px(297f)
        weather.layout(left, wTop, left + weather.measuredWidth, wTop + weather.measuredHeight)
        val mTop = wTop + weather.measuredHeight + px(3f)
        music.layout(left, mTop, left + music.measuredWidth, mTop + music.measuredHeight)
        val tTop = mTop + music.measuredHeight + tileTop
        recorder.layout(left, tTop, left + recorder.measuredWidth, tTop + recorder.measuredHeight)
        val torchLeft = left + recorder.measuredWidth + px(48f)
        torch.layout(torchLeft, tTop, torchLeft + torch.measuredWidth, tTop + torch.measuredHeight)
        val hw = handle.measuredWidth
        handle.layout((width - hw) / 2, height - handle.measuredHeight, (width + hw) / 2, height)
    }

    // --- touch (A11 TPageWidgetMgr, events from the host) ----------------------------------------------------

    private fun inside(v: View, ev: MotionEvent): Boolean {
        if (v.visibility != VISIBLE) return false
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return ev.rawX >= loc[0] && ev.rawX < loc[0] + v.width && ev.rawY >= loc[1] && ev.rawY < loc[1] + v.height
    }

    fun onTouchDown(ev: MotionEvent) {
        when {
            inside(torch, ev) -> torchScale.down()
            inside(music, ev) -> musicScale.down()
            inside(recorder, ev) -> recorderScale.down()
        }
    }

    fun onTouchUp() { torchScale.up(); musicScale.up(); recorderScale.up() }

    /** A11 TPageWidgetMgr.onClick: a short tap on a container (not on its buttons). */
    fun onClick(ev: MotionEvent) {
        when {
            inside(music, ev) -> onMusicClick()
            inside(torch, ev) -> onTorchClick()
        }
    }

    // --- torch -----------------------------------------------------------------------------------------------

    private fun onTorchClick() {
        val on = !torchOn
        if (on && batteryLevel <= 1) {
            callbacks.showToast(context.getString(R.string.smartiscan_kg_torch_low_battery))
            return
        }
        callbacks.setTorch(on)
        // A11 Utils.vibrateEffectWithPrivilege(1, 0): a short click.
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        setTorchState(on)
    }

    /**
     * A11 TPageWidgetMgr.setTorchState: the tile goes from white 0x33 to 0xFFDD33 opaque in 80 ms
     * (AccelerateInterpolator) when on, back in 70 ms when off. Also from FlashlightController changes.
     */
    fun setTorchState(on: Boolean) {
        if (torchOn == on) return
        torchOn = on
        torchIcon.setImageDrawable(art(if (on) "keyguard.torch.on" else "keyguard.torch.off"))
        torchAnim?.cancel()
        val (from, to) = if (on) 0xFFFFFF to 0xFFDD33 else 0xFFDD33 to 0xFFFFFF
        torchAnim = ValueAnimator.ofArgb(from, to).apply {
            duration = if (on) 80 else 70
            interpolator = AccelerateInterpolator()
            addUpdateListener {
                val color = (it.animatedValue as Int) and 0xFFFFFF
                val f = it.animatedFraction
                val alpha = if (on) (204f * f + 51f).toInt() else (255f - 204f * f).toInt()
                torch.setBackgroundColor((alpha shl 24) or color)
            }
            start()
        }
    }

    fun setBattery(level: Int, charging: Boolean, powerSave: Boolean) {
        batteryLevel = level
        weather.battery.set(level, powerSave)
    }

    // --- music panel (TpageMusicAnimHelper) ------------------------------------------------------------------

    private fun onMusicClick() {
        val extended = musicExtended
        musicAnim?.let { if (it.isRunning) it.end() }
        val panelH = max(music.panelHeight - 1, 0)
        val exH = px(384f)
        val conH = px(234f)
        val base = px(48f)
        val total = if (extended) 300f else 400f
        val dec2 = DecelerateInterpolator(2f)
        val dec15 = DecelerateInterpolator(1.5f)
        val over = OvershootInterpolator(1.1f)
        val dec = DecelerateInterpolator()
        musicAnim = ValueAnimator.ofFloat(0f, total).apply {
            duration = total.toLong()
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                if (!extended) {
                    val down = total * 0.7f
                    panelTransY = if (t > down) panelH else (panelH * dec2.getInterpolation(t / down)).toInt()
                    tileTop = ((panelH * over.getInterpolation(t / total)) - panelTransY + base).toInt()
                    val delay = total * 0.075f
                    val dur = total * 0.67f
                    tileHeight = when {
                        t < delay -> exH
                        t > delay + dur -> conH
                        else -> (exH - (exH - conH) * dec.getInterpolation((t - delay) / dur)).toInt()
                    }
                } else {
                    val up = total * 0.6f
                    panelTransY = if (t < up) (panelH * (1f - dec15.getInterpolation(t / up))).toInt() else 0
                    tileTop = ((panelH * (1f - over.getInterpolation(t / total))) - panelTransY + base).toInt()
                    val delay = total * 0.094f
                    val dur = total * 0.53f
                    tileHeight = when {
                        t < delay -> conH
                        t > delay + dur -> exH
                        else -> (conH + (exH - conH) * dec.getInterpolation((t - delay) / dur)).toInt()
                    }
                }
                music.panelTransY = panelTransY
                val f = a.animatedFraction
                val panelAlpha = if (extended) max(0f, 1f - (f.toDouble().pow(0.25) * 1.5).toFloat())
                    else f.toDouble().pow(4.0).toFloat()
                music.setPanelAlpha(panelAlpha)
                music.setAlbumButtonAlpha(if (extended) 1f - panelAlpha else max((1f - f) * 2f - 1f, 0f))
                requestLayout()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationStart(animation: Animator) {
                    if (extended) {
                        music.setPanelClickable(false)
                        music.setAlbumButtonVisible(true)
                        music.setAlbumButtonAlpha(0f)
                    } else {
                        music.setPanelVisible(true)
                    }
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (extended) {
                        music.setAlbumButtonVisible(true)
                        music.setAlbumButtonAlpha(1f)
                        music.setPanelVisible(false)
                    } else {
                        music.setAlbumButtonVisible(false)
                        music.setPanelClickable(true)
                    }
                }
            })
            start()
        }
        musicExtended = !extended
    }
}

/**
 * A11 TPageMusicWidget (tpage_music_widget_view): square cover with the bottom third gradient, app icon,
 * track and singer, the play key on the cover, and the prev / play / next panel below the cover.
 */
class KeyguardMusicCard(
    context: Context,
    private val style: KeyguardStyle,
    private val callbacks: KeyguardWidgetCallbacks,
) : ViewGroup(context) {
    private fun px(v: Float) = (v * style.scale).roundToInt()
    private fun art(key: String) = style.artwork[key]?.newDrawable(resources)?.mutate()

    /** Set by the music source; transport calls go through it. */
    var controls: KeyguardMusicControls? = null

    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        visibility = INVISIBLE
    }
    private val prev = button(R.string.smartiscan_kg_previous_song)
    private val play = button(R.string.smartiscan_kg_play)
    private val next = button(R.string.smartiscan_kg_next_song)
    private val cover = CoverView(context)
    private val iconBox = FrameLayout(context).apply {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) { outline.setOval(0, 0, view.width, view.height) }
        }
        clipToOutline = true
    }
    private val icon = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val albumPlay = View(context).apply { contentDescription = context.getString(R.string.smartiscan_kg_play) }
    private val title = text(52.5f, Color.WHITE, style.boldFont, R.string.smartiscan_kg_track_name)
    private val singer = text(32.5f, 0xCCFFFFFF.toInt(), style.textFont, R.string.smartiscan_kg_singer_name)

    var panelTransY = 0
    val panelHeight get() = panel.height

    private var track: KeyguardTrack? = null
    private var downTime = 0L
    private var downX = 0f
    private var downY = 0f
    private var cancelClick = false
    private var cool = true
    private var lastCalm = 0L
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private fun button(desc: Int) = View(context).apply {
        contentDescription = context.getString(desc)
        isClickable = true
    }

    private fun text(sizePx: Float, color: Int, font: Typeface, desc: Int) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx * style.scale)
        setTextColor(color)
        typeface = font
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.MARQUEE
        marqueeRepeatLimit = -1
        isHorizontalFadingEdgeEnabled = true
        gravity = Gravity.START
        contentDescription = context.getString(desc)
        isSelected = true // marquee without focus
    }

    init {
        clipChildren = false
        setBackgroundColor(0x33FFFFFF)
        val bs = px(138f)
        panel.addView(prev, LinearLayout.LayoutParams(bs, bs))
        panel.addView(play, LinearLayout.LayoutParams(bs, bs).apply { leftMargin = px(90f); rightMargin = px(90f) })
        panel.addView(next, LinearLayout.LayoutParams(bs, bs))
        prev.background = states("keyguard.music.prev")
        next.background = states("keyguard.music.next")
        iconBox.addView(icon, FrameLayout.LayoutParams(-1, -1))
        addView(panel)
        addView(cover)
        addView(iconBox)
        addView(albumPlay)
        addView(title)
        addView(singer)
        prev.setOnClickListener { if (!clickInvalid() && coolDown()) controls?.previous() }
        next.setOnClickListener { if (!clickInvalid() && coolDown()) controls?.next() }
        play.setOnClickListener { if (!clickInvalid() && coolDown()) controls?.playPause() }
        albumPlay.isClickable = true
        albumPlay.setOnClickListener { if (calm()) play.callOnClick() }
        icon.isClickable = true
        icon.setOnClickListener { if (!clickInvalid()) controls?.launchApp() }
        setPanelClickable(false)
        update(null)
    }

    /** A11 music_kgou_default_background (any thread). */
    fun kugouFallback(): Drawable? = art("keyguard.music.fallback_cover.kgou")

    /** theme states (normal, pressed) are one StateListDrawable already; a single image stays as it is. */
    private fun states(key: String): Drawable? = art(key)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        fun exact(v: View, vw: Int, vh: Int) =
            v.measure(MeasureSpec.makeMeasureSpec(vw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(vh, MeasureSpec.EXACTLY))
        exact(panel, w, px(234f))
        exact(cover, w, w)
        exact(iconBox, px(168f), px(168f))
        exact(albumPlay, px(138f), px(138f))
        val tw = px(500f)
        title.measure(MeasureSpec.makeMeasureSpec(tw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val singerTop = px(698f) + title.measuredHeight + px(6f)
        singer.measure(MeasureSpec.makeMeasureSpec(tw, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(max(w - singerTop, 0), MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val coverH = cover.measuredHeight
        // music_panel alignBottom the cover, bottomMargin -panelTransY
        val pTop = coverH - panel.measuredHeight + panelTransY
        panel.layout(0, pTop, w, pTop + panel.measuredHeight)
        cover.layout(0, 0, w, coverH)
        iconBox.layout(0, 0, iconBox.measuredWidth, iconBox.measuredHeight)
        val ar = w - px(51f)
        val ab = coverH - px(48f)
        albumPlay.layout(ar - albumPlay.measuredWidth, ab - albumPlay.measuredHeight, ar, ab)
        val tl = px(48f)
        val tt = px(698f)
        title.layout(tl, tt, tl + title.measuredWidth, tt + title.measuredHeight)
        val st = tt + title.measuredHeight + px(6f)
        singer.layout(tl, st, tl + singer.measuredWidth, st + singer.measuredHeight)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            downTime = SystemClock.elapsedRealtime()
            cancelClick = false
            downX = ev.x; downY = ev.y
        } else if (hypot(ev.x - downX, ev.y - downY) > slop) {
            cancelClick = true
        }
        return super.dispatchTouchEvent(ev)
    }

    /** A11 MusicWidgetBase.checkClickInvalid: held over 500 ms or moved beyond the touch slop. */
    private fun clickInvalid() = SystemClock.elapsedRealtime() - downTime > 500 || cancelClick

    /** A11 btnCoolDoTouch: one control press per 500 ms. */
    private fun coolDown(): Boolean {
        if (!cool) return false
        cool = false
        postDelayed({ cool = true }, 500)
        return true
    }

    /** A11 KeyguardUtils.calmClick (200 ms). */
    private fun calm(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - lastCalm < 200) return false
        lastCalm = now
        return true
    }

    fun setPanelVisible(v: Boolean) { panel.visibility = if (v) VISIBLE else INVISIBLE }
    fun setPanelAlpha(a: Float) { for (i in 0 until panel.childCount) panel.getChildAt(i).alpha = a }
    fun setPanelClickable(c: Boolean) { for (i in 0 until panel.childCount) panel.getChildAt(i).isClickable = c }
    fun setAlbumButtonAlpha(a: Float) { albumPlay.alpha = a }
    fun setAlbumButtonVisible(v: Boolean) {
        if (v && albumPlay.visibility != VISIBLE) updatePlayKeys()
        albumPlay.visibility = if (v) VISIBLE else GONE
    }

    /**
     * A11 MusicWidgetBase.updateMusicTrack / updateAlbumArt / onAlbumChanged and updateMusicState. A new track
     * without a title or artist keeps the previous texts, as in A11.
     */
    fun update(t: KeyguardTrack?) {
        val old = track
        track = t
        if (t != null) {
            if (!t.title.isNullOrEmpty()) title.text = t.title
            if (!t.artist.isNullOrEmpty()) singer.text = t.artist
        }
        val art = t?.artwork
        if (art != null) {
            cover.setImageBitmap(art)
            cover.mask = t.maskColor
            panel.setBackgroundColor(t.maskColor)
        } else {
            cover.setImageDrawable(art("keyguard.music.default_cover"))
            cover.mask = 0
            panel.setBackgroundColor(0)
        }
        val alias = KeyguardMusicSource.iconAlias(t?.packageName)
        icon.setImageDrawable(alias?.let { art("keyguard.music.app_icon.$it") } ?: art("keyguard.music.app_icon"))
        icon.visibility = if (icon.drawable == null) GONE else VISIBLE
        if (old?.state != t?.state || old == null) updatePlayKeys()
    }

    /** State 3 (playing) shows the pause images, every other state the play images. */
    private fun updatePlayKeys() {
        val playing = track?.state == android.media.session.PlaybackState.STATE_PLAYING
        play.background = states(if (playing) "keyguard.music.pause" else "keyguard.music.play")
        albumPlay.background = art(if (playing) "keyguard.music.album_pause" else "keyguard.music.album_play")
        val desc = context.getString(if (playing) R.string.smartiscan_kg_pause else R.string.smartiscan_kg_play)
        play.contentDescription = desc
        albumPlay.contentDescription = desc
    }

    /** A11 SquareImageView: centre-cropped cover, gradient of [mask] over the bottom third. */
    private class CoverView(context: Context) : ImageView(context) {
        private val paint = Paint()
        var mask = 0
            set(value) { if (field != value) { field = value; invalidate() } }

        init { scaleType = ScaleType.CENTER_CROP }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (mask == 0) return
            val y = height * 2 / 3
            val c = mask and 0xFFFFFF
            paint.shader = LinearGradient(0f, y.toFloat(), 0f, height.toFloat(),
                intArrayOf(c, 0x08000000 or c, -0x1000000 or c), floatArrayOf(0f, 0.26f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRect(0f, y.toFloat(), width.toFloat(), height.toFloat(), paint)
        }
    }
}

/** Transport calls of the card (KeyguardMusicSource). */
interface KeyguardMusicControls {
    fun playPause()
    fun next()
    fun previous()
    fun launchApp()
}

/**
 * A11 tpage_weather_widget_view: temperature bottom left, "city · weather" and the AQI tag bottom right, the
 * battery top right; "no weather data" text when there is none.
 */
class KeyguardWeatherView(context: Context, private val style: KeyguardStyle) : ViewGroup(context) {
    private fun px(v: Float) = (v * style.scale).roundToInt()

    private val tempNum = text(216f, style.textFont)
    private val tempUnit = text(63f, style.boldFont)
    private val location = text(42f, style.boldFont)
    private val aqi = text(30f, style.textFont).apply {
        background = style.artwork["keyguard.weather.aqi_bg"]?.newDrawable(resources)?.mutate()
        visibility = GONE
    }
    private val noData = text(48f, style.textFont).apply {
        maxWidth = px(666f)
        setSingleLine(false)
        maxLines = Int.MAX_VALUE
        setText(R.string.smartiscan_kg_no_weather)
    }
    val battery = KeyguardWidgetBattery(context, style)

    private fun text(sizePx: Float, font: Typeface) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx * style.scale)
        setTextColor(Color.WHITE)
        typeface = font
        maxLines = 1
    }

    init {
        for (v in listOf(tempNum, tempUnit, location, aqi, battery, noData)) addView(v)
        update(null)
    }

    /** A11 WeatherBatteryHelper.updateWeather. */
    fun update(w: KeyguardWeather?) {
        if (w == null) {
            aqi.visibility = GONE
            noData.visibility = VISIBLE
            tempNum.setText(R.string.smartiscan_kg_default_temperature)
            tempUnit.text = "°C"
        } else {
            tempNum.text = w.temp.toString()
            tempUnit.text = if (w.fahrenheit) "°F" else "°C"
            location.text = firstUpper(w.city) + " · " + description(w.code)
            if (w.aqi >= 0) { aqi.visibility = VISIBLE; aqi.text = aqiText(w.aqi) } else aqi.visibility = GONE
            noData.visibility = GONE
        }
        requestLayout()
    }

    private fun description(code: Int): String {
        val index = when (code) {
            in 0..32 -> code
            49 -> 33
            in 53..58 -> code - 19
            else -> 40
        }
        return resources.getStringArray(R.array.smartiscan_kg_weather).getOrNull(index)
            ?: context.getString(R.string.smartiscan_kg_unknown)
    }

    private fun aqiText(v: Int) = context.getString(when {
        v in 0..50 -> R.string.smartiscan_kg_aqi_good
        v in 51..100 -> R.string.smartiscan_kg_aqi_moderate
        v in 101..150 -> R.string.smartiscan_kg_aqi_low
        v in 151..200 -> R.string.smartiscan_kg_aqi_middle
        v in 201..300 -> R.string.smartiscan_kg_aqi_high
        v > 300 -> R.string.smartiscan_kg_aqi_hazardous
        else -> R.string.smartiscan_kg_unknown
    })

    /** A11 firstCharToUppercase: only for names without any CJK ideograph. */
    private fun firstUpper(s: String?): String {
        if (s.isNullOrEmpty()) return s ?: ""
        if (s.any { it.code in 19968..40869 }) return s
        return s.substring(0, 1).uppercase() + s.substring(1)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val wrap = MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST)
        val hWrap = MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST)
        for (v in listOf(tempNum, tempUnit, location, aqi, noData)) v.measure(wrap, hWrap)
        battery.measure(MeasureSpec.makeMeasureSpec(px(327f), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(px(174f), MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        tempNum.layout(0, h - tempNum.measuredHeight, tempNum.measuredWidth, h)
        val ul = tempNum.measuredWidth + px(3f)
        val ut = tempNum.top + px(55f)
        tempUnit.layout(ul, ut, ul + tempUnit.measuredWidth, ut + tempUnit.measuredHeight)
        // LinearLayout (gravity bottom) right / bottom 40: location, then aqi with marginLeft 20, marginBottom 3
        val rowBottom = h - px(40f)
        val aqiW = if (aqi.visibility == GONE) 0 else aqi.measuredWidth + px(20f)
        val locLeft = w - aqiW - location.measuredWidth
        location.layout(locLeft, rowBottom - location.measuredHeight, locLeft + location.measuredWidth, rowBottom)
        if (aqi.visibility != GONE) {
            val ab = rowBottom - px(3f)
            aqi.layout(w - aqi.measuredWidth, ab - aqi.measuredHeight, w, ab)
        }
        noData.layout(w - noData.measuredWidth, h - px(40f) - noData.measuredHeight, w, h - px(40f))
        val bt = px(76f)
        battery.layout(w - battery.measuredWidth, bt, w, bt + battery.measuredHeight)
    }
}

/**
 * A11 TPageBatteryView in its normal (small) mode: a 138 x 90 rounded battery (stroke 6, radius 18, cap 9 x 27
 * radius 3) right-aligned, filled with the level colour at 40%, and the level in 66 px bold (60 px at 100%).
 * Green above 10%, red at 10% or less, yellow in power save. The quick-charge big mode is not drawn (A16 has
 * no quick-charge signal; stage 5 charging).
 */
class KeyguardWidgetBattery(context: Context, private val style: KeyguardStyle) : View(context) {
    private var level = 0
    private var color = GREEN
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()
    private val bounds = Rect()

    fun set(level: Int, powerSave: Boolean) {
        val c = when { powerSave -> YELLOW; level > 10 -> GREEN; else -> RED }
        if (this.level != level || color != c) { this.level = level; color = c; invalidate() }
    }

    override fun onDraw(canvas: Canvas) {
        val s = style.scale
        val bw = 138f * s; val bh = 90f * s; val cw = 9f * s; val ch = 27f * s
        val stroke = 6f * s; val r = 18f * s; val cr = 3f * s
        val off = width - bw - cw - 1f * s
        paint.reset(); paint.isAntiAlias = true
        paint.color = color
        paint.style = Paint.Style.FILL
        path.reset()
        rect.set(off, ((bh - ch + stroke) / 2f).toInt() + 1f * s, cw + cr + off, ((bh + ch - stroke) / 2f).toInt() + 1f * s)
        path.addRoundRect(rect, cr, cr, Path.Direction.CW)
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        path.reset()
        rect.set(cw + off, stroke / 2f + 1f * s, bw - stroke / 2f + cw + off, bh - stroke / 2f + 1f * s)
        path.addRoundRect(rect, r, r, Path.Direction.CW)
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
        paint.alpha = 102
        canvas.drawPath(path, paint)
        // text
        paint.reset(); paint.isAntiAlias = true
        paint.isFakeBoldText = true
        paint.typeface = style.textFont
        paint.color = 0xCCFFFFFF.toInt()
        paint.textSize = (if (level == 100) 60f else 66f) * s
        val text = level.toString()
        paint.getTextBounds(text, 0, text.length, bounds)
        val x = (bw - bounds.width()) / 2f + (width - bw - stroke)
        val y = ((bh + bounds.height()) / 2f).toInt() + 1f * s
        canvas.drawText(text, x, y, paint)
    }

    private companion object {
        const val GREEN = -8201941 // 0xFF82D92B
        const val RED = -1225150
        const val YELLOW = -8909
    }
}
