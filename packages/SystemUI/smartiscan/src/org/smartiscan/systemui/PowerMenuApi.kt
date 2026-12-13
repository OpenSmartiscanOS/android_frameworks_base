package org.smartiscan.systemui

import android.content.res.Resources
import android.graphics.Typeface
import android.graphics.drawable.Drawable

/**
 * A11 power key menu and shutdown verification values (SmartisanGlobalActions, com.android.systemui.shutdown.*).
 * [scale] = device short side / 1080 (design pixels at 1080 width); [art] = theme drawables by full theme key
 * ([PowerMenuView.THEME_KEYS]); keys the theme lacks are drawn with plain shapes; [regular] / [bold] = theme fonts.
 */
class PowerMenuStyle(
    /** Design pixel to device pixel factor. */
    val scale: Float,
    /** Theme drawables by full theme key (system.power.*, plus the reused widget.* / keyguard.pattern.* keys). */
    val art: Map<String, Drawable.ConstantState>,
    /** Regular UI font (verification tips, password page title). */
    val regular: Typeface,
    /** Bold UI font (menu title, buttons, keypad cancel / confirm). */
    val bold: Typeface,
)

/** Targets of the Lineage "advanced reboot" submenu (opened by a long press on the reboot button). */
enum class RebootTarget {
    /** Reboot to recovery. */
    RECOVERY,

    /** Reboot to the bootloader. */
    BOOTLOADER,

    /** Reboot to fastbootd (only offered when the device supports it). */
    FASTBOOTD,
}

/** What [PowerMenuView] tells its host. All calls are on the main thread. */
interface PowerMenuCallbacks {
    /** The user tapped the power off button: the host decides (verify the credential or shut down). */
    fun onShutdownClicked()

    /** The user tapped the reboot button. */
    fun onRebootClicked()

    /** The user picked an entry of the advanced reboot submenu. */
    fun onAdvancedReboot(target: RebootTarget)

    /** Any touch or key on the menu or the verification page (the host calls PowerManager.userActivity, throttled). */
    fun onUserActivity()

    /**
     * The view is finished (exit animation, cancel of the verification page, any reason) and always the last call:
     * the host removes the window. It may follow [ShutdownVerifyHost.onVerifyCancelled]; make the release idempotent.
     */
    fun onDismissed()
}

/** The host side of the shutdown verification pages (credential check and results). All calls are on the main thread. */
interface ShutdownVerifyHost {
    /**
     * Check the entered credential and call [result] on the main thread: `ok = true`, or `ok = false` with the
     * remaining lockout in ms (0 = none). [pin] is set for [PowerMenuView.VERIFY_PIN], [pattern] (cell indices 0..8,
     * row * 3 + column) for [PowerMenuView.VERIFY_PATTERN], [password] for [PowerMenuView.VERIFY_PASSWORD]. The
     * char sequence is wiped by the view after [result]; copy it before returning if it is used later.
     */
    fun check(kind: Int, pin: CharSequence?, pattern: List<Int>?, password: CharSequence?, result: (ok: Boolean, lockoutMs: Long) -> Unit)

    /** Ongoing lockout in ms when the page opens (A11 "N 秒后重试" countdown), 0 = none. */
    fun currentLockoutMs(): Long

    /**
     * Verified: the success slide-up finished and the A11 550 ms wait ([PowerMenuMetrics.VERIFIED_SHUTDOWN_DELAY_MS])
     * has elapsed behind a black screen. The host shuts down right now (no extra delay).
     */
    fun onVerified()

    /** The user cancelled: the page has slid out; the host removes the window (followed by [PowerMenuCallbacks.onDismissed]). */
    fun onVerifyCancelled()
}

/** A11 numbers (design pixels unless noted) and timings of the power menu, with their source. */
object PowerMenuMetrics {
    /** config_power_menu_anim_time. */
    const val ANIM_MS = 450L

    /** Exit mask fade and action fade: POWER_MENU_ANIM_DURATION + 100. */
    const val FADE_MS = 550L

    /** Background screenshot scale at the end of the enter animation. */
    const val SCREENSHOT_SCALE = 0.93f

    /** Mask alpha at the start / end of the enter animation (END_ALPHA 0.85). */
    const val MASK_ALPHA_START = 0.6f
    const val MASK_ALPHA_END = 0.85f

    /** Delay between the click on power off and the shutdown call (startActionAnimator + postDelayed 550). */
    const val ACTION_DELAY_MS = 550L

    /** Delay between the verification success and the shutdown (POWER_MENU_ANIM_DURATION + 100). */
    const val VERIFIED_SHUTDOWN_DELAY_MS = 550L

    /** ShutDownEncryptionBaseView.SNAP_TOP_DURATION_MIN: slide in / out of the verification pages. */
    const val SLIDE_MS = 300L

    /** Delay before the cancel slide-out: the password page waits for the keyboard to go. */
    const val CANCEL_DELAY_PASSWORD_MS = 650L
    const val CANCEL_DELAY_MS = 100L

    /** The menu panel goes away this long after the verification page started (A11 postDelayed 500). */
    const val MENU_HIDE_DELAY_MS = 500L

    /** Time a wrong attempt stays visible before the page resets (no lockout). */
    const val WRONG_RESET_MS = 400L

    /** Wrong attempt vibration (Vibrator.vibrate({0, 200})). */
    const val WRONG_VIBRATE_MS = 200L

    /** Panel content colour (framework smartisan_power_menu_item, #f5f5f5f5). */
    const val PANEL_COLOR = 0xF5F5F5F5.toInt()

    /** Menu title colour (title_text_color). */
    const val TITLE_COLOR = 0x99000000.toInt()

    /** Button text shadow (button_text_shadow_colors). */
    const val BUTTON_SHADOW = 0x26000000

    /** Verification tips: PIN / password page (cmpl_unlock_view_tips_normal), pattern page, wrong, shadow. */
    const val TIP_COLOR = 0x66000000
    const val TIP_COLOR_PATTERN = 0x99000000.toInt()
    const val TIP_COLOR_WRONG = 0xFFD44D44.toInt()
    const val TIP_SHADOW = 0x2DFFFFFF

    /** Keypad cancel / confirm text and the password field text (#9e000000). */
    const val KEY_TEXT_COLOR = 0x9E000000.toInt()

    /** Pattern page gradient (pattern_view_background, top / bottom). */
    const val PATTERN_BG_TOP = 0xFFFFFFFF.toInt()
    const val PATTERN_BG_BOTTOM = 0xFFF5F5F5.toInt()
}

/** Theme lookups with plain fallbacks: a missing or broken drawable is null, never an exception. */
internal class PowerArt(private val style: PowerMenuStyle, private val resources: Resources) {
    /** A fresh drawable for the full theme [key], or null. */
    fun get(key: String): Drawable? = try {
        style.art[key]?.newDrawable(resources)?.mutate()
    } catch (e: Exception) {
        null
    }

    operator fun contains(key: String) = key in style.art

    companion object {
        const val P = "system.power."
    }
}
