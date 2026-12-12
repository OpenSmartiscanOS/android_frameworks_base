package org.smartiscan.systemui.adapter

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.plugins.qs.QSTile
import com.android.systemui.qs.QSHost
import com.android.systemui.settings.brightness.BrightnessController
import com.android.systemui.settings.brightness.MirrorController
import com.android.systemui.settings.brightness.ToggleSlider
import com.android.settingslib.RestrictedLockUtils
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.combine
import org.smartiscan.systemui.QsPage
import org.smartiscan.systemui.QsItem
import org.smartiscan.systemui.QsStyle

/** Presentation clients of existing tiles. Owns only one-off native instances absent from QSHost. */
class QsTilesBridge(
    private val frame: FrameLayout,
    private val compose: View,
    private val host: QSHost,
    private val brightnessFactory: BrightnessController.Factory,
    private val activityStarter: ActivityStarter,
    private val keyguardState: com.android.systemui.statusbar.policy.KeyguardStateController,
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SmartiscanQs").apply { isDaemon = true }
    }
    private val disposed = AtomicBoolean()
    private val token = AtomicLong()
    private var page: QsPage? = null
    private var snapshot = StyleSnapshot()
    private var specs = emptyList<String>()
    private var displayed = false
    private val tiles = linkedMapOf<String, QSTile>()
    private val owned = mutableSetOf<QSTile>()
    private val callbacks = mutableMapOf<QSTile, QSTile.Callback>()
    private val states = mutableMapOf<String, QsItem>()
    private val availability = mutableMapOf<String, Boolean>()
    private var brightness: BrightnessController? = null
    private var nativeVisibility = View.VISIBLE
    private var autoMode = false
    private var ringer = AudioManager.RINGER_MODE_NORMAL
    // The following observer state belongs exclusively to worker.
    private var receiverContext: Context? = null
    private var registration = -1L
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { refreshThin() }
    }
    private val audioReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { refreshThin() }
    }
    private val hostCallback = QSHost.Callback {
        main.post { if (!disposed.get() && page != null) render(snapshot, displayed, true) }
    }

    companion object {
        val specKeys = linkedMapOf(
            "toggleAirplane" to "airplane", "toggleWifi" to "wifi",
            "toggleMobileData" to "cell", "toggleVpn" to "vpn", "toggleWifiAp" to "hotspot",
            "toggleBluetooth" to "bt", "toggleGPS" to "location", "toggleProtectEyes" to "night",
            "toggleReadingMode" to "reading", "toggleKeepScreenOn" to "caffeine",
            "toggleAutoBrightness" to "auto", "toggleVibrate" to "vibrate", "toggleMute" to "mute",
            "toggleDisableButtons" to "dnd", "togglepowersave" to "battery",
            "togglerrecordscreen" to "record", "toggleFlashlight" to "flashlight",
            "toggleRealtimeSubtitle" to "caption", "toggleAutoRotate" to "rotation")
        val nativeSpecs = mapOf("reading" to "reading_mode", "record" to "screenrecord")
        private val thin = setOf("auto", "vibrate", "mute")
        private var debug = "qsTiles detached"
        fun dump(pw: java.io.PrintWriter) { pw.println(debug) }
    }

    init {
        host.addCallback(hostCallback)
        frame.repeatWhenAttached {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                try {
                    combine(ShadePagesHost.presentation, ShadePagesHost.mountedState) { s, mode ->
                        s to mode
                    }.collect { (s, mode) -> render(s, mode) }
                } finally { display(false) }
            }
        }
    }

    fun active() = displayed
    fun canScroll(direction: Int) = displayed && page?.scroll?.canScrollVertically(direction) == true

    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        host.removeCallback(hostCallback)
        release()
        worker.shutdown() // finish queued unregisters before terminating
        debug = "qsTiles detached"
    }

    private fun render(next: StyleSnapshot, mode: Boolean, force: Boolean = false) {
        if (disposed.get()) return
        val style = next.qs
        if (style == null || !next.enabled) { release(); snapshot = next; return }
        val keys = next.qsLayout.mapNotNull(specKeys::get).distinct()
            .ifEmpty { specKeys.values.toList() }
        if (!force && snapshot.qs === style && keys == specs &&
                next.userId == snapshot.userId && page != null) {
            display(mode)
            return
        }
        val previousScroll = if (force) page?.scroll?.scrollY ?: 0 else 0
        release()
        snapshot = next
        specs = keys
        val ticket = token.incrementAndGet()
        autoMode = false
        ringer = AudioManager.RINGER_MODE_NORMAL
        val view = QsPage(frame.context, style)
        page = view
        view.visibility = View.GONE
        frame.addView(view, FrameLayout.LayoutParams(-1, -1))
        view.onClickTile = { key, _ ->
            when {
                key == "caption" -> message("实时字幕：待实现", "Live captions: not implemented yet")
                key in thin -> clickThin(key)
                // A11 WifiSmartisanTile / BluetoothTile / DndSmartisanTile toggle on tap; the A16 tiles open a
                // dialog on click and toggle on their secondary (header) click.
                available(key) && key in DIRECT_TOGGLE -> tiles[key]?.secondaryClick(null)
                // A11 MobileDataTile switches at once; the A16 tile asks for confirmation before turning data on.
                // P1.4 -21 (A11 switch_mobile_mode): on a secure lockscreen not yet verified, unlock first and
                // switch after the keyguard is gone; an insecure lockscreen switches at once.
                available(key) && key == "cell" -> {
                    val enable = states[key]?.active != true
                    if (keyguardState.isShowing && keyguardState.isMethodSecure && !keyguardState.isUnlocked)
                        activityStarter.postQSRunnableDismissingKeyguard { setMobileDataAfterUnlock(enable) }
                    else setMobileData(enable)
                }
                available(key) -> tiles[key]?.click(null)
                // A11 has no unavailable state (VpnTile opens the VPN settings): a native tile that exists but
                // is unavailable right now opens its settings page instead.
                availability[key] != false && tiles[key] != null -> tiles.getValue(key).longClick(null)
                else -> message("此开关当前不可用", "This switch is currently unavailable")
            }
        }
        view.onLongClickTile = { key, _ ->
            when {
                key == "caption" -> message("实时字幕：待实现", "Live captions: not implemented yet")
                key in thin || key == "caffeine" -> activityStarter.postStartActivityDismissingKeyguard(
                    Intent(if (key == "auto" || key == "caffeine") Settings.ACTION_DISPLAY_SETTINGS else Settings.ACTION_SOUND_SETTINGS), 0)
                key == "record" -> message(
                    if (states[key]?.active == true) "点击按钮结束录屏" else "点击按钮开始录屏",
                    if (states[key]?.active == true) "Tap to stop recording" else "Tap to start recording")
                key == "flashlight" -> if (available(key)) message(
                    if (states[key]?.active == true) "点击按钮关闭手电筒" else "点击按钮打开手电筒",
                    if (states[key]?.active == true) "Tap to turn off flashlight" else "Tap to turn on flashlight")
                    else message("此开关当前不可用", "This switch is currently unavailable")
                availability[key] == false -> message("此开关当前不可用", "This switch is currently unavailable")
                tiles[key] != null -> tiles.getValue(key).longClick(null)
                else -> message("此开关当前不可用", "This switch is currently unavailable")
            }
        }
        view.onSettings = {
            activityStarter.postStartActivityDismissingKeyguard(Intent(Settings.ACTION_SETTINGS), 0)
        }
        val current = host.tiles.associateBy { it.tileSpec }
        for (key in keys) {
            if (key in thin || key == "caption") continue
            val spec = nativeSpecs[key] ?: key
            // Native factory explicitly requires the main dispatcher; never called from drawing.
            val tile = current[spec] ?: host.createTile(spec)?.also {
                it.tileSpec = spec
                if (it.currentTileUser != next.userId) it.userSwitch(next.userId)
                owned += it
            }
            if (tile != null) {
                tiles[key] = tile
                // STATE_INACTIVE does not imply availability (e.g. unsupported ReadingMode).
                // Query the native capability once on the worker, outside publication/drawing.
                onWorker {
                    if (ticket != token.get()) return@onWorker
                    val supported = tile.isAvailable
                    main.post { if (ticket == token.get() && tiles[key] === tile) {
                        availability[key] = supported
                        update()
                    } }
                }
                val callback = QSTile.Callback { state ->
                    val text = if (key == "wifi" &&
                            state.state == android.service.quicksettings.Tile.STATE_ACTIVE)
                        state.secondaryLabel?.toString()?.takeIf { it.isNotEmpty() } else null
                    val item = QsItem(key, text ?: label(key),
                        state.state == android.service.quicksettings.Tile.STATE_ACTIVE,
                        state.state != android.service.quicksettings.Tile.STATE_UNAVAILABLE,
                        state.contentDescription?.toString() ?: state.label?.toString().orEmpty())
                    main.post { if (ticket == token.get() && tiles[key] === tile) {
                        states[key] = item; update()
                    } }
                }
                callbacks[tile] = callback
                tile.addCallback(callback)
                tile.refreshState()
            }
        }
        brightness = brightnessFactory.create(Slider(view))
        val context = host.userContext
        onWorker {
            if (ticket != token.get()) return@onWorker
            receiverContext = context
            registration = ticket
            context.contentResolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false, observer)
            context.registerReceiver(audioReceiver, IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION),
                Context.RECEIVER_EXPORTED)
            refreshThin()
        }
        update()
        display(mode)
        if (previousScroll > 0) view.post { view.scroll.scrollTo(0, previousScroll) }
    }

    private fun display(value: Boolean) {
        val view = page ?: return
        // qs_frame can have a native top margin; translate the window header boundary to local space.
        view.setTopInset((ShadePagesHost.notificationTop(0f) - frame.y -
            ((frame.parent as? View)?.y ?: 0f)).toInt().coerceAtLeast(0))
        if (displayed == value) return
        displayed = value
        update()
        if (value) {
            nativeVisibility = compose.visibility
            compose.visibility = View.INVISIBLE // keep original measurement and compose lifecycle
            view.visibility = View.VISIBLE
            tiles.values.forEach { it.setListening(this, true) }
            brightness?.registerCallbacks()
        } else {
            view.visibility = View.GONE
            compose.visibility = nativeVisibility
            tiles.values.forEach { it.setListening(this, false) }
            brightness?.unregisterCallbacks()
        }
    }

    private fun label(key: String): String {
        val zh = frame.resources.configuration.locales[0].language == "zh"
        val labels = mapOf(
            "airplane" to ("飞行模式" to "Airplane mode"), "wifi" to ("无线网络" to "Wi-Fi"),
            "cell" to ("蜂窝移动数据" to "Mobile data"), "vpn" to ("VPN" to "VPN"),
            "hotspot" to ("个人热点" to "Hotspot"), "bt" to ("蓝牙" to "Bluetooth"),
            "location" to ("定位服务" to "Location"), "night" to ("夜间护眼" to "Night Light"),
            "reading" to ("阅读模式" to "Reading mode"), "caffeine" to ("屏幕常亮" to "Caffeine"),
            "auto" to ("自动亮度" to "Auto brightness"), "vibrate" to ("振动" to "Vibrate"),
            "mute" to ("静音" to "Mute"), "dnd" to ("防打扰模式" to "Do Not Disturb"),
            "battery" to ("省电模式" to "Battery Saver"), "record" to ("录屏模式" to "Screen record"),
            "flashlight" to ("手电筒" to "Flashlight"), "caption" to ("实时字幕（待实现）" to "Captions (pending)"),
            "rotation" to ("自动旋转屏幕" to "Auto-rotate"))
        val value = labels.getValue(key)
        return if (zh) value.first else value.second
    }

    private fun available(key: String) = states[key]?.available == true && availability[key] == true

    private fun update() {
        debug = "qsTiles displayed=$displayed auto=$autoMode ringer=$ringer states=" +
            specs.joinToString("|") { key ->
                val item = states[key]
                "$key:" + when (key) {
                    "auto" -> "thin:$autoMode"
                    "vibrate" -> "thin:" + (ringer == AudioManager.RINGER_MODE_VIBRATE)
                    "mute" -> "thin:" + (ringer == AudioManager.RINGER_MODE_SILENT)
                    "caption" -> "pending"
                    else -> "${item?.active}:${available(key)}:${tiles[key]?.javaClass?.simpleName}"
                }
            }
        page?.update(specs.map { key ->
            when (key) {
                "auto" -> QsItem(key, label(key), autoMode, true, label(key))
                "vibrate" -> QsItem(key, label(key), ringer == AudioManager.RINGER_MODE_VIBRATE, true, label(key))
                "mute" -> QsItem(key, label(key), ringer == AudioManager.RINGER_MODE_SILENT, true, label(key))
                "caption" -> QsItem(key, label(key), false, true, label(key), true)
                else -> states[key]?.copy(available = available(key)) ?: QsItem(key, label(key), false, false, label(key))
            }
        })
    }

    private fun onWorker(action: () -> Unit) {
        try { worker.execute(action) }
        catch (e: java.util.concurrent.RejectedExecutionException) {
            if (!disposed.get()) throw e
        }
    }

    private fun refreshThin() {
        if (disposed.get()) return
        onWorker {
            val context = receiverContext ?: return@onWorker
            val ticket = registration
            if (ticket != token.get()) return@onWorker
            val auto = Settings.System.getInt(context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL) ==
                    Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            val mode = context.getSystemService(AudioManager::class.java).ringerMode
            main.post { if (ticket == token.get() && page != null) {
                autoMode = auto; ringer = mode; update()
            } }
        }
    }

    private fun clickThin(key: String) {
        val ticket = token.get()
        onWorker {
            val context = receiverContext ?: return@onWorker
            if (ticket != registration || ticket != token.get()) return@onWorker
            if (key == "auto") {
                val current = Settings.System.getInt(context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                    if (current == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) 0 else 1)
            } else {
                val audio = context.getSystemService(AudioManager::class.java)
                val selected = if (key == "vibrate") AudioManager.RINGER_MODE_VIBRATE else AudioManager.RINGER_MODE_SILENT
                audio.ringerMode = if (audio.ringerMode == selected) AudioManager.RINGER_MODE_NORMAL else selected
            }
            refreshThin()
        }
    }

    /** Public TelephonyManager API (SystemUI holds MODIFY_PHONE_STATE), on the worker; the native tile follows. */
    private fun setMobileData(enable: Boolean) {
        val ticket = token.get()
        onWorker {
            val context = receiverContext ?: return@onWorker
            if (ticket != registration || ticket != token.get()) return@onWorker
            val sub = android.telephony.SubscriptionManager.getDefaultDataSubscriptionId()
            if (sub == android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID) return@onWorker
            context.getSystemService(android.telephony.TelephonyManager::class.java)
                .createForSubscriptionId(sub)
                .setDataEnabledForReason(android.telephony.TelephonyManager.DATA_ENABLED_REASON_USER, enable)
        }
    }

    /**
     * After the keyguard is gone the shade page may have been rebuilt (new token), so this one does not check
     * the registration; the application context outlives the page.
     */
    private fun setMobileDataAfterUnlock(enable: Boolean) {
        val context = frame.context.applicationContext
        // the bridge (and its worker) may be disposed by now: a short thread of its own
        Thread({
            val sub = android.telephony.SubscriptionManager.getDefaultDataSubscriptionId()
            if (sub == android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID) return@Thread
            context.getSystemService(android.telephony.TelephonyManager::class.java)
                .createForSubscriptionId(sub)
                .setDataEnabledForReason(android.telephony.TelephonyManager.DATA_ENABLED_REASON_USER, enable)
        }, "SmartiscanQsData").start()
    }

    private fun message(chinese: String, english: String) {
        Toast.makeText(frame.context,
            if (frame.resources.configuration.locales[0].language == "zh") chinese else english,
            Toast.LENGTH_SHORT).show()
    }

    private fun release() {
        if (page == null) return
        token.incrementAndGet()
        display(false)
        tiles.values.forEach { tile -> callbacks[tile]?.let(tile::removeCallback) }
        owned.forEach { it.destroy() }
        tiles.clear(); owned.clear(); callbacks.clear(); states.clear(); availability.clear()
        page?.let { frame.removeView(it) }
        page = null
        brightness = null
        onWorker {
            receiverContext?.let {
                it.contentResolver.unregisterContentObserver(observer)
                it.unregisterReceiver(audioReceiver)
            }
            receiverContext = null
            registration = -1L
        }
    }

    private inner class Slider(private val view: QsPage) : ToggleSlider {
        private var listener: ToggleSlider.Listener? = null
        init { view.brightness.onValueChanged = { tracking, value, stop ->
            listener?.onChanged(tracking, value, stop)
        } }
        override fun setOnChangedListener(value: ToggleSlider.Listener?) { listener = value }
        override fun setMax(value: Int) { view.brightness.maximum = value }
        override fun getMax() = view.brightness.maximum
        override fun setValue(value: Int) { view.brightness.value = value }
        override fun getValue() = view.brightness.value
        override fun showView() { view.brightness.visibility = View.VISIBLE }
        override fun hideView() { view.brightness.visibility = View.INVISIBLE }
        override fun isVisible() = view.brightness.visibility == View.VISIBLE
        override fun setEnforcedAdmin(admin: RestrictedLockUtils.EnforcedAdmin?) { view.brightness.isEnabled = admin == null }
        override fun setMirrorControllerAndMirror(controller: MirrorController?) {}
        override fun mirrorTouchEvent(event: android.view.MotionEvent) = false
        override fun showToast(resId: Int) { Toast.makeText(frame.context, resId, Toast.LENGTH_SHORT).show() }
    }
}

/** Tiles that A11 toggles on tap (WifiSmartisanTile, BluetoothTile, DndSmartisanTile). */
private val DIRECT_TOGGLE = setOf("wifi", "bt", "dnd")
