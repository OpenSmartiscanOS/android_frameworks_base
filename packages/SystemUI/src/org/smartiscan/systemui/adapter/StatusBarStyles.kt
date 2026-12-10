package org.smartiscan.systemui.adapter

import android.content.res.ColorStateList
import android.graphics.Color
import android.util.TypedValue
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
    // Only home clocks registered by bindClocks are themed; shade/keyguard clocks stay native.
    private val nativeClockTint = java.util.WeakHashMap<Clock, Int>()

    @JvmStatic fun clockColor(clock: Clock, nativeTint: Int): Int {
        if (!nativeClockTint.containsKey(clock)) return nativeTint
        nativeClockTint[clock] = nativeTint
        val style = StyleCache.state.value
        if (!style.enabled || style.statusFont == null ||
            style.lightIconColor == null || style.darkIconColor == null) return nativeTint
        return if (Color.red(nativeTint) + Color.green(nativeTint) + Color.blue(nativeTint) < 384)
            style.darkIconColor else style.lightIconColor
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
                        // Native background detection, Lineage position, formatting and visibility stay intact.
                    }
                }
            }
        }
    }
}

/** A single existing ImageView; native binding still owns every other property. */
class StatusIconStyle(private val view: ImageView) {
    private val nativeWidth = view.layoutParams.width
    private val nativeHeight = view.layoutParams.height
    private val nativeScaleType = view.scaleType
    private var themed = false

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
        tint(nativeTint)
    }

    fun tint(nativeTint: Int) {
        val style = StyleCache.state.value
        val color = if (themed) {
            if (Color.red(nativeTint) + Color.green(nativeTint) + Color.blue(nativeTint) < 384)
                style.darkIconColor else style.lightIconColor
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
