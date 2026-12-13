package org.smartiscan.systemui.adapter

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.provider.Settings
import android.util.Log
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.plugins.VolumeDialogController
import javax.inject.Inject

/**
 * A11 system mute (FEATURES SmartisanSystemUI-43..48, spec volume-p15-spec 5.x), with public APIs only (user
 * 2026-12-13, no AudioService hook). A11 kept the ringer mode NORMAL and silenced the speaker in the audio policy
 * (`systemMute`, not in A16); here:
 * - ringer: internal mode VIBRATE (`telephony_vibration_enabled` and a vibrator) or SILENT, through the volume
 *   controller (SystemUI is the registered volume controller);
 * - media: the speaker's media level is saved and set to 0 (G1: only the speaker; with another output the
 *   speaker is handled when it becomes the output again);
 * - G2/G3: while muted, volume keys and the panel sliders change the saved levels, the audible level stays 0;
 * - G4: a ringer mode change made elsewhere ends the mute (user intent);
 * - timed mute: an exact alarm to our own receiver; restored at SystemUI start.
 * State in Settings.Secure (survives reboots): [KEY_ON], [KEY_UNTIL], [KEY_SAVED].
 */
@SysUISingleton
class SmartiscanSystemMute @Inject constructor(
    private val context: Context,
    private val controller: VolumeDialogController,
) {
    interface Listener {
        fun onSystemMuteChanged(muted: Boolean, untilMillis: Long)
    }

    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)!!
    private val alarms = context.getSystemService(AlarmManager::class.java)!!
    private val listeners = ArrayList<Listener>()
    private var started = false

    var muted = false
        private set
    var untilMillis = 0L
        private set

    /** Saved state: media level of the speaker (-1 none), ring level (-1 none), our ringer mode, pending restore. */
    private var savedMusic = -1
    private var savedRing = -1
    private var ourRinger = -1
    /** The controller state has shown [ourRinger] once (our own change arrives asynchronously). */
    private var ringerConfirmed = false
    private var speakerZeroed = false
    /** The media level was changed during this mute (G2/G3): the panel shows the saved value. */
    private var musicChanged = false
    private var restorePending = false
    /** Ignore our own writes when they come back through the controller state. */
    private var writing = 0

    private val alarmIntent: PendingIntent by lazy {
        PendingIntent.getBroadcast(context, 0, Intent(ACTION_UNMUTE).setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action == ACTION_UNMUTE) {
                Log.i(TAG, "timed mute ended")
                setMuted(false, 0)
            }
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = main.post { onOutputChanged() }.let {}
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = main.post { onOutputChanged() }.let {}
    }

    private val stateCallback = object : VolumeDialogController.Callbacks {
        override fun onStateChanged(state: VolumeDialogController.State) = onState(state)
        override fun onShowRequested(reason: Int, keyguardLocked: Boolean, lockTaskModeState: Int) {}
        override fun onDismissRequested(reason: Int) {}
        override fun onLayoutDirectionChanged(layoutDirection: Int) {}
        override fun onConfigurationChanged() {}
        override fun onShowVibrateHint() {}
        override fun onShowSilentHint() {}
        override fun onScreenOff() {}
        override fun onShowSafetyWarning(flags: Int) {}
        override fun onAccessibilityModeChanged(showA11yStream: Boolean?) {}
        override fun onCaptionComponentStateChanged(isComponentEnabled: Boolean?, fromTooltip: Boolean?) {}
        override fun onCaptionEnabledStateChanged(isEnabled: Boolean?, checkBeforeSwitch: Boolean?) {}
        override fun onShowCsdWarning(csdWarning: Int, durationMs: Int) {}
        override fun onVolumeChangedFromKey() {}
    }

    /** Called once at SystemUI start (also when the Smartiscan panel is off: the mute is system state). */
    fun start() {
        if (started) return
        started = true
        load()
        context.registerReceiver(receiver, IntentFilter(ACTION_UNMUTE), null, main, Context.RECEIVER_NOT_EXPORTED)
        audio.registerAudioDeviceCallback(deviceCallback, main)
        controller.addCallback(stateCallback, main)
        if (muted) {
            // A11 readSmartisanOSPersistedSettings: expired -> unmute now, otherwise re-arm the alarm.
            if (untilMillis != 0L && untilMillis <= System.currentTimeMillis()) setMuted(false, 0)
            else if (untilMillis != 0L) armAlarm()
        } else if (restorePending) {
            onOutputChanged()
        }
    }

    fun addListener(l: Listener) { listeners += l }
    fun removeListener(l: Listener) { listeners -= l }

    /** Panel / tile entry: start (untilMillis 0 = until cancelled) or end the system mute. */
    fun setMuted(on: Boolean, untilMillis: Long) {
        if (on) {
            val wasMuted = muted
            muted = true
            this.untilMillis = untilMillis
            if (!wasMuted) {
                savedRing = audio.getStreamVolume(AudioManager.STREAM_RING)
                val vibrate = Settings.Global.getInt(context.contentResolver, TELEPHONY_VIBRATION, 0) == 1 &&
                    controller.hasVibrator()
                ourRinger = if (vibrate) AudioManager.RINGER_MODE_VIBRATE else AudioManager.RINGER_MODE_SILENT
                ringerConfirmed = false
                write { controller.setRingerMode(ourRinger, false) }
                zeroSpeakerIfActive()
                // A11 onMuteChanged: 300 ms later one 70 ms buzz when vibration is on and the ringer was not vibrate.
                if (vibrate) main.postDelayed({
                    controller.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 70), intArrayOf(0, 125), -1))
                }, 300)
            }
            alarms.cancel(alarmIntent)
            if (untilMillis != 0L) armAlarm()
            Log.i(TAG, "system mute on until=$untilMillis ringer=$ourRinger speakerZeroed=$speakerZeroed")
        } else {
            if (!muted) return
            muted = false
            this.untilMillis = 0
            alarms.cancel(alarmIntent)
            if (ourRinger >= 0 && audio.ringerModeInternal == ourRinger) {
                write { controller.setRingerMode(AudioManager.RINGER_MODE_NORMAL, false) }
                if (savedRing > 0) write { audio.setStreamVolume(AudioManager.STREAM_RING, savedRing, 0) }
            }
            ourRinger = -1
            savedRing = -1
            if (speakerZeroed) {
                if (speakerActive()) restoreSpeaker() else restorePending = true
            }
            Log.i(TAG, "system mute off restorePending=$restorePending")
        }
        save()
        notifyListeners()
    }

    /** G2/G3: while muted the panel sliders change the saved levels, not the audible ones. Returns true if taken. */
    fun onSliderLevel(stream: Int, level: Int): Boolean {
        if (!muted) return false
        when (stream) {
            AudioManager.STREAM_RING -> { savedRing = level; save(); return true }
            AudioManager.STREAM_MUSIC -> if (speakerZeroed) {
                savedMusic = level; musicChanged = true; save(); return true
            }
        }
        return false
    }

    /** Level the panel shows while muted (the saved one), or -1 to show the live level. */
    fun displayedLevel(stream: Int): Int = when {
        !muted -> -1
        stream == AudioManager.STREAM_RING -> savedRing
        // A11 shows the speaker media bar at 0 while muted; after a change made during the mute, the new value.
        stream == AudioManager.STREAM_MUSIC && speakerZeroed && musicChanged -> savedMusic
        else -> -1
    }

    private fun onState(state: VolumeDialogController.State) {
        // The first controller states after a SystemUI start are not filled in yet (ringer mode -1).
        if (!muted || state.ringerModeInternal < 0) return
        if (ourRinger >= 0 && state.ringerModeInternal == ourRinger) ringerConfirmed = true
        if (writing > 0) return
        // G4: the ringer mode was changed elsewhere -> the user left the mute.
        if (ourRinger >= 0 && state.ringerModeInternal == ourRinger) ringerConfirmed = true
        if (ourRinger >= 0 && ringerConfirmed && state.ringerModeInternal != ourRinger) {
            Log.i(TAG, "ringer mode changed elsewhere (${state.ringerModeInternal}), ending the system mute")
            ourRinger = -1
            setMuted(false, 0)
            return
        }
        // G2: a volume key raised the speaker media level: keep it as the saved level, stay silent.
        val music = state.states.get(AudioManager.STREAM_MUSIC) ?: return
        if (speakerZeroed && speakerActive() && music.level > 0) {
            savedMusic = music.level
            musicChanged = true
            write { audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) }
            save()
        }
    }

    /** G1: the speaker becomes (or stops being) the media output. */
    private fun onOutputChanged() {
        if (muted) zeroSpeakerIfActive()
        else if (restorePending && speakerActive()) restoreSpeaker()
    }

    private fun zeroSpeakerIfActive() {
        if (speakerZeroed || !speakerActive()) return
        savedMusic = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        write { audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) }
        speakerZeroed = true
        save()
    }

    private fun restoreSpeaker() {
        if (savedMusic >= 0) write { audio.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusic, 0) }
        savedMusic = -1
        speakerZeroed = false
        musicChanged = false
        restorePending = false
        save()
    }

    private fun speakerActive(): Boolean {
        val attrs = android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).build()
        val devices = audio.getAudioDevicesForAttributes(attrs)
        return devices.isEmpty() || devices.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    private fun armAlarm() {
        // System uid: exact alarms need no SCHEDULE_EXACT_ALARM.
        alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, untilMillis, alarmIntent)
    }

    private inline fun write(block: () -> Unit) {
        writing++
        try { block() } finally { main.post { writing-- } }
    }

    private fun notifyListeners() {
        for (l in listeners.toList()) l.onSystemMuteChanged(muted, untilMillis)
    }

    private fun load() {
        val cr = context.contentResolver
        muted = Settings.Secure.getInt(cr, KEY_ON, 0) == 1
        untilMillis = Settings.Secure.getLong(cr, KEY_UNTIL, 0L)
        val parts = (Settings.Secure.getString(cr, KEY_SAVED) ?: "").split(',')
        fun part(i: Int) = parts.getOrNull(i)?.toIntOrNull() ?: -1
        savedMusic = part(0)
        savedRing = part(1)
        ourRinger = part(2)
        ringerConfirmed = muted
        speakerZeroed = part(3) == 1
        restorePending = part(4) == 1
    }

    private fun save() {
        val cr = context.contentResolver
        Settings.Secure.putInt(cr, KEY_ON, if (muted) 1 else 0)
        Settings.Secure.putLong(cr, KEY_UNTIL, untilMillis)
        Settings.Secure.putString(cr, KEY_SAVED, listOf(savedMusic, savedRing, ourRinger,
            if (speakerZeroed) 1 else 0, if (restorePending) 1 else 0).joinToString(","))
    }

    companion object {
        private const val TAG = "SmartiscanSystemMute"
        const val KEY_ON = "smartiscan_system_mute"
        const val KEY_UNTIL = "smartiscan_system_mute_until"
        const val KEY_SAVED = "smartiscan_system_mute_saved"
        /** A11 Settings.Global telephony_vibration_enabled: vibrate instead of silent while muted. */
        const val TELEPHONY_VIBRATION = "telephony_vibration_enabled"
        private const val ACTION_UNMUTE = "org.smartiscan.systemui.action.SYSTEM_UNMUTE"
    }
}
