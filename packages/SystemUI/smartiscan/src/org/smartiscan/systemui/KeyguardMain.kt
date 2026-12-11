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

    fun setButtonLabels(widget: CharSequence, camera: CharSequence) {
        widgetButton.contentDescription = widget
        cameraButton.contentDescription = camera
    }
}
