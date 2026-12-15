package org.smartiscan.systemui.adapter

import android.service.notification.StatusBarNotification

/**
 * P2.3 stage 2c: how long a heads-up of an org.smartiscan.* app stays (MmsSmartisan-32; A11
 * `NotificationSmt.setNotificationTickStayTime`). The notification extra [EXTRA_STAY_MS] (Long, ms) replaces the
 * A16 auto dismiss time of the heads-up, limited to [MAX_MS]; other packages and a missing or invalid extra keep
 * the A16 value. Called from HeadsUpManagerImpl when the removal time is computed (a few Bundle reads, no IPC).
 */
object SmartiscanHeadsUpStay {
    const val EXTRA_STAY_MS = "org.smartiscan.extra.HEADS_UP_STAY_MS"
    const val MAX_MS = 30_000

    @JvmStatic
    fun stayMs(sbn: StatusBarNotification?, defaultMs: Int): Int {
        if (sbn == null || !StyleCache.state.value.enabled) return defaultMs
        if (!sbn.packageName.startsWith("org.smartiscan.")) return defaultMs
        val v = sbn.notification.extras.getLong(EXTRA_STAY_MS, 0L)
        return if (v > 0L) v.coerceAtMost(MAX_MS.toLong()).toInt() else defaultMs
    }
}
