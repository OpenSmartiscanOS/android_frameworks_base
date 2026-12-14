package org.smartiscan.systemui.adapter

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.database.ContentObserver
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.plugins.statusbar.StatusBarStateController
import com.android.systemui.statusbar.StatusBarState
import com.android.systemui.statusbar.notification.collection.NotifPipeline
import com.android.systemui.statusbar.notification.collection.NotificationEntry
import com.android.systemui.statusbar.notification.collection.notifcollection.NotifCollectionListener
import com.android.systemui.statusbar.notification.headsup.HeadsUpManager
import com.android.systemui.statusbar.notification.headsup.OnHeadsUpChangedListener
import java.util.concurrent.Executors
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import org.smartiscan.systemui.CallBannerView
import org.smartiscan.systemui.R

/**
 * P2.1 stage 2c: the A11 incoming call banner (InCallUISmartisan-17/-29; spec dialer-p21-spec-b-incall.md 3.2).
 *
 * The dialer posts a CallStyle incoming-call notification with a full screen intent. A16 already turns that into
 * a sticky heads-up (a full screen intent keeps it pinned until it is removed or dragged away), so the native
 * HeadsUpManager keeps owning the lifecycle. While such a heads-up is on, [CallBannerView] is drawn in its own
 * window over the status bar and the (underneath, unseen) native heads-up row; the buttons send the answer and
 * decline PendingIntents of the notification, a drag up removes the heads-up (the call keeps ringing and the
 * notification stays in the shade, A11 action_incallui_heads_up_unpinned).
 *
 * Switches: smartiscan_systemui (card style loaded), Settings.Secure smartiscan_incall_banner (default 1).
 * Either off leaves the native heads-up. Not shown on the keyguard (the full screen call page takes over there).
 */
@SysUISingleton
class SmartiscanCallBanner @Inject constructor(
    private val context: Context,
    private val headsUp: HeadsUpManager,
    private val pipeline: NotifPipeline,
    private val statusBarState: StatusBarStateController,
) : CoreStartable, OnHeadsUpChangedListener {
    private val main = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(WindowManager::class.java)!!
    private val loader = Executors.newSingleThreadExecutor()

    private var view: CallBannerView? = null
    private var key: String? = null
    private var dismissing = false

    override fun start() {
        headsUp.addListener(this)
        pipeline.addCollectionListener(object : NotifCollectionListener {
            override fun onEntryUpdated(entry: NotificationEntry) {
                if (entry.key == key) bind(entry)
            }
            override fun onEntryRemoved(entry: NotificationEntry, reason: Int) {
                if (entry.key == key) hide(animate = false)
            }
        })
        val observer = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) { SmartiscanCallChip.hidden.value = chipHidden() }
        }
        context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(KEY_HIDE_CHIP), false, observer, UserHandle.USER_ALL)
        context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(KEY_SYSTEMUI), false, observer, UserHandle.USER_ALL)
        SmartiscanCallChip.hidden.value = chipHidden()
    }

    private fun chipHidden() = secureInt(KEY_SYSTEMUI, 1) != 0 && secureInt(KEY_HIDE_CHIP, 1) != 0

    private fun secureInt(k: String, def: Int) = Settings.Secure.getInt(context.contentResolver, k, def)

    override fun onHeadsUpStateChanged(entry: NotificationEntry, isHeadsUp: Boolean) {
        if (!isHeadsUp) {
            if (entry.key == key) hide(animate = !dismissing)
            return
        }
        if (!isIncomingCall(entry) || view != null) return
        if (secureInt(KEY_BANNER, 1) == 0 || statusBarState.state != StatusBarState.SHADE) return
        val style = StyleCache.state.value.let { if (it.enabled) it.notification else null } ?: return
        show(entry, style)
    }

    private fun show(entry: NotificationEntry, style: org.smartiscan.systemui.NotificationStyle) {
        val v = CallBannerView(context, style.scale, style.textFont)
        val e = entry.key
        v.onAnswer = { send(entry, Notification.EXTRA_ANSWER_INTENT) }
        v.onDecline = { send(entry, Notification.EXTRA_DECLINE_INTENT) }
        // A11 banner: tapping the panel itself does nothing (only the two buttons and the swipe up), so no onOpen
        v.onDismiss = { dismissing = true; remove(e) }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, v.totalHeight,
            WindowManager.LayoutParams.TYPE_VOLUME_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            title = WINDOW_TITLE
            gravity = android.view.Gravity.TOP
            windowAnimations = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            privateFlags = privateFlags or WindowManager.LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS
        }
        try {
            wm.addView(v, lp)
        } catch (ex: Exception) {
            Log.w(TAG, "addView: $ex")
            return
        }
        view = v
        key = e
        dismissing = false
        bind(entry)
        v.post { v.enter() }
    }

    private fun bind(entry: NotificationEntry) {
        val v = view ?: return
        val n = entry.sbn.notification
        val person = n.extras.getParcelable(Notification.EXTRA_CALL_PERSON, android.app.Person::class.java)
        val title = person?.name ?: n.extras.getCharSequence(Notification.EXTRA_TITLE)
        val type = n.extras.getCharSequence(EXTRA_LABEL) ?: context.getString(R.string.smartiscan_call_type_phone)
        val decline = actionIcon(n, Notification.EXTRA_DECLINE_INTENT)
        val answer = actionIcon(n, Notification.EXTRA_ANSWER_INTENT)
        v.bind(title, type, null, decline, answer)
        val icon = n.getLargeIcon() ?: person?.icon ?: return
        val k = entry.key
        loader.execute {
            val d: Drawable? = try { icon.loadDrawable(context) } catch (ex: Exception) { null }
            if (d != null) main.post { if (k == key) view?.bind(title, type, d, decline, answer) }
        }
    }

    private fun actionIcon(n: Notification, extra: String): Drawable? {
        val pi = n.extras.getParcelable(extra, PendingIntent::class.java) ?: return null
        val a = n.actions?.firstOrNull { it.actionIntent == pi } ?: return null
        return try { a.getIcon()?.loadDrawable(context)?.mutate() } catch (ex: Exception) { null }
    }

    private fun send(entry: NotificationEntry, extra: String) {
        val pi = entry.sbn.notification.extras.getParcelable(extra, PendingIntent::class.java) ?: return
        try { pi.send() } catch (ex: PendingIntent.CanceledException) { Log.w(TAG, "send: $ex") }
    }

    private fun remove(k: String) {
        headsUp.removeNotification(k, true, false, "smartiscan call banner")
        // the heads-up may already be gone (or refuse): never leave the window behind
        if (k == key && !headsUp.isHeadsUpEntry(k)) hide(animate = !dismissing)
    }

    private fun hide(animate: Boolean) {
        val v = view ?: return
        view = null
        key = null
        val done: () -> Unit = { try { wm.removeViewImmediate(v) } catch (ex: Exception) { Log.w(TAG, "removeView: $ex") }; Unit }
        if (animate && v.isAttachedToWindow) v.exit(done) else done()
    }

    private fun isIncomingCall(entry: NotificationEntry): Boolean {
        val n = entry.sbn.notification
        return entry.sbn.packageName == DIALER && n.category == Notification.CATEGORY_CALL &&
            n.extras.getInt(Notification.EXTRA_CALL_TYPE, -1) == Notification.CallStyle.CALL_TYPE_INCOMING
    }

    companion object {
        private const val TAG = "SmartiscanCallBanner"
        private const val WINDOW_TITLE = "SmartiscanCallBanner"
        const val DIALER = "org.smartiscan.dialer"
        const val EXTRA_LABEL = "org.smartiscan.dialer.extra.LABEL"
        const val KEY_BANNER = "smartiscan_incall_banner"
        const val KEY_HIDE_CHIP = "smartiscan_hide_call_chip"
        const val KEY_SYSTEMUI = "smartiscan_systemui"
    }
}

/** A11 has no status bar call chip: [hidden] makes OngoingCallInteractor see no call (smartiscan_hide_call_chip). */
object SmartiscanCallChip {
    @JvmField val hidden = MutableStateFlow(false)
}
