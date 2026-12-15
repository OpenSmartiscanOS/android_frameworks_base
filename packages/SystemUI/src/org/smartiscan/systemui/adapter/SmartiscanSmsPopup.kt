package org.smartiscan.systemui.adapter

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.util.Log
import android.view.WindowManager
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.plugins.statusbar.StatusBarStateController
import com.android.systemui.statusbar.StatusBarState
import com.android.systemui.statusbar.notification.collection.NotifPipeline
import com.android.systemui.statusbar.notification.collection.NotificationEntry
import com.android.systemui.statusbar.notification.collection.notifcollection.NotifCollectionListener
import javax.inject.Inject
import org.smartiscan.systemui.R
import org.smartiscan.systemui.SmsPopupView

/**
 * P2.3 stage 2c: the A11 lock screen new-message pop-up (SmartisanSystemUI `PopUpStatusBar`, spec
 * docs/rebuild/mms-p23-spec-a-app.md 9.3).
 *
 * Driven by the new-message notification of org.smartiscan.mms (channel sms_new, `Notifier.update`): a new
 * message is a notification whose `when` is newer than the last one shown, posted within the last [FRESH_MS]
 * (so old notifications re-added after a SystemUI restart do not pop up). While the keyguard is showing, the
 * pop-up is drawn in its own window (TYPE_VOLUME_OVERLAY, like A11) and the screen is woken. Unlocked, the
 * messaging app draws its own PopupActivity, so nothing is done here.
 *
 * The buttons send the PendingIntents of the notification actions (order set by Notifier: reply with RemoteInput,
 * mark read, copy the verification code when there is one); the call button dials the SMS_ADDRESS extra through
 * ActivityStarter (asks for the unlock). The notification stays in the shade (A11 hid it, see the stage report).
 * It closes on the X, a tap outside, the timeout, unlocking, screen off, or when the notification is gone.
 *
 * Switches: smartiscan_systemui (card style loaded), Settings.Secure smartiscan_mms_popup_mode (0 off, 1 on,
 * 2 lock screen only; 1 and 2 both pop up on the lock screen). No IPC outside the user's events.
 */
@SysUISingleton
class SmartiscanSmsPopup @Inject constructor(
    private val context: Context,
    private val pipeline: NotifPipeline,
    private val statusBarState: StatusBarStateController,
    private val activityStarter: ActivityStarter,
) : CoreStartable {
    private val main = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(WindowManager::class.java)!!
    private val power = context.getSystemService(PowerManager::class.java)!!

    private var view: SmsPopupView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var key: String? = null
    private var lastWhen = 0L
    private val timeout = Runnable { hide(animate = true) }

    override fun start() {
        pipeline.addCollectionListener(object : NotifCollectionListener {
            override fun onEntryAdded(entry: NotificationEntry) = onPosted(entry)
            override fun onEntryUpdated(entry: NotificationEntry) = onPosted(entry)
            override fun onEntryRemoved(entry: NotificationEntry, reason: Int) {
                if (entry.key == key) hide(animate = true)
            }
        })
        statusBarState.addCallback(object : StatusBarStateController.StateListener {
            override fun onStateChanged(newState: Int) {
                if (newState == StatusBarState.SHADE) hide(animate = true)
            }
        })
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { hide(animate = false) }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_EXPORTED)
    }

    private fun secureInt(k: String, def: Int) = Settings.Secure.getInt(context.contentResolver, k, def)

    private fun onPosted(entry: NotificationEntry) {
        val sbn = entry.sbn
        if (sbn.packageName != MMS) return
        val n = sbn.notification
        if (n.channelId != CHANNEL_NEW) return
        if (key == entry.key && view != null) { // the shown message list changed (another message, or read elsewhere)
            if (n.`when` >= lastWhen) { lastWhen = n.`when`; bind(entry) }
            return
        }
        // a new message: newer than the last shown one and freshly posted
        if (n.`when` <= lastWhen) return
        if (System.currentTimeMillis() - sbn.postTime > FRESH_MS) { lastWhen = maxOf(lastWhen, n.`when`); return }
        lastWhen = n.`when`
        if (secureInt(KEY_SYSTEMUI, 1) == 0 || secureInt(KEY_MODE, 1) == 0) return
        if (secureInt("device_provisioned", 1) == 0 || view != null) return
        if (statusBarState.state == StatusBarState.SHADE) return // unlocked: the messaging app's PopupActivity
        val style = StyleCache.state.value.let { if (it.enabled) it.notification else null } ?: return
        show(entry, style)
    }

    private fun show(entry: NotificationEntry, style: org.smartiscan.systemui.NotificationStyle) {
        val v = SmsPopupView(context, style.scale, style.textFont)
        v.onClose = { hide(animate = true) }
        v.onSend = { text -> sendReply(text) }
        v.onFocusRequest = { focus -> setFocusable(focus) }
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_VOLUME_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply {
            title = WINDOW_TITLE
            windowAnimations = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            privateFlags = privateFlags or WindowManager.LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS
        }
        try {
            wm.addView(v, p)
        } catch (ex: Exception) {
            Log.w(TAG, "addView: $ex")
            return
        }
        view = v; lp = p; key = entry.key
        bind(entry)
        if (!power.isInteractive) {
            power.wakeUp(SystemClock.uptimeMillis(), PowerManager.WAKE_REASON_APPLICATION, "smartiscan sms popup")
        }
        v.post { v.enter() }
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, TIMEOUT_MS)
    }

    private fun bind(entry: NotificationEntry) {
        val v = view ?: return
        val n = entry.sbn.notification
        val e = n.extras
        val title = e.getCharSequence(Notification.EXTRA_TITLE_BIG) ?: e.getCharSequence(Notification.EXTRA_TITLE)
        val pages = pagesOf(e)
        if (pages.isEmpty()) { hide(animate = true); return }
        val acts = n.actions.orEmpty()
        val reply = acts.firstOrNull { !it.remoteInputs.isNullOrEmpty() }
        val others = acts.filter { it.remoteInputs.isNullOrEmpty() && it.actionIntent != null }
        val list = ArrayList<SmsPopupView.Action>()
        others.getOrNull(0)?.let { a -> list += SmsPopupView.Action(SmsPopupView.KIND_READ, a.title) { send(a.actionIntent); hide(animate = true) } }
        others.getOrNull(1)?.let { a -> list += SmsPopupView.Action(SmsPopupView.KIND_COPY, a.title) { send(a.actionIntent); hide(animate = true) } }
        val address = e.getString(EXTRA_ADDRESS)
        if (!address.isNullOrEmpty()) {
            list += SmsPopupView.Action(SmsPopupView.KIND_CALL, context.getString(R.string.smartiscan_popup_call)) {
                val dial = Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", address, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                activityStarter.startActivity(dial, true)
                hide(animate = true)
            }
        }
        if (list.isEmpty()) { // several threads: no actions on the notification, offer to open it
            n.contentIntent?.let { ci ->
                list += SmsPopupView.Action(SmsPopupView.KIND_OPEN, context.getString(R.string.smartiscan_popup_open)) {
                    activityStarter.startPendingIntentDismissingKeyguard(ci)
                    hide(animate = true)
                }
            }
        }
        val replyAction = reply?.let { SmsPopupView.Action(SmsPopupView.KIND_REPLY, it.title) { } }
        v.bind(title, pages, list, replyAction, context.getString(R.string.smartiscan_popup_pull_down),
            context.getString(R.string.smartiscan_popup_send), context.getString(R.string.smartiscan_popup_reply_hint),
            context.getString(R.string.smartiscan_popup_close))
        replyTarget = reply
    }

    private var replyTarget: Notification.Action? = null

    /** Messages newest first: BigText lines (several unread of one thread), inbox lines, or the text. Spans (bold code) are kept. */
    private fun pagesOf(e: android.os.Bundle): List<CharSequence> {
        val big = e.getCharSequence(Notification.EXTRA_BIG_TEXT)
        val lines = e.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        val out = ArrayList<CharSequence>()
        if (!big.isNullOrEmpty()) {
            var start = 0
            for (i in 0..big.length) if (i == big.length || big[i] == '\n') {
                if (i > start) out += big.subSequence(start, i)
                start = i + 1
            }
        } else if (!lines.isNullOrEmpty()) {
            out += lines.take(MAX_PAGES)
        } else {
            e.getCharSequence(Notification.EXTRA_TEXT)?.let { if (it.isNotEmpty()) out += it }
        }
        return out.take(MAX_PAGES).map { SpannableStringBuilder(it) }
    }

    private fun send(pi: PendingIntent?) {
        try { pi?.send() } catch (ex: PendingIntent.CanceledException) { Log.w(TAG, "send: $ex") }
    }

    private fun sendReply(text: String) {
        val a = replyTarget ?: return
        val ri = a.remoteInputs?.firstOrNull() ?: return
        val fill = Intent()
        val b = android.os.Bundle().apply { putCharSequence(ri.resultKey, text) }
        RemoteInput.addResultsToIntent(arrayOf(ri), fill, b)
        RemoteInput.setResultsSource(fill, RemoteInput.SOURCE_FREE_FORM_INPUT)
        try { a.actionIntent.send(context, 0, fill) } catch (ex: PendingIntent.CanceledException) { Log.w(TAG, "reply: $ex") }
        hide(animate = true)
    }

    private fun setFocusable(focus: Boolean) {
        val v = view ?: return
        val p = lp ?: return
        p.flags = if (focus) p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            else p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        try { wm.updateViewLayout(v, p) } catch (ex: Exception) { Log.w(TAG, "updateViewLayout: $ex") }
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, TIMEOUT_MS) // typing keeps it open: restart the timeout
    }

    private fun hide(animate: Boolean) {
        val v = view ?: return
        view = null; lp = null; key = null; replyTarget = null
        main.removeCallbacks(timeout)
        val done: () -> Unit = { try { wm.removeViewImmediate(v) } catch (ex: Exception) { Log.w(TAG, "removeView: $ex") }; Unit }
        if (animate && v.isAttachedToWindow) v.exit(done) else done()
    }

    companion object {
        private const val TAG = "SmartiscanSmsPopup"
        private const val WINDOW_TITLE = "SmartiscanSmsPopup"
        const val MMS = "org.smartiscan.mms"
        const val CHANNEL_NEW = "sms_new"
        const val EXTRA_ADDRESS = "org.smartiscan.extra.SMS_ADDRESS"
        const val KEY_MODE = "smartiscan_mms_popup_mode"
        const val KEY_SYSTEMUI = "smartiscan_systemui"
        private const val FRESH_MS = 15_000L
        private const val TIMEOUT_MS = 30_000L
        private const val MAX_PAGES = 8
    }
}
