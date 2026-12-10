package org.smartiscan.systemui.adapter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.provider.Settings
import android.text.format.DateFormat
import com.android.systemui.settings.UserTracker
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.smartiscan.systemui.ShadeHeaderText

/** The shade never formats time or reads the 12/24-hour setting during rendering or opening. */
class ShadeClock(
    private val context: Context,
    private val userTracker: UserTracker,
    private val worker: Executor,
    private val main: Executor,
) {
    private val generation = AtomicLong()
    private var resolver: android.content.ContentResolver? = null // worker only
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { refresh() }
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { refresh() }
    }

    fun start() {
        context.registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_LOCALE_CHANGED)
        }, Context.RECEIVER_EXPORTED)
        refresh()
    }

    /** Switch off (StyleRuntime, worker): no more time broadcasts or setting reads. */
    fun stop() {
        generation.incrementAndGet()
        try { context.unregisterReceiver(receiver) } catch (e: IllegalArgumentException) { }
        resolver?.unregisterContentObserver(observer)
        resolver = null
    }

    fun refresh() {
        val ticket = generation.incrementAndGet()
        worker.execute {
            val user = userTracker.userId
            val userContext = userTracker.userContext
            val nextResolver = userContext.contentResolver
            if (resolver !== nextResolver) {
                resolver?.unregisterContentObserver(observer)
                resolver = nextResolver
                nextResolver.registerContentObserver(
                    Settings.System.getUriFor(Settings.System.TIME_12_24), false, observer)
            }
            val locale = context.resources.configuration.locales[0]
            val is24 = DateFormat.is24HourFormat(userContext)
            val now = Calendar.getInstance()
            val clockPattern = if (is24) "k:mm" else "h:mm"
            val text = ShadeHeaderText(
                SimpleDateFormat(clockPattern, locale).format(now.time),
                SimpleDateFormat("EEE", locale).format(now.time),
                SimpleDateFormat(if (locale.language == "zh") "M.dd" else "MMM.d", locale).format(now.time),
                if (is24) null else SimpleDateFormat("a", locale).format(now.time),
            )
            main.execute {
                if (ticket == generation.get() && user == userTracker.userId)
                    ShadeClockCache.mutable.value = text
            }
        }
    }
}

object ShadeClockCache {
    internal val mutable = MutableStateFlow(ShadeHeaderText("", "", "", null))
    val state = mutable.asStateFlow()
}
