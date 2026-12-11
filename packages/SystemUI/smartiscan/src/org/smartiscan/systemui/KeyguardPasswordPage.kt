package org.smartiscan.systemui

import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * A11 KeyguardPasswordView (layout-xxhdpi/keyguard_password_view), design px: cancel top left and emergency
 * dial top right (48 from the side, 156 from the top, min 200 x 140, 42 px bold, text at the top corner), tip at
 * y 588 (48 px bold), the 666 x 153 field 90 px below the tips (password_input_bg, padding 30, 60 px white,
 * centred, at most 16 characters, IME Done submits).
 */
class KeyguardPasswordPage(context: Context, private val style: KeyguardSecurityStyle) : FrameLayout(context) {
    private fun px(v: Float) = (v * style.scale).roundToInt()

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
    val field = EditText(context).apply {
        background = style.artwork["keyguard.input.bg"]?.newDrawable(resources)
        setPadding(px(30f), 0, px(30f), 0)
        typeface = style.regularFont
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 60f * style.scale)
        setTextColor(0xFFFFFFFF.toInt())
        gravity = Gravity.CENTER
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        imeOptions = EditorInfo.IME_FLAG_FORCE_ASCII or EditorInfo.IME_ACTION_DONE or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        filters = arrayOf(InputFilter.LengthFilter(16))
        isCursorVisible = false
    }
    val cancel = TextView(context).apply {
        typeface = style.boldFont
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 42f * style.scale)
        setTextColor(KeyguardSecurityStyle.KEY_TEXT_COLOR)
        gravity = Gravity.TOP or Gravity.LEFT
        minWidth = px(200f); minHeight = px(140f)
        text = context.getString(R.string.smartiscan_kg_cancel)
    }
    val emergencySlot = FrameLayout(context)
    private val tips = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    init {
        tips.addView(tip, LinearLayout.LayoutParams(-1, -2))
        tips.addView(rebootTip, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(30f) })
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        column.addView(tips, LinearLayout.LayoutParams(-1, -2))
        column.addView(field, LinearLayout.LayoutParams(px(666f), px(153f)).apply {
            gravity = Gravity.CENTER_HORIZONTAL; topMargin = px(90f)
        })
        addView(column, LayoutParams(-1, -2).apply { topMargin = px(588f) })
        addView(cancel, LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = px(48f); topMargin = px(156f)
        })
        addView(emergencySlot, LayoutParams(-2, -2, Gravity.TOP or Gravity.RIGHT).apply {
            rightMargin = px(48f); topMargin = px(156f)
        })
    }

    /** Native EmergencyButton as the A11 top right text ("紧急拨号" until the native label applies). */
    fun styleEmergencyButton(button: TextView) {
        button.background = null
        button.typeface = style.boldFont
        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, 42f * style.scale)
        button.setTextColor(KeyguardSecurityStyle.KEY_TEXT_COLOR)
        button.gravity = Gravity.TOP or Gravity.RIGHT
        button.isAllCaps = false
        button.setPadding(0, 0, 0, 0)
        button.minWidth = px(200f); button.minHeight = px(140f)
        button.stateListAnimator = null
        emergencySlot.removeAllViews()
        (button.parent as? ViewGroup)?.removeView(button)
        emergencySlot.addView(button, LayoutParams(-2, -2))
    }

    fun setTip(text: CharSequence, wrong: Boolean) {
        tip.text = text
        tip.setTextColor(if (wrong) KeyguardSecurityStyle.TIP_COLOR_WRONG else KeyguardSecurityStyle.TIP_COLOR)
    }

    fun setRebootTip(text: CharSequence?) {
        rebootTip.text = text ?: ""
        rebootTip.visibility = if (text.isNullOrEmpty()) GONE else VISIBLE
    }

    /** A11: the tip shakes 400 ms on a wrong password. */
    fun shakeTip(end: () -> Unit) {
        shakeAnimator(tip, style.scale).apply {
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { end() }
            })
            start()
        }
    }
}
