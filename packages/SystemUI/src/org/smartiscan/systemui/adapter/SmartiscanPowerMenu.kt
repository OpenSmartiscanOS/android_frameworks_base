package org.smartiscan.systemui.adapter

import android.app.ActivityManager
import android.app.StatusBarManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.service.dreams.IDreamManager
import android.util.Log
import android.view.Display
import android.view.WindowManager
import com.android.internal.widget.LockPatternChecker
import com.android.internal.widget.LockPatternUtils
import com.android.internal.widget.LockPatternView
import com.android.internal.widget.LockscreenCredential
import com.android.systemui.broadcast.BroadcastDispatcher
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.keyguard.WakefulnessLifecycle
import com.android.systemui.plugins.GlobalActions.GlobalActionsManager
import com.android.systemui.screenshot.ImageCapture
import com.android.systemui.settings.UserTracker
import com.android.systemui.shade.ShadeController
import javax.inject.Inject
import org.lineageos.internal.util.PowerMenuUtils
import org.smartiscan.sdk.theme.ThemeManager
import org.smartiscan.systemui.PowerMenuCallbacks
import org.smartiscan.systemui.PowerMenuStyle
import org.smartiscan.systemui.PowerMenuView
import org.smartiscan.systemui.RebootTarget
import org.smartiscan.systemui.ShutdownVerifyHost
import org.smartiscan.ui.Design
import org.smartiscan.ui.Fonts

/**
 * P1.5 A11 power key menu and shutdown verification (SmartisanSystemUI-10, -58, -60..-72; spec
 * docs/rebuild/powermenu-p15-spec.md). [GlobalActionsImpl.showGlobalActions] asks [shouldHandle] and hands the
 * request over; everything else (window, screenshot, actions, credential check) lives here, the views are
 * [PowerMenuView] in the smartiscan module.
 *
 * Switches: Settings.Secure smartiscan_power_menu (default 1, 0 = native GlobalActionsDialogLite) and
 * smartiscan_shutdown_verify (default 1, 0 = power off without the credential). A theme without the
 * [PowerMenuView.REQUIRED_KEYS] also means native; without [PowerMenuView.VERIFY_KEYS] power off skips the check.
 */
@SysUISingleton
class SmartiscanPowerMenu @Inject constructor(
    private val context: Context,
    private val userTracker: UserTracker,
    private val lockPatternUtils: LockPatternUtils,
    private val imageCapture: ImageCapture,
    private val shadeController: ShadeController,
    private val broadcastDispatcher: BroadcastDispatcher,
    private val dreamManager: IDreamManager,
    private val wakefulness: WakefulnessLifecycle,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker: Handler by lazy { Handler(HandlerThread(TAG).apply { start() }.looper) }
    private val wm = context.getSystemService(WindowManager::class.java)!!
    private val power = context.getSystemService(PowerManager::class.java)!!
    private val statusBar = context.getSystemService(StatusBarManager::class.java)
    private val displays = context.getSystemService(DisplayManager::class.java)!!

    private var style: PowerMenuStyle? = null
    private var styleLoading = false
    private var styleReload = false

    /** One menu at a time (A11: a second request while shown is ignored). */
    private var session: Session? = null

    private val themeListener = ThemeManager.ThemeListener { main.post { loadStyle() } }

    init {
        // Load at SystemUI start (GlobalActionsImpl is created then): the first long press must not miss the theme.
        main.post {
            ThemeManager.from(context).addListener(main::post, themeListener)
            loadStyle()
        }
    }

    /**
     * Whether the Smartisan menu takes this request: the switch is on and the theme has the required keys. The
     * style is loaded in the background on first use; until then (and while a request is pending) the answer
     * follows the last loaded theme.
     */
    fun shouldHandle(): Boolean {
        if (session != null) return true
        if (secureInt(KEY_POWER_MENU, 1) == 0) return false
        val st = style ?: return false
        return PowerMenuView.REQUIRED_KEYS.all { it in st.art }
    }

    /** GlobalActionsImpl.showGlobalActions: shows the menu 500 ms later (A11 PWM 1500 + 500 ms). */
    fun show(manager: GlobalActionsManager) {
        // PWM falls back to its legacy menu when onGlobalActionsShown does not come within 5 s (spec 2.2).
        manager.onGlobalActionsShown()
        if (session != null) return
        val st = style ?: run { manager.onGlobalActionsHidden(); return }
        val s = Session(manager, st)
        session = s
        s.start()
    }

    /** GlobalActionsImpl.disable(DISABLE2_GLOBAL_ACTIONS): closes at once, no animation. */
    fun dismissNow() {
        session?.close()
    }

    private fun secureInt(key: String, def: Int) =
        Settings.Secure.getIntForUser(context.contentResolver, key, def, userTracker.userId)

    private fun loadStyle() {
        if (styleLoading) {
            styleReload = true
            return
        }
        styleLoading = true
        worker.post {
            val theme = ThemeManager.from(context)
            val art = HashMap<String, Drawable.ConstantState>()
            if (theme.current != null) {
                for (k in PowerMenuView.THEME_KEYS) theme.getDrawable(k)?.constantState?.let { art[k] = it }
            }
            val regular = if (theme.getFont("font.ui.regular", Fonts.WEIGHT_REGULAR) != null)
                Fonts.typeface(context, Fonts.WEIGHT_REGULAR) else Typeface.DEFAULT
            val bold = if (theme.getFont("font.ui.bold", Fonts.WEIGHT_BOLD) != null)
                Fonts.typeface(context, Fonts.WEIGHT_BOLD) else Typeface.DEFAULT_BOLD
            val st = PowerMenuStyle(Design.scale(context), art, regular, bold)
            val missing = PowerMenuView.REQUIRED_KEYS.filter { it !in art }
            val missingVerify = PowerMenuView.VERIFY_KEYS.count { it !in art }
            Log.i(TAG, "theme ${theme.current}: ${art.size} keys, missing required $missing, missing verify $missingVerify")
            main.post {
                style = st
                styleLoading = false
                if (styleReload) {
                    styleReload = false
                    loadStyle()
                }
            }
        }
    }

    /** Targets of the Lineage advanced reboot submenu (native RestartRecoveryAction etc.), empty when off. */
    private fun advancedTargets(): List<RebootTarget> {
        if (!PowerMenuUtils.isAdvancedRestartPossible(context)) return emptyList()
        val list = context.resources.getStringArray(
            org.lineageos.platform.internal.R.array.config_restartActionsList)
        return list.mapNotNull {
            when (it) {
                "restart_recovery" -> RebootTarget.RECOVERY
                "restart_bootloader" -> RebootTarget.BOOTLOADER
                "restart_fastboot" -> RebootTarget.FASTBOOTD
                else -> null
            }
        }.distinct()
    }

    /** One shown menu: window, receivers and the verification page. Every exit path ends in [release]. */
    private inner class Session(private val manager: GlobalActionsManager, private val st: PowerMenuStyle) {
        private val h = Handler(Looper.getMainLooper())
        private var view: PowerMenuView? = null
        private var params: WindowManager.LayoutParams? = null
        private var released = false
        private var acting = false
        private var lastUserActivity = 0L
        private val userId = userTracker.userId

        private val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (acting) return
                when (intent.action) {
                    // A11 handleClose: screen off (also the power key pressed again) closes without animation.
                    Intent.ACTION_SCREEN_OFF -> close()
                    Intent.ACTION_CLOSE_SYSTEM_DIALOGS -> {
                        val reason = intent.getStringExtra(REASON_KEY)
                        if (reason == REASON_GLOBAL_ACTIONS) return
                        val v = view ?: return close()
                        // A11: with the verification page up close at once, else the exit animation.
                        // Home / recents (Quickstep closes system dialogs on the gesture) cancel the page (spec 7.3).
                        if (pageUp) v.cancelVerify() else v.dismiss(true)
                    }
                }
            }
        }

        // A11 PWM closed the menu 100 ms after the power key; SCREEN_OFF only comes once the display is off.
        private val sleepObserver = object : WakefulnessLifecycle.Observer {
            override fun onStartedGoingToSleep() {
                if (!acting) close()
            }
        }

        private val userCallback = object : UserTracker.Callback {
            override fun onUserChanged(newUser: Int, userContext: Context) = close()
        }

        private var pageUp = false

        fun start() {
            shadeController.instantCollapseShade()
            try {
                // A11 PWM sendCloseSystemWindows("globalactions") before the menu.
                ActivityManager.getService().closeSystemDialogs(REASON_GLOBAL_ACTIONS)
            } catch (e: Exception) {
                Log.w(TAG, "closeSystemDialogs: $e")
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
            }
            broadcastDispatcher.registerReceiver(receiver, filter, null, UserHandle.ALL)
            userTracker.addCallback(userCallback, context.mainExecutor)
            wakefulness.addObserver(sleepObserver)
            h.postDelayed({ capture() }, SHOW_DELAY_MS)
        }

        private fun capture() {
            if (released) return
            try {
                if (dreamManager.isDreaming) dreamManager.awaken()
            } catch (e: Exception) {
                Log.w(TAG, "awaken: $e")
            }
            worker.post {
                val shot = try {
                    imageCapture.captureDisplay(Display.DEFAULT_DISPLAY, null)
                } catch (e: Exception) {
                    Log.w(TAG, "screenshot: $e")
                    null
                }
                h.post {
                    if (released) shot?.recycle() else attach(shot)
                }
            }
        }

        private fun attach(shot: Bitmap?) {
            val v = PowerMenuView(context, st, callbacks)
            v.patternStealth = !lockPatternUtils.isVisiblePatternEnabled(userId)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_VOLUME_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
                PixelFormat.TRANSLUCENT,
            ).apply {
                title = WINDOW_TITLE
                windowAnimations = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                privateFlags = privateFlags or WindowManager.LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS
            }
            view = v
            params = lp
            try {
                wm.addView(v, lp)
            } catch (e: Exception) {
                Log.w(TAG, "addView: $e")
                view = null
                shot?.recycle()
                release()
                return
            }
            // A11: pull down disabled while shown.
            statusBar?.disable(StatusBarManager.DISABLE_EXPAND)
            v.show(shot, displays.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0, advancedTargets())
        }

        /** Makes the window an IME target: hides the keyboard of the app below, lets the password page type. */
        private fun takeImeFocus(hideBelow: Boolean) {
            val v = view ?: return
            val lp = params ?: return
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv()
            if (hideBelow) {
                lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            }
            try {
                wm.updateViewLayout(v, lp)
            } catch (e: Exception) {
                Log.w(TAG, "updateViewLayout: $e")
            }
        }

        private val callbacks = object : PowerMenuCallbacks {
            override fun onShutdownClicked() {
                val v = view ?: return
                val kind = verifyKind()
                if (kind == 0) {
                    act { manager.shutdown() }
                    return
                }
                pageUp = true
                takeImeFocus(hideBelow = false)
                val pinLength = if (kind == PowerMenuView.VERIFY_PIN &&
                    lockPatternUtils.isAutoPinConfirmEnabled(userId)) {
                    lockPatternUtils.getPinLength(userId).coerceAtLeast(0)
                } else 0
                v.showVerify(kind, pinLength, verifyHost)
            }

            override fun onRebootClicked() = act { manager.reboot(false, null) }

            override fun onAdvancedReboot(target: RebootTarget) {
                val reason = when (target) {
                    RebootTarget.RECOVERY -> PowerManager.REBOOT_RECOVERY
                    RebootTarget.BOOTLOADER -> PowerManager.REBOOT_BOOTLOADER
                    RebootTarget.FASTBOOTD -> PowerManager.REBOOT_FASTBOOT
                }
                act { manager.reboot(false, reason) }
            }

            override fun onUserActivity() {
                val now = SystemClock.uptimeMillis()
                if (now - lastUserActivity < USER_ACTIVITY_THROTTLE_MS) return
                lastUserActivity = now
                power.userActivity(now, PowerManager.USER_ACTIVITY_EVENT_OTHER, 0)
            }

            override fun onDismissed() = release()
        }

        /** A11 startActionAnimator + postDelayed(550), then the native shutdown / reboot (spec 6.4). */
        private fun act(action: () -> Unit) {
            val v = view ?: return
            if (acting) return
            acting = true
            takeImeFocus(hideBelow = true)
            statusBar?.disable(0)
            v.playAction(Runnable { runAction(action) })
        }

        private fun runAction(action: () -> Unit) {
            try {
                action()
            } catch (e: Exception) {
                Log.w(TAG, "action: $e")
            }
            // The native shutdown UI (same window type, added later) covers this black window. If the device is still
            // up after a while, the request failed: do not leave a black screen behind.
            h.postDelayed({ release() }, ACTION_STALE_MS)
        }

        /** 0 = no verification; else the page kind of the current user's credential (spec 7.1 / 7.2). */
        private fun verifyKind(): Int {
            if (secureInt(KEY_SHUTDOWN_VERIFY, 1) == 0) return 0
            if (!PowerMenuView.VERIFY_KEYS.all { it in st.art }) {
                Log.w(TAG, "theme lacks shutdown verification art, powering off without it")
                return 0
            }
            return when (lockPatternUtils.getCredentialTypeForUser(userId)) {
                // The page draws A11's 3 x 3 grid; other Lineage sizes are not verified (same as the native menu).
                LockPatternUtils.CREDENTIAL_TYPE_PATTERN ->
                    if (lockPatternUtils.getLockPatternSize(userId) == GRID) PowerMenuView.VERIFY_PATTERN else 0
                LockPatternUtils.CREDENTIAL_TYPE_PIN -> PowerMenuView.VERIFY_PIN
                LockPatternUtils.CREDENTIAL_TYPE_PASSWORD -> PowerMenuView.VERIFY_PASSWORD
                else -> 0
            }
        }

        private val verifyHost = object : ShutdownVerifyHost {
            override fun check(
                kind: Int,
                pin: CharSequence?,
                pattern: List<Int>?,
                password: CharSequence?,
                result: (ok: Boolean, lockoutMs: Long) -> Unit,
            ) {
                // The factories copy the characters, the view may wipe its buffer after this returns.
                val credential = when (kind) {
                    PowerMenuView.VERIFY_PATTERN -> LockscreenCredential.createPattern(
                        (pattern ?: emptyList()).map { LockPatternView.Cell.of(it / 3, it % 3, GRID) }, GRID)
                    PowerMenuView.VERIFY_PASSWORD -> LockscreenCredential.createPasswordOrNone(password ?: "")
                    else -> LockscreenCredential.createPinOrNone(pin ?: "")
                }
                LockPatternChecker.checkCredential(lockPatternUtils, credential, userId,
                    object : LockPatternChecker.OnCheckCallback {
                        override fun onChecked(matched: Boolean, timeoutMs: Int) {
                            credential.zeroize()
                            if (matched) {
                                lockPatternUtils.reportSuccessfulPasswordAttempt(userId)
                                result(true, 0)
                                return
                            }
                            // Same accounting as the bouncer (KeyguardSecurityContainerController).
                            lockPatternUtils.reportFailedPasswordAttempt(userId)
                            var lockout = 0L
                            if (timeoutMs > 0) {
                                lockPatternUtils.reportPasswordLockout(timeoutMs, userId)
                                val deadline = lockPatternUtils.setLockoutAttemptDeadline(userId, timeoutMs)
                                lockout = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
                            }
                            result(false, lockout)
                        }

                        override fun onCancelled() {
                            credential.zeroize()
                            result(false, 0)
                        }
                    })
            }

            override fun currentLockoutMs(): Long {
                val deadline = lockPatternUtils.getLockoutAttemptDeadline(userId)
                return if (deadline == 0L) 0 else (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            }

            override fun onVerified() {
                // The view already played the success slide-up and the 550 ms black wait (A11 what=2).
                acting = true
                statusBar?.disable(0)
                runAction { manager.shutdown() }
            }

            override fun onVerifyCancelled() {
                pageUp = false
            }
        }

        /** Closes without animation (A11 handleClose). */
        fun close() {
            val v = view
            if (v == null) release() else v.dismiss(false)
        }

        /** The single release of every exit path (spec 10.3); idempotent. */
        fun release() {
            if (released) return
            released = true
            h.removeCallbacksAndMessages(null)
            if (!acting) statusBar?.disable(0)
            try {
                broadcastDispatcher.unregisterReceiver(receiver)
            } catch (e: Exception) {
                Log.w(TAG, "unregisterReceiver: $e")
            }
            userTracker.removeCallback(userCallback)
            wakefulness.removeObserver(sleepObserver)
            view?.let { v ->
                try {
                    wm.removeViewImmediate(v)
                } catch (e: Exception) {
                    Log.w(TAG, "removeView: $e")
                }
            }
            view = null
            if (session === this) session = null
            manager.onGlobalActionsHidden()
        }
    }

    companion object {
        private const val TAG = "SmartiscanPowerMenu"
        const val KEY_POWER_MENU = "smartiscan_power_menu"
        const val KEY_SHUTDOWN_VERIFY = "smartiscan_shutdown_verify"
        private const val WINDOW_TITLE = "SmartiscanPowerMenu"
        private const val REASON_KEY = "reason"
        private const val REASON_GLOBAL_ACTIONS = "globalactions"

        /** A11 PWM: CLOSE_SYSTEM_DIALOGS at 1500 ms, the menu at +500 ms. */
        private const val SHOW_DELAY_MS = 500L
        private const val GRID: Byte = 3
        private const val USER_ACTIVITY_THROTTLE_MS = 1000L

        /** Window kept after a shutdown / reboot request before giving up on it. */
        private const val ACTION_STALE_MS = 15_000L
    }
}
