package org.smartiscan.systemui.adapter

import android.content.res.ColorStateList
import android.graphics.Color
import android.util.TypedValue
import android.view.View
import android.widget.ImageView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.res.R
import com.android.systemui.statusbar.policy.Clock
import com.android.systemui.statusbar.connectivity.WifiIcons
import com.android.systemui.statusbar.pipeline.wifi.ui.model.WifiIcon
import com.android.systemui.statusbar.pipeline.mobile.domain.model.SignalIconModel
import kotlin.math.roundToInt

/** Primitive mapping at the native boundary. Never looks up a theme or a setting. */
object StatusBarStyles {
    /**
     * A11 SignalClusterView: Wi-Fi left of the mobile signal (A16 slot order has mobile first). The layout of
     * StatusIconContainer walks children in [order] when the network icons are themed: the two swap places.
     */
    @JvmStatic fun order(group: android.view.ViewGroup, index: Int): Int {
        val style = StyleCache.state.value
        if (!style.enabled || style.statusIcons.isEmpty()) return index
        var wifi = -1
        var mobile = -1
        for (i in 0 until group.childCount) {
            when ((group.getChildAt(i) as? com.android.systemui.statusbar.StatusIconDisplayable)?.slot) {
                "wifi" -> wifi = i
                "mobile" -> mobile = i
            }
        }
        if (wifi < 0 || mobile < 0) return index
        return when (index) { wifi -> mobile; mobile -> wifi; else -> index }
    }

    // Only home clocks registered by bindClocks are themed; shade/keyguard clocks stay native.
    private val nativeClockTint = java.util.WeakHashMap<Clock, Int>()

    @JvmStatic fun clockColor(clock: Clock, nativeTint: Int): Int {
        if (!nativeClockTint.containsKey(clock)) return nativeTint
        nativeClockTint[clock] = nativeTint
        val style = StyleCache.state.value
        if (!style.enabled || style.statusFont == null ||
            style.lightIconColor == null || style.darkIconColor == null) return nativeTint
        return StyleCache.iconColor(Color.red(nativeTint) + Color.green(nativeTint) + Color.blue(nativeTint) >= 384)
            ?: nativeTint
    }

    private var a11Format12: java.text.SimpleDateFormat? = null
    private var a11Format24: java.text.SimpleDateFormat? = null

    /**
     * A11 SmartisanSystemUI Clock.getSmallTime: twelve_hour_time_format "h:mm a" / twenty_four_hour_time_format
     * "H:mm", formatted with Locale.ENGLISH (shows "PM" in every language), AM/PM at normal size. Only for the
     * themed clocks; null keeps the native format. Main thread (Clock.updateClock).
     */
    @JvmStatic fun smallTime(clock: Clock, calendar: java.util.Calendar, is24: Boolean): CharSequence? {
        if (!nativeClockTint.containsKey(clock)) return null
        val style = StyleCache.state.value
        if (!style.enabled || style.statusFont == null || style.lightIconColor == null) return null
        val format = if (is24) {
            a11Format24 ?: java.text.SimpleDateFormat("H:mm", java.util.Locale.ENGLISH).also { a11Format24 = it }
        } else {
            a11Format12 ?: java.text.SimpleDateFormat("h:mm a", java.util.Locale.ENGLISH).also { a11Format12 = it }
        }
        format.timeZone = calendar.timeZone
        return format.format(calendar.time)
    }

    fun wifiKey(icon: WifiIcon.Visible): String? {
        val level = icon.level ?: return if (icon.res == WifiIcons.WIFI_NO_NETWORK)
            "system.statusbar.wifi.disconnected" else null
        val family = if (icon.isValidated) "validated" else "unvalidated"
        return "system.statusbar.wifi." + family + ".level_" + level.coerceIn(0, 4)
    }

    fun mobileKey(icon: SignalIconModel): String? {
        if (icon !is SignalIconModel.Cellular || icon.carrierNetworkChange) return null
        // A11 has six artwork steps, A16 normally reports five. Preserve both endpoints.
        val level = (icon.level * 5f / (icon.numberOfLevels - 1).coerceAtLeast(1))
            .roundToInt().coerceIn(0, 5)
        val family = if (icon.showExclamationMark) "unvalidated" else "validated"
        return "system.statusbar.mobile." + family + ".level_" + level
    }

    fun bindClocks(vararg clocks: Clock) {
        for (clock in clocks) {
            val nativeFont = clock.typeface
            val nativeHeight = clock.layoutParams.height
            nativeClockTint.putIfAbsent(clock, clock.currentTextColor)
            clock.repeatWhenAttached {
                repeatOnLifecycle(Lifecycle.State.CREATED) {
                    StyleCache.state.collect { style ->
                        val themed = style.enabled && style.lightIconColor != null &&
                            style.statusFont != null
                        clock.typeface = if (themed) style.statusFont else nativeFont
                        // A11 centers Clock inside a match-parent status bar; native 55px minimum
                        // height adds a one-pixel truncation when centering in the 120px container.
                        val height = if (themed) android.view.ViewGroup.LayoutParams.MATCH_PARENT
                            else nativeHeight
                        if (clock.layoutParams.height != height) {
                            clock.layoutParams = clock.layoutParams.apply { this.height = height }
                        }
                        clock.setTextSize(TypedValue.COMPLEX_UNIT_PX, if (themed) style.clockTextPx
                            else clock.resources.getDimension(R.dimen.status_bar_clock_size))
                        clock.setTextColor(clockColor(clock, nativeClockTint.getValue(clock)))
                        clock.smartiscanRefresh()
                        // Native background detection, Lineage position, formatting and visibility stay intact.
                    }
                }
            }
        }
    }
}

/** A11 gap between network icons and before the battery, design px. */
private const val ICON_GAP = 13f

/** A single existing ImageView; native binding still owns every other property. */
class StatusIconStyle(private val view: ImageView) {
    private val nativeWidth = view.layoutParams.width
    private val nativeHeight = view.layoutParams.height
    private val nativeScaleType = view.scaleType
    private var themed = false
    private var nativeMargins: IntArray? = null

    fun apply(key: String?, nativeTint: Int) {
        val style = StyleCache.state.value
        val art = if (style.enabled) style.statusIcons[key] else null
        themed = art != null && style.lightIconColor != null && style.darkIconColor != null
        if (themed) {
            val drawable = art!!.newDrawable(view.resources).mutate()
            size(drawable.intrinsicWidth, drawable.intrinsicHeight)
            view.scaleType = ImageView.ScaleType.CENTER
            view.setImageDrawable(drawable)
        } else {
            size(nativeWidth, nativeHeight)
            view.scaleType = nativeScaleType
        }
        groupMargins(themed)
        tint(nativeTint)
    }

    /**
     * A11 keeps 13 design px between the network icons and before the battery; A16 gives every icon
     * group 3 sp on both sides and the icon container 3 sp end padding. Themed icons split the gap on
     * their group (wifi_group / mobile_group, two levels up): end = gap - container end padding,
     * start = the rest, so icon to icon and last icon to battery are both 13. Native margins are
     * restored when unthemed. Runs on bind only (no draw-path work).
     */
    private fun groupMargins(themed: Boolean) {
        val lp = (view.parent?.parent as? View)?.layoutParams as? android.view.ViewGroup.MarginLayoutParams ?: return
        if (!themed) {
            val saved = nativeMargins ?: return
            nativeMargins = null
            set(lp, saved[0], saved[1])
            return
        }
        if (nativeMargins == null) nativeMargins = intArrayOf(lp.marginStart, lp.marginEnd)
        val gap = (ICON_GAP * org.smartiscan.ui.Design.scale(view.context)).roundToInt()
        var container = view.parent
        while (container != null && container !is com.android.systemui.statusbar.phone.StatusIconContainer) container = container.parent
        val end = (gap - ((container as? View)?.paddingEnd ?: 0)).coerceAtLeast(0)
        set(lp, gap - end, end)
    }

    private fun set(lp: android.view.ViewGroup.MarginLayoutParams, start: Int, end: Int) {
        if (lp.marginStart == start && lp.marginEnd == end) return
        lp.marginStart = start
        lp.marginEnd = end
        (view.parent?.parent as View).layoutParams = lp
    }

    fun tint(nativeTint: Int) {
        val style = StyleCache.state.value
        val color = if (themed && ShadePagesHost.inStatusRow(view)) style.shade?.statusColor
        else if (themed) {
            StyleCache.iconColor(Color.red(nativeTint) + Color.green(nativeTint) + Color.blue(nativeTint) >= 384)
        } else null
        view.imageTintList = ColorStateList.valueOf(color ?: nativeTint)
    }

    private fun size(width: Int, height: Int) {
        val params = view.layoutParams
        if (params.width != width || params.height != height) {
            params.width = width
            params.height = height
            view.layoutParams = params
        }
    }
}
