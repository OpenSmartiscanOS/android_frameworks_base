package org.smartiscan.systemui.adapter

import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.DateFormat
import android.util.Log
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.settings.UserTracker
import java.io.PrintWriter
import java.util.Calendar
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.smartiscan.sdk.theme.ThemeManager
import org.smartiscan.systemui.KeyguardStyle
import org.smartiscan.systemui.KeyguardText
import org.smartiscan.systemui.R
import org.smartiscan.ui.Design
import org.smartiscan.ui.Fonts

/** Published on the main thread; keyguard views read only this. */
data class KeyguardSnapshot(
    val userId: Int = -1,
    /** smartiscan_keyguard on and every main page asset present: the Smartiscan blueprint applies. */
    val style: KeyguardStyle? = null,
    val text: KeyguardText? = null,
    val wallpaper: Bitmap? = null,
    /** A11 BitmapGaussianBlur theme 1 for the clock strip (dark text). */
    val lightWallpaper: Boolean = false,
    /** A11 BlurView levels of [wallpaper] (1/8 thumbnail, StackBlur radius 1..25). */
    val blur: org.smartiscan.systemui.KeyguardBlurLevels? = null,
    /** A11 unlock page art (keypad, dots); null keeps the native unlock pages. */
    val security: org.smartiscan.systemui.KeyguardSecurityStyle? = null,
) {
    val active: Boolean get() = style != null
}

object KeyguardCache {
    internal val mutable = MutableStateFlow(KeyguardSnapshot())
    val state = mutable.asStateFlow()
}

/**
 * P1.4 keyguard runtime. Settings, theme, wallpaper decode and date formatting run on the worker; the
 * keyguard draw and touch paths only read [KeyguardCache].
 */
@SysUISingleton
class KeyguardRuntime @Inject constructor(
    private val context: Context,
    private val userTracker: UserTracker,
    @Main private val main: Executor,
) : CoreStartable {
    private val worker = Executors.newSingleThreadExecutor { job ->
        Thread(job, "SmartiscanKeyguard").apply { isDaemon = true }
    }
    private val request = AtomicLong()
    private var resolver: android.content.ContentResolver? = null // worker only
    private var active = false // worker only
    private var started = false
    private var style: KeyguardStyle? = null // worker only
    private var security: org.smartiscan.systemui.KeyguardSecurityStyle? = null // worker only
    private var wallpaper: Bitmap? = null // worker only
    private var light = false // worker only
    private var blur: org.smartiscan.systemui.KeyguardBlurLevels? = null // worker only
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { reload() }
    }
    private val timeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { worker.execute { publishText() } }
    }
    private val themeListener by lazy { ThemeManager.ThemeListener { reload() } }
    private val wallpaperListener = WallpaperManager.OnColorsChangedListener { _, which ->
        if (which and (WallpaperManager.FLAG_LOCK or WallpaperManager.FLAG_SYSTEM) != 0) {
            worker.execute { if (active) { loadWallpaper(); publish() } }
        }
    }
    private val userCallback = object : UserTracker.Callback {
        override fun onUserChanging(newUser: Int, userContext: Context) {
            request.incrementAndGet()
            KeyguardCache.mutable.value = KeyguardSnapshot()
        }
        override fun onUserChanged(newUser: Int, userContext: Context) { reload() }
    }

    override fun start() {
        if (started || !SmartiscanLibraries.present) return
        started = true
        userTracker.addCallback(userCallback, main)
        reload()
    }

    private fun reload() {
        val ticket = request.incrementAndGet()
        worker.execute {
            if (ticket != request.get()) return@execute
            val userResolver = userTracker.userContext.contentResolver
            if (resolver !== userResolver) {
                resolver?.unregisterContentObserver(observer)
                resolver = userResolver
                userResolver.registerContentObserver(Settings.Secure.getUriFor(SWITCH), false, observer)
            }
            // default on; 0 = native A16 lockscreen
            val enabled = Settings.Secure.getInt(userResolver, SWITCH, 1) == 1
            if (!enabled) {
                deactivate()
                publish()
                return@execute
            }
            activate()
            style = loadStyle()
            security = loadSecurity()
            loadWallpaper()
            publish()
        }
    }

    private fun activate() {
        if (active) return
        active = true
        context.registerReceiver(timeReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_LOCALE_CHANGED)
        }, Context.RECEIVER_EXPORTED)
        ThemeManager.from(context).addListener(worker, themeListener)
        WallpaperManager.getInstance(context).addOnColorsChangedListener(wallpaperListener,
            Handler(Looper.getMainLooper()))
    }

    private fun deactivate() {
        if (!active) return
        active = false
        context.unregisterReceiver(timeReceiver)
        ThemeManager.from(context).removeListener(themeListener)
        WallpaperManager.getInstance(context).removeOnColorsChangedListener(wallpaperListener)
        style = null
        security = null
        wallpaper = null
        blur = null
    }

    private fun loadStyle(): KeyguardStyle? {
        val manager = ThemeManager.from(context)
        if (manager.current == null) return null
        val art = mutableMapOf<String, Drawable.ConstantState>()
        for (k in listOf("goto_widget", "goto_widget_dark", "goto_camera", "goto_camera_dark")) {
            val key = "keyguard.main.$k"
            art[key] = manager.getDrawable(key)?.constantState ?: return null
        }
        // Optional: the camera page is black without it; no pill art keeps a plain pill.
        for (key in listOf("keyguard.camera.splash", "keyguard.reboot_hint.bg", "keyguard.reboot_hint.bg_multi")) {
            manager.getDrawable(key)?.constantState?.let { art[key] = it }
        }
        // Stage 4 widget page; missing art leaves the element empty.
        for (key in WIDGET_KEYS) manager.getDrawable(key)?.constantState?.let { art[key] = it }
        val regular = if (manager.getFont("font.ui.regular", Fonts.WEIGHT_REGULAR) != null)
            Fonts.typeface(context, Fonts.WEIGHT_REGULAR) else Typeface.DEFAULT
        val bold = if (manager.getFont("font.ui.bold", Fonts.WEIGHT_BOLD) != null)
            Fonts.typeface(context, Fonts.WEIGHT_BOLD) else Typeface.DEFAULT_BOLD
        return KeyguardStyle(Design.scale(context), art.toMap(), regular, bold)
    }

    /** A11 easy password page art; all keys are needed, else the native PIN page stays. */
    private fun loadSecurity(): org.smartiscan.systemui.KeyguardSecurityStyle? {
        val manager = ThemeManager.from(context)
        if (manager.current == null) return null
        val art = mutableMapOf<String, Drawable.ConstantState>()
        val keys = (0..9).map { "keyguard.keypad.$it" } + listOf("keyguard.keypad.delete", "keyguard.keypad.blank",
            "keyguard.pin.dot_empty", "keyguard.pin.dot_full", "keyguard.pin.dot_error")
        for (key in keys) art[key] = manager.getDrawable(key)?.constantState ?: return null
        // Optional: without them the native pattern page stays.
        for (key in listOf("keyguard.pattern.bg", "keyguard.pattern.dot_on", "keyguard.pattern.dot_wrong",
                "keyguard.input.bg", "keyguard.sim.confirm", "keyguard.sim.dot", "keyguard.sim.dot_error")) {
            manager.getDrawable(key)?.constantState?.let { art[key] = it }
        }
        val regular = if (manager.getFont("font.ui.regular", Fonts.WEIGHT_REGULAR) != null)
            Fonts.typeface(context, Fonts.WEIGHT_REGULAR) else Typeface.DEFAULT
        val bold = if (manager.getFont("font.ui.bold", Fonts.WEIGHT_BOLD) != null)
            Fonts.typeface(context, Fonts.WEIGHT_BOLD) else Typeface.DEFAULT_BOLD
        return org.smartiscan.systemui.KeyguardSecurityStyle(Design.scale(context), art.toMap(), bold, regular)
    }

    /**
     * Lock wallpaper (system wallpaper when none is set for the lock screen), decoded near screen size. A live
     * wallpaper has no file: nothing is drawn and the native wallpaper shows through.
     */
    private fun loadWallpaper() {
        wallpaper = null
        light = false
        blur = null
        val wm = WallpaperManager.getInstance(userTracker.userContext)
        val dm = context.resources.displayMetrics
        val target = maxOf(dm.widthPixels, dm.heightPixels)
        val fd = try {
            wm.getWallpaperFile(WallpaperManager.FLAG_LOCK) ?: wm.getWallpaperFile(WallpaperManager.FLAG_SYSTEM)
        } catch (e: RuntimeException) {
            Log.w(TAG, "wallpaper file: $e"); null
        }
        if (fd != null) {
            fd.use {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFileDescriptor(it.fileDescriptor, null, bounds)
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= target) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                wallpaper = try {
                    BitmapFactory.decodeFileDescriptor(it.fileDescriptor, null, opts)
                } catch (e: OutOfMemoryError) {
                    Log.w(TAG, "wallpaper decode: $e"); null
                }
            }
        } else if (wm.wallpaperInfo == null) {
            // Static built-in fallback wallpaper (no custom file yet): draw built-in drawable so A11 blur works.
            wallpaper = try {
                val d = wm.getBuiltInDrawable(dm.widthPixels, dm.heightPixels, true, 0.5f, 0.5f, WallpaperManager.FLAG_SYSTEM)
                    ?: wm.getDrawable(WallpaperManager.FLAG_SYSTEM)
                if (d != null) {
                    val bw = d.intrinsicWidth.takeIf { it > 0 } ?: dm.widthPixels
                    val bh = d.intrinsicHeight.takeIf { it > 0 } ?: dm.heightPixels
                    val scale = minOf(1f, target.toFloat() / maxOf(bw, bh).coerceAtLeast(1))
                    val w = (bw * scale).roundToInt().coerceAtLeast(1)
                    val h = (bh * scale).roundToInt().coerceAtLeast(1)
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                        val c = Canvas(bmp)
                        d.setBounds(0, 0, w, h)
                        d.draw(c)
                    }
                } else null
            } catch (e: Throwable) {
                Log.w(TAG, "built-in wallpaper fallback: $e"); null
            }
        }
        if (wallpaper == null) return
        light = wallpaper?.let { isLightClockStrip(it) } ?: false
        blur = wallpaper?.let {
            org.smartiscan.systemui.KeyguardBlurLevels.build(it, dm.widthPixels, dm.heightPixels)
        }
    }

    /**
     * A11 BitmapGaussianBlur.getWallpaperTheme over the clock strip (screen bottom - 129 .. - 39 px design,
     * centre-cropped), scaled to width/10 x 20: mean 0.21R + 0.72G + 0.07B >= 192 is light.
     * TODO(P1.4 8.1): A11 may compute an empty strip (integer division) and always report dark; verify.
     */
    private fun isLightClockStrip(b: Bitmap): Boolean {
        val dm = context.resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        if (w <= 0 || h <= 0) return false
        val scale = maxOf(w.toFloat() / b.width, h.toFloat() / b.height)
        val left = (b.width - w / scale) / 2
        val top = (b.height - h / scale) / 2
        val s = Design.scale(context)
        val y0 = top + (h - 129f * s) / scale
        val y1 = top + (h - 39f * s) / scale
        val small = Bitmap.createBitmap(maxOf(1, w / 10), 20, Bitmap.Config.ARGB_8888)
        Canvas(small).drawBitmap(b, Rect(left.roundToInt(), y0.roundToInt(),
            (left + w / scale).roundToInt(), y1.roundToInt()), Rect(0, 0, small.width, small.height), null)
        var sum = 0.0
        val px = IntArray(small.width * small.height)
        small.getPixels(px, 0, small.width, 0, 0, small.width, small.height)
        for (c in px) sum += 0.21 * ((c shr 16) and 255) + 0.72 * ((c shr 8) and 255) + 0.07 * (c and 255)
        small.recycle()
        return sum / px.size >= 192
    }

    /** A11 KeyguardUtils.getDateString / KeyguardHostView.updateTimeDate. Worker only. */
    private fun formatText(): KeyguardText {
        val userContext = userTracker.userContext
        val res = context.resources
        val now = Calendar.getInstance()
        val is24 = DateFormat.is24HourFormat(userContext)
        val time = DateFormat.format(if (is24) "kk:mm" else "hh:mm", now).toString()
        val amPm = if (is24) null else res.getString(
            if (now.get(Calendar.AM_PM) == Calendar.AM) R.string.smartiscan_kg_am else R.string.smartiscan_kg_pm)
        val weekDay = DateFormat.format("E", now).toString()
        val month = now.get(Calendar.MONTH) + 1
        val monthText = res.getStringArray(R.array.smartiscan_kg_months)[month - 1]
        val day = now.get(Calendar.DAY_OF_MONTH)
        // Numeric month strings (zh) pad the day to two digits: 12.06.
        val dayText = if (day < 10 && monthText.toIntOrNull() == month) "0$day" else "$day"
        val date = monthText + res.getString(R.string.smartiscan_kg_date_space) + dayText +
            res.getString(R.string.smartiscan_kg_day_symbol)
        return KeyguardText(time, amPm, weekDay, date)
    }

    private fun publishText() {
        if (!active) return
        val text = formatText()
        val ticket = request.get()
        main.execute {
            if (ticket == request.get() && KeyguardCache.mutable.value.active)
                KeyguardCache.mutable.value = KeyguardCache.mutable.value.copy(text = text)
        }
    }

    private fun publish() {
        val userId = userTracker.userId
        val snapshot = if (active && style != null)
            KeyguardSnapshot(userId, style, formatText(), wallpaper, light, blur, security)
        else KeyguardSnapshot(userId)
        val ticket = request.get()
        main.execute {
            if (ticket == request.get() && userId == userTracker.userId) KeyguardCache.mutable.value = snapshot
        }
    }

    override fun dump(pw: PrintWriter, args: Array<out String>) {
        val s = KeyguardCache.state.value
        pw.println("keyguard active=" + s.active + " user=" + s.userId + " text=" + s.text +
            " wallpaper=" + s.wallpaper?.let { "${it.width}x${it.height}" } + " light=" + s.lightWallpaper)
    }

    companion object {
        const val SWITCH = "smartiscan_keyguard"
        private val WIDGET_KEYS = listOf("keyguard.widget.unlock_handle", "keyguard.widget.unlock_handle_dark",
            "keyguard.weather.aqi_bg", "keyguard.music.prev", "keyguard.music.next", "keyguard.music.play",
            "keyguard.music.pause", "keyguard.music.album_play", "keyguard.music.album_pause",
            "keyguard.music.default_cover", "keyguard.music.fallback_cover.kgou", "keyguard.music.app_icon",
            "keyguard.torch.on", "keyguard.torch.off") +
            listOf("kgou", "kwo", "liz", "qingt", "qq", "wyy", "xiam", "xmly", "spotify").map { "keyguard.music.app_icon.$it" }
        private const val TAG = "SmartiscanKeyguard"
    }
}
