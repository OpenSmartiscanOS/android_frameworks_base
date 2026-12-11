package org.smartiscan.systemui.adapter

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.content.ContentResolver
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.drawable.Drawable
import android.provider.Settings
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.settings.UserTracker
import com.android.systemui.statusbar.policy.ConfigurationController
import java.io.PrintWriter
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.smartiscan.sdk.theme.ThemeManager
import org.smartiscan.ui.Design
import org.smartiscan.ui.Fonts
import org.smartiscan.systemui.ToastStyle
import org.smartiscan.systemui.ShadeStyle
import org.smartiscan.systemui.QsStyle

/** Immutable publication; UI consumes only memory, never ThemeManager or Settings. */
data class StyleSnapshot(
    val userId: Int = -1,
    val enabled: Boolean = false,
    val themeId: String? = null,
    val generation: Long = -1,
    val battery: Map<String, Drawable.ConstantState> = emptyMap(),
    val toast: ToastStyle? = null,
    val shade: ShadeStyle? = null,
    val qs: QsStyle? = null,
    val qsLayout: List<String> = emptyList(),
    val statusIcons: Map<String, Drawable.ConstantState> = emptyMap(),
    val statusFont: android.graphics.Typeface? = null,
    val clockTextPx: Float = 0f,
    val statusBarHeightPx: Int = 0,
    val statusBarContentEndPx: Int = 0,
    val powerSaveColor: Int? = null,
    val lightIconColor: Int? = null,
    val darkIconColor: Int? = null,
    /** The desktop asks for this icon colour while it owns the status bar (A11 USER_CUSTOMIZED decoration). */
    val homeColor: Pair<String, Int>? = null,
    /** [homeColor] applies now (main thread, StyleCache.onTopPackage). */
    val homeOnTop: Boolean = false,
    /** A11 notification card values (SmartiscanNotifications); null keeps the native templates. */
    val notification: org.smartiscan.systemui.NotificationStyle? = null,
)

data class BatteryStatus(val charging: Boolean, val full: Boolean, val plugged: Boolean)

object StyleCache {
    internal val batteryStatusMutable = MutableStateFlow<BatteryStatus?>(null)
    val batteryStatus = batteryStatusMutable.asStateFlow()
    internal val mutable = MutableStateFlow(StyleSnapshot())
    val state = mutable.asStateFlow()
    private var topPackage: String? = null // main thread

    /** Main thread, from the native status bar attributes of the default display. */
    @JvmStatic
    fun onTopPackage(displayId: Int, packageName: String?) {
        if (displayId != android.view.Display.DEFAULT_DISPLAY) return
        topPackage = packageName
        val s = mutable.value
        val onTop = homeOnTop(s)
        if (onTop != s.homeOnTop) mutable.value = s.copy(homeOnTop = onTop)
    }

    /** Main thread: a snapshot from the worker with the current top package applied. */
    internal fun publish(s: StyleSnapshot) {
        org.smartiscan.systemui.NotificationText.style = if (s.enabled) s.notification else null
        mutable.value = s.copy(homeOnTop = homeOnTop(s))
        NotificationGeometry.onPublished()
    }

    private fun homeOnTop(s: StyleSnapshot) = s.enabled && s.homeColor != null && s.homeColor.first == topPackage

    /** Icon colour for a dark ([darkArea]) or light area; the desktop colour while the desktop is on top. */
    fun iconColor(darkArea: Boolean): Int? {
        val s = state.value
        if (s.homeOnTop) s.homeColor?.let { return it.second }
        return if (darkArea) s.lightIconColor else s.darkIconColor
    }

    /**
     * The A11 battery shows plugging in with its own charging animation, so the native plug chip is skipped
     * (SystemEventCoordinator.notifyPluggedIn). Only when SmartiscanBattery will really draw for [level]: switch
     * on, the raw battery broadcast received, and every image and colour that level needs in either power mode.
     */
    @JvmStatic
    fun handlesPlugAnimation(level: Int): Boolean {
        val s = state.value
        if (!s.enabled || batteryStatus.value == null) return false
        if (s.powerSaveColor == null || s.lightIconColor == null || s.darkIconColor == null) return false
        val shown = level.coerceIn(1, 100)
        val keys = listOf("normal.level_$shown", "power_save.level_$shown", "full", "normal.background",
            "low.background", "power_save.background")
        return keys.all { "system.statusbar.battery.$it" in s.battery }
    }
}

/** Native startup/user/config callbacks. Provider/Binder/file work stays on the worker. */
@SysUISingleton
class StyleRuntime @Inject constructor(
    private val context: Context,
    private val userTracker: UserTracker,
    @Main private val mainExecutor: Executor,
) : CoreStartable, ConfigurationController.ConfigurationListener {
    private val worker = Executors.newSingleThreadScheduledExecutor { job ->
        Thread(job, "SmartiscanStyles").apply { isDaemon = true }
    }
    private val shadeClock = ShadeClock(context, userTracker, worker, mainExecutor)
    private val shadeCarrier = ShadeCarrier(context, worker, mainExecutor)
    private val request = AtomicLong()
    private var resolver: ContentResolver? = null // worker only
    private var started = false
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { reload() }
    }
    private val userCallback = object : UserTracker.Callback {
        override fun onUserChanged(newUser: Int, userContext: Context) {
            if (StyleCache.state.value.enabled) shadeClock.refresh()
            reload()
        }
        override fun onUserChanging(newUser: Int, userContext: Context) {
            request.incrementAndGet()
            ShadeClockCache.mutable.value = org.smartiscan.systemui.ShadeHeaderText("", "", "", null)
            StyleCache.mutable.value = StyleSnapshot()
            StatusBarGeometry.publish(StyleCache.mutable.value)
        }
    }
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { publishBattery(intent) }
    }

    private fun publishBattery(intent: Intent) {
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val value = BatteryStatus(status == BatteryManager.BATTERY_STATUS_CHARGING,
            status == BatteryManager.BATTERY_STATUS_FULL,
            intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
        mainExecutor.execute { StyleCache.batteryStatusMutable.value = value }
    }

    private val themeCallback by lazy { ThemeManager.ThemeListener { reload() } }
    private var active = false // worker only: theme, battery and clock work registered
    private var retries = 0 // worker only: theme service not reachable yet
    private var lastConfig: String? = null

    override fun start() {
        if (started) return
        started = true
        // The shared libraries are optional for SystemUI: without them everything stays native.
        if (!SmartiscanLibraries.present) return
        userTracker.addCallback(userCallback, mainExecutor)
        // Return without waiting for a Binder request or resource decode.
        worker.execute { reload() }
    }

    /** Switch on: theme, raw battery and shade clock updates. Worker only. */
    private fun activate() {
        if (active) return
        active = true
        shadeClock.start()
        shadeCarrier.start()
        // Protected system broadcast; raw status differs from A16's presentation isCharging.
        context.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            Context.RECEIVER_EXPORTED)?.let { publishBattery(it) }
        ThemeManager.from(context).addListener(worker, themeCallback)
    }

    /** Switch off: only the switch observer stays; no decoding, retries or broadcasts. Worker only. */
    private fun deactivate() {
        if (!active) return
        active = false
        shadeClock.stop()
        shadeCarrier.stop()
        context.unregisterReceiver(batteryReceiver)
        ThemeManager.from(context).removeListener(themeCallback)
        mainExecutor.execute { StyleCache.batteryStatusMutable.value = null }
    }

    override fun onConfigChanged(newConfig: Configuration) {
        if (!started || !SmartiscanLibraries.present) return
        // Only what changes the decoded images, fonts or design scale; not rotation alone.
        val key = "" + newConfig.densityDpi + "/" + newConfig.fontScale + "/" + newConfig.smallestScreenWidthDp +
            "/" + (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) + "/" + newConfig.locales
        if (key == lastConfig) return
        lastConfig = key
        if (StyleCache.state.value.enabled) shadeClock.refresh()
        reload()
    }

    private fun reload() {
        val ticket = request.incrementAndGet()
        worker.execute {
            val userId = userTracker.userId
            val userResolver = userTracker.userContext.contentResolver
            if (resolver !== userResolver) {
                resolver?.unregisterContentObserver(observer)
                resolver = userResolver
                userResolver.registerContentObserver(
                    Settings.Secure.getUriFor("smartiscan_systemui"), false, observer)
                userResolver.registerContentObserver(
                    Settings.Secure.getUriFor(HOME_COLOR_KEY), false, observer)
                userResolver.registerContentObserver(
                    Settings.Secure.getUriFor("smartiscan_qs_tiles_layout"), false, observer)
            }
            // default on (stage 6); 0 = native A16 SystemUI
            val enabled = Settings.Secure.getInt(userResolver, "smartiscan_systemui", 1) == 1
            if (!enabled) {
                deactivate()
                retries = 0
                val off = StyleSnapshot(userId, false)
                mainExecutor.execute {
                    if (ticket == request.get() && userId == userTracker.userId) {
                        StyleCache.publish(off)
                        StatusBarGeometry.publish(off)
                    }
                }
                return@execute
            }
            activate()
            val manager = ThemeManager.from(context)
            val current = manager.current // first call deliberately runs on worker
            val layout = Settings.Secure.getString(userResolver, "smartiscan_qs_tiles_layout")
                ?.split('|')?.map(String::trim)?.filter(String::isNotEmpty)?.distinct()?.take(64)
                ?: QsTilesBridge.specKeys.keys.toList()
            var snapshot = StyleSnapshot(userId, enabled, current?.id, current?.generation ?: -1,
                qsLayout = layout,
                homeColor = parseHomeColor(Settings.Secure.getString(userResolver, HOME_COLOR_KEY)))
            if (current != null) {
                val art = mutableMapOf<String, Drawable.ConstantState>()
                for (family in listOf("normal", "power_save")) {
                    for (level in 1..100) {
                        val key = "system.statusbar.battery.$family.level_$level"
                        manager.getDrawable(key)?.constantState?.let { art[key] = it }
                    }
                }
                for (suffix in listOf("full", "normal.background", "low.background",
                        "power_save.background")) {
                    val key = "system.statusbar.battery.$suffix"
                    manager.getDrawable(key)?.constantState?.let { art[key] = it }
                }
                val statusIcons = mutableMapOf<String, Drawable.ConstantState>()
                for ((kind, max) in listOf("wifi" to 4, "mobile" to 5)) {
                    for (family in listOf("validated", "unvalidated")) {
                        for (level in 0..max) {
                            val key = "system.statusbar." + kind + "." + family + ".level_" + level
                            manager.getDrawable(key)?.constantState?.let { statusIcons[key] = it }
                        }
                    }
                }
                val disconnected = "system.statusbar.wifi.disconnected"
                manager.getDrawable(disconnected)?.constantState?.let { statusIcons[disconnected] = it }
                // A11 Clock constructor overrides the XML bold with weight 500.
                val statusFont = if (manager.getFont("font.ui.medium", Fonts.WEIGHT_MEDIUM) != null)
                    Fonts.typeface(context, Fonts.WEIGHT_MEDIUM) else null
                val bg = manager.getDrawable("system.toast.background")?.constantState
                val textColor = manager.getColor("system.toast.text", 0)
                val toast = if (bg != null && textColor != 0) {
                    ToastStyle(bg, textColor, Fonts.typeface(context, Fonts.WEIGHT_BOLD),
                        Design.textPx(context, 33.75f), Design.px(context, 45f),
                        Design.px(context, 25f), Design.px(context, 150f))
                } else null
                snapshot = snapshot.copy(battery = art.toMap(), toast = toast, shade = loadShade(manager),
                    notification = loadNotification(manager), qs = loadQs(manager),
                    statusIcons = statusIcons.toMap(), statusFont = statusFont,
                    // A11 values-sw432dp overrides the default 14sp with 32px.
                    clockTextPx = Design.textPx(context, 32f),
                    statusBarHeightPx = Design.px(context, 120f),
                    // A11: irregular_status_bar_margin_right (72) + battery margin (7).
                    statusBarContentEndPx = Design.px(context, 79f),
                    powerSaveColor = manager.getColor("system.statusbar.battery.power_save.color", 0)
                        .takeIf { it != 0 },
                    lightIconColor = manager.getColor("system.statusbar.icon.on_dark", 0).takeIf { it != 0 },
                    darkIconColor = manager.getColor("system.statusbar.icon.on_light", 0).takeIf { it != 0 })
                if (manager.current?.generation != current.generation) {
                    reload()
                    return@execute
                }
            }
            val ready = snapshot
            mainExecutor.execute {
                if (ticket == request.get() && userId == userTracker.userId) {
                    StyleCache.publish(ready)
                    StatusBarGeometry.publish(ready)
                }
            }
            // The theme service may start after SystemUI: retry a few times (5 s, 10 s, ... up to 60 s, 8 tries),
            // then rely on the theme listener and the switch observer.
            if (current == null && retries < MAX_RETRIES) {
                val delay = minOf(60L, 5L shl retries++)
                worker.schedule({ if (ticket == request.get()) reload() }, delay, TimeUnit.SECONDS)
            } else if (current != null) {
                retries = 0
            }
        }
    }

    /** A11 notification card colours (system.notification.*) and the theme fonts; all needed, else native. */
    private fun loadNotification(manager: ThemeManager): org.smartiscan.systemui.NotificationStyle? {
        val keys = listOf("title", "time", "text", "action", "icon.tint", "icon.circle", "icon.stroke", "card", "divider", "stack", "edge")
        val c = keys.map { manager.getColor("system.notification.$it.color", 0) }
        if (c.any { it == 0 }) return null
        if (manager.getFont("font.ui.regular", 400) == null) return null
        return org.smartiscan.systemui.NotificationStyle(Design.scale(context), Fonts.typeface(context, 400),
            Fonts.typeface(context, Fonts.WEIGHT_BOLD), c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7], c[8], c[9], c[10])
    }

    private fun loadShade(manager: ThemeManager): ShadeStyle? {
        val keys = listOf("status.background", "header.background", "header.shadow", "header.search",
            "header.divider", "footer.background", "tab.notifications.background", "tab.notifications.icon",
            "tab.switches.background", "tab.switches.icon")
        val artwork = mutableMapOf<String, Drawable.ConstantState>()
        for (suffix in keys) {
            val key = "system.shade." + suffix
            artwork[key] = manager.getDrawable(key)?.constantState ?: return null
        }
        if (manager.getFont("font.ui.light", 300) == null ||
                manager.getFont("font.ui.regular", 400) == null) return null
        val clock = manager.getColor("system.shade.header.clock.color", 0)
        val date = manager.getColor("system.shade.header.date.color", 0)
        val tab = manager.getColor("system.shade.tab.text.color", 0)
        val panel = manager.getColor("system.shade.panel.color", 0)
        val status = manager.getColor("system.shade.status.color", 0)
        if (clock == 0 || date == 0 || tab == 0 || panel == 0 || status == 0) return null
        return ShadeStyle(Design.scale(context), artwork.toMap(),
            Fonts.typeface(context, 300), Fonts.typeface(context, 400), clock, date, tab, panel, status,
            Fonts.typeface(context, Fonts.WEIGHT_BOLD), manager.getDrawable("system.shade.clear_all")?.constantState)
    }

    private fun loadQs(manager: ThemeManager): QsStyle? {
        val keys = listOf(
            "system.qs.icon.airplane.on",
            "system.qs.icon.airplane.off",
            "system.qs.icon.wifi.on",
            "system.qs.icon.wifi.off",
            "system.qs.icon.cell.on",
            "system.qs.icon.cell.off",
            "system.qs.icon.vpn.on",
            "system.qs.icon.vpn.off",
            "system.qs.icon.hotspot.on",
            "system.qs.icon.hotspot.off",
            "system.qs.icon.bt.on",
            "system.qs.icon.bt.off",
            "system.qs.icon.location.on",
            "system.qs.icon.location.off",
            "system.qs.icon.night.on",
            "system.qs.icon.night.off",
            "system.qs.icon.reading.on",
            "system.qs.icon.reading.off",
            "system.qs.icon.caffeine.on",
            "system.qs.icon.caffeine.off",
            "system.qs.icon.auto.on",
            "system.qs.icon.auto.off",
            "system.qs.icon.vibrate.on",
            "system.qs.icon.vibrate.off",
            "system.qs.icon.mute.on",
            "system.qs.icon.mute.off",
            "system.qs.icon.dnd.on",
            "system.qs.icon.dnd.off",
            "system.qs.icon.battery.on",
            "system.qs.icon.battery.off",
            "system.qs.icon.record.on",
            "system.qs.icon.record.off",
            "system.qs.icon.flashlight.on",
            "system.qs.icon.flashlight.off",
            "system.qs.icon.caption.on",
            "system.qs.icon.caption.off",
            "system.qs.icon.rotation.on",
            "system.qs.icon.rotation.off",
            "system.qs.tile.on",
            "system.qs.tile.off",
            "system.qs.tile.airplane",
            "system.qs.brightness.background.zero",
            "system.qs.brightness.icon.zero",
            "system.qs.brightness.icon.small",
            "system.qs.brightness.mark.zero",
            "system.qs.brightness.background",
            "system.qs.brightness.icon",
            "system.qs.brightness.mark.off",
            "system.qs.brightness.mark.on",
            "system.qs.settings")
        val artwork = mutableMapOf<String, Drawable.ConstantState>()
        for (key in keys) artwork[key] = manager.getDrawable(key)?.constantState ?: return null
        if (manager.getFont("font.ui.regular", 400) == null) return null
        val active = manager.getColor("system.qs.color.active", 0)
        val airplane = manager.getColor("system.qs.color.airplane", 0)
        val inactive = manager.getColor("system.qs.color.inactive", 0)
        if (active == 0 || airplane == 0 || inactive == 0) return null
        return QsStyle(Design.scale(context), artwork.toMap(), Fonts.typeface(context, 400),
            active, airplane, inactive)
    }

    override fun dump(pw: PrintWriter, args: Array<out String>) {
        pw.println("libraries=" + SmartiscanLibraries.present + " active=" + active + " retries=" + retries)
        pw.println("batteryStatus=" + StyleCache.batteryStatus.value)
        val s = StyleCache.state.value
        ShadePagesHost.dump(pw)
        QsTilesBridge.dump(pw)
        pw.println("user=" + s.userId + " enabled=" + s.enabled + " theme=" + s.themeId)
        pw.println("generation=" + s.generation + " batteryKeys=" + s.battery.size +
            " shadeReady=" + (s.shade != null) + " toastReady=" + (s.toast != null) + " statusIcons=" + s.statusIcons.size)
        pw.println("qsReady=" + (s.qs != null) + " qsLayout=" + s.qsLayout.joinToString("|"))
        pw.println("clockTextPx=" + s.clockTextPx + " clockWeight=" + s.statusFont?.weight +
            " statusBarHeightPx=" + s.statusBarHeightPx + " contentEndPx=" + s.statusBarContentEndPx)
    }
}

private const val MAX_RETRIES = 8

/** Written by our desktop (SmartiscanLauncher StatusBarColor): "<package>:#AARRGGBB", empty = none. */
private const val HOME_COLOR_KEY = "smartiscan_statusbar_home_color"

private fun parseHomeColor(value: String?): Pair<String, Int>? {
    val i = value?.lastIndexOf(':') ?: return null
    if (i <= 0) return null
    val color = try { android.graphics.Color.parseColor(value.substring(i + 1)) } catch (e: IllegalArgumentException) { return null }
    return value.substring(0, i) to color
}

/**
 * org.smartiscan.sdk and org.smartiscan.ui are optional shared libraries of SystemUI (Android.bp
 * optional_uses_libs): without them SystemUI still starts, and every Smartiscan entry stays native because the
 * cache is never enabled. Checked once; only this object touches the classes by name.
 */
object SmartiscanLibraries {
    val present: Boolean by lazy {
        try {
            Class.forName("org.smartiscan.sdk.theme.ThemeManager")
            Class.forName("org.smartiscan.ui.Design")
            true
        } catch (e: Throwable) {
            android.util.Log.w("SmartiscanStyles", "shared libraries missing, native SystemUI: " + e)
            false
        }
    }
}
