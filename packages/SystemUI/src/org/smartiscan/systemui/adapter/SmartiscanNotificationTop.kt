package org.smartiscan.systemui.adapter

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.provider.Settings
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.statusbar.notification.collection.PipelineEntry
import com.android.systemui.statusbar.notification.collection.listbuilder.pluggable.NotifComparator
import javax.inject.Inject

/**
 * P2.3 stage 2c: "pin to the top of the notification centre" per app (MmsSmartisan-19/S04; A11 `OP_NOTIFY_TOP`
 * and `BaseStatusBar` queue-top sorting). The packages come from `Settings.Secure smartiscan_notification_top_pkgs`
 * (comma separated), plus org.smartiscan.mms while the messaging app's own switch `smartiscan_mms_notification_top`
 * is 1. [comparator] is a global NotifComparator (NotifPipeline.setComparators), so pinned notifications go first
 * inside whatever section A16 puts them in; the section rules are untouched. The settings are cached in the
 * process (ContentObserver, main thread); the comparator only reads the volatile set. smartiscan_systemui=0 empties it.
 */
@SysUISingleton
class SmartiscanNotificationTop @Inject constructor(private val context: Context) {
    @Volatile private var pinned: Set<String> = emptySet()

    val comparator = object : NotifComparator("SmartiscanTop") {
        override fun compare(o1: PipelineEntry, o2: PipelineEntry): Int {
            val set = pinned
            if (set.isEmpty()) return 0
            return rank(set, o2) - rank(set, o1) // pinned (1) before others (0)
        }
    }

    private fun rank(set: Set<String>, e: PipelineEntry): Int {
        val pkg = e.asListEntry()?.representativeEntry?.sbn?.packageName ?: return 0
        return if (pkg in set) 1 else 0
    }

    init {
        val main = Handler(Looper.getMainLooper())
        val observer = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) { load(); comparator.invalidateList("smartiscan top pkgs changed") }
        }
        for (k in arrayOf(KEY_PKGS, KEY_MMS, KEY_SYSTEMUI)) {
            context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(k), false, observer, UserHandle.USER_ALL)
        }
        load()
    }

    private fun load() {
        val cr = context.contentResolver
        if (Settings.Secure.getInt(cr, KEY_SYSTEMUI, 1) == 0) { pinned = emptySet(); return }
        val s = HashSet<String>()
        Settings.Secure.getString(cr, KEY_PKGS)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() && it.length < 256 }
            ?.take(64)?.let { s.addAll(it) }
        if (Settings.Secure.getInt(cr, KEY_MMS, 0) == 1) s.add("org.smartiscan.mms")
        pinned = s
    }

    companion object {
        const val KEY_PKGS = "smartiscan_notification_top_pkgs"
        const val KEY_MMS = "smartiscan_mms_notification_top"
        const val KEY_SYSTEMUI = "smartiscan_systemui"
    }
}
