package org.smartiscan.systemui

import android.content.res.Resources
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import kotlin.math.ceil

/**
 * A11 SmartisanVolumePanel values. [scale] = device short side / 1080 (design pixels at 1080 width);
 * [art] = the system.volume.* theme drawables ([VolumePanelView.THEME_KEYS]); [regular] / [bold] = theme fonts.
 */
class VolumeStyle(
    /** Design pixel to device pixel factor. */
    val scale: Float,
    /** Theme drawables by full theme key (system.volume.*); keys the theme lacks are drawn with plain shapes. */
    val art: Map<String, Drawable.ConstantState>,
    /** Regular UI font. */
    val regular: Typeface,
    /** Bold UI font (all panel texts are bold). */
    val bold: Typeface,
)

/** Stream numbers the panel works with (android.media.AudioManager.STREAM_* values, BRIGHTNESS is ours). */
object VolumeStreams {
    /** STREAM_MUSIC: the right column. */
    const val MUSIC = 3

    /** STREAM_RING: the middle column (STREAM_NOTIFICATION = 5 also lives in the middle column, pass RING). */
    const val RING = 2

    /** STREAM_ALARM: shown in the middle column, the label stays the ring label. */
    const val ALARM = 4

    /** STREAM_VOICE_CALL: shown in the middle column with the call label and call icons. */
    const val VOICE_CALL = 0

    /** Screen brightness: the left column, only visible when the panel is expanded. */
    const val BRIGHTNESS = -1
}

/**
 * Icon states of the 90x90 icon under each bar (A11 SmartisanVolumePanel.updateStreamTypeIcon). The view resolves the
 * icon again from the live bar value while the user drags, so each constant stands for an icon family plus a variant:
 * the level-dependent part (high / middle / small, open / close) is always chosen from the current value.
 */
object VolumeIcons {
    /** Derive from the stream: ring without vibrate icon, media on the speaker, alarm, call, brightness. */
    const val AUTO = 0
    const val RING_HIGH = 1
    const val RING_MIDDLE = 2
    const val RING_SMALL = 3

    /** Ring family; shown at level 0 or when dimmed (system mute) while "vibrate in silent" is on. */
    const val RING_VIBRATE = 4

    /** Ring family; shown at level 0 or when dimmed while "vibrate in silent" is off. */
    const val RING_MUTE = 5
    const val MEDIA_OPEN = 6
    const val MEDIA_CLOSE = 7
    const val WIRED_OPEN = 8
    const val WIRED_CLOSE = 9
    const val BT_OPEN = 10
    const val BT_CLOSE = 11
    const val ALARM_OPEN = 12
    const val ALARM_CLOSE = 13
    const val CALL_OPEN = 14
    const val CALL_CLOSE = 15
    const val BRIGHTNESS_HIGH = 16
    const val BRIGHTNESS_SMALL = 17
    const val BRIGHTNESS_CLOSE = 18

    /** Ring family with the vibrate icon at level 0 / dimmed (same as [RING_VIBRATE] for the zero state). */
    const val RING_AUTO_VIBRATE = 19

    /** Media on a wired headset, open / close chosen by level. */
    const val WIRED_AUTO = 20

    /** Media on a Bluetooth headset, open / close chosen by level. */
    const val BT_AUTO = 21

    /** [forStream] headset argument: no headset. */
    const val HEADSET_NONE = 0

    /** [forStream] headset argument: Bluetooth headset (A11 mCurrentHeadsetType 1). */
    const val HEADSET_BLUETOOTH = 1

    /** [forStream] headset argument: wired headset (A11 mCurrentHeadsetType 2). */
    const val HEADSET_WIRED = 2

    /** The icon code for [stream]: the host only needs to know the stream, the headset and "vibrate in silent". */
    fun forStream(stream: Int, vibrateWhenSilent: Boolean = false, headset: Int = HEADSET_NONE): Int = when (stream) {
        VolumeStreams.MUSIC -> when (headset) {
            HEADSET_WIRED -> WIRED_AUTO
            HEADSET_BLUETOOTH -> BT_AUTO
            else -> MEDIA_OPEN
        }
        VolumeStreams.ALARM -> ALARM_OPEN
        VolumeStreams.VOICE_CALL, 6 -> CALL_OPEN
        VolumeStreams.BRIGHTNESS -> BRIGHTNESS_HIGH
        else -> if (vibrateWhenSilent) RING_AUTO_VIBRATE else RING_MUTE
    }

    /** Theme key suffix (after system.volume.) of the icon for [code]; [p] / [maxP] in bar progress units. */
    internal fun resolve(code: Int, stream: Int, p: Int, maxP: Int, dimmed: Boolean): String {
        if (stream == VolumeStreams.BRIGHTNESS || code in BRIGHTNESS_HIGH..BRIGHTNESS_CLOSE) {
            return when {
                p <= 0 -> "ic_smartisan_volume_panel_brightness_close"
                p / 62.5f <= 8f -> "ic_smartisan_volume_panel_brightness_small"
                else -> "ic_smartisan_volume_panel_brightness_hight"
            }
        }
        val l16 = if (maxP <= 0) 0 else ceil(p * 16.0 / maxP).toInt()
        val zero = p <= 0
        val family = when (code) {
            in RING_HIGH..RING_MUTE, RING_AUTO_VIBRATE -> 0
            in MEDIA_OPEN..BT_CLOSE, WIRED_AUTO, BT_AUTO -> 1
            ALARM_OPEN, ALARM_CLOSE -> 2
            CALL_OPEN, CALL_CLOSE -> 3
            else -> when (stream) {
                VolumeStreams.MUSIC -> 1
                VolumeStreams.ALARM -> 2
                VolumeStreams.VOICE_CALL, 6 -> 3
                else -> 0
            }
        }
        return when (family) {
            0 -> if (zero || dimmed) {
                if (code == RING_VIBRATE || code == RING_AUTO_VIBRATE) "ic_smartisan_volume_panel_vibrate"
                else "ic_smartisan_volume_panel_ringtone_mute"
            } else when {
                l16 <= 5 -> "ic_smartisan_volume_panel_ring_small"
                l16 <= 10 -> "ic_smartisan_volume_panel_ring_middle"
                else -> "ic_smartisan_volume_panel_ring_High"
            }
            1 -> when (code) {
                WIRED_OPEN, WIRED_CLOSE, WIRED_AUTO -> if (zero) "headset" else "headset_active"
                BT_OPEN, BT_CLOSE, BT_AUTO -> if (zero) "wireless_headset" else "wireless_headset_active"
                else -> if (zero) "ic_smartisan_volume_panel_media_close" else "ic_smartisan_volume_panel_media_open"
            }
            2 -> if (zero) "ic_smartisan_volume_panel_alarm_close" else "ic_smartisan_volume_panel_alarm_open"
            else -> if (zero) "ic_smartisan_volume_panel_call_close" else "ic_smartisan_volume_panel_call_open"
        }
    }
}

/**
 * Current state of one stream. [level] / [max] / [min] are user steps (A11: 16 steps); for [VolumeStreams.BRIGHTNESS]
 * they are the 0..1000 progress ([max] = 1000). [icon] is a [VolumeIcons] code. [dimmed] draws the bar and the
 * name grey regardless of the level (A11: ring while the system mute is on).
 */
class VolumeStreamUi(
    /** [VolumeStreams] value. */
    val stream: Int,
    /** Current level in user steps (brightness: 0..1000). */
    val level: Int,
    /** Highest level (brightness: 1000). */
    val max: Int,
    /** [VolumeIcons] code. */
    val icon: Int,
    /** Grey bar and name. */
    val dimmed: Boolean,
    /** Lowest level the bar can reach (A11: alarm 1, call 1 while in a call; brightness: auto-brightness floor). */
    val min: Int = 0,
)

/** What the panel needs from its host window / adapter. All calls arrive on the main thread. */
interface VolumePanelHost {
    /** The user dragged a stream slider; [level] is in user steps (not x10). */
    fun setStreamLevel(stream: Int, level: Int)

    /** Brightness slider, [progress] 0..1000 as A11; [tracking] true while dragging (temporary value), false on release. */
    fun setBrightness(progress: Int, tracking: Boolean)

    /** Start the system mute. 0 = until cancelled ("一直静音"); otherwise one of [VolumePanelView.MUTE_STEPS_SEC]. Also used to change an active mute. */
    fun startMute(durationSec: Long)

    /** Cancel the system mute (the bottom bell button). */
    fun cancelMute()

    /** The user expanded / collapsed the panel; the host persists it. */
    fun onExpandedChanged(expanded: Boolean)

    /** Any touch on the panel: the host pokes user activity. */
    fun onUserActivity()

    /** The hide animation finished: the host can remove or hide the window. */
    fun onHidden()
}

/** Lookup of themed drawables: key suffix after the system.volume. prefix. Returns null when missing (callers draw plain shapes). */
internal class VolumeArt(private val style: VolumeStyle, private val resources: Resources) {
    private val cache = HashMap<String, Drawable?>()

    fun get(name: String): Drawable? {
        if (cache.containsKey(name)) return cache[name]
        val d = try {
            style.art[PREFIX + name]?.newDrawable(resources)?.mutate()
        } catch (e: Exception) {
            null
        }
        cache[name] = d
        return d
    }

    companion object {
        const val PREFIX = "system.volume."
    }
}
