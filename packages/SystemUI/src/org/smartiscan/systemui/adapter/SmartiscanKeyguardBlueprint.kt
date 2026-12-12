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
    private var batteryCharging = false
    private var powerSave = false
    private val batteryCallback = object : com.android.systemui.statusbar.policy.BatteryController.BatteryStateChangeCallback {
        override fun onBatteryLevelChanged(level: Int, pluggedIn: Boolean, charging: Boolean) {
            batteryLevel = level; batteryCharging = charging
            host?.widgetPage?.setBattery(level, charging, powerSave)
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
        override fun onLaunchCamera() {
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
                combine(KeyguardCache.state, transitionInteractor.startedKeyguardTransitionStep) { s, step ->
                    s to step
                }.collect { (s, step) ->
                    val to = step.to
                    hiddenByState = to in HIDDEN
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
                        }
                        host?.let { v ->
                            s.text?.let(v.main::setText)
                            v.main.setLightWallpaper(s.lightWallpaper)
                            v.widgetPage.setLightWallpaper(s.lightWallpaper)
                            v.setCameraSplash(style.artwork["keyguard.camera.splash"]?.newDrawable(holder.resources))
                        }
                        SmartiscanKeyguardTouch.host = host
                        updateRebootTip()
                    }
                    // Keyguard shown again (camera closed, relock): A11 main page.
                    // From the unlock page too (cancel, back, falsing): A11 slides back to the main page.
                    if (step.transitionState == TransitionState.STARTED && to == KeyguardState.LOCKSCREEN) {
                        host?.reset()
                    }
                    holder.visibility = if (hiddenByState) View.INVISIBLE else View.VISIBLE
                    // The camera curtain stays until the camera occludes the keyguard (or it is gone).
                    cameraLayer?.visibility = if (step.transitionState == TransitionState.FINISHED &&
                            (to == KeyguardState.OCCLUDED || to == KeyguardState.GONE) || hiddenByState)
                        View.INVISIBLE else View.VISIBLE
                    wallpaperView?.bitmap = s.wallpaper
                    blurView?.wallpaper = s.wallpaper
                    blurView?.levels = s.blur
                    constraintLayout.invalidate()
                }
            }
            launch {
                updateMonitor.registerCallback(fingerprintCallback)
                flashlightController.addCallback(flashlightListener)
                batteryController.addCallback(batteryCallback)
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    updateMonitor.removeCallback(fingerprintCallback)
                    flashlightController.removeCallback(flashlightListener)
                    batteryController.removeCallback(batteryCallback)
                }
            }
            launch {
                powerInteractor.isAwake.collect { awake ->
                    if (!awake) fingerprintFailures = 0
                    if (!awake) host?.reset() else updateRebootTip()
                    host?.main?.setBreathing(awake)
                    SmartiscanKeyguardTouch.awake = awake
                }
            }
            launch {
                bouncerInteractor.isShowing.collect { showing ->
                    SmartiscanKeyguardTouch.bouncer = showing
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
        layers.forEach { (it.parent as? ViewGroup)?.removeView(it) }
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
    private var owning = false

    /** The unlock page verified (A11 snapToTopDismiss): the lockscreen slides up with it. */
    @JvmStatic
    fun slideOut(duration: Long) {
        host?.slideOut(duration)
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
