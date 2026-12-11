package org.smartiscan.systemui

import android.content.Context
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

/**
 * A11 SIM PIN / PUK pages (layout-xxhdpi/keyguard_sim_pin_view, keyguard_sim_puk_unlock_view), design px.
 * PIN: tip y 430.5 (45 px white), the 798 px field at y 546 (password_input_bg, padding 150, 42 px dots, the
 * 120 px confirm key inside on the right), keypad 108 px above the bottom; the delete key stays a delete key.
 * PUK: title row y 108..254 (40 px, 2 px #14ffffff lines), tip 40 px below it (360 high, 4 lines, bottom
 * aligned, 40 px), then the field (⚠ placement inferred). Submitting needs the confirm key.
 */
class KeyguardSimPad(context: Context, private val style: KeyguardSecurityStyle, private val puk: Boolean) :
    FrameLayout(context) {
    interface Listener {
        fun onDigit(digit: Int)
        fun onDelete()
        fun onConfirm()
        fun onKeyDown()
    }

    var listener: Listener? = null
    private fun px(v: Float) = (v * style.scale).roundToInt()
    private fun art(key: String): Drawable? = style.artwork[key]?.newDrawable(resources)?.mutate()

    val title = TextView(context).apply {
        typeface = style.regularFont
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 40f * style.scale)
        setTextColor(KeyguardSecurityStyle.TIP_COLOR)
        gravity = Gravity.CENTER
    }
    private val tip = TextView(context).apply {
        typeface = style.regularFont
        setTextSize(TypedValue.COMPLEX_UNIT_PX, (if (puk) 40f else 45f) * style.scale)
        setTextColor(KeyguardSecurityStyle.TIP_COLOR)
        gravity = if (puk) Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM else Gravity.CENTER
        if (puk) { maxLines = 4; setPadding(px(26f), px(26f), px(26f), px(26f)) }
    }
    private val dots = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
    }
    private val confirm = ImageView(context).apply {
        setImageDrawable(art("keyguard.sim.confirm"))
        isEnabled = false
        contentDescription = context.getString(R.string.smartiscan_kg_confirm)
        setOnClickListener { if (inputEnabled) listener?.onConfirm() }
    }
    val emergencySlot = FrameLayout(context)
    private val keys = ArrayList<View>()
    private var entered = 0
    private var error = false
    private var inputEnabled = true

    init {
        val field = FrameLayout(context).apply { background = art("keyguard.input.bg") }
        field.addView(dots, LayoutParams(-1, -1).apply { leftMargin = px(150f); rightMargin = px(150f) })
        field.addView(confirm, LayoutParams(-2, -2, Gravity.RIGHT or Gravity.CENTER_VERTICAL))
        if (puk) {
            val bar = FrameLayout(context)
            bar.addView(title, LayoutParams(-1, -1))
            bar.addView(View(context).apply { setBackgroundColor(0x14FFFFFF) }, LayoutParams(-1, px(2f), Gravity.TOP))
            bar.addView(View(context).apply { setBackgroundColor(0x14FFFFFF) }, LayoutParams(-1, px(2f), Gravity.BOTTOM))
            addView(bar, LayoutParams(-1, px(146f)).apply { topMargin = px(108f) })
            addView(tip, LayoutParams(-1, px(360f)).apply { topMargin = px(108f + 146f + 40f) })
            addView(field, LayoutParams(px(798f), -2, Gravity.CENTER_HORIZONTAL).apply {
                topMargin = px(108f + 146f + 40f + 360f + 40f)
            })
        } else {
            addView(tip, LayoutParams(-1, -2).apply { topMargin = px(430.5f) })
            addView(field, LayoutParams(px(798f), -2, Gravity.CENTER_HORIZONTAL).apply { topMargin = px(546f) })
        }
        val keyboard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(36f), 0, px(36f), 0)
        }
        for (row in listOf(listOf(1, 2, 3), listOf(4, 5, 6), listOf(7, 8, 9))) {
            keyboard.addView(row(row.map { digitKey(it) }), LinearLayout.LayoutParams(-1, px(222f)))
        }
        val delete = View(context).apply {
            background = art("keyguard.keypad.delete")
            contentDescription = context.getString(R.string.smartiscan_kg_delete)
            isClickable = true
            setOnClickListener { if (inputEnabled) listener?.onDelete() }
            setOnTouchListener(::keyTouch)
        }
        keys.add(delete)
        keyboard.addView(row(listOf(emergencySlot, digitKey(0), delete)), LinearLayout.LayoutParams(-1, px(222f)))
        addView(keyboard, LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = px(108f) })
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

    private fun digitKey(d: Int) = View(context).apply {
        background = art("keyguard.keypad.$d")
        contentDescription = d.toString()
        isClickable = true
        setOnClickListener { if (inputEnabled) listener?.onDigit(d) }
        setOnTouchListener(::keyTouch)
        keys.add(this)
    }

    /** Native EmergencyButton as the A11 blank key. */
    fun styleEmergencyKey(button: TextView) {
        button.background = art("keyguard.keypad.blank")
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

    /** One 42 px dot per digit (at most 16), error art for all of them after a failure. */
    fun setEntered(length: Int) {
        entered = length
        while (dots.childCount < length) dots.addView(ImageView(context), LinearLayout.LayoutParams(px(42f), px(42f)))
        while (dots.childCount > length) dots.removeViewAt(dots.childCount - 1)
        for (i in 0 until dots.childCount) {
            (dots.getChildAt(i) as ImageView).setImageDrawable(art(if (error) "keyguard.sim.dot_error" else "keyguard.sim.dot"))
        }
        confirm.isEnabled = length > 0 && inputEnabled
    }

    fun setTip(text: CharSequence, wrong: Boolean) {
        tip.text = text
        tip.setTextColor(if (wrong) KeyguardSecurityStyle.TIP_COLOR_WRONG else KeyguardSecurityStyle.TIP_COLOR)
    }

    fun setInputEnabled(enabled: Boolean) {
        inputEnabled = enabled
        for (k in keys) k.isEnabled = enabled
        confirm.isEnabled = enabled && entered > 0
    }

    /** A11 failure: dots in the error art, keys off; [reset] after 1000 ms (SIM mCancelRunnable). */
    fun showError(text: CharSequence, reset: () -> Unit) {
        error = true
        setEntered(entered)
        setTip(text, true)
        setInputEnabled(false)
        postDelayed({
            error = false
            setInputEnabled(true)
            reset()
        }, 1000)
    }
}
