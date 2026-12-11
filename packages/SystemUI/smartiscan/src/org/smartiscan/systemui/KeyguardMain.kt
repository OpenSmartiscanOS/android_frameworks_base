package org.smartiscan.systemui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * A11 KeyguardSmartisan main page values (keyguard_host_view_delta, tpage_main_layout, tpage_time_layout).
 * Design pixels at 1080 width; [scale] = device short side / 1080.
 */
class KeyguardStyle(
    val scale: Float,
    /** keyguard.main.*: goto_widget, goto_widget_dark, goto_camera, goto_camera_dark */
    val artwork: Map<String, Drawable.ConstantState>,
    val textFont: Typeface,
    val boldFont: Typeface,
) {
    companion object {
        /** KeyguardHostView.updateTimeDate: dark wallpaper (theme 0) / light wallpaper (theme 1). */
        const val TIME_COLOR_ON_DARK = 0xE6FFFFFF.toInt()
        const val TIME_COLOR_ON_LIGHT = 0xFF454545.toInt()
    }
}

/** Formatted by the adapter worker; [amPm] null in 24-hour mode (tv_am_pm GONE). */
data class KeyguardText(val time: String, val amPm: String?, val weekDay: String, val date: String)

/** Lock wallpaper drawn centre-cropped (KeyguardViewPager.getCenterCropRect). Draws nothing without a bitmap. */
class KeyguardWallpaperView(context: Context) : View(context) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val src = Rect()
    private val dst = Rect()
    var bitmap: Bitmap? = null
        set(value) { if (field !== value) { field = value; invalidate() } }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap ?: return
        if (width == 0 || height == 0) return
        val viewRatio = width.toFloat() / height
        val bitmapRatio = b.width.toFloat() / b.height
        if (bitmapRatio > viewRatio) {
            val w = (b.height * viewRatio).roundToInt()
            src.set((b.width - w) / 2, 0, (b.width + w) / 2, b.height)
        } else {
            val h = (b.width / viewRatio).roundToInt()
            src.set(0, (b.height - h) / 2, b.width, (b.height + h) / 2)
        }
        dst.set(0, 0, width, height)
        canvas.drawBitmap(b, src, dst, paint)
    }
}

/**
 * A11 main page (slide_content): bottom clock block and the two 114 px buttons. Full screen; the wallpaper
 * is drawn separately below the shade panel.
 */
class KeyguardMainView(context: Context, private val style: KeyguardStyle) : FrameLayout(context) {
    private fun px(v: Float) = (v * style.scale).roundToInt()
    private fun art(key: String) = style.artwork[key]?.newDrawable(resources)?.mutate()

    private val amPm = label()
    private val weekDay = label()
    private val date = label()
    private val time = TextView(context).apply {
        typeface = style.textFont
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 90f * style.scale)
        includeFontPadding = false
        maxLines = 1
        fontFeatureSettings = "wgnl"
    }
    /** tpage_time_container; scaled by the breathing animation (stage 2). */
    val timeBlock = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val widgetButton = ImageView(context)
    val cameraButton = ImageView(context)
    private var darkText: Boolean? = null

    private fun label() = TextView(context).apply {
        typeface = style.boldFont
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 27f * style.scale)
    }

    init {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(amPm, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = px(18f) })
        row.addView(weekDay, LinearLayout.LayoutParams(-2, -2))
        row.addView(date, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = px(18f) })
        timeBlock.addView(row, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
        timeBlock.addView(time, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
        addView(timeBlock, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = px(39f)
        })
        addView(widgetButton, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.LEFT).apply {
            leftMargin = px(30f); bottomMargin = px(30f)
        })
        addView(cameraButton, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.RIGHT).apply {
            rightMargin = px(30f); bottomMargin = px(30f)
        })
        setLightWallpaper(false)
    }

    fun setText(text: KeyguardText) {
        time.text = text.time
        amPm.visibility = if (text.amPm == null) GONE else VISIBLE
        amPm.text = text.amPm ?: ""
        weekDay.text = text.weekDay
        date.text = text.date
    }

    /** Light wallpaper: dark text and the *_dark button art (KeyguardHostView theme 1). */
    fun setLightWallpaper(light: Boolean) {
        if (darkText == light) return
        darkText = light
        val color = if (light) KeyguardStyle.TIME_COLOR_ON_LIGHT else KeyguardStyle.TIME_COLOR_ON_DARK
        for (v in listOf(amPm, weekDay, date, time)) v.setTextColor(color)
        val suffix = if (light) "_dark" else ""
        widgetButton.setImageDrawable(art("keyguard.main.goto_widget$suffix"))
        cameraButton.setImageDrawable(art("keyguard.main.goto_camera$suffix"))
    }

    // --- A11 MainPageAnimHelper: breathing and press zoom, scale = (v + 100) / 100, v in 0..5 ---------------
    private var zoomValue = 0f
    private var zoomAnimator: android.animation.ValueAnimator? = null
    private var breathing = false
    private var pressed = false
    private val zoomCurve = android.view.animation.AccelerateDecelerateInterpolator()

    private fun applyZoom(v: Float) {
        zoomValue = v
        val scale = (v + 100f) / 100f
        for (view in listOf(timeBlock, widgetButton, cameraButton)) { view.scaleX = scale; view.scaleY = scale }
    }

    private fun zoomTo(target: Float, duration: Long, delay: Long, then: (() -> Unit)?) {
        zoomAnimator?.cancel()
        zoomAnimator = android.animation.ValueAnimator.ofFloat(zoomValue, target).apply {
            this.duration = duration
            startDelay = delay
            interpolator = zoomCurve
            addUpdateListener { applyZoom(it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(a: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(a: android.animation.Animator) { if (!cancelled) then?.invoke() }
            })
            start()
        }
    }

    private fun breatheOut() { if (breathing && !pressed) zoomTo(5f, 1500, 1000) { breatheIn() } }
    private fun breatheIn() { if (breathing && !pressed) zoomTo(0f, 1500, 0) { breatheOut() } }

    /** Screen on and attached: zoomOut (1000 ms delay, 1500 ms) and zoomIn (1500 ms) forever; off stops. */
    fun setBreathing(on: Boolean) {
        if (breathing == on) return
        breathing = on
        if (on) breatheOut() else { zoomAnimator?.cancel(); applyZoom(0f) }
    }

    /** Touch down on the main page: to 1.05 in 300 ms; up: back to 1.00 in 300 ms, then breathing resumes. */
    fun pressZoom(down: Boolean) {
        if (pressed == down) return
        pressed = down
        if (timeBlock.alpha == 0f) return
        if (down) zoomTo(5f, 300, 0, null) else zoomTo(0f, 300, 0) { breatheOut() }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        zoomAnimator?.cancel()
    }

    // --- A11 runHideTimeAnim / runShowTimeAnim (wallpaper-only mode) ------------------------------------------

    fun hideTime(animate: Boolean) {
        timeBlock.animate().cancel(); widgetButton.animate().cancel(); cameraButton.animate().cancel()
        val shift = 150f * style.scale
        if (!animate) {
            timeBlock.alpha = 0f
            widgetButton.translationX = -shift; cameraButton.translationX = shift
            widgetButton.visibility = GONE; cameraButton.visibility = GONE
            return
        }
        timeBlock.animate().alpha(0f).setDuration(250).setInterpolator(android.view.animation.AccelerateInterpolator()).start()
        val acc = android.view.animation.AccelerateInterpolator(0.95f)
        widgetButton.animate().translationX(-shift).setDuration(200).setInterpolator(acc)
            .withEndAction { widgetButton.visibility = GONE }.start()
        cameraButton.animate().translationX(shift).setDuration(200).setInterpolator(acc)
            .withEndAction { cameraButton.visibility = GONE }.start()
    }

    fun showTime(animate: Boolean) {
        timeBlock.animate().cancel(); widgetButton.animate().cancel(); cameraButton.animate().cancel()
        if (rebootLocked) { timeBlock.alpha = 1f; return }
        widgetButton.visibility = VISIBLE; cameraButton.visibility = VISIBLE
        if (!animate) {
            timeBlock.alpha = 1f; widgetButton.translationX = 0f; cameraButton.translationX = 0f
            return
        }
        timeBlock.animate().alpha(1f).setDuration(250).setInterpolator(android.view.animation.AccelerateInterpolator()).start()
        val dec = android.view.animation.DecelerateInterpolator()
        widgetButton.animate().translationX(0f).setDuration(200).setInterpolator(dec).start()
        cameraButton.animate().translationX(0f).setDuration(200).setInterpolator(dec).start()
    }

    /** A11 setShowTimeInfoProgress (secure swipe): p2 = min(p / 0.1, 1); alpha sqrt(1 - p2); buttons out 150 px. */
    fun setShowTimeProgress(p: Float) {
        val p2 = minOf(p / 0.1f, 1f)
        timeBlock.alpha = kotlin.math.sqrt(1f - p2)
        val shift = 150f * style.scale * p2
        widgetButton.translationX = -shift
        cameraButton.translationX = shift
        val v = if (p2 >= 1f || rebootLocked) GONE else VISIBLE
        widgetButton.visibility = v; cameraButton.visibility = v
        rebootPill.alpha = timeBlock.alpha
    }

    // --- A11 keystore_lock_tips_main (KeyguardSmartisan-15): pill above the clock until the first unlock ---
    private val rebootPill = TextView(context).apply {
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 39f * style.scale)
        setTextColor(0xCCFFFFFF.toInt())
        gravity = Gravity.CENTER
        visibility = GONE
    }
    private var rebootTip: CharSequence? = null

    init {
        addView(rebootPill, LayoutParams(-2, px(90f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = px(252f)
        })
    }

    /**
     * Restarted and not unlocked yet (A11 KeyStore LOCKED): the pill shows [text] and the widget / camera
     * buttons go away (disableFunctionButton). Null hides it.
     */
    fun setRebootTip(text: CharSequence?) {
        if (rebootTip == text) return
        rebootTip = text
        if (text == null) {
            rebootPill.visibility = GONE
            widgetButton.visibility = VISIBLE; cameraButton.visibility = VISIBLE
            widgetButton.translationX = 0f; cameraButton.translationX = 0f
            return
        }
        rebootPill.text = text
        // More than one line within the screen width: the multi-line art and 54 px side margins.
        val paint = rebootPill.paint
        val multi = paint.measureText(text.toString()) > resources.displayMetrics.widthPixels
        rebootPill.background = style.artwork[if (multi) "keyguard.reboot_hint.bg_multi" else "keyguard.reboot_hint.bg"]
            ?.newDrawable(resources)
        (rebootPill.layoutParams as LayoutParams).apply {
            leftMargin = if (multi) px(54f) else 0; rightMargin = leftMargin
            width = if (multi) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT
        }
        rebootPill.visibility = VISIBLE
        val shift = 150f * style.scale
        widgetButton.translationX = -shift; cameraButton.translationX = shift
        widgetButton.visibility = GONE; cameraButton.visibility = GONE
    }

    val rebootLocked: Boolean get() = rebootTip != null

    fun setButtonLabels(widget: CharSequence, camera: CharSequence) {
        widgetButton.contentDescription = widget
        cameraButton.contentDescription = camera
    }
}
