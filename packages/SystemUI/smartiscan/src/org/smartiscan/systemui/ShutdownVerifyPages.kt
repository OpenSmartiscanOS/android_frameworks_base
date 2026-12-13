package org.smartiscan.systemui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.graphics.Shader
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max
import kotlin.math.roundToInt

/** What a verification page tells [PowerMenuView]. */
internal interface VerifyEvents {
    /** Cancel button / Back: slide the page down. */
    fun cancel()

    /** The credential was accepted: slide the page up. */
    fun verified()

    /** The user touched the page (host userActivity). */
    fun activity()
}

/** Overwrites and empties [sb] (the credential must not stay in memory). */
internal fun wipe(sb: StringBuilder) {
    for (i in 0 until sb.length) sb.setCharAt(i, '\u0000')
    sb.setLength(0)
}

/**
 * Shared part of the A11 shutdown verification pages (ShutDownEncryptionBaseView): theme art and text helpers, the
 * check -> wrong / correct / lockout state machine, the "N 秒后重试" countdown, the 200 ms wrong vibration.
 * The page is as large as the view; the slide is done by [PowerMenuView].
 */
internal abstract class VerifyPage(
    context: Context,
    protected val style: PowerMenuStyle,
    protected val kind: Int,
    protected val host: ShutdownVerifyHost,
    protected val events: VerifyEvents,
    protected val irregular: Boolean,
) : FrameLayout(context) {
    protected val art = PowerArt(style, resources)
    protected val mainHandler = Handler(Looper.getMainLooper())

    /** True once the page is being cancelled / accepted / released: no more input or timers. */
    protected var finished = false
    private var countdown: CountDownTimer? = null
    private var fakeStatusBar: ImageView? = null
    private val resetRunnable = Runnable { if (!finished) resetState() }

    init {
        isClickable = true
    }

    protected fun px(v: Float) = (v * style.scale).roundToInt()
    protected fun tpx(v: Float) = Math.round(Math.round(v) * style.scale).toFloat()

    /** A tip text view: regular font, [size] design px, [color], centered, A11 #2dffffff shadow below. */
    protected fun tipView(size: Float, color: Int): TextView = TextView(context).apply {
        typeface = style.regular
        setTextSize(TypedValue.COMPLEX_UNIT_PX, tpx(size))
        setTextColor(color)
        gravity = Gravity.CENTER
        setShadowLayer(0.1f, 0f, 2f * style.scale, PowerMenuMetrics.TIP_SHADOW)
    }

    /** common_bg tiled (A11 shutdown_encryption_background_repeat); plain light grey without the art. */
    protected fun tiledBackground(): Drawable {
        val d = art.get(PowerArt.P + "common_bg")
        val w = d?.intrinsicWidth ?: 0
        val h = d?.intrinsicHeight ?: 0
        if (d == null || w <= 0 || h <= 0) return ColorDrawable(0xFFF0F0F0.toInt())
        return try {
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            d.setBounds(0, 0, w, h)
            d.draw(Canvas(b))
            BitmapDrawable(resources, b).apply { setTileModeXY(Shader.TileMode.REPEAT, Shader.TileMode.REPEAT) }
        } catch (e: Exception) {
            ColorDrawable(0xFFF0F0F0.toInt())
        }
    }

    /** The A11 fake status bar (145 high sm_status_bar_background_opaque) over the top of a notch screen. */
    protected fun addFakeStatusBar() {
        if (!irregular) return
        val d = art.get("system.shade.status.background") ?: return
        val v = ImageView(context)
        v.scaleType = ImageView.ScaleType.FIT_XY
        v.setImageDrawable(d)
        fakeStatusBar = v
        addView(v, LayoutParams(-1, px(145f), Gravity.TOP))
    }

    /** Page enter finished its first layout and starts to slide in: restore an ongoing lockout countdown. */
    open fun onShown() {
        val left = host.currentLockoutMs()
        if (left > 0) startCountdown(left)
    }

    /** Slide position (translationY) while the page moves; the password page raises the keyboard here. */
    open fun onSlide(y: Float) {}

    /** Hide the soft keyboard (password page). */
    open fun hideKeyboard() {}

    /** A hardware key, true if consumed. */
    open fun handleKey(e: KeyEvent): Boolean = false

    /** Stop input and timers: the page is being cancelled or accepted. */
    fun disableInput() {
        finished = true
        countdown?.cancel()
        countdown = null
        mainHandler.removeCallbacksAndMessages(null)
        setInputEnabled(false)
    }

    /** A11 preDismiss: the fake status bar goes before the page slides out. */
    fun preDismiss() {
        fakeStatusBar?.visibility = GONE
    }

    /** Drop timers and the entered secret. */
    fun release() {
        finished = true
        countdown?.cancel()
        countdown = null
        mainHandler.removeCallbacksAndMessages(null)
        wipeInput()
    }

    /** Enable or disable the whole input. */
    abstract fun setInputEnabled(on: Boolean)

    /** A11 resetState: clear the input, enable it; the tip text is left alone. */
    abstract fun resetState()

    /** The normal tip ("输入密码" / "绘制图案"). */
    abstract fun resetTips()

    /** Visual state of a wrong attempt (tip, dots / pattern, shake). */
    abstract fun showWrong()

    /** Red countdown text in the tip. */
    abstract fun showCountdownTip(text: CharSequence)

    /** Overwrite any entered secret. */
    abstract fun wipeInput()

    /** The credential was accepted (visual state). */
    open fun onCorrect() {}

    /** Stops a pending automatic reset (the user started a new gesture). */
    protected fun cancelReset() {
        mainHandler.removeCallbacks(resetRunnable)
    }

    /** Ask the host to check; [pin] / [password] are wiped when the answer comes. */
    protected fun submit(pin: StringBuilder?, pattern: List<Int>?, password: StringBuilder?) {
        if (finished) return
        setInputEnabled(false)
        val secret = pin ?: password
        host.check(kind, pin, pattern, password) { ok, lockoutMs ->
            if (secret != null) wipe(secret)
            if (!finished) {
                if (ok) {
                    onCorrect()
                    events.verified()
                } else {
                    onWrong(lockoutMs)
                }
            }
        }
    }

    /** A11 checkResult(false): 200 ms vibration, wrong state, countdown or the 400 ms reset. */
    protected open fun onWrong(lockoutMs: Long) {
        vibrateWrong()
        showWrong()
        if (lockoutMs > 0) startCountdown(lockoutMs) else mainHandler.postDelayed(resetRunnable, PowerMenuMetrics.WRONG_RESET_MS)
    }

    private fun vibrateWrong() {
        try {
            context.getSystemService(Vibrator::class.java)
                ?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, PowerMenuMetrics.WRONG_VIBRATE_MS), -1))
        } catch (e: Exception) {
        }
    }

    /** A11 handleAttemptLockout: input off, red "N 秒后重试" every second (rounded down), then reset. */
    protected fun startCountdown(ms: Long) {
        countdown?.cancel()
        mainHandler.removeCallbacks(resetRunnable)
        setInputEnabled(false)
        countdown = object : CountDownTimer(ms, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val n = (millisUntilFinished / 1000L).toInt()
                showCountdownTip(resources.getQuantityString(R.plurals.smartiscan_power_try_later, n, n))
            }

            override fun onFinish() {
                countdown = null
                if (!finished) {
                    resetState()
                    resetTips()
                }
            }
        }.start()
    }

    protected fun plainOval(color: Int): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        countdown?.cancel()
        countdown = null
    }
}

/**
 * A11 ShutDownEncryptionEasyPasswordView: tip at y 705 (35 px, not bold), 50 px dots 50 px below it (20 px each side),
 * the 4 x 3 keypad of sm_keyboard_* images (300 x 185 each, 740 high) on the bottom of the screen. Left bottom is
 * "取消", right bottom the delete key (a confirm key from 4 digits unless [pinLength] > 0 submits by itself).
 * No key sound and no key haptics (A11).
 */
internal class ShutdownPinPage(
    context: Context,
    style: PowerMenuStyle,
    host: ShutdownVerifyHost,
    events: VerifyEvents,
    irregular: Boolean,
    private val pinLength: Int,
) : VerifyPage(context, style, PowerMenuView.VERIFY_PIN, host, events, irregular) {
    private val entered = StringBuilder()
    private var count = 0
    private var error = false
    private var inputOn = true
    private var dotCount = if (pinLength > 0) pinLength.coerceAtMost(MAX_LEN) else 4
    private val confirmFrom = if (pinLength > 0) -1 else 4
    private val tip = tipView(35f, PowerMenuMetrics.TIP_COLOR)
    private val dots = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val keys = ArrayList<View>()
    private val leftKey = TextView(context)
    private val rightKey = TextView(context)

    init {
        background = tiledBackground()
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(tip, LinearLayout.LayoutParams(-1, -2).apply { leftMargin = px(12.5f); rightMargin = px(12.5f) })
        column.addView(dots, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = px(50f) })
        addView(column, LayoutParams(-1, -2).apply { topMargin = px(705f) })

        val keyboard = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for (r in listOf(listOf(1, 2, 3), listOf(4, 5, 6), listOf(7, 8, 9))) {
            keyboard.addView(row(r.map { digitKey(it) }), LinearLayout.LayoutParams(-1, px(185f)))
        }
        styleFunctionKey(leftKey)
        styleFunctionKey(rightKey)
        leftKey.background = keyArt("blank")
        leftKey.text = context.getString(R.string.smartiscan_power_verify_cancel)
        leftKey.isClickable = true
        leftKey.setOnClickListener { events.cancel() }
        rightKey.isClickable = true
        rightKey.setOnClickListener {
            if (!inputOn || finished) return@setOnClickListener
            if (confirming()) submitPin() else delete()
        }
        keys.add(rightKey)
        keyboard.addView(row(listOf(leftKey, digitKey(0), rightKey)), LinearLayout.LayoutParams(-1, px(185f)))
        addView(keyboard, LayoutParams(-1, -2, Gravity.BOTTOM))
        art.get(PowerArt.P + "sm_keypad_shadow")?.let {
            val shadow = ImageView(context)
            shadow.scaleType = ImageView.ScaleType.FIT_XY
            shadow.setImageDrawable(it)
            addView(shadow, LayoutParams(-1, px(14f), Gravity.BOTTOM).apply { bottomMargin = px(740f) })
        }
        addFakeStatusBar()
        tip.setText(R.string.smartiscan_power_verify_enter_password)
        rebuildDots()
        updateRightKey()
    }

    private fun keyArt(name: String): Drawable? = art.get(PowerArt.P + "sm_keyboard_$name")

    private fun row(views: List<View>) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        for (v in views) addView(v, LinearLayout.LayoutParams(0, -1, 1f))
    }

    private fun plainKey(): Drawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(0xFFEEEEEE.toInt()))
        addState(intArrayOf(), ColorDrawable(0xFFFFFFFF.toInt()))
    }

    private fun digitKey(d: Int): View {
        val v = TextView(context)
        val bg = keyArt(d.toString())
        v.background = bg ?: plainKey()
        if (bg == null) {
            // Without the art the digit is not in a bitmap: draw it.
            v.text = d.toString()
            v.typeface = style.regular
            v.setTextSize(TypedValue.COMPLEX_UNIT_PX, tpx(60f))
            v.setTextColor(0xFF666666.toInt())
            v.gravity = Gravity.CENTER
        }
        v.contentDescription = d.toString()
        v.isClickable = true
        v.setOnClickListener { digit(d) }
        keys.add(v)
        return v
    }

    private fun styleFunctionKey(v: TextView) {
        v.typeface = style.bold
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX, tpx(37.5f))
        v.setTextColor(PowerMenuMetrics.KEY_TEXT_COLOR)
        v.setShadowLayer(0.1f, 0f, 2f * style.scale, PowerMenuMetrics.TIP_SHADOW)
        v.gravity = Gravity.CENTER
    }

    private fun confirming() = confirmFrom > 0 && count >= confirmFrom

    private fun updateRightKey() {
        if (confirming()) {
            rightKey.background = keyArt("blank")
            rightKey.text = context.getString(R.string.smartiscan_power_verify_confirm)
            rightKey.contentDescription = rightKey.text
        } else {
            val bg = keyArt("delete")
            rightKey.background = bg ?: plainKey()
            rightKey.text = if (bg == null) "\u232B" else ""
            rightKey.contentDescription = context.getString(R.string.smartiscan_kg_delete)
        }
    }

    private fun rebuildDots() {
        dots.removeAllViews()
        // 16 digits would be wider than the screen: shrink the cells then.
        val k = if (dotCount * 90f > 960f) 960f / (dotCount * 90f) else 1f
        repeat(dotCount) {
            dots.addView(ImageView(context), LinearLayout.LayoutParams(px(50f * k), px(50f * k)).apply {
                leftMargin = px(20f * k); rightMargin = px(20f * k)
            })
        }
        refreshDots()
    }

    private fun refreshDots() {
        for (i in 0 until dots.childCount) {
            val key = when {
                error -> "easy_password_dot_error"
                i < count -> "easy_password_dot_full"
                else -> "easy_password_dot_empty"
            }
            val color = when (key) {
                "easy_password_dot_error" -> 0xFFE4665D.toInt()
                "easy_password_dot_full" -> 0xFF888888.toInt()
                else -> 0x30606060
            }
            (dots.getChildAt(i) as ImageView).setImageDrawable(art.get(PowerArt.P + key) ?: plainOval(color))
        }
    }

    private fun digit(d: Int) {
        if (!inputOn || finished || entered.length >= MAX_LEN) return
        if (pinLength > 0 && entered.length >= pinLength) return
        entered.append(('0' + d))
        count = entered.length
        events.activity()
        if (count > dotCount) {
            dotCount = count
            rebuildDots()
        } else {
            refreshDots()
        }
        updateRightKey()
        if (pinLength > 0 && count == pinLength) post { submitPin() }
    }

    private fun delete() {
        if (!inputOn || finished || entered.isEmpty()) return
        val last = entered.length - 1
        entered.setCharAt(last, '\u0000')
        entered.setLength(last)
        count = entered.length
        if (pinLength <= 0 && dotCount > 4) {
            dotCount = max(4, count)
            rebuildDots()
        } else {
            refreshDots()
        }
        updateRightKey()
    }

    private fun submitPin() {
        if (finished || !inputOn || entered.isEmpty()) return
        submit(entered, null, null)
    }

    override fun handleKey(e: KeyEvent): Boolean {
        val code = e.keyCode
        val isDigit = code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 || code in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9
        if (!isDigit && code != KeyEvent.KEYCODE_DEL && code != KeyEvent.KEYCODE_ENTER && code != KeyEvent.KEYCODE_NUMPAD_ENTER) return false
        if (e.action == KeyEvent.ACTION_DOWN) {
            when {
                code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> digit(code - KeyEvent.KEYCODE_0)
                code in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> digit(code - KeyEvent.KEYCODE_NUMPAD_0)
                code == KeyEvent.KEYCODE_DEL -> delete()
                else -> if (pinLength <= 0 && confirming()) submitPin()
            }
        }
        return true
    }

    override fun setInputEnabled(on: Boolean) {
        inputOn = on
        for (k in keys) k.isEnabled = on
    }

    override fun resetState() {
        wipe(entered)
        count = 0
        error = false
        dotCount = if (pinLength > 0) pinLength.coerceAtMost(MAX_LEN) else 4
        rebuildDots()
        updateRightKey()
        setInputEnabled(true)
    }

    override fun resetTips() {
        tip.setText(R.string.smartiscan_power_verify_enter_password)
        tip.setTextColor(PowerMenuMetrics.TIP_COLOR)
    }

    override fun showWrong() {
        error = true
        refreshDots()
        tip.setText(R.string.smartiscan_power_verify_wrong_password)
        tip.setTextColor(PowerMenuMetrics.TIP_COLOR_WRONG)
        shakeAnimator(dots, style.scale).start()
    }

    override fun onWrong(lockoutMs: Long) {
        super.onWrong(lockoutMs)
        if (lockoutMs > 0) {
            // A11: 500 ms after the wrong shake the dots are empty again while the countdown runs.
            mainHandler.postDelayed({
                if (!finished) {
                    wipe(entered)
                    count = 0
                    error = false
                    refreshDots()
                    updateRightKey()
                }
            }, 500L)
        }
    }

    override fun showCountdownTip(text: CharSequence) {
        tip.text = text
        tip.setTextColor(PowerMenuMetrics.TIP_COLOR_WRONG)
    }

    override fun wipeInput() = wipe(entered)

    private companion object {
        const val MAX_LEN = 16
    }
}

/**
 * A11 ShutDownEncryptionPatternView: light gradient page, tip at y 327 (45 px), the framework pattern view 543 px from
 * the top (reused [KeyguardPatternGrid]: same art, geometry and hit test as the lock screen) and a 228 x 144 "取消"
 * button right under it. A wrong pattern is reported from the first cell on (A11 pattern.size >= 1).
 */
internal class ShutdownPatternPage(
    context: Context,
    style: PowerMenuStyle,
    host: ShutdownVerifyHost,
    events: VerifyEvents,
    irregular: Boolean,
    stealth: Boolean,
) : VerifyPage(context, style, PowerMenuView.VERIFY_PATTERN, host, events, irregular) {
    private val grid = KeyguardPatternGrid(context, KeyguardSecurityStyle(style.scale, style.art, style.bold, style.regular))
    private val tip = tipView(45f, PowerMenuMetrics.TIP_COLOR_PATTERN)
    private val cancel = TextView(context)

    init {
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(PowerMenuMetrics.PATTERN_BG_TOP, PowerMenuMetrics.PATTERN_BG_BOTTOM))
        addView(tip, LayoutParams(-1, -2).apply { topMargin = px(327f); leftMargin = px(12.5f); rightMargin = px(12.5f) })
        grid.stealth = stealth
        grid.listener = object : KeyguardPatternGrid.Listener {
            override fun onPatternStart() {
                // A11: a new gesture right after a wrong one clears the old pattern first, the pending reset must not hit it.
                cancelReset()
            }

            override fun onCellAdded(cells: List<Int>) {}

            override fun onPatternDetected(cells: List<Int>) {
                events.activity()
                submit(null, cells, null)
            }
        }
        addView(grid, LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = px(543f) })
        cancel.apply {
            text = context.getString(R.string.smartiscan_power_verify_cancel)
            typeface = style.bold
            setTextSize(TypedValue.COMPLEX_UNIT_PX, tpx(40.5f))
            setTextColor(PowerMenuMetrics.TIP_COLOR_PATTERN)
            setShadowLayer(0.1f, 0f, 2f * style.scale, PowerMenuMetrics.TIP_SHADOW)
            gravity = Gravity.CENTER
            isClickable = true
            background = art.get(PowerArt.P + "pattern_cancel_btn")
            setOnClickListener { events.cancel() }
        }
        addView(cancel, LayoutParams(px(228f), px(144f), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = px(543f) + px(1080f)
        })
        addFakeStatusBar()
        tip.setText(R.string.smartiscan_power_verify_draw_pattern)
    }

    override fun setInputEnabled(on: Boolean) = grid.setInputEnabled(on)

    override fun resetState() {
        grid.clear()
        grid.setInputEnabled(true)
    }

    override fun resetTips() {
        tip.setText(R.string.smartiscan_power_verify_draw_pattern)
        tip.setTextColor(PowerMenuMetrics.TIP_COLOR_PATTERN)
    }

    override fun showWrong() {
        grid.setMode(KeyguardPatternGrid.Mode.WRONG)
        tip.setText(R.string.smartiscan_power_verify_wrong_pattern)
        tip.setTextColor(PowerMenuMetrics.TIP_COLOR_WRONG)
        shakeAnimator(tip, style.scale).start()
    }

    override fun onWrong(lockoutMs: Long) {
        super.onWrong(lockoutMs)
        // Without lockout the next gesture is accepted at once (it clears the red pattern itself).
        if (lockoutMs <= 0) grid.setInputEnabled(true)
    }

    override fun onCorrect() = grid.setMode(KeyguardPatternGrid.Mode.CORRECT)

    override fun showCountdownTip(text: CharSequence) {
        tip.text = text
        tip.setTextColor(PowerMenuMetrics.TIP_COLOR_WRONG)
    }

    override fun wipeInput() = grid.clear()
}

/**
 * A11 ShutDownEncryptionPasswordView: title bar "密码" with the blue "取消" small button on the right (120 high, 120
 * lower on a notch screen), tip 580 px under it, the 720 x 132 field 50 px under the tip. The keyboard comes up while
 * the page slides in (below 48 px offset); IME Done submits, there is no confirm button.
 */
private val IME_RETRY_MS = longArrayOf(150L, 400L)

internal class ShutdownPasswordPage(
    context: Context,
    style: PowerMenuStyle,
    host: ShutdownVerifyHost,
    events: VerifyEvents,
    irregular: Boolean,
) : VerifyPage(context, style, PowerMenuView.VERIFY_PASSWORD, host, events, irregular) {
    private val tip = tipView(35f, PowerMenuMetrics.TIP_COLOR)
    private val field = EditText(context)
    private var imeWanted = false

    init {
        background = tiledBackground()
        val top = if (irregular) px(120f) else 0
        val bar = FrameLayout(context)
        bar.setBackgroundColor(0xFFFFFFFF.toInt())
        val title = TextView(context).apply {
            setText(R.string.smartiscan_power_verify_password_title)
            typeface = style.regular
            paintFlags = paintFlags or Paint.FAKE_BOLD_TEXT_FLAG or Paint.ANTI_ALIAS_FLAG
            setTextSize(TypedValue.COMPLEX_UNIT_PX, tpx(45f))
            setTextColor(PowerMenuMetrics.TITLE_COLOR)
            gravity = Gravity.CENTER
            maxLines = 1
        }
        bar.addView(title, LayoutParams(-2, -2, Gravity.CENTER))
        val cancel = TextView(context).apply {
            text = context.getString(R.string.smartiscan_power_verify_cancel)
            typeface = style.bold
            setTextSize(TypedValue.COMPLEX_UNIT_PX, tpx(33.75f))
            setTextColor(0xFFFFFFFF.toInt())
            setShadowLayer(0.1f, 0f, -2f * style.scale, PowerMenuMetrics.BUTTON_SHADOW)
            gravity = Gravity.CENTER
            isClickable = true
            background = art.get("widget.button.small.highlight") ?: GradientDrawable().apply {
                setColor(0xFF5079D9.toInt()); cornerRadius = px(20f).toFloat()
            }
            setOnClickListener { events.cancel() }
        }
        bar.addView(cancel, LayoutParams(px(165f), px(120f), Gravity.RIGHT or Gravity.CENTER_VERTICAL).apply { rightMargin = px(15f) })
        addView(bar, LayoutParams(-1, px(120f)).apply { topMargin = top })
        val divider = View(context)
        divider.background = art.get("widget.titlebar.divider") ?: ColorDrawable(0x14000000)
        addView(divider, LayoutParams(-1, max(1, px(1.675f))).apply { topMargin = top + px(120f) })

        field.apply {
            background = art.get(PowerArt.P + "password_input_text_bg") ?: GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt()); cornerRadius = px(20f).toFloat()
            }
            setPadding(px(30f), 0, px(30f), 0)
            typeface = style.regular
            setTextSize(TypedValue.COMPLEX_UNIT_PX, tpx(60f))
            setTextColor(PowerMenuMetrics.KEY_TEXT_COLOR)
            gravity = Gravity.CENTER
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_FLAG_FORCE_ASCII or EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setOnEditorActionListener { _, actionId, event ->
                val enter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (actionId == 0 || actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_NEXT ||
                    actionId == EditorInfo.IME_ACTION_GO || enter) {
                    submitPassword()
                    true
                } else {
                    false
                }
            }
        }
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(tip, LinearLayout.LayoutParams(-1, -2).apply { leftMargin = px(12.5f); rightMargin = px(12.5f) })
        column.addView(field, LinearLayout.LayoutParams(px(720f), px(132f)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; topMargin = px(50f)
        })
        addView(column, LayoutParams(-1, -2).apply { topMargin = top + px(120f) + px(580f) })
        addFakeStatusBar()
        tip.setText(R.string.smartiscan_power_verify_enter_password)
    }

    private fun submitPassword() {
        if (finished || !field.isEnabled) return
        val t = field.text
        if (t.isNullOrEmpty()) return
        val pw = StringBuilder(t)
        field.setText("")
        events.activity()
        submit(null, null, pw)
    }

    private fun showKeyboard() {
        if (finished || !field.isEnabled) return
        field.requestFocus()
        // The host makes the window IME focusable just before the page opens; until the server has caught up a
        // show request is dropped, so ask through the insets API and retry showSoftInput a few times.
        field.post {
            try {
                field.windowInsetsController?.show(android.view.WindowInsets.Type.ime())
            } catch (e: Exception) {
            }
        }
        for (delay in IME_RETRY_MS) {
            mainHandler.postDelayed({
                if (!finished && imeWanted && field.isEnabled && field.hasFocus() &&
                    field.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) != true) {
                    try {
                        context.getSystemService(InputMethodManager::class.java)?.showSoftInput(field, 0)
                    } catch (e: Exception) {
                    }
                }
            }, delay)
        }
    }

    override fun onSlide(y: Float) {
        // A11 triggerShowSoftInput: when the page is within 48 px of the top.
        if (!imeWanted && y < px(48f)) {
            imeWanted = true
            showKeyboard()
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && imeWanted) showKeyboard()
    }

    override fun hideKeyboard() {
        imeWanted = false
        try {
            context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
        } catch (e: Exception) {
        }
    }

    override fun setInputEnabled(on: Boolean) {
        field.isEnabled = on
    }

    override fun resetState() {
        field.setText("")
        field.isEnabled = true
        if (imeWanted) showKeyboard()
    }

    override fun resetTips() {
        tip.setText(R.string.smartiscan_power_verify_enter_password)
        tip.setTextColor(PowerMenuMetrics.TIP_COLOR)
    }

    override fun showWrong() {
        tip.setText(R.string.smartiscan_power_verify_wrong_password)
        tip.setTextColor(PowerMenuMetrics.TIP_COLOR_WRONG)
        shakeAnimator(tip, style.scale).start()
    }

    override fun showCountdownTip(text: CharSequence) {
        tip.text = text
        tip.setTextColor(PowerMenuMetrics.TIP_COLOR_WRONG)
    }

    override fun wipeInput() {
        field.setText("")
    }
}
