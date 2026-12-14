package org.smartiscan.systemui

import android.animation.Keyframe
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** A11 unlock page art and fonts (keyguard.keypad.*, keyguard.pin.*), from the theme. */
class KeyguardSecurityStyle(
    val scale: Float,
    val artwork: Map<String, Drawable.ConstantState>,
    val boldFont: Typeface,
    val regularFont: Typeface,
) {
    /** SIM confirm key, SIM dots and the input field art: the A11 SIM PIN / PUK pages can be used. */
    val simReady: Boolean get() = listOf("keyguard.sim.confirm", "keyguard.sim.dot", "keyguard.sim.dot_error",
        "keyguard.input.bg").all { it in artwork }

    /** keyguard.input.bg present: the A11 complex password page can be used. */
    val passwordReady: Boolean get() = "keyguard.input.bg" in artwork

    /** keyguard.pattern.bg / dot_on / dot_wrong present: the A11 pattern page can be used. */
    val patternReady: Boolean get() = listOf("keyguard.pattern.bg", "keyguard.pattern.dot_on",
        "keyguard.pattern.dot_wrong").all { it in artwork }
    companion object {
        const val TIP_COLOR = 0xFFFFFFFF.toInt() // sm_password_tip
        const val TIP_COLOR_WRONG = 0xFFD44D44.toInt() // sm_password_tip_wrong
        const val REBOOT_TIP_COLOR = 0xCCFFFFFF.toInt()
        const val KEY_TEXT_COLOR = 0xFFFFFFFF.toInt()
    }
}

/** A11 shake (playShakeAnimation): translationX 0/-25/25/-25/25/-25/25/0 at 0/.1/.26/.42/.58/.74/.9/1, 400 ms. */
fun shakeAnimator(target: View, scale: Float): ObjectAnimator {
    val d = 25f * scale
    val frames = arrayOf(0f to 0f, 0.10f to -d, 0.26f to d, 0.42f to -d, 0.58f to d, 0.74f to -d, 0.90f to d, 1f to 0f)
        .map { Keyframe.ofFloat(it.first, it.second) }.toTypedArray()
    return ObjectAnimator.ofPropertyValuesHolder(target, PropertyValuesHolder.ofKeyframe(View.TRANSLATION_X, *frames))
        .apply { duration = 400 }
}

/**
 * A11 KeyguardPINView (layout-xxhdpi/keyguard_pin_view + easy_password_keyboard), full screen in design px:
 * tip at y 588 (48 px bold), dots 96 px below (45 px, 36 px each side), 4 x 3 keypad 78 px from the bottom
 * (rows 222, keys 312 x 198, 12 px margins, 36 px side padding). The emergency key is supplied by the adapter
 * ([emergencySlot]) so that the native EmergencyButton logic stays in charge.
 */
class KeyguardPinPad(context: Context, private val style: KeyguardSecurityStyle) : FrameLayout(context) {
    interface Listener {
        fun onDigit(digit: Int)
        fun onDelete()
        fun onCancel()
        fun onConfirm()
        fun onKeyDown()
    }

    var listener: Listener? = null
    private fun px(v: Float) = (v * style.scale).roundToInt()
    private fun art(key: String) = style.artwork[key]?.newDrawable(resources)?.mutate()

    private val tip = TextView(context).apply {
        typeface = style.boldFont
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 48f * style.scale)
        setTextColor(KeyguardSecurityStyle.TIP_COLOR)
        gravity = Gravity.CENTER
    }
    private val rebootTip = TextView(context).apply {
        typeface = style.regularFont
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 42f * style.scale)
        setTextColor(KeyguardSecurityStyle.REBOOT_TIP_COLOR)
        gravity = Gravity.CENTER
        visibility = GONE
    }
    private val dots = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val keys = ArrayList<View>()
    /** Bottom-left key: the adapter puts the native EmergencyButton here. */
    val emergencySlot = FrameLayout(context)
    private val deleteKey = TextView(context)
    private var dotCount = 4
    private var entered = 0
    private var error = false
    private var inputEnabled = true
    /** Digits from which the bottom right key confirms (native: no auto confirm); -1 never. */
    private var confirmFrom = -1

    init {
        val tips = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        tips.addView(tip, LinearLayout.LayoutParams(-1, -2))
        tips.addView(rebootTip, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(30f) })
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(tips, LinearLayout.LayoutParams(-1, -2))
        column.addView(dots, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL; topMargin = px(96f)
        })
        addView(column, LayoutParams(-1, -2).apply { topMargin = px(588f) })

        val keyboard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(36f), 0, px(36f), 0)
        }
        val order = listOf(listOf(1, 2, 3), listOf(4, 5, 6), listOf(7, 8, 9))
        for (row in order) keyboard.addView(row(row.map { digitKey(it) }), LinearLayout.LayoutParams(-1, px(222f)))
        deleteKey.apply {
            typeface = style.boldFont
            setTextSize(TypedValue.COMPLEX_UNIT_PX, 42f * style.scale)
            setTextColor(KeyguardSecurityStyle.KEY_TEXT_COLOR)
            gravity = Gravity.CENTER
            setOnClickListener {
                if (!inputEnabled) return@setOnClickListener
                when {
                    entered == 0 -> listener?.onCancel()
                    confirming -> listener?.onConfirm()
                    else -> listener?.onDelete()
                }
            }
            // While the key confirms, a long press deletes the last digit.
            setOnLongClickListener {
                if (inputEnabled && confirming) { listener?.onDelete(); true } else false
            }
            setOnTouchListener(::keyTouch)
        }
        keys.add(deleteKey)
        keyboard.addView(row(listOf(emergencySlot, digitKey(0), deleteKey)), LinearLayout.LayoutParams(-1, px(222f)))
        addView(keyboard, LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = px(78f) })
        setDotCount(4)
        updateDeleteKey()
    }

    private fun keyTouch(v: View, e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN && inputEnabled) listener?.onKeyDown()
        return false
    }

    private fun row(views: List<View>) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        for (v in views) addView(v, LinearLayout.LayoutParams(0, -1, 1f).apply {
            val m = px(12f); setMargins(m, m, m, m)
        })
    }

    /** Theme keys with normal / pressed states come back as one selector (ThemeManager). */
    private fun states(key: String): Drawable = art(key) ?: android.graphics.drawable.ColorDrawable(0)

    private fun digitKey(d: Int) = View(context).apply {
        background = states("keyguard.keypad.$d")
        contentDescription = d.toString()
        isClickable = true
        setOnClickListener { if (inputEnabled) listener?.onDigit(d) }
        setOnTouchListener(::keyTouch)
        keys.add(this)
    }

    /** Native EmergencyButton styled as the A11 blank key (sm_keyboard_blank, 42 px bold white). */
    fun styleEmergencyKey(button: TextView) {
        button.background = states("keyguard.keypad.blank")
        button.typeface = style.boldFont
        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, 42f * style.scale)
        button.setTextColor(KeyguardSecurityStyle.KEY_TEXT_COLOR)
        button.gravity = Gravity.CENTER
        button.isAllCaps = false
        button.setPadding(0, 0, 0, 0)
        button.minHeight = 0; button.minWidth = 0
        button.stateListAnimator = null
        emergencySlot.removeAllViews()
        (button.parent as? ViewGroup)?.removeView(button)
        emergencySlot.addView(button, LayoutParams(-1, -1))
    }

    fun setDotCount(count: Int) {
        if (count == dotCount && dots.childCount == count) return
        dotCount = count
        dots.removeAllViews()
        repeat(count) {
            dots.addView(ImageView(context), LinearLayout.LayoutParams(px(45f), px(45f)).apply {
                leftMargin = px(36f); rightMargin = px(36f)
            })
        }
        updateDots()
    }

    /** [length] digits entered so far. */
    fun setEntered(length: Int) {
        entered = length
        if (dotCount < length) setDotCount(length) else updateDots()
        updateDeleteKey()
    }

    private fun updateDots() {
        for (i in 0 until dots.childCount) {
            val key = when { error -> "keyguard.pin.dot_error"; i < entered -> "keyguard.pin.dot_full"; else -> "keyguard.pin.dot_empty" }
            (dots.getChildAt(i) as ImageView).setImageDrawable(art(key))
        }
    }

    private val confirming get() = confirmFrom > 0 && entered >= confirmFrom

    fun setConfirmFrom(digits: Int) {
        confirmFrom = digits
        updateDeleteKey()
    }

    /** Hardware keyboard entry points (SmartiscanPinView.onKeyDown). */
    fun digit(d: Int) { if (inputEnabled) listener?.onDigit(d) }
    fun delete() { if (inputEnabled && entered > 0) listener?.onDelete() }
    fun confirm() { if (inputEnabled) listener?.onConfirm() }

    /**
     * A11: the delete key reads "Cancel" on the blank key art while nothing is entered. Native rule (user
     * 2026-12-11): without auto confirm it reads "Confirm" from [confirmFrom] digits.
     */
    private fun updateDeleteKey() {
        if (confirming) {
            deleteKey.background = states("keyguard.keypad.blank")
            deleteKey.text = context.getString(R.string.smartiscan_kg_confirm)
            deleteKey.contentDescription = deleteKey.text
        } else if (entered == 0) {
            deleteKey.background = states("keyguard.keypad.blank")
            deleteKey.text = context.getString(R.string.smartiscan_kg_cancel)
            deleteKey.contentDescription = deleteKey.text
        } else {
            deleteKey.background = states("keyguard.keypad.delete")
            deleteKey.text = ""
            deleteKey.contentDescription = context.getString(R.string.smartiscan_kg_delete)
        }
    }

    fun setTip(text: CharSequence, wrong: Boolean) {
        tip.text = text
        tip.setTextColor(if (wrong) KeyguardSecurityStyle.TIP_COLOR_WRONG else KeyguardSecurityStyle.TIP_COLOR)
    }

    /** A11 handleFingerprintFailed: the tip shakes 400 ms. */
    fun shakeTip() { shakeAnimator(tip, style.scale).start() }

    fun setRebootTip(text: CharSequence?) {
        rebootTip.text = text ?: ""
        rebootTip.visibility = if (text.isNullOrEmpty()) GONE else VISIBLE
    }

    fun setInputEnabled(enabled: Boolean) {
        inputEnabled = enabled
        for (k in keys) k.isEnabled = enabled
    }

    /** A11 onCheckResult wrong: all dots error, the dots shake 400 ms with the keys disabled, then reset. */
    fun playError(end: () -> Unit) {
        error = true
        updateDots()
        setInputEnabled(false)
        shakeAnimator(dots, style.scale).apply {
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    error = false
                    setInputEnabled(true)
                    end()
                }
            })
            start()
        }
    }

    /** Fingerprint success (handleFingerprintSuccess): all dots full. */
    fun fillDots() {
        entered = dotCount
        updateDots()
    }
}
