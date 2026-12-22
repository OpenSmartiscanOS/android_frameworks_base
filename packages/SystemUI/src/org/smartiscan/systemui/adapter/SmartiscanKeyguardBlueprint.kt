package org.smartiscan.systemui.adapter

import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.keyguard.domain.interactor.KeyguardTransitionInteractor
import com.android.systemui.keyguard.shared.model.KeyguardBlueprint
import com.android.systemui.keyguard.shared.model.KeyguardSection
import com.android.systemui.keyguard.shared.model.KeyguardState
import com.android.systemui.keyguard.shared.model.TransitionState
import com.android.systemui.bouncer.domain.interactor.PrimaryBouncerInteractor
import com.android.systemui.camera.CameraGestureHelper
import com.android.systemui.power.domain.interactor.PowerInteractor
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.systemui.keyguard.ui.view.layout.sections.AccessibilityActionsSection
import com.android.systemui.keyguard.ui.view.layout.sections.AodBurnInSection
import com.android.systemui.keyguard.ui.view.layout.sections.AodNotificationIconsSection
import com.android.systemui.keyguard.ui.view.layout.sections.AodPromotedNotificationSection
import com.android.systemui.keyguard.ui.view.layout.sections.DefaultNotificationStackScrollLayoutSection
import com.android.systemui.keyguard.ui.view.layout.sections.DefaultStatusBarSection
import com.android.systemui.keyguard.ui.view.layout.sections.DefaultUdfpsAccessibilityOverlaySection
import com.android.systemui.keyguard.ui.view.layout.sections.removeView
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.smartiscan.systemui.KeyguardBlurView
import org.smartiscan.systemui.KeyguardHostCallbacks
import org.smartiscan.systemui.KeyguardHostLayout
import org.smartiscan.systemui.KeyguardStyle
import org.smartiscan.systemui.KeyguardWallpaperView
import org.smartiscan.systemui.R

/**
 * P1.4: the A11 lockscreen as a native blueprint. Chosen by KeyguardBlueprintInteractor while
 * [KeyguardCache] is active (smartiscan_keyguard on, theme art present). A11 has no lockscreen clock plugin,
 * smartspace, shortcuts, indication text or lock icon, so those native sections are left out.
 */
@SysUISingleton
class SmartiscanKeyguardBlueprint @Inject constructor(
    accessibilityActionsSection: AccessibilityActionsSection,
    defaultStatusBarSection: DefaultStatusBarSection,
    defaultNotificationStackScrollLayoutSection: DefaultNotificationStackScrollLayoutSection,
    aodNotificationIconsSection: AodNotificationIconsSection,
    aodPromotedNotificationSection: AodPromotedNotificationSection,
    aodBurnInSection: AodBurnInSection,
    mainSection: SmartiscanKeyguardSection,
    udfpsAccessibilityOverlaySection: DefaultUdfpsAccessibilityOverlaySection,
) : KeyguardBlueprint {
    override val id: String = ID

    override val sections = listOf(
        accessibilityActionsSection,
        defaultStatusBarSection,
        defaultNotificationStackScrollLayoutSection,
        aodNotificationIconsSection,
        aodPromotedNotificationSection,
        aodBurnInSection,
        mainSection,
        udfpsAccessibilityOverlaySection,
    )

    companion object {
        const val ID = "smartiscan"
    }
}

/**
 * A11 main page in KeyguardRootView, and the A11 layers (alpha_layer, KeyguardViewPager wallpaper, BlurView) in
 * the shade window just below the notification panel, so that the keyguard status bar and the shade stay above.
 */
class SmartiscanKeyguardSection @Inject constructor(
    private val transitionInteractor: KeyguardTransitionInteractor,
    private val powerInteractor: PowerInteractor,
    private val bouncerInteractor: PrimaryBouncerInteractor,
    private val keyguardStateController: KeyguardStateController,
    private val cameraGestureHelper: dagger.Lazy<CameraGestureHelper>,
    private val keyguardViewMediator: dagger.Lazy<com.android.systemui.keyguard.KeyguardViewMediator>,
    private val unlockAnimationController:
        dagger.Lazy<com.android.systemui.keyguard.KeyguardUnlockAnimationController>,
    private val updateMonitor: com.android.keyguard.KeyguardUpdateMonitor,
    private val selectedUser: com.android.systemui.user.domain.interactor.SelectedUserInteractor,
    private val flashlightController: com.android.systemui.statusbar.policy.FlashlightController,
    private val batteryController: com.android.systemui.statusbar.policy.BatteryController,
    private val activityStarter: com.android.systemui.plugins.ActivityStarter,
    private val pin: SmartiscanKeyguardPin,
    @Application private val scope: CoroutineScope,
) : KeyguardSection() {
    /** Stage 4 widget page: torch (FlashlightController), app launch and the lockscreen toast. */
    private val widgetCallbacks = object : org.smartiscan.systemui.KeyguardWidgetCallbacks {
        override fun setTorch(on: Boolean) { flashlightController.setFlashlight(on) }
        override fun launchDismissingKeyguard(intent: android.content.Intent) {
            activityStarter.postStartActivityDismissingKeyguard(intent, 0)
        }
        override fun showToast(text: CharSequence) {
            val h = host ?: return
            val toastStyle = StyleCache.state.value.toast ?: return
            // A11 ToastKeyguard with LENGTH_SHORT (2 s)
            h.showToast(org.smartiscan.systemui.SystemToast(h.context, text, toastStyle), 2000)
        }
    }
    private val flashlightListener = object : com.android.systemui.statusbar.policy.FlashlightController.FlashlightListener {
        override fun onFlashlightChanged(enabled: Boolean) { host?.post { host?.widgetPage?.setTorchState(enabled) } }
        override fun onFlashlightError() {}
        override fun onFlashlightAvailabilityChanged(available: Boolean) {}
    }
    private var batteryLevel = 100
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var torchDialog: android.app.Dialog? = null
    /** The keyguard transition ends on the A11 main page (the pin indicator shows there). */
    private var pinOnLockscreen = false
    private var pinBlur: android.animation.ValueAnimator? = null

    /**
     * A11 KeyguardViewManager.handleBackKeyDown / mPendingLongBackRun (-07): Back held on the lockscreen for
     * 3 s (user 2026-12-11: as the A11 text says, A11 code waits 1 s) switches the torch; the first time asks.
     * Only three-button navigation and keyboards send a held Back; gesture navigation has none (as in A11).
     */
    private val backHold = Runnable { onBackHeld() }

    // --- A11 charging animation (ChargeAnimController) ---------------------------------------------------

    private var chargeLayer: FrameLayout? = null
    private var charge: org.smartiscan.systemui.KeyguardChargeView? = null
    private var chargeMoon = false
    private var powerConnectedAt = 0L
    private val chargeDecimals = org.smartiscan.systemui.ChargeDecimals()
    private val delayedChargeStop = Runnable { charge?.stop(true) }
    private val chargeTick = object : Runnable {
        override fun run() {
            val c = charge ?: return
            if (!c.playing) return
            val now = android.os.SystemClock.elapsedRealtime()
            c.setBattery(batteryLevel, chargeDecimals.update(batteryLevel, now))
            // A11 TPageBatteryHelper CHARGE_UPDATE_PERIOD_DEFAULT
            mainHandler.postDelayed(this, 500)
        }
    }
    private val chargeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, intent: android.content.Intent) {
            when (intent.action) {
                android.content.Intent.ACTION_POWER_CONNECTED -> {
                    mainHandler.removeCallbacks(delayedChargeStop)
                    val visible = keyguardStateController.isShowing &&
                        (!keyguardStateController.isOccluded || updateMonitor.isDreaming)
                    if (visible && charge?.playing != true && host != null) {
                        powerConnectedAt = android.os.SystemClock.elapsedRealtime()
                        startCharge(c)
                    }
                }
                // A11: unplugged within 500 ms of plugging: stop 500 ms later
                android.content.Intent.ACTION_POWER_DISCONNECTED ->
                    if (android.os.SystemClock.elapsedRealtime() - powerConnectedAt < 500)
                        mainHandler.postDelayed(delayedChargeStop, 500)
                    else charge?.stop(true)
                android.content.Intent.ACTION_CLOSE_SYSTEM_DIALOGS -> charge?.stop(true)
            }
        }
    }

    private fun startCharge(ctx: android.content.Context) {
        val layer = chargeLayer ?: return
        val style = hostStyle ?: return
        val moon = android.provider.Settings.Secure.getInt(ctx.contentResolver, CHARGE_STYLE, 0) == 1
        if (charge == null || chargeMoon != moon) {
            layer.removeAllViews()
            chargeMoon = moon
            val theme = org.smartiscan.sdk.theme.ThemeManager.from(ctx)
            val source = object : org.smartiscan.systemui.KeyguardChargeSource {
                override fun openVideo(moon: Boolean) =
                    theme.openVideo(if (moon) "keyguard.charge.moon" else "keyguard.charge.default")
                override fun frameCount() = theme.getFrameCount("keyguard.charge.moon_frames")
                override fun frame(index: Int) = theme.getFrame("keyguard.charge.moon_frames", index)
                override fun batteryLevel() = this@SmartiscanKeyguardSection.batteryLevel
                override fun goToSleep() {
                    ctx.getSystemService(android.os.PowerManager::class.java)
                        ?.goToSleep(android.os.SystemClock.uptimeMillis())
                }
                override fun onStopped() {
                    mainHandler.removeCallbacks(chargeTick)
                    layer.visibility = View.GONE
                    SmartiscanKeyguardTouch.charging = false
                }
            }
            charge = org.smartiscan.systemui.KeyguardChargeView(ctx, style.scale, moon, source) { w ->
                org.smartiscan.ui.Fonts.typeface(ctx, w)
            }.also { layer.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        }
        val c = charge ?: return
        layer.visibility = View.VISIBLE
        if (!c.start(SmartiscanKeyguardTouch.awake)) { layer.visibility = View.GONE; return }
        SmartiscanKeyguardTouch.charging = true
        SmartiscanKeyguardTouch.chargeStop = { charge?.stop(true) }
        mainHandler.removeCallbacks(chargeTick)
        mainHandler.post(chargeTick)
    }

    // --- A11 WirelessChargingDisplay: dock clock while charging (user 2026-12-12) ----------------------

    private var pluggedIn = false
    private var dockWanted = -1 // style being shown or loaded, -1 none
    private val dockWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "SmartiscanKgDock").apply { isDaemon = true }
    }

    /** Main thread: show or hide the clock page for the charging state and the two switches. */
    private fun updateDock() {
        val h = host
        val ctx = h?.context
        val enabled = ctx != null && android.provider.Settings.Secure.getInt(ctx.contentResolver, DOCK_CLOCK, 0) == 1
        val styleIdx = if (ctx == null) 0 else
            android.provider.Settings.Secure.getInt(ctx.contentResolver, DOCK_STYLE, 0).takeIf { it in 0..3 } ?: 0
        val want = if (enabled && pluggedIn) styleIdx else -1
        if (want == dockWanted) return
        dockWanted = want
        if (want < 0 || h == null || ctx == null) {
            h?.hideDock()
            KeyguardUi.pure.value = false
            return
        }
        val keyStyle = hostStyle ?: return
        val theme = org.smartiscan.sdk.theme.ThemeManager.from(ctx)
        dockWorker.execute {
            val art = org.smartiscan.systemui.KeyguardDockArt.load(theme::getDrawable, want)
            mainHandler.post {
                val cur = host ?: return@post
                if (dockWanted != want || art == null) return@post
                val view = org.smartiscan.systemui.KeyguardDockView(ctx, keyStyle.scale, want, art, keyStyle.boldFont)
                cur.showDock(view)
                view.updateTime(false)
                view.updateBattery(batteryLevel, StyleCache.batteryStatus.value?.full == true, powerSave)
                // A11 Utils.hideStatusBar while the display shows
                KeyguardUi.pure.value = true
            }
        }
    }

    // --- A11 KeyguardViewPager auto change (-17): the wallpaper app sets the next lock wallpaper ----------

    private var lastWallpaperChange = 0L

    /**
     * A11 scheduleChangeWallpaper on screen on and screen off: frequency 0 changes every time (A11 changes on
     * both, so twice per on/off cycle), N minutes changes when N minutes have passed since the last change.
     * The change itself is the wallpaper app's next_lock_wallpaper (FLAG_LOCK); the lockscreen redraws from
     * the wallpaper change.
     */
    private fun maybeChangeWallpaper(ctx: android.content.Context) {
        val r = ctx.contentResolver
        if (android.provider.Settings.Secure.getInt(r, AUTO_WALLPAPER, 0) != 1) return
        if (!keyguardStateController.isShowing) return
        val minutes = android.provider.Settings.Secure.getInt(r, AUTO_WALLPAPER_MINUTES, 0)
        val now = android.os.SystemClock.elapsedRealtime()
        if (minutes > 0 && lastWallpaperChange != 0L && now - lastWallpaperChange < minutes * 60_000L) return
        if (minutes > 0 && lastWallpaperChange == 0L) { lastWallpaperChange = now; return }
        lastWallpaperChange = now
        dockWorker.execute {
            try {
                r.call(android.net.Uri.parse("content://org.smartiscan.wallpaper"), "next_lock_wallpaper", null, null)
            } catch (e: RuntimeException) {
                android.util.Log.w("SmartiscanKeyguard", "next_lock_wallpaper: $e")
            }
        }
    }

    // --- A11 pocket mode (-08, KeyguardViewManager proximity + PreventMistakenlyTouchHelper toast) --------

    private var sensors: android.hardware.SensorManager? = null
    private var proximity: android.hardware.Sensor? = null
    private var pocketRegistered = false
    /** Volume up + down pressed together: off until the next screen on (A11 mDisablePreventTouchWindow). */
    private var pocketDismissed = false
    private var volumeUpDown = 0L
    private var volumeDownDown = 0L
    private val pocketListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            val max = proximity?.maximumRange ?: 5.000305f
            setPocket(e.values[0] < max)
        }
        override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {}
    }

    private fun setPocket(near: Boolean) {
        if (SmartiscanKeyguardTouch.pocket == near) return
        SmartiscanKeyguardTouch.pocket = near
    }

    /** A11 updateProxySensorState: switch on, not dismissed, lockscreen shown and the screen on. Main thread. */
    private fun updatePocket() {
        val h = host
        val enabled = h != null && android.provider.Settings.Secure.getInt(h.context.contentResolver, POCKET, 0) == 1
        val want = enabled && !pocketDismissed && SmartiscanKeyguardTouch.awake && h!!.isShown && !hiddenByState
        if (want == pocketRegistered) return
        val sm = sensors ?: return
        val sensor = proximity ?: return
        if (want) sm.registerListener(pocketListener, sensor, android.hardware.SensorManager.SENSOR_DELAY_FASTEST, mainHandler)
        else { sm.unregisterListener(pocketListener); setPocket(false) }
        pocketRegistered = want
    }

    /** A11 PhoneWindowManagerSMT: volume up and down within 400 ms leave pocket mode for this screen on. */
    private fun onVolumeKey(event: android.view.KeyEvent) {
        if (event.action != android.view.KeyEvent.ACTION_DOWN || event.repeatCount != 0) return
        when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_VOLUME_UP -> volumeUpDown = event.eventTime
            android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> volumeDownDown = event.eventTime
            else -> return
        }
        if (volumeUpDown > 0 && volumeDownDown > 0 && kotlin.math.abs(volumeUpDown - volumeDownDown) < 400 &&
                pocketRegistered) {
            pocketDismissed = true
            updatePocket()
        }
    }

    private fun onBackKey(event: android.view.KeyEvent) {
        onVolumeKey(event)
        if (event.keyCode != android.view.KeyEvent.KEYCODE_BACK) return
        when (event.action) {
            android.view.KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                mainHandler.removeCallbacks(backHold)
                val h = host
                if (h != null && h.isShown && SmartiscanKeyguardTouch.awake && !bouncerInteractor.isBouncerShowing())
                    mainHandler.postDelayed(backHold, 3000)
            }
            else -> {
                mainHandler.removeCallbacks(backHold)
                // The held Back is released: the ask dialog may take keys now (else this UP would close it).
                if (event.action == android.view.KeyEvent.ACTION_UP) torchDialog?.window?.clearFlags(
                    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            }
        }
    }

    private fun onBackHeld() {
        val h = host ?: return
        val ctx = h.context
        // A11 order: camera in use, battery <= 1 %, then the switch (the ultra-low battery mode is not built).
        if (!flashlightController.isAvailable) { widgetCallbacks.showToast(ctx.getString(R.string.smartiscan_kg_torch_camera)); return }
        if (batteryLevel <= 1) { widgetCallbacks.showToast(ctx.getString(R.string.smartiscan_kg_torch_low_battery)); return }
        val resolver = ctx.contentResolver
        val enabled = android.provider.Settings.Secure.getInt(resolver, TORCH_VIA_BACK, 0) == 1
        val asked = android.provider.Settings.Secure.getInt(resolver, TORCH_BACK_ASKED, 0) == 1
        if (enabled) {
            flashlightController.setFlashlight(!flashlightController.isEnabled)
            if (!asked) android.provider.Settings.Secure.putInt(resolver, TORCH_BACK_ASKED, 1)
        } else if (!asked && torchDialog == null) {
            showTorchDialog(ctx)
        }
    }

    /** A11 showTorchAlertDialog: TYPE_KEYGUARD_DIALOG, "开启" enables and switches the torch on. */
    private fun showTorchDialog(ctx: android.content.Context) {
        val resolver = ctx.contentResolver
        val dialog = org.smartiscan.ui.app.AlertDialog.Builder(ctx)
            .setTitle(R.string.smartiscan_kg_torch_ask_title)
            .setMessage(R.string.smartiscan_kg_torch_ask_text)
            .setNegativeButton(R.string.smartiscan_kg_torch_ask_no) { _, _ ->
                android.provider.Settings.Secure.putInt(resolver, TORCH_BACK_ASKED, 1)
            }
            .setPositiveButton(R.string.smartiscan_kg_torch_ask_ok) { _, _ ->
                android.provider.Settings.Secure.putInt(resolver, TORCH_BACK_ASKED, 1)
                android.provider.Settings.Secure.putInt(resolver, TORCH_VIA_BACK, 1)
                flashlightController.setFlashlight(!flashlightController.isEnabled)
            }
            .setOnDismissListener { torchDialog = null }
            .create()
        dialog.window?.setType(android.view.WindowManager.LayoutParams.TYPE_KEYGUARD_DIALOG)
        // Shown while Back is still held: keys stay with the lockscreen until the release.
        dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        torchDialog = dialog
        dialog.show()
    }
    private var batteryCharging = false
    private var powerSave = false
    private val batteryCallback = object : com.android.systemui.statusbar.policy.BatteryController.BatteryStateChangeCallback {
        override fun onBatteryLevelChanged(level: Int, pluggedIn: Boolean, charging: Boolean) {
            batteryLevel = level; batteryCharging = charging
            host?.widgetPage?.setBattery(level, charging, powerSave)
            this@SmartiscanKeyguardSection.pluggedIn = pluggedIn
            updateDock()
            host?.dock?.updateBattery(level, StyleCache.batteryStatus.value?.full == true, powerSave)
        }
        override fun onPowerSaveChanged(isPowerSave: Boolean) {
            powerSave = isPowerSave
            host?.widgetPage?.setBattery(batteryLevel, batteryCharging, powerSave)
        }
    }
    private var fingerprintFailures = 0
    private val fingerprintCallback = object : com.android.keyguard.KeyguardUpdateMonitorCallback() {
        override fun onBiometricAuthFailed(type: android.hardware.biometrics.BiometricSourceType) {
            if (type != android.hardware.biometrics.BiometricSourceType.FINGERPRINT) return
            if (bouncerInteractor.isBouncerShowing()) return
            fingerprintFailures++
            if (fingerprintFailures >= 3 && keyguardStateController.isMethodSecure) {
                bouncerInteractor.show(/* isScrimmed= */ true, "SmartiscanKeyguard#fingerprint")
            } else {
                host?.shakeForFingerprint()
            }
        }
        override fun onBiometricAuthenticated(
            userId: Int, type: android.hardware.biometrics.BiometricSourceType, isStrong: Boolean,
        ) { fingerprintFailures = 0 }
    }

    private fun updateRebootTip() {
        val h = host ?: return
        val locked = !updateMonitor.isUserUnlocked(selectedUser.getSelectedUserId())
        h.main.setRebootTip(if (locked) h.context.getString(R.string.smartiscan_kg_reboot_tip) else null)
    }

    private var job: Job? = null
    private var layers: List<View> = emptyList()
    private var wallpaperView: KeyguardWallpaperView? = null
    private var blurView: KeyguardBlurView? = null
    private var preDraw: ViewTreeObserver.OnPreDrawListener? = null
    private var host: KeyguardHostLayout? = null
    private var hostStyle: KeyguardStyle? = null
    private var hiddenByState = false
    private var bouncerState = false
    private var cameraLayer: FrameLayout? = null

    private val callbacks = object : KeyguardHostCallbacks {
        override fun isSecure() = keyguardStateController.isMethodSecure
        override fun onUnlockPageProgress(progress: Float) {
            if (!bouncerInteractor.isBouncerShowing() && progress > 0f) {
                bouncerInteractor.show(/* isScrimmed= */ false, "SmartiscanKeyguard#swipe")
            }
            bouncerInteractor.setPanelExpansion(1f - progress)
        }
        override fun onUnlockPageSettled(shown: Boolean) {
            bouncerInteractor.setPanelExpansion(if (shown) 0f else 1f)
        }
        override fun onSlideStart() {
            SmartiscanKeyguardTouch.surfaceSwipe = true
            keyguardViewMediator.get().showSurfaceBehindKeyguard()
        }
        override fun onSlideCancelled() {
            if (!SmartiscanKeyguardTouch.surfaceSwipe) return
            SmartiscanKeyguardTouch.surfaceSwipe = false
            unlockAnimationController.get().smartiscanCancelSwipe()
        }
        override fun onUnlock() {
            val mediator = keyguardViewMediator.get()
            if (SmartiscanKeyguardTouch.surfaceSwipe && mediator.requestedShowSurfaceBehindKeyguard()) {
                SmartiscanKeyguardTouch.surfaceSwipe = false
                mediator.exitKeyguardAndFinishSurfaceBehindRemoteAnimation(/* showKeyguard= */ false)
                return
            }
            SmartiscanKeyguardTouch.surfaceSwipe = false
            // Not secure: show() finds no security screen and finishes the keyguard.
            bouncerInteractor.show(/* isScrimmed= */ true, "SmartiscanKeyguard#unlock")
        }
        override fun onUnlockSlideStart() {
            // A11: the launcher starts rising its bricks 150 ms into the 300 ms slide-off
            // (KeyguardHostView SEND_KEYGUARD_DISMISS_DELAY).
            SmartiscanKeyguardTouch.sendKeyguardToDismiss(150)
        }
        override fun onLaunchCamera() {
            charge?.stop(true) // A11 ChargeAnimController.onCameraLaunch
            cameraGestureHelper.get().launchCamera(
                android.app.StatusBarManager.CAMERA_LAUNCH_SOURCE_QUICK_AFFORDANCE)
        }
        override fun onPureWallpaper(pure: Boolean) { KeyguardUi.pure.value = pure }
    }

    override fun addViews(constraintLayout: ConstraintLayout) {
        val holder = FrameLayout(constraintLayout.context).apply {
            id = R.id.smartiscan_keyguard_main
            clipChildren = false
        }
        constraintLayout.addView(holder)
        val window = constraintLayout.parent as? ViewGroup ?: return
        val panel = window.findViewById<View>(com.android.systemui.res.R.id.notification_panel)
        val index = window.indexOfChild(panel).takeIf { it >= 0 } ?: return
        val ctx = constraintLayout.context
        val black = View(ctx).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            visibility = View.INVISIBLE
        }
        val wallpaper = KeyguardWallpaperView(ctx).apply { id = R.id.smartiscan_keyguard_wallpaper }
        val blur = KeyguardBlurView(ctx).apply { visibility = View.INVISIBLE }
        val camera = FrameLayout(ctx)
        cameraLayer = camera
        layers = listOf(black, wallpaper, blur, camera)
        layers.forEachIndexed { i, v ->
            v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            window.addView(v, index + i, ViewGroup.LayoutParams(-1, -1))
        }
        wallpaperView = wallpaper
        blurView = blur
        // A11 pinned_anim_window (type 2009): the pinned task card (-12), above the lockscreen layers.
        SmartiscanKeyguardPin.PinLayer(ctx).apply { visibility = View.GONE; clipChildren = false }.also {
            window.addView(it, ViewGroup.LayoutParams(-1, -1))
            layers = layers + it
            pin.attach(it)
        }
        // A11 charging animation window (type 2020 over everything): the top layer of the shade window.
        chargeLayer = FrameLayout(ctx).apply { visibility = View.GONE }.also {
            window.addView(it, ViewGroup.LayoutParams(-1, -1))
            layers = layers + it
        }
        // Follows KeyguardRootView visibility and alpha (shade expansion, unlock, occlusion). The A11 unlock
        // page keeps the blurred wallpaper, so the native lockscreen fade toward the bouncer is not copied.
        val listener = ViewTreeObserver.OnPreDrawListener {
            val shown = constraintLayout.isShown && !hiddenByState
            val visibility = if (shown) View.VISIBLE else View.INVISIBLE
            if (wallpaper.visibility != visibility) wallpaper.visibility = visibility
            val alpha = if (bouncerState) 1f else constraintLayout.alpha
            if (wallpaper.alpha != alpha) wallpaper.alpha = alpha
            if (blur.alpha != alpha) blur.alpha = alpha
            if (!shown && black.visibility == View.VISIBLE) black.visibility = View.INVISIBLE
            if (!shown && blur.visibility == View.VISIBLE) blur.visibility = View.INVISIBLE
            true
        }
        constraintLayout.viewTreeObserver.addOnPreDrawListener(listener)
        preDraw = listener
    }

    override fun bindData(constraintLayout: ConstraintLayout) {
        job?.cancel()
        val holder = constraintLayout.findViewById<FrameLayout>(R.id.smartiscan_keyguard_main) ?: return
        job = scope.launch {
            launch {
                combine(
                    KeyguardCache.state,
                    transitionInteractor.startedKeyguardTransitionStep,
                    transitionInteractor.finishedKeyguardState,
                ) { s, step, finished ->
                    Triple(s, step, finished)
                }.collect { (s, step, finished) ->
                    val to = step.to
                    val goneOrOccluded = finished == KeyguardState.GONE || finished == KeyguardState.OCCLUDED
                    hiddenByState = to in HIDDEN || goneOrOccluded
                    bouncerState = to == KeyguardState.PRIMARY_BOUNCER ||
                        step.from == KeyguardState.PRIMARY_BOUNCER
                    val style = s.style
                    if (style == null) {
                        holder.removeAllViews(); host = null; hostStyle = null
                        SmartiscanKeyguardTouch.host = null
                    } else {
                        if (hostStyle !== style) {
                            holder.removeAllViews()
                            host = KeyguardHostLayout(holder.context, style, callbacks, widgetCallbacks).also {
                                it.main.setButtonLabels(holder.context.getString(R.string.smartiscan_kg_widget),
                                    holder.context.getString(R.string.smartiscan_kg_camera))
                                it.wallpaperLayer = wallpaperView
                                it.blurLayer = blurView
                                it.blackLayer = layers.firstOrNull()
                                cameraLayer?.let(it::attachCameraLayer)
                                holder.addView(it, FrameLayout.LayoutParams(-1, -1))
                                it.widgetPage.setTorchState(flashlightController.isEnabled)
                                it.widgetPage.setBattery(batteryLevel, batteryCharging, powerSave)
                            }
                            hostStyle = style
                            dockWanted = -1
                            updateDock()
                        }
                        host?.let { v ->
                            s.text?.let(v.main::setText)
                            // minute tick (A11 updateTime with the flip / roll animation)
                            v.dock?.updateTime(true)
                            v.main.setLightWallpaper(s.lightWallpaper)
                            v.widgetPage.setLightWallpaper(s.lightWallpaper)
                            v.setCameraSplash(style.artwork["keyguard.camera.splash"]?.newDrawable(holder.resources))
                        }
                        SmartiscanKeyguardTouch.host = host
                        updateRebootTip()
                    }
                    // Keyguard shown again (camera closed, relock): A11 main page.
                    // From the unlock page too (cancel, back, falsing): A11 slides back to the main page.
                    // A11: occluded (not dreaming), gone or off stops the charging animation.
                    if (to == KeyguardState.GONE || to == KeyguardState.OCCLUDED || to in HIDDEN)
                        charge?.stop(to == KeyguardState.OCCLUDED)
                    if (step.transitionState == TransitionState.STARTED && to == KeyguardState.LOCKSCREEN) {
                        host?.reset()
                    }
                    // A11 PinRootView lives on the main page: shown with the lockscreen, not over the unlock page.
                    pinOnLockscreen = to == KeyguardState.LOCKSCREEN
                    pin.setKeyguardShown(pinOnLockscreen && !SmartiscanKeyguardTouch.bouncer && style != null,
                        unlocked = to == KeyguardState.GONE)
                    holder.visibility = if (hiddenByState) View.INVISIBLE else View.VISIBLE
                    updatePocket()
                    // The camera curtain stays until the camera occludes the keyguard (or it is gone).
                    cameraLayer?.visibility = if (goneOrOccluded || to in HIDDEN)
                        View.INVISIBLE else View.VISIBLE
                    wallpaperView?.bitmap = s.wallpaper
                    blurView?.wallpaper = s.wallpaper
                    blurView?.levels = s.blur
                    constraintLayout.invalidate()
                }
            }
            launch {
                val ctx = constraintLayout.context
                sensors = ctx.getSystemService(android.hardware.SensorManager::class.java)
                proximity = sensors?.getDefaultSensor(android.hardware.Sensor.TYPE_PROXIMITY)
                val pocketObserver = object : android.database.ContentObserver(mainHandler) {
                    override fun onChange(selfChange: Boolean) { updatePocket() }
                }
                ctx.contentResolver.registerContentObserver(
                    android.provider.Settings.Secure.getUriFor(POCKET), false, pocketObserver)
                val dockObserver = object : android.database.ContentObserver(mainHandler) {
                    override fun onChange(selfChange: Boolean) { updateDock() }
                }
                ctx.contentResolver.registerContentObserver(
                    android.provider.Settings.Secure.getUriFor(DOCK_CLOCK), false, dockObserver)
                ctx.contentResolver.registerContentObserver(
                    android.provider.Settings.Secure.getUriFor(DOCK_STYLE), false, dockObserver)
                ctx.registerReceiver(chargeReceiver, android.content.IntentFilter().apply {
                    addAction(android.content.Intent.ACTION_POWER_CONNECTED)
                    addAction(android.content.Intent.ACTION_POWER_DISCONNECTED)
                    addAction(android.content.Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
                }, null, mainHandler, android.content.Context.RECEIVER_EXPORTED)
                SmartiscanKeyguardTouch.pocketToast = {
                    host?.let { h ->
                        StyleCache.state.value.toast?.let { st ->
                            // A11 PreventMistakenlyTouchHelper: Toast of 3000 ms
                            h.showToast(org.smartiscan.systemui.SystemToast(h.context,
                                h.context.getString(R.string.smartiscan_kg_pocket_toast), st), 3000)
                        }
                    }
                }
                try { kotlinx.coroutines.awaitCancellation() } finally {
                    ctx.contentResolver.unregisterContentObserver(pocketObserver)
                    ctx.contentResolver.unregisterContentObserver(dockObserver)
                    pin.setKeyguardShown(false)
                    dockWanted = -1
                    host?.hideDock()
                    ctx.unregisterReceiver(chargeReceiver)
                    mainHandler.removeCallbacks(chargeTick)
                    mainHandler.removeCallbacks(delayedChargeStop)
                    charge?.stop(false)
                    if (pocketRegistered) { sensors?.unregisterListener(pocketListener); pocketRegistered = false }
                    setPocket(false)
                    SmartiscanKeyguardTouch.pocketToast = null
                }
            }
            launch {
                // A11 KeyguardHostView PinnedStateCallback: selector / card hide the time block and buttons,
                // the card blurs the wallpaper (200 ms, 500 ms from the selector), back to the indicator shows them.
                pin.stateListener = { from, to ->
                    val h = host
                    when (to) {
                        org.smartiscan.systemui.KeyguardPinView.STATE_SELECTOR,
                        org.smartiscan.systemui.KeyguardPinView.STATE_CARD -> h?.main?.hideTime(false)
                        else -> h?.main?.showTime(true)
                    }
                    val toCard = to == org.smartiscan.systemui.KeyguardPinView.STATE_CARD
                    val fromCard = from == org.smartiscan.systemui.KeyguardPinView.STATE_CARD
                    if (toCard || fromCard) {
                        pinBlur?.cancel()
                        val b = blurView
                        if (b != null) {
                            b.visibility = View.VISIBLE
                            pinBlur = android.animation.ValueAnimator.ofFloat(if (toCard) 0f else 1f, if (toCard) 1f else 0f).apply {
                                duration = if (toCard && from == org.smartiscan.systemui.KeyguardPinView.STATE_SELECTOR) 500 else 200
                                addUpdateListener { b.setProgress(it.animatedValue as Float) }
                                start()
                            }
                        }
                    }
                }
                try { kotlinx.coroutines.awaitCancellation() } finally {
                    pin.stateListener = null
                    pinBlur?.cancel()
                }
            }
            launch {
                SmartiscanKeyguardTouch.keyListener = ::onBackKey
                updateMonitor.registerCallback(fingerprintCallback)
                flashlightController.addCallback(flashlightListener)
                batteryController.addCallback(batteryCallback)
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    updateMonitor.removeCallback(fingerprintCallback)
                    SmartiscanKeyguardTouch.keyListener = null
                    mainHandler.removeCallbacks(backHold)
                    torchDialog?.dismiss()
                    flashlightController.removeCallback(flashlightListener)
                    batteryController.removeCallback(batteryCallback)
                }
            }
            launch {
                powerInteractor.isAwake.collect { awake ->
                    if (awake) { pocketDismissed = false; volumeUpDown = 0; volumeDownDown = 0 }
                    host?.context?.let(::maybeChangeWallpaper)
                    if (!awake) { fingerprintFailures = 0; charge?.stop(true) }
                    if (!awake) host?.reset() else updateRebootTip()
                    if (!awake) pin.onScreenOff() else pin.onScreenOn()
                    host?.main?.setBreathing(awake)
                    SmartiscanKeyguardTouch.awake = awake
                    updatePocket()
                }
            }
            launch {
                bouncerInteractor.isShowing.collect { showing ->
                    SmartiscanKeyguardTouch.bouncer = showing
                    pin.setKeyguardShown(pinOnLockscreen && !showing && hostStyle != null)
                    // Bouncer hidden (cancel, back): the lockscreen returns to its main page.
                    if (!showing) { blurView?.setProgress(0f); host?.main?.setShowTimeProgress(0f) }
                }
            }
        }
    }

    override fun applyConstraints(constraintSet: ConstraintSet) {
        constraintSet.apply {
            constrainWidth(R.id.smartiscan_keyguard_main, ConstraintSet.MATCH_CONSTRAINT)
            constrainHeight(R.id.smartiscan_keyguard_main, ConstraintSet.MATCH_CONSTRAINT)
            connect(R.id.smartiscan_keyguard_main, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(R.id.smartiscan_keyguard_main, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID,
                ConstraintSet.BOTTOM)
            connect(R.id.smartiscan_keyguard_main, ConstraintSet.START, ConstraintSet.PARENT_ID,
                ConstraintSet.START)
            connect(R.id.smartiscan_keyguard_main, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
        }
    }

    override fun removeViews(constraintLayout: ConstraintLayout) {
        job?.cancel()
        job = null
        preDraw?.let { constraintLayout.viewTreeObserver.removeOnPreDrawListener(it) }
        preDraw = null
        pin.detach()
        layers.forEach { (it.parent as? ViewGroup)?.removeView(it) }
        chargeLayer = null
        charge = null
        SmartiscanKeyguardTouch.charging = false
        layers = emptyList()
        wallpaperView = null
        blurView = null
        cameraLayer = null
        host = null
        hostStyle = null
        SmartiscanKeyguardTouch.host = null
        KeyguardUi.pure.value = false
        constraintLayout.removeView(R.id.smartiscan_keyguard_main)
    }

    private companion object {
        /** A11 Settings.Global enable_torch_via_back_key / Settings.System keyguard_torch_via_back_key_counts. */
        /** Wallpaper app keys (P1.4w, user decision 7): auto change switch and frequency in minutes. */
        const val AUTO_WALLPAPER = "smartiscan_wallpaper_auto_switch"
        const val AUTO_WALLPAPER_MINUTES = "smartiscan_wallpaper_auto_switch_minutes"
        /** Dock clock page while charging (A11 showed it on the Smartisan wireless dock only). */
        const val DOCK_CLOCK = "smartiscan_keyguard_charging_clock"
        /** A11 Settings.Global clock_theme_style: 0 Flip, 1 Rolling, 2 LCD, 3 Rolling 2. */
        const val DOCK_STYLE = "smartiscan_keyguard_clock_style"
        /** A11 Settings.Global keyguard_charging_anim: 0 default style, 1 moon. */
        const val CHARGE_STYLE = "smartiscan_keyguard_charging_anim"
        /** A11 Settings.Global prevent_locked_screen_wrong_touch_enable (DEFAULTS.md). */
        const val POCKET = "smartiscan_lockscreen_anti_touch"
        const val TORCH_VIA_BACK = "smartiscan_keyguard_torch_via_back"
        const val TORCH_BACK_ASKED = "smartiscan_keyguard_torch_back_asked"
        val HIDDEN = setOf(KeyguardState.OFF, KeyguardState.DOZING, KeyguardState.AOD, KeyguardState.DREAMING,
            KeyguardState.GLANCEABLE_HUB)
    }
}

/** Main-thread UI state shared with the keyguard status bar. */
object KeyguardUi {
    /** A11 wallpaper-only mode: the status bar is hidden too. */
    val pure = kotlinx.coroutines.flow.MutableStateFlow(false)
}

/**
 * NotificationShadeWindowViewController asks this before its own lockscreen intercepts (drag down, panel
 * swipe): gestures that start on the A11 lockscreen body below the status bar go to [KeyguardHostLayout].
 */
object SmartiscanKeyguardTouch {
    internal var host: KeyguardHostLayout? = null
    internal var awake = false
    internal var bouncer = false
    /** A non-secure A11 swipe asked for the surface behind (KeyguardUnlockAnimationController). */
    @JvmStatic var surfaceSwipe = false
    /** Lockscreen key events seen by the shade window (observed, never consumed). Main thread. */
    internal var keyListener: ((android.view.KeyEvent) -> Unit)? = null

    /** WindowRootViewKeyEventHandler.dispatchKeyEventPreIme: every key event of the shade window. */
    @JvmStatic
    fun onKeyEvent(event: android.view.KeyEvent) { keyListener?.invoke(event) }
    private var owning = false

    /** The unlock page verified (A11 snapToTopDismiss): the lockscreen slides up with it. */
    @JvmStatic
    fun slideOut(duration: Long) {
        host?.slideOut(duration)
    }

    /** True while the A11 lockscreen is the visible blueprint (KeyguardUnlockAnimationController). */
    @JvmStatic
    fun hostActive(): Boolean = host?.isShown == true

    private val dismissHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val dismissBroadcast = Runnable {
        val ctx = host?.context ?: return@Runnable
        val i = android.content.Intent("action_keyguard_to_dismiss").setPackage("org.smartiscan.launcher")
        ctx.sendBroadcast(i)
    }

    /**
     * A11 action_keyguard_to_dismiss: one-shot hint to our home app that the keyguard is sliding
     * away, so its unlock animation overlaps the slide. Explicit to the launcher package (A11 sent
     * it to UserHandle.ALL because its keyguard was a standalone app; ours lives in SystemUI, so no
     * AMS whitelist hook is needed). Cosmetic only: a spoofed or lost copy at worst plays or skips
     * an animation, and the launcher keeps USER_PRESENT as the fallback. Fire-and-forget like A11.
     */
    @JvmStatic
    fun sendKeyguardToDismiss(delayMs: Long) {
        dismissHandler.removeCallbacks(dismissBroadcast)
        dismissHandler.postDelayed(dismissBroadcast, delayMs)
    }

    /** A11 pocket mode: proximity near on the lockscreen, every touch of the shade window is ignored. */
    internal var pocket = false
    internal var pocketToast: (() -> Unit)? = null
    private var pocketDrop = false

    /**
     * NotificationShadeWindowViewController.dispatchTouchEvent: true drops the event (A11 KeyguardHostView
     * returns false on ACTION_DOWN in pocket and disables the shade expansion).
     */
    /** The A11 charging animation is on screen: a touch only stops it (BaseChargeView.dispatchTouchEvent). */
    internal var charging = false
    internal var chargeStop: (() -> Unit)? = null

    @JvmStatic
    fun dropForPocket(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            if (charging) {
                chargeStop?.invoke()
                pocketDrop = true
            } else {
                pocketDrop = pocket && host?.isShown == true && !bouncer
                if (pocketDrop) pocketToast?.invoke()
            }
        }
        val result = pocketDrop
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) pocketDrop = false
        return result
    }

    @JvmStatic
    fun owns(ev: MotionEvent, statusBarState: Int, panelFullyExpanded: Boolean): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            val h = host
            owning = h != null && h.isShown && awake && !bouncer && panelFullyExpanded &&
                statusBarState == com.android.systemui.statusbar.StatusBarState.KEYGUARD &&
                ev.y >= StyleCache.state.value.statusBarHeightPx
        }
        val result = owning
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            owning = false
        }
        return result
    }
}
