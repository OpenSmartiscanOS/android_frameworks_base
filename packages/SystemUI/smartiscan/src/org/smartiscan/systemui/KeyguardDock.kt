package org.smartiscan.systemui

import android.content.Context
import android.graphics.Camera
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.Gravity
import android.view.OrientationEventListener
import android.view.View
import android.view.ViewGroup
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.view.animation.BaseInterpolator
import android.view.animation.Transformation
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.animation.LinearInterpolator
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A11 WirelessChargingDisplay clock page (user 2026-12-12: shown while charging, the A11 landscape layout
 * as it is): a 2242 x 1080 page rotated 270 (or 90, following the device orientation) on black, with the
 * clock chosen by smartiscan_keyguard_clock_style (A11 clock_theme_style: 0 Flip, 1 Rolling, 2 LCD,
 * 3 Rolling 2). Images are the theme keys keyguard.dock.<A11 name>, loaded by [KeyguardDockArt].
 */
class KeyguardDockView(
    context: Context,
    private val scale: Float,
    val style: Int,
    private val art: Map<String, Drawable>,
    private val bold: Typeface,
) : FrameLayout(context) {
    private val page: DockClock = when (style) {
        1 -> RollingClock(context, false)
        2 -> LcdClock(context)
        3 -> RollingClock(context, true)
        else -> FlipClock(context)
    }
    private val rotationBox = FrameLayout(context).apply {
        clipChildren = false
        rotation = 270f
        addView(page, LayoutParams(-1, -1))
    }
    private val orientation = object : OrientationEventListener(context) {
        override fun onOrientationChanged(o: Int) {
            // A11 MyOrientationEventListener: top right 270, top left 90
            if (o in 11..169) rotationBox.rotation = 270f
            else if (o in 191..349) rotationBox.rotation = 90f
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        clipChildren = false
        addView(rotationBox, LayoutParams(px(2242f), px(1080f), Gravity.CENTER))
        // A11 KeyguardUtils.keepScreenOn while the display shows
        keepScreenOn = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (orientation.canDetectOrientation()) orientation.enable()
    }

    override fun onDetachedFromWindow() {
        orientation.disable()
        super.onDetachedFromWindow()
    }

    fun updateTime(anim: Boolean) = page.updateTime(System.currentTimeMillis(), anim)

    fun updateBattery(level: Int, full: Boolean, powerSave: Boolean) =
        page.updateBattery(level.coerceIn(0, 100), full, powerSave)

    private fun px(v: Float) = (v * scale).roundToInt()
    private fun img(name: String) = art["keyguard.dock.$name"]?.constantState?.newDrawable(resources)?.mutate()

    private fun text(sizePx: Float, color: Int) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx * scale)
        setTextColor(color)
        typeface = bold
        maxLines = 1
    }

    private fun hourOf(c: Calendar, h24: Boolean): Int =
        if (h24) c.get(Calendar.HOUR_OF_DAY) else c.get(Calendar.HOUR).let { if (it == 0) 12 else it }

    /** One clock page: children placed at A11 RelativeLayout positions (design pixels of the 2242 x 1080 page). */
    private abstract inner class DockClock(context: Context) : ViewGroup(context) {
        abstract fun updateTime(time: Long, anim: Boolean)
        abstract fun updateBattery(level: Int, full: Boolean, powerSave: Boolean)

        protected fun place(v: View, l: Float, t: Float, w: Float, h: Float) {
            v.measure(MeasureSpec.makeMeasureSpec(px(w), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(px(h), MeasureSpec.EXACTLY))
            v.layout(px(l), px(t), px(l) + px(w), px(t) + px(h))
        }

        protected fun wrap(v: View) {
            val u = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            v.measure(u, u)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        }
    }

    // --- Flip (flip_charging_clock, FlipClock, WirelessChargingTime, FlipNumber) ---------------------------

    private inner class FlipClock(context: Context) : DockClock(context) {
        private val hour = FlipNumber(context)
        private val minute = FlipNumber(context)
        private val battery = ImageView(context)
        private val level = text(47.5f, 0x66FFFFFF) // wireless_charging_text_size 19dp
        private val amPm = text(47.5f, 0xFFFF7F00.toInt())

        init {
            clipChildren = false
            for (v in listOf(hour, minute, battery, level, amPm)) addView(v)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            // WirelessChargingTime: paddingLeft -144, centred; minute leftMargin 18; FlipNumber 908 x 936
            val timeW = -144f + 908f + 18f + 908f
            val timeL = (2242f - timeW) / 2f
            val timeT = (1080f - 936f) / 2f
            place(hour, timeL - 144f, timeT, 908f, 936f)
            place(minute, timeL - 144f + 908f + 18f, timeT, 908f, 936f)
            // battery: toRightOf time + 20dp, alignTop + 8dp
            val bl = timeL + timeW + 50f
            val bt = timeT + 20f
            wrap(battery)
            battery.layout(px(bl), px(bt), px(bl) + battery.measuredWidth, px(bt) + battery.measuredHeight)
            wrap(level)
            val lt = battery.bottom + px(18f) // wireless_charging_battery_level_text_topMargin 7.2dp
            level.layout(px(bl), lt, px(bl) + level.measuredWidth, lt + level.measuredHeight)
            wrap(amPm)
            val ab = px(timeT + 936f) - px(5f)
            amPm.layout(px(bl), ab - amPm.measuredHeight, px(bl) + amPm.measuredWidth, ab)
        }

        override fun updateTime(time: Long, anim: Boolean) {
            val c = Calendar.getInstance().apply { timeInMillis = time }
            val h24 = DateFormat.is24HourFormat(context)
            val h = hourOf(c, h24)
            val m = c.get(Calendar.MINUTE)
            if (anim) { hour.setNumberWithAnim(h); minute.setNumberWithAnim(m) } else { hour.setNumber(h); minute.setNumber(m) }
            if (h24) amPm.visibility = GONE
            else { amPm.text = if (c.get(Calendar.AM_PM) == Calendar.AM) "AM" else "PM"; amPm.visibility = VISIBLE }
        }

        /** WirelessChargingBattery: full / empty / 10 (100) / 09 (> 90) / 01..09, _powersave in power save. */
        override fun updateBattery(level: Int, full: Boolean, powerSave: Boolean) {
            val idx = when {
                full -> "full"
                level == 0 -> "empty"
                level == 100 -> "10"
                level > 90 -> "09"
                else -> "%02d".format((level - 1) / 10 + 1)
            }
            battery.setImageDrawable(img("wireless_charging_battery_$idx" + if (powerSave) "_powersave" else ""))
            this.level.text = "$level%"
            requestLayout()
        }
    }

    /** A11 FlipNumber: two digits on an upper and a lower half card; changes flip in 1000 ms. */
    private inner class FlipNumber(context: Context) : ViewGroup(context) {
        private val tensUp = ImageView(context); private val unitsUp = ImageView(context)
        private val coverUp = cover("cover_top", 229)
        private val tensLow = ImageView(context); private val unitsLow = ImageView(context)
        private val coverLow = cover("cover_bottom", 127)
        private val shadow = cover("cover_bottom_shadow", 255).apply { visibility = GONE }
        private val axleL = ImageView(context).apply { setImageDrawable(img("flip_axle")) }
        private val axleR = ImageView(context).apply { setImageDrawable(img("flip_axle")) }
        private val flipUp = Half(); private val tensUpF = ImageView(context); private val unitsUpF = ImageView(context)
        private val coverUpF = cover("cover_top", 229)
        private val flipLow = Half(); private val tensLowF = ImageView(context); private val unitsLowF = ImageView(context)
        private val coverLowF = cover("cover_bottom", 255)
        private var number = -1

        private inner class Half : ViewGroup(context) {
            init { clipChildren = false; clipToPadding = false }
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                val w = (r - l) / 2
                getChildAt(0).layout(0, 0, w, b - t)
                getChildAt(1).layout(w, 0, 2 * w, b - t)
                // covers (and the lower shadow) span both digits
                for (i in 2 until childCount) getChildAt(i).layout(0, 0, r - l, b - t)
            }
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
                for (i in 0 until childCount) getChildAt(i).measure(
                    MeasureSpec.makeMeasureSpec(if (i < 2) measuredWidth / 2 else measuredWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY))
            }
        }
        private val up = Half(); private val low = Half()

        private fun cover(name: String, alpha: Int) = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            setImageDrawable(img(name)); imageAlpha = alpha
        }

        init {
            clipChildren = false
            up.addView(tensUp); up.addView(unitsUp); up.addView(coverUp)
            low.addView(tensLow); low.addView(unitsLow); low.addView(coverLow); low.addView(shadow)
            flipUp.addView(tensUpF); flipUp.addView(unitsUpF); flipUp.addView(coverUpF)
            flipLow.addView(tensLowF); flipLow.addView(unitsLowF); flipLow.addView(coverLowF)
            flipUp.visibility = GONE; flipLow.visibility = GONE
            for (v in listOf(up, low, axleL, axleR, flipUp, flipLow)) addView(v)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
            val w = measuredWidth; val h = measuredHeight / 2
            for (v in listOf(up, low, flipUp, flipLow)) v.measure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
            val u = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            axleL.measure(u, u); axleR.measure(u, u)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val w = r - l; val h = (b - t) / 2
            up.layout(0, 0, w, h); flipUp.layout(0, 0, w, h)
            low.layout(0, h, w, 2 * h); flipLow.layout(0, h, w, 2 * h)
            // flip_axle_left / _right: on the card edges, centred vertically
            val at = (b - t - axleL.measuredHeight) / 2
            axleL.layout(0, at, axleL.measuredWidth, at + axleL.measuredHeight)
            axleR.layout(w - axleR.measuredWidth, at, w, at + axleR.measuredHeight)
        }

        private fun d(n: Int, side: String, half: String) = img("flip_${n}_${side}_$half")

        fun setNumber(n0: Int) {
            val n = n0.coerceIn(0, 60)
            if (n == number) return
            unitsUp.setImageDrawable(d(n % 10, "right", "top")); unitsLow.setImageDrawable(d(n % 10, "right", "bottom"))
            tensUp.setImageDrawable(d(n / 10, "left", "top")); tensLow.setImageDrawable(d(n / 10, "left", "bottom"))
            number = n
        }

        fun setNumberWithAnim(n0: Int) {
            val n = n0.coerceIn(0, 60)
            if (n == number) return
            if (number < 0) { setNumber(n); return }
            flip(number, n)
            number = n
        }

        /** A11 FlipNumber.startFlipAnimation: old upper half folds down, new lower half unfolds, 1000 ms. */
        private fun flip(old: Int, n: Int) {
            unitsUpF.setImageDrawable(d(old % 10, "right", "top")); tensUpF.setImageDrawable(d(old / 10, "left", "top"))
            unitsLowF.setImageDrawable(d(n % 10, "right", "bottom")); tensLowF.setImageDrawable(d(n / 10, "left", "bottom"))
            unitsUp.setImageDrawable(d(n % 10, "right", "top")); tensUp.setImageDrawable(d(n / 10, "left", "top"))
            unitsLow.setImageDrawable(d(old % 10, "right", "bottom")); tensLow.setImageDrawable(d(old / 10, "left", "bottom"))
            val ip = FlipDownInterpolator(1f, 0.75f)
            fun Animation.go(v: View, set: Boolean = false) {
                interpolator = ip; duration = 1000
                if (set) v.animation = this else v.startAnimation(this)
            }
            val upper = HalfFlip(0f, -180f, flipUp.width / 2f, flipUp.height.toFloat(), upper = true)
            upper.setAnimationListener(object : Animation.AnimationListener {
                override fun onAnimationStart(a: Animation) {}
                override fun onAnimationRepeat(a: Animation) {}
                override fun onAnimationEnd(a: Animation) {
                    flipLow.visibility = GONE; flipUp.visibility = GONE; shadow.visibility = GONE
                    unitsLow.setImageDrawable(d(n % 10, "right", "bottom")); tensLow.setImageDrawable(d(n / 10, "left", "bottom"))
                }
            })
            flipUp.visibility = VISIBLE; flipLow.visibility = VISIBLE; shadow.visibility = VISIBLE
            upper.go(flipUp)
            HalfFlip(180f, 0f, flipLow.width / 2f, 0f, upper = false).go(flipLow)
            PhaseAlpha(1f, 0f) { t -> if (t <= 0.5f) 2f * t else null }.go(coverUpF)
            PhaseAlpha(1f, 0f) { t -> if (t <= 0.67f) 2f * t else 1f }.go(coverLow)
            PhaseAlpha(1f, 0.5f) { t -> if (t > 0.5f) (t - 0.5f) * 2f else null }.go(coverLowF)
            PhaseAlpha(0f, 1f) { t -> if (t > 0.33f) (t - 0.5f) * 2f else 0f }.go(shadow, set = true)
        }
    }

    // --- Rolling / Rolling 2 (rolling_charging_clock, rolling_2_charging_clock) -----------------------------

    private inner class RollingClock(context: Context, private val second: Boolean) : DockClock(context) {
        private val frames = List(4) { FrameLayout(context) }
        private val digits = List(4) { ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY } }
        private val lowers = List(4) { ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY; visibility = GONE } }
        private val values = IntArray(4) { -1 }
        private val bg = if (second) null else ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY; setImageDrawable(img("clock_02_cut_bg2")) }
        private val bg31 = if (second) null else ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY; setImageDrawable(img("clock_02_cut_bg3")) }
        private val bg32 = if (second) null else ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY; setImageDrawable(img("clock_02_cut_bg3")) }
        private val colon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            setImageDrawable(img(if (second) "clock_03_cut_axle" else "clock_02_cut_colon"))
        }
        private val fore = if (second) null else ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY; setImageDrawable(img("clock_02_number_above")) }
        private val battery = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY }
        private val percent = text(48f, 0x4CFFFFFF)
        private val amPm = text(54f, if (second) 0xFFFF7F00.toInt() else Color.WHITE)

        init {
            if (second) setBackgroundColor(Color.BLACK) else background = img("clock_02_cut_bg")
            listOfNotNull(bg, bg31, bg32).forEach { addView(it) }
            frames.forEachIndexed { i, f ->
                if (second) {
                    f.background = img(if (i % 2 == 0) "clock_03_cut_left_bg" else "clock_03_cut_right_bg")
                    f.foreground = img("clock_03_number_above")
                }
                f.addView(digits[i], LayoutParams(-1, -1)); f.addView(lowers[i], LayoutParams(-1, -1))
                addView(f)
            }
            addView(colon)
            fore?.let { addView(it) }
            for (v in listOf(battery, percent, amPm)) addView(v)
        }

        private fun digitArt(i: Int, n: Int): Drawable? =
            if (second) img("clock_03_$n") else img(if (i % 2 == 0) "clock_02_left_$n" else "clock_02_right_$n")

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            if (!second) {
                place(bg!!, 108f, 54f, 2242f - 108f - 264f, 1080f - 108f)
                place(bg31!!, 105f, 72f, 924f, 1080f - 144f)
                place(bg32!!, 105f + 924f + 30f, 72f, 924f, 1080f - 144f)
                var x = 177f
                place(frames[0], x, 72f, 390f, 936f); x += 390f
                place(frames[1], x, 72f, 390f, 936f); x += 390f
                place(colon, x, 72f, 174f, 936f); x += 174f
                place(frames[2], x, 72f, 390f, 936f); x += 390f
                place(frames[3], x, 72f, 390f, 936f)
                place(fore!!, 168f, 72f, 2242f - 168f - 324f, 1080f - 144f)
                place(battery, 2242f - 117f - 105f, 96f, 105f, 64f)
                wrap(percent)
                percent.layout(battery.left, battery.bottom + px(18f), battery.left + percent.measuredWidth,
                    battery.bottom + px(18f) + percent.measuredHeight)
                wrap(amPm)
                val ab = px(72f + 936f) - px(9f)
                amPm.layout(battery.left, ab - amPm.measuredHeight, battery.left + amPm.measuredWidth, ab)
            } else {
                val top = ((1080 - 937) / 2).toFloat()
                var x = 120f
                place(frames[0], x, top, 459f, 937f); x += 459f + 3f
                place(frames[1], x, top, 459f, 937f); x += 459f + 6f
                place(colon, x, top, 24f, 936f); x += 24f + 6f
                place(frames[2], x, top, 459f, 937f); x += 459f + 3f
                place(frames[3], x, top, 459f, 937f); x += 459f
                place(battery, x + 42f, 102f, 105f, 64f)
                wrap(percent)
                percent.layout(battery.left, battery.bottom + px(20f), battery.left + percent.measuredWidth,
                    battery.bottom + px(20f) + percent.measuredHeight)
                wrap(amPm)
                val ab = px(top + 937f) - px(15f)
                amPm.layout(battery.left, ab - amPm.measuredHeight, battery.left + amPm.measuredWidth, ab)
            }
        }

        override fun updateTime(time: Long, anim: Boolean) {
            val c = Calendar.getInstance().apply { timeInMillis = time }
            val h24 = DateFormat.is24HourFormat(context)
            if (h24) amPm.visibility = INVISIBLE
            else { amPm.text = if (c.get(Calendar.AM_PM) == Calendar.AM) "AM" else "PM"; amPm.visibility = VISIBLE }
            val h = hourOf(c, h24); val m = c.get(Calendar.MINUTE)
            val next = intArrayOf(h / 10, h % 10, m / 10, m % 10)
            if (!anim || values.any { it < 0 }) {
                for (i in 0..3) { values[i] = next[i]; digits[i].setImageDrawable(digitArt(i, next[i])) }
                return
            }
            if (second) {
                // RollingClock2: each digit rolls on its own
                for (i in 0..3) if (values[i] != next[i]) roll(i, next[i])
            } else {
                // RollingClock: both hour digits roll when either changes, same for the minutes
                if (values[0] != next[0] || values[1] != next[1]) { roll(0, next[0]); roll(1, next[1]) }
                if (values[2] != next[2] || values[3] != next[3]) { roll(2, next[2]); roll(3, next[3]) }
            }
        }

        /** A11 setNumberWithAnim: the digit moves up by its height in 300 ms while the next one comes in. */
        private fun roll(i: Int, n: Int) {
            val num = digits[i]; val low = lowers[i]
            val h = num.height
            low.translationY = h.toFloat()
            low.setImageDrawable(digitArt(i, n))
            low.visibility = VISIBLE
            values[i] = n
            ValueAnimator.ofInt(0, h).apply {
                duration = 300
                interpolator = LinearInterpolator()
                addUpdateListener { val y = it.animatedValue as Int; num.translationY = -y.toFloat(); low.translationY = (h - y).toFloat() }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        num.translationY = 0f; num.setImageDrawable(digitArt(i, n))
                        low.visibility = GONE; low.translationY = 0f
                    }
                })
                start()
            }
        }

        /** rolling_charging_clock_battery_level: 0 empty, 1..10, 11 full. */
        override fun updateBattery(level: Int, full: Boolean, powerSave: Boolean) {
            val i = when { full -> 11; level == 0 -> 0; level == 100 -> 10; level > 90 -> 9; else -> (level - 1) / 10 + 1 }
            val name = when (i) { 0 -> "empty"; 11 -> "full"; else -> "%02d".format(i) }
            battery.setImageDrawable(img("wireless_charging_battery_$name"))
            percent.text = "$level%"
            requestLayout()
        }
    }

    // --- LCD (lcd_charging_clock, LCDClock) -----------------------------------------------------------------

    private inner class LcdClock(context: Context) : DockClock(context) {
        private val digits = List(4) { ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY } }
        private val colon = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY; setImageDrawable(img("clock_01_cut_10")) }
        private val battery = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY }
        private val percent = text(48f, 0xE6000000.toInt())
        private val pm = text(63f, 0xE6000000.toInt()).apply { text = "PM" }
        private val am = text(63f, 0xE6000000.toInt()).apply { text = "AM" }

        init {
            setBackgroundColor(0xFFC9C9B0.toInt())
            digits.forEach { addView(it) }
            for (v in listOf(colon, battery, percent, pm, am)) addView(v)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val top = ((1080 - 648) / 2).toFloat()
            var x = 153f
            place(digits[0], x, top, 364f, 648f); x += 364f + 57f
            place(digits[1], x, top, 364f, 648f); x += 364f + 57f
            place(colon, x, top, 87f, 648f); x += 87f + 57f
            place(digits[2], x, top, 364f, 648f); x += 364f + 57f
            place(digits[3], x, top, 364f, 648f); x += 364f
            place(battery, x + 90f, top, 105f, 69f)
            wrap(percent)
            percent.layout(battery.left, battery.bottom + px(12f), battery.left + percent.measuredWidth,
                battery.bottom + px(12f) + percent.measuredHeight)
            wrap(pm); wrap(am)
            val pb = px(top + 648f) + px(18f)
            pm.layout(battery.left, pb - pm.measuredHeight, battery.left + pm.measuredWidth, pb)
            val ab = pm.top + px(9f)
            am.layout(battery.left, ab - am.measuredHeight, battery.left + am.measuredWidth, ab)
        }

        override fun updateTime(time: Long, anim: Boolean) {
            val c = Calendar.getInstance().apply { timeInMillis = time }
            val h24 = DateFormat.is24HourFormat(context)
            if (h24) { am.visibility = INVISIBLE; pm.visibility = INVISIBLE } else {
                am.visibility = VISIBLE; pm.visibility = VISIBLE
                val isAm = c.get(Calendar.AM_PM) == Calendar.AM
                am.alpha = if (isAm) 1f else 0.17f
                pm.alpha = if (isAm) 0.17f else 1f
            }
            val h = hourOf(c, h24); val m = c.get(Calendar.MINUTE)
            // lcd_charging_clock_number_hour_tens: an empty cell for 0
            digits[0].setImageDrawable(img(if (h / 10 == 0) "clock_01_cut_empty" else "clock_01_cut_%02d".format(h / 10)))
            digits[1].setImageDrawable(img("clock_01_cut_%02d".format(h % 10)))
            digits[2].setImageDrawable(img("clock_01_cut_%02d".format(m / 10)))
            digits[3].setImageDrawable(img("clock_01_cut_%02d".format(m % 10)))
        }

        /** lcd_charging_clock_battery_level: < 5, < 10, < 40, < 70, else. */
        override fun updateBattery(level: Int, full: Boolean, powerSave: Boolean) {
            val i = when { level < 5 -> 1; level < 10 -> 2; level < 40 -> 3; level < 70 -> 4; else -> 5 }
            battery.setImageDrawable(img("clock_01_cut_power_%02d".format(i)))
            percent.text = "$level%"
            requestLayout()
        }
    }
}

/** Theme images of one clock style, decoded off the main thread when the display is about to show. */
object KeyguardDockArt {
    fun names(style: Int): List<String> {
        val battery = (listOf("empty") + (1..10).map { "%02d".format(it) } + listOf("full")).map { "wireless_charging_battery_$it" }
        return when (style) {
            1 -> (0..9).map { "clock_02_left_$it" } + (0..9).map { "clock_02_right_$it" } + battery +
                listOf("clock_02_cut_bg", "clock_02_cut_bg2", "clock_02_cut_bg3", "clock_02_cut_colon", "clock_02_number_above")
            2 -> (0..10).map { "clock_01_cut_%02d".format(it) } + "clock_01_cut_empty" + (1..5).map { "clock_01_cut_power_%02d".format(it) }
            3 -> (0..9).map { "clock_03_$it" } + battery +
                listOf("clock_03_cut_axle", "clock_03_cut_left_bg", "clock_03_cut_right_bg", "clock_03_number_above")
            else -> (0..9).flatMap { n -> listOf("right") .plus(if (n <= 6) listOf("left") else emptyList())
                    .flatMap { s -> listOf("top", "bottom").map { h -> "flip_${n}_${s}_$h" } } } +
                listOf("cover_top", "cover_bottom", "cover_bottom_shadow", "flip_axle") + battery + battery.map { it + "_powersave" }
        }
    }

    /** null when the theme lacks the clock (the display then does not show). */
    fun load(get: (String) -> Drawable?, style: Int): Map<String, Drawable>? {
        val out = HashMap<String, Drawable>()
        for (n in names(style)) out["keyguard.dock.$n"] = get("keyguard.dock.$n") ?: return null
        return out
    }
}

/** A11 FlipDownInterpolator: elastic ease out with amplitude [a] and period [p]. */
private class FlipDownInterpolator(private val a0: Float, private val p: Float) : BaseInterpolator() {
    private val s0 = (p / (2 * PI) * asin(1f / a0)).toFloat()
    override fun getInterpolation(input: Float): Float {
        if (input == 0f) return 0f
        if (input == 1f) return 1f
        var a = a0; var s = s0
        if (a < 1f) { a = 1f; s = p / 4f }
        return 1f + 2.0.pow((-10f * input).toDouble()).toFloat() * a * sin((input - s) * 2 * PI / p).toFloat()
    }
}

/** A11 UpperFlipAnimation / LowerFlipAnimation: rotateX around the hinge, each visible during its half. */
private class HalfFlip(
    private val from: Float, private val to: Float, private val cx: Float, private val cy: Float, private val upper: Boolean,
) : Animation() {
    private var camera: Camera? = null
    override fun initialize(width: Int, height: Int, parentWidth: Int, parentHeight: Int) {
        super.initialize(width, height, parentWidth, parentHeight)
        camera = Camera().apply { setLocation(0f, 0f, -40f) }
    }
    override fun applyTransformation(t: Float, tr: Transformation) {
        val inHalf = if (upper) t <= 0.5f else t > 0.5f
        if (!inHalf) { tr.alpha = 0f; return }
        val c = camera ?: return
        val m = tr.matrix
        c.save(); c.rotateX(from + (to - from) * t); c.getMatrix(m); c.restore()
        m.preTranslate(-cx, -cy); m.postTranslate(cx, cy)
    }
}

/** A11 Upper/LowerFlipAlphaAnimation, LowerAlphaAnimation, LowerShadowAlphaAnimation: alpha on a remapped time. */
private class PhaseAlpha(from: Float, to: Float, private val phase: (Float) -> Float?) : AlphaAnimation(from, to) {
    override fun applyTransformation(t: Float, tr: Transformation) {
        phase(t)?.let { super.applyTransformation(it, tr) }
    }
}
