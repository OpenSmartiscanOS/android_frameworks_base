/*
 * Copyright (C) 2026 OpenSmartiscanOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.statusbar.pipeline.shared.ui

import android.content.Context
import android.content.res.Resources
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import androidx.annotation.DrawableRes
import com.android.systemui.res.R
import kotlin.math.roundToInt

/**
 * Smartisan OS artwork for the mobile signal, network type, roaming and Wi-Fi status bar icons.
 *
 * Mirrors A11 SmartisanSystemUI `SignalClusterView`: five ascending bars with the network type
 * glyph (4G, 5G, ...) drawn over the top-left of the same canvas, a grey "R" next to it while
 * roaming, and a five-level Wi-Fi fan with a separate "connected, no internet" glyph.
 */
object SmartisanStatusIcons {

    @JvmStatic
    fun isEnabled(context: Context): Boolean =
        context.resources.getBoolean(R.bool.config_smartisanSignalIcons)

    private val SIGNAL_LEVELS =
        intArrayOf(
            R.drawable.smartisan_signal_0,
            R.drawable.smartisan_signal_1,
            R.drawable.smartisan_signal_2,
            R.drawable.smartisan_signal_3,
            R.drawable.smartisan_signal_4,
            R.drawable.smartisan_signal_5,
        )

    private val WIFI_LEVELS =
        intArrayOf(
            R.drawable.smartisan_wifi_0,
            R.drawable.smartisan_wifi_1,
            R.drawable.smartisan_wifi_2,
            R.drawable.smartisan_wifi_3,
            R.drawable.smartisan_wifi_4,
        )

    @DrawableRes val ROAMING: Int = R.drawable.smartisan_signal_roam
    @DrawableRes val WIFI_INACTIVE: Int = R.drawable.smartisan_wifi_null
    @DrawableRes val WIFI_NO_INTERNET: Int = R.drawable.smartisan_wifi_warning

    /** Scales an A16 level in [0, numberOfLevels) to the six Smartisan states (0..5 bars). */
    fun signalBars(level: Int, numberOfLevels: Int): Int {
        val maxSmartisan = SIGNAL_LEVELS.size - 1
        if (numberOfLevels <= 1) return 0
        val maxAosp = numberOfLevels - 1
        return (level.coerceIn(0, maxAosp) * maxSmartisan.toFloat() / maxAosp)
            .roundToInt()
            .coerceIn(0, maxSmartisan)
    }

    /**
     * Signal bars with the optional network type glyph layered on top. Both layers share the
     * 56x45 A11 canvas, so the result is tinted as a single icon.
     */
    fun cellular(context: Context, bars: Int, @DrawableRes typeGlyph: Int?): Drawable {
        val signal = context.getDrawable(SIGNAL_LEVELS[bars.coerceIn(0, SIGNAL_LEVELS.size - 1)])!!
        if (typeGlyph == null) return signal
        return LayerDrawable(arrayOf(signal, context.getDrawable(typeGlyph)!!))
    }

    /**
     * Smartisan glyph for an A16 network type icon, matched on the SettingsLib resource entry
     * name (`ic_<type>_mobiledata[_updated]`). Returns null for types Smartisan never drew
     * (e.g. carrier Wi-Fi) so the caller can keep the stock icon.
     */
    @DrawableRes
    fun networkTypeGlyph(context: Context, @DrawableRes aospRes: Int): Int? {
        val name =
            try {
                context.resources.getResourceEntryName(aospRes)
            } catch (e: Resources.NotFoundException) {
                return null
            }
        val type = name.removePrefix("ic_").substringBefore("_mobiledata", missingDelimiterValue = "")
        return when (type) {
            "1x" -> R.drawable.smartisan_signal_type_1x
            "3g" -> R.drawable.smartisan_signal_type_3g
            "4g", "4g_lte", "lte" -> R.drawable.smartisan_signal_type_4g
            "4g_plus", "4g_lte_plus", "lte_plus" -> R.drawable.smartisan_signal_type_4gp
            "5g", "5g_e", "5g_plus" -> R.drawable.smartisan_signal_type_5g
            "e" -> R.drawable.smartisan_signal_type_e
            "g" -> R.drawable.smartisan_signal_type_g
            "h" -> R.drawable.smartisan_signal_type_h
            "h_plus" -> R.drawable.smartisan_signal_type_hp
            else -> null
        }
    }

    /** Wi-Fi fan for a level in [0, 4]; unvalidated networks use the A11 warning glyph. */
    @DrawableRes
    fun wifi(level: Int, isValidated: Boolean): Int =
        if (isValidated) WIFI_LEVELS[level.coerceIn(0, WIFI_LEVELS.size - 1)] else WIFI_NO_INTERNET
}
