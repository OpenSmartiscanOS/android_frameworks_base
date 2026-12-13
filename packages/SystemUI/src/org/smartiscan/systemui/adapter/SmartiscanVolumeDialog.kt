package org.smartiscan.systemui.adapter

import android.content.Context
import android.database.ContentObserver
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.plugins.VolumeDialog
import com.android.systemui.plugins.VolumeDialogController
import com.android.systemui.volume.CsdWarningDialog
import com.android.systemui.volume.SafetyWarningDialog
import java.util.Optional
import javax.inject.Inject
import org.smartiscan.sdk.theme.ThemeManager
import org.smartiscan.systemui.VolumeIcons
import org.smartiscan.systemui.VolumePanelHost
import org.smartiscan.systemui.VolumePanelView
import org.smartiscan.systemui.VolumeStreamUi
import org.smartiscan.systemui.VolumeStreams
import org.smartiscan.systemui.VolumeStyle
import org.smartiscan.ui.Design
import org.smartiscan.ui.Fonts

/**
 * P1.5 A11 volume panel (SmartisanSystemUI-09, -29..-54; spec docs/rebuild/volume-p15-spec.md): a
 * [VolumeDialog] whose window (TYPE_VOLUME_OVERLAY, full screen, not focusable) holds [VolumePanelView] from the
 * smartiscan module. Data comes from the native [VolumeDialogController] (it is the registered volume controller,
 * A11 VolumeUI.updateController); brightness, headset type and the system mute ([SmartiscanSystemMute]) are added
 * here. Chosen by [SmartiscanVolumeSwitch] while Settings.Secure smartiscan_volume_panel is 1.
 */
@SysUISingleton
class SmartiscanVolumeDialog @Inject constructor(
    private val context: Context,
    private val controller: VolumeDialogController,
    private val mute: SmartiscanSystemMute,
    private val csdFactory: CsdWarningDialog.Factory,
) : VolumeDialog {
    private val main = Handler(Looper.getMainLooper())
    private val worker: Handler by lazy { Handler(HandlerThread(TAG).apply { start() }.looper) }
    private val wm = context.getSystemService(WindowManager::class.java)!!
    private val audio = context.getSystemService(AudioManager::class.java)!!
    private val displays = context.getSystemService(DisplayManager::class.java)!!
    private val a11y = context.getSystemService(AccessibilityManager::class.java)!!

    private var root: FrameLayout? = null
    private var panel: VolumePanelView? = null
    private var style: VolumeStyle? = null
    private var styleDirty = true
    private var attached = false
    private var initialized = false
    private var state: VolumeDialogController.State? = null
    private var fromKey = false
    private var brightnessTracking = false
    private var safetyWarning: SafetyWarningDialog? = null
    private var csdDialog: CsdWarningDialog? = null

    private val host = object : VolumePanelHost {
        override fun setStreamLevel(stream: Int, level: Int) {
            val s = if (stream == VolumeStreams.RING) ringStream() else stream
            if (mute.onSliderLevel(s, level)) {
                pushStreams()
                return
            }
            controller.setStreamVolume(s, level, false)
        }

        override fun setBrightness(progress: Int, tracking: Boolean) {
            brightnessTracking = tracking
            val (min, max) = brightnessRange()
            val value = min + progress.coerceIn(0, 1000) * (max - min) / 1000f
            // A11: temporary while dragging, written on release (A16 BrightnessController does the same).
            displays.setTemporaryBrightness(Display.DEFAULT_DISPLAY, value)
            if (!tracking) displays.setBrightness(Display.DEFAULT_DISPLAY, value)
        }

        override fun startMute(durationSec: Long) {
            mute.setMuted(true, if (durationSec <= 0) 0 else System.currentTimeMillis() + durationSec * 1000)
        }

        override fun cancelMute() = mute.setMuted(false, 0)

        override fun onExpandedChanged(expanded: Boolean) {
            Settings.System.putInt(context.contentResolver, KEY_EXPANDED, if (expanded) 1 else 0)
        }

        override fun onUserActivity() = controller.userActivity()

        override fun onHidden() {
            // A show request during the hide animation re-showed the panel: keep the window.
            if (panel?.isPanelShown == true) return
            // A11 dismiss: without "keep expanded" the next show starts collapsed.
            if (Settings.Global.getInt(context.contentResolver, KEY_KEEP_EXPANDED, 1) == 0) {
                Settings.System.putInt(context.contentResolver, KEY_EXPANDED, 0)
            }
            detach()
            controller.notifyVisible(false)
            if (styleDirty) dropPanel()
        }
    }

    private val callbacks = object : VolumeDialogController.Callbacks {
        override fun onShowRequested(reason: Int, keyguardLocked: Boolean, lockTaskModeState: Int) = show(reason)
        override fun onDismissRequested(reason: Int) { panel?.hide(true) }
        override fun onStateChanged(state: VolumeDialogController.State) {
            this@SmartiscanVolumeDialog.state = state
            pushStreams()
        }
        override fun onLayoutDirectionChanged(layoutDirection: Int) {}
        override fun onConfigurationChanged() {
            styleDirty = true
            if (!attached) dropPanel()
        }
        override fun onShowVibrateHint() {}
        override fun onShowSilentHint() {}
        override fun onScreenOff() { panel?.hide(false) }
        override fun onShowSafetyWarning(flags: Int) = showSafetyWarning(flags)
        override fun onAccessibilityModeChanged(showA11yStream: Boolean?) {
            panel?.setAccessibilityActive(a11y.isEnabled)
        }
        override fun onCaptionComponentStateChanged(isComponentEnabled: Boolean?, fromTooltip: Boolean?) {}
        override fun onCaptionEnabledStateChanged(isEnabled: Boolean?, checkBeforeSwitch: Boolean?) {}
        override fun onShowCsdWarning(csdWarning: Int, durationMs: Int) = showCsdWarning(csdWarning)
        override fun onVolumeChangedFromKey() { fromKey = true }
    }

    private val muteListener = object : SmartiscanSystemMute.Listener {
        override fun onSystemMuteChanged(muted: Boolean, untilMillis: Long) {
            panel?.setMuted(muted, untilMillis)
            pushStreams()
        }
    }

    private val brightnessObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) { if (!brightnessTracking) pushStreams() }
    }

    private val themeListener = ThemeManager.ThemeListener {
        main.post {
            styleDirty = true
            if (!attached) dropPanel()
        }
    }

    override fun init(windowType: Int, callback: VolumeDialog.Callback?) {
        if (initialized) return
        initialized = true
        mute.start()
        mute.addListener(muteListener)
        controller.addCallback(callbacks, main)
        controller.getState()
        ThemeManager.from(context).addListener(main::post, themeListener)
        loadStyle()
    }

    override fun destroy() {
        if (!initialized) return
        initialized = false
        panel?.hide(false)
        detach()
        dropPanel()
        controller.removeCallback(callbacks)
        mute.removeListener(muteListener)
        ThemeManager.from(context).removeListener(themeListener)
    }

    // ---- show / hide -----------------------------------------------------------------------------------

    private fun show(reason: Int) {
        val st = style
        if (st == null || styleDirty && !attached) {
            loadStyle { show(reason) }
            return
        }
        val p = panel ?: createPanel(st)
        if (!attached) attach()
        val keep = Settings.Global.getInt(context.contentResolver, KEY_KEEP_EXPANDED, 1) == 1
        val expanded = keep && Settings.System.getInt(context.contentResolver, KEY_EXPANDED, 0) == 1
        p.setMuted(mute.muted, mute.untilMillis)
        p.setAccessibilityActive(a11y.isEnabled)
        pushStreams()
        p.show(activeColumnStream(), expanded, fromKey)
        fromKey = false
        controller.notifyVisible(true)
    }

    private fun createPanel(st: VolumeStyle): VolumePanelView {
        val r = FrameLayout(context)
        val p = VolumePanelView(context, st, host)
        r.addView(p, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root = r
        panel = p
        return p
    }

    private fun dropPanel() {
        if (attached) return
        root = null
        panel = null
        styleDirty = true
        style = null
    }

    private fun attach() {
        val r = root ?: return
        // A11 setVolumePanelWindowLayoutParams: TYPE_VOLUME_OVERLAY, full screen, not focusable, no dim, system bar
        // insets ignored (absolute positions from the top), screen kept on while shown.
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_VOLUME_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_FULLSCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        )
        lp.title = "Volume control"
        lp.windowAnimations = 0
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        lp.setFitInsetsTypes(0)
        r.isMotionEventSplittingEnabled = false
        wm.addView(r, lp)
        attached = true
        context.contentResolver.registerContentObserver(
            Settings.System.getUriFor("screen_brightness_float"), false, brightnessObserver)
        context.contentResolver.registerContentObserver(
            Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false, brightnessObserver)
    }

    private fun detach() {
        if (!attached) return
        attached = false
        context.contentResolver.unregisterContentObserver(brightnessObserver)
        root?.let { wm.removeViewImmediate(it) }
    }

    private fun loadStyle(then: (() -> Unit)? = null) {
        worker.post {
            val theme = ThemeManager.from(context)
            val art = HashMap<String, Drawable.ConstantState>()
            if (theme.current != null) {
                for (k in VolumePanelView.THEME_KEYS) theme.getDrawable(k)?.constantState?.let { art[k] = it }
            }
            val regular = if (theme.getFont("font.ui.regular", Fonts.WEIGHT_REGULAR) != null)
                Fonts.typeface(context, Fonts.WEIGHT_REGULAR) else Typeface.DEFAULT
            val bold = if (theme.getFont("font.ui.bold", Fonts.WEIGHT_BOLD) != null)
                Fonts.typeface(context, Fonts.WEIGHT_BOLD) else Typeface.DEFAULT_BOLD
            val st = VolumeStyle(Design.scale(context), art, regular, bold)
            main.post {
                if (!attached) {
                    style = st
                    styleDirty = false
                    panel = null
                    root = null
                }
                then?.invoke()
            }
        }
    }

    // ---- state -> panel --------------------------------------------------------------------------------

    private fun inCall(): Boolean = audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION

    /** The middle column: ring, or the call volume during a call (A11 -32/-40). */
    private fun ringStream(): Int = if (inCall()) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_RING

    /** The stream the collapsed panel shows (A11 -32): the last adjusted one, folded onto the three columns. */
    private fun activeColumnStream(): Int = when (state?.activeStream ?: AudioManager.STREAM_MUSIC) {
        AudioManager.STREAM_MUSIC, AudioManager.STREAM_ACCESSIBILITY -> VolumeStreams.MUSIC
        AudioManager.STREAM_ALARM -> VolumeStreams.ALARM
        AudioManager.STREAM_VOICE_CALL, 6 /* BLUETOOTH_SCO */ -> VolumeStreams.VOICE_CALL
        else -> if (inCall()) VolumeStreams.VOICE_CALL else VolumeStreams.RING
    }

    private fun headset(): Int {
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        for (d in audio.getAudioDevicesForAttributes(attrs)) {
            when (d.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET -> return VolumeIcons.HEADSET_WIRED
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID -> return VolumeIcons.HEADSET_BLUETOOTH
            }
        }
        val music = state?.states?.get(AudioManager.STREAM_MUSIC)
        return if (music?.routedToBluetooth == true) VolumeIcons.HEADSET_BLUETOOTH else VolumeIcons.HEADSET_NONE
    }

    private fun vibrateWhenSilent(): Boolean =
        Settings.Global.getInt(context.contentResolver, SmartiscanSystemMute.TELEPHONY_VIBRATION, 0) == 1 &&
            controller.hasVibrator()

    private fun streamUi(stream: Int, column: Int, headset: Int, dimmed: Boolean): VolumeStreamUi {
        val ss = state?.states?.get(stream)
        val shown = mute.displayedLevel(stream)
        val level = if (shown >= 0) shown else ss?.level ?: 0
        return VolumeStreamUi(column, level, ss?.levelMax ?: 16,
            VolumeIcons.forStream(column, vibrateWhenSilent(), headset), dimmed, ss?.levelMin ?: 0)
    }

    private fun brightnessRange(): Pair<Float, Float> {
        val info = context.display?.brightnessInfo
        return if (info != null) info.brightnessMinimum to info.brightnessMaximum else 0f to 1f
    }

    private fun brightnessUi(): VolumeStreamUi {
        val (min, max) = brightnessRange()
        val cur = Settings.System.getFloat(context.contentResolver, "screen_brightness_float", 0.5f)
        val p = if (max > min) Math.round((cur - min) * 1000f / (max - min)).coerceIn(0, 1000) else 0
        return VolumeStreamUi(VolumeStreams.BRIGHTNESS, p, 1000, VolumeIcons.BRIGHTNESS_HIGH, false)
    }

    private fun pushStreams() {
        val p = panel ?: return
        if (state == null) return
        val headset = headset()
        val muted = mute.muted
        val ringS = ringStream()
        val ringCol = if (ringS == AudioManager.STREAM_VOICE_CALL) VolumeStreams.VOICE_CALL else VolumeStreams.RING
        val ring = streamUi(ringS, ringCol, headset, muted && ringCol == VolumeStreams.RING)
        val media = streamUi(AudioManager.STREAM_MUSIC, VolumeStreams.MUSIC, headset, muted)
        val main = when (activeColumnStream()) {
            VolumeStreams.MUSIC -> media
            VolumeStreams.ALARM -> streamUi(AudioManager.STREAM_ALARM, VolumeStreams.ALARM, headset, false)
            else -> ring
        }
        p.setStreams(main, ring, media, brightnessUi())
    }

    // ---- native warnings (kept as in A16, spec 8.2) -----------------------------------------------------

    private fun showSafetyWarning(flags: Int) {
        if ((flags and (AudioManager.FLAG_SHOW_UI or AudioManager.FLAG_SHOW_UI_WARNINGS)) == 0 && !attached) return
        if (safetyWarning != null) return
        safetyWarning = object : SafetyWarningDialog(context, controller.audioManager) {
            override fun cleanUp() { safetyWarning = null }
        }.also { it.show() }
    }

    private fun showCsdWarning(csdWarning: Int) {
        if (csdDialog != null) return
        csdDialog = csdFactory.create(csdWarning, { csdDialog = null }, Optional.empty()).also { it.show() }
    }

    companion object {
        private const val TAG = "SmartiscanVolume"
        /** A11 Settings.System volume_panel_is_expanded / Settings.Global keep_media_panel_expanded (user 2026-12-13). */
        const val KEY_EXPANDED = "volume_panel_is_expanded"
        const val KEY_KEEP_EXPANDED = "keep_media_panel_expanded"
    }
}

/**
 * Settings.Secure smartiscan_volume_panel (default 1): the A11 panel; 0 = the native volume dialog. Switches at run
 * time (destroy the old dialog, init the other). The system mute keeps running either way (it is system state).
 */
class SmartiscanVolumeSwitch(
    private val context: Context,
    private val nativeFactory: () -> VolumeDialog,
    private val smartiscan: dagger.Lazy<SmartiscanVolumeDialog>,
    private val mute: dagger.Lazy<SmartiscanSystemMute>,
) : VolumeDialog {
    private var current: VolumeDialog? = null
    private var nativeDialog: VolumeDialog? = null
    private var windowType = 0
    private var callback: VolumeDialog.Callback? = null
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = select()
    }

    override fun init(windowType: Int, callback: VolumeDialog.Callback?) {
        this.windowType = windowType
        this.callback = callback
        mute.get().start()
        context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(SWITCH), false, observer)
        select()
    }

    override fun destroy() {
        context.contentResolver.unregisterContentObserver(observer)
        current?.destroy()
        current = null
    }

    private fun select() {
        val want: VolumeDialog = if (Settings.Secure.getInt(context.contentResolver, SWITCH, 1) != 0) {
            smartiscan.get()
        } else {
            nativeDialog ?: nativeFactory().also { nativeDialog = it }
        }
        if (want === current) return
        current?.destroy()
        current = want
        Log.i("SmartiscanVolume", "volume dialog: ${want.javaClass.simpleName}")
        want.init(windowType, callback)
    }

    companion object {
        const val SWITCH = "smartiscan_volume_panel"
    }
}
