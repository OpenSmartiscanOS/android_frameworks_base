package org.smartiscan.systemui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import java.util.concurrent.Executor

/**
 * A11 MediaUpdateHelper + media.MediaController for the widget page music card, on public APIs: active media
 * sessions of the whitelisted packages (MediaSessionManager, SystemUI holds MEDIA_CONTENT_CONTROL), playback
 * state, metadata and transport controls. Binder work runs on its own thread; the card gets [KeyguardTrack]
 * snapshots on the main thread.
 */
class KeyguardMusicSource(
    private val context: Context,
    private val card: KeyguardMusicCard,
    private val callbacks: KeyguardWidgetCallbacks,
) : KeyguardMusicControls {
    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var bg: Handler? = null
    private val sessions = context.getSystemService(MediaSessionManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val whitelist = context.resources.getStringArray(R.array.smartiscan_kg_music_packages).toSet()
    private var controller: MediaController? = null // bg thread
    private var track: KeyguardTrack? = null // main thread
    private var inCall = false // main thread (audio mode)

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list -> choose(list) }
    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) { publish() }
        override fun onMetadataChanged(metadata: MediaMetadata?) { publish() }
        override fun onSessionDestroyed() {
            // A11 onSessionDestroyed: track cleared, state paused.
            controller?.unregisterCallback(this)
            controller = null
            main.post { setTrack(null) }
        }
    }
    private val modeListener = AudioManager.OnModeChangedListener { mode -> main.post { inCall = isCallMode(mode) } }

    fun start() {
        if (thread != null) return
        val t = HandlerThread("SmartiscanKgMusic").apply { start() }
        thread = t
        val h = Handler(t.looper)
        bg = h
        val executor = Executor { h.post(it) }
        h.post {
            try {
                sessions?.addOnActiveSessionsChangedListener(sessionsListener, null, h)
                choose(sessions?.getActiveSessions(null) ?: emptyList())
            } catch (e: SecurityException) {
                Log.w(TAG, "media sessions: $e")
            }
            audio?.addOnModeChangedListener(executor, modeListener)
            val mode = audio?.mode ?: AudioManager.MODE_NORMAL
            main.post { inCall = isCallMode(mode) }
        }
    }

    fun stop() {
        val h = bg ?: return
        val t = thread
        h.post {
            sessions?.removeOnActiveSessionsChangedListener(sessionsListener)
            audio?.removeOnModeChangedListener(modeListener)
            controller?.unregisterCallback(controllerCallback)
            controller = null
            t?.quitSafely()
        }
        thread = null
        bg = null
    }

    /** A11: the first whitelisted session playing or buffering, else the last whitelisted one. Bg thread. */
    private fun choose(list: List<MediaController>?) {
        val valid = list.orEmpty().filter { it.packageName in whitelist }
        val pick = valid.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING || it.playbackState?.state == PlaybackState.STATE_BUFFERING
        } ?: valid.lastOrNull()
        if (pick?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(controllerCallback)
            controller = pick
            pick?.registerCallback(controllerCallback, bg!!)
        }
        publish()
    }

    /** Bg thread: snapshot of the current controller, artwork mask colour computed here. */
    private fun publish() {
        val c = controller
        if (c == null) {
            main.post { setTrack(null) }
            return
        }
        val md = c.metadata
        var art: Bitmap? = md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
        var mask = 0
        if (art == null && c.packageName == KUGOU) {
            // A11: Kugou without artwork shows its own background with a fixed mask colour.
            art = (card.kugouFallback() as? android.graphics.drawable.BitmapDrawable)?.bitmap
            if (art != null) mask = 0x3797FE
        }
        if (art != null && mask == 0) mask = primaryColor(art)
        val t = KeyguardTrack(c.packageName, md?.getString(MediaMetadata.METADATA_KEY_TITLE),
            md?.getString(MediaMetadata.METADATA_KEY_ARTIST), art, if (art != null) mask or -0x1000000 else 0,
            c.playbackState?.state ?: PlaybackState.STATE_NONE)
        main.post { setTrack(t) }
    }

    private fun setTrack(t: KeyguardTrack?) {
        // A11 updateMusicTrack: same title and artist without artwork keeps the previous artwork.
        val old = track
        val merged = if (t != null && t.artwork == null && old != null && old.title == t.title && old.artist == t.artist)
            t.copy(artwork = old.artwork, maskColor = old.maskColor) else t
        track = merged
        card.update(merged)
    }

    // --- controls (main thread) ------------------------------------------------------------------------------

    /** A11 MediaController.playpause: refused during a call, "no song" without a session. */
    override fun playPause() {
        if (inCall) { callbacks.showToast(context.getString(R.string.smartiscan_kg_music_in_call)); return }
        val t = track
        if (t == null) { callbacks.showToast(context.getString(R.string.smartiscan_kg_no_track)); return }
        val play = t.state in PAUSED_STATES
        onBg {
            val c = controller ?: return@onBg
            if (c.packageName in MEDIA_KEY_PACKAGES) mediaKey(if (play) KeyEvent.KEYCODE_MEDIA_PLAY else KeyEvent.KEYCODE_MEDIA_PAUSE)
            else if (play) c.transportControls.play() else c.transportControls.pause()
        }
    }

    override fun next() = skip(true)
    override fun previous() = skip(false)

    private fun skip(next: Boolean) {
        if (track == null) { callbacks.showToast(context.getString(R.string.smartiscan_kg_no_track)); return }
        onBg {
            val c = controller ?: return@onBg
            if (c.packageName in MEDIA_KEY_PACKAGES) mediaKey(if (next) KeyEvent.KEYCODE_MEDIA_NEXT else KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            else if (next) c.transportControls.skipToNext() else c.transportControls.skipToPrevious()
        }
    }

    /** A11 launchSmartisanMusicActivity: the session's app, or the default music app without a session. */
    override fun launchApp() {
        val pkg = track?.packageName
        onBg {
            val intent = pkg?.let { context.packageManager.getLaunchIntentForPackage(it) }
                ?: Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            main.post { callbacks.launchDismissingKeyguard(intent) }
        }
    }

    private fun mediaKey(code: Int) {
        val now = SystemClock.uptimeMillis()
        audio?.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        audio?.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
    }

    private fun onBg(job: () -> Unit) { bg?.post(job) }

    companion object {
        private const val TAG = "SmartiscanKgMusic"
        private const val KUGOU = "com.kugou.android"
        /** A11 MediaController.checkPackage: these apps get media keys instead of transport controls. */
        private val MEDIA_KEY_PACKAGES = setOf("com.ximalaya.ting.android", "com.tencent.qqmusic", "cn.kuwo.player")
        private val PAUSED_STATES = setOf(PlaybackState.STATE_NONE, PlaybackState.STATE_STOPPED,
            PlaybackState.STATE_PAUSED, PlaybackState.STATE_ERROR)
        /** A11 Const.PACKAGE_OTHER_MUSIC_LIST -> theme key suffix of ICON_OTHER_MUSIC_LIST. */
        private val ICONS = mapOf(KUGOU to "kgou", "cn.kuwo.player" to "kwo", "com.yibasan.lizhifm" to "liz",
            "fm.qingting.qtradio" to "qingt", "com.tencent.qqmusic" to "qq", "com.netease.cloudmusic" to "wyy",
            "fm.xiami.main" to "xiam", "com.ximalaya.ting.android" to "xmly", "com.spotify.music" to "spotify")

        fun iconAlias(pkg: String?): String? = pkg?.let { ICONS[it] }

        /** Telephony call states other than idle (A11 checks every SIM slot). */
        private fun isCallMode(mode: Int) = mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_CALL_SCREENING || mode == AudioManager.MODE_CALL_REDIRECT

        /**
         * A11 ColorPicker.computePrimaryColor over the whole artwork: average of pixel (1, 0) and pixel
         * (w - 2, h - 1), HSV value minus 0.1.
         */
        fun primaryColor(src: Bitmap): Int {
            val b = if (src.config == Bitmap.Config.HARDWARE) src.copy(Bitmap.Config.ARGB_8888, false) else src
            if (b.width < 2 || b.height < 1) return b.getPixel(0, 0)
            val p1 = b.getPixel(1, 0)
            val p2 = b.getPixel(b.width - 2, b.height - 1)
            val hsv = FloatArray(3)
            Color.RGBToHSV((Color.red(p1) + Color.red(p2)) / 2, (Color.green(p1) + Color.green(p2)) / 2,
                (Color.blue(p1) + Color.blue(p2)) / 2, hsv)
            hsv[2] = maxOf(0f, hsv[2] - 0.1f)
            val c = Color.HSVToColor(hsv)
            return Color.argb((Color.alpha(p1) + Color.alpha(p2)) / 2, Color.red(c), Color.green(c), Color.blue(c))
        }
    }
}
