package org.smartiscan.systemui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.ContentObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import java.util.Locale
import org.smartiscan.sdk.weather.WeatherContract

/**
 * A11 WeatherBatteryHelper data side on [WeatherContract]: one query when the widget page attaches, then a
 * query after each provider change notification (A11 used the weather broadcast). Only a provider from the
 * system image is read. Runs on its own thread; the view gets [KeyguardWeather] on the main thread.
 */
class KeyguardWeatherSource(private val context: Context, private val view: KeyguardWeatherView) {
    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var bg: Handler? = null
    private var observer: ContentObserver? = null
    private var observing = false // bg thread
    /** The provider may be installed or updated later: retry the observer and the query. */
    private val packages = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, intent: android.content.Intent) { load() }
    }

    fun start() {
        if (thread != null) return
        val t = HandlerThread("SmartiscanKgWeather").apply { start() }
        thread = t
        val h = Handler(t.looper)
        bg = h
        val o = object : ContentObserver(h) {
            override fun onChange(selfChange: Boolean) { load() }
        }
        observer = o
        h.post {
            context.registerReceiver(packages, android.content.IntentFilter().apply {
                addAction(android.content.Intent.ACTION_PACKAGE_ADDED)
                addAction(android.content.Intent.ACTION_PACKAGE_REPLACED)
                addAction(android.content.Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            }, null, h, Context.RECEIVER_NOT_EXPORTED)
            load()
        }
    }

    fun stop() {
        val h = bg ?: return
        val t = thread
        val o = observer
        h.post {
            context.unregisterReceiver(packages)
            if (observing) o?.let { context.contentResolver.unregisterContentObserver(it) }
            observing = false
            t?.quitSafely()
        }
        thread = null
        bg = null
        observer = null
    }

    private fun load() {
        val w = query()
        main.post { view.update(w) }
    }

    private fun query(): KeyguardWeather? {
        val provider = context.packageManager.resolveContentProvider(WeatherContract.AUTHORITY, 0) ?: return null
        if (provider.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM == 0) {
            Log.w(TAG, "ignoring weather provider of ${provider.packageName}: not a system app")
            return null
        }
        return try {
            if (!observing) {
                observer?.let { context.contentResolver.registerContentObserver(CURRENT_URI, false, it) }
                observing = true
            }
            context.contentResolver.query(CURRENT_URI, null, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return null
                fun int(col: String) = c.getColumnIndex(col).takeIf { it >= 0 }?.let(c::getInt) ?: 0
                val f = fahrenheit()
                val city = c.getColumnIndex(WeatherContract.COLUMN_CITY).takeIf { it >= 0 }?.let(c::getString)
                KeyguardWeather(int(WeatherContract.COLUMN_WEATHER_CODE),
                    int(if (f) WeatherContract.COLUMN_TEMP_FAHRENHEIT else WeatherContract.COLUMN_TEMP_CELSIUS), f,
                    c.getColumnIndex(WeatherContract.COLUMN_AQI).takeIf { it >= 0 }?.let(c::getInt) ?: -1,
                    city?.take(64))
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "weather query: $e")
            null
        }
    }

    /** A16 regional preference (locale extension mu) instead of the A11 Settings.System temperature_unit. */
    private fun fahrenheit(): Boolean =
        Locale.getDefault(Locale.Category.FORMAT).getUnicodeLocaleType("mu") == "fahrenhe"

    private companion object {
        const val TAG = "SmartiscanKgWeather"
        /** WeatherContract.CURRENT_URI from compile-time constants: no SDK class is needed at run time. */
        val CURRENT_URI: android.net.Uri = android.net.Uri.parse("content://" + WeatherContract.AUTHORITY + "/current")
    }
}
