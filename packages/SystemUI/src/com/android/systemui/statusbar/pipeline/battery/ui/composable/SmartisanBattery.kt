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

package com.android.systemui.statusbar.pipeline.battery.ui.composable

import android.content.Context
import android.graphics.Rect
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.android.systemui.res.R
import com.android.systemui.statusbar.phone.domain.interactor.IsAreaDark
import com.android.systemui.statusbar.pipeline.battery.ui.viewmodel.BatteryViewModel

/**
 * Smartisan OS status bar battery: a filled pill with the level number knocked out of it.
 *
 * Behaviour ported from A11 `com.android.systemui.statusbar.widget.SmartisanBattery`:
 * - level 1..100 uses a numbered pill; levels <= [LOW_LEVEL] are pre-colored red,
 * - battery saver uses the pre-colored yellow pill,
 * - plugged in and full shows the plug pill,
 * - while charging, a solid pill fades in for 500ms and out for 1000ms over the numbered pill,
 *   then holds for 1000ms.
 *
 * White artwork follows the status bar icon tint; red and yellow artwork keeps its color, as it
 * did on Smartisan OS.
 */
object SmartisanBattery {
    /** Same threshold as A11 SmartisanBattery.BATTERY_LOW_THRED. */
    const val LOW_LEVEL = 10

    /** Smartisan artwork is 59x45 px at xxhdpi; the visible pill is about 36 px tall. */
    internal const val ASSET_ASPECT = 59f / 45f
    internal const val ASSET_TO_PILL_HEIGHT = 45f / 36f

    /** A11 timings: background fades in 500ms, out 1000ms, then the level shows for 1000ms. */
    internal const val FADE_IN_MS = 500
    internal const val FADE_OUT_MS = 1000
    internal const val HOLD_MS = 1000

    @JvmStatic
    fun isEnabled(context: Context): Boolean =
        context.resources.getBoolean(R.bool.config_smartisanBatteryIcon)

    @DrawableRes
    private fun levelRes(context: Context, level: Int, powerSave: Boolean): Int {
        val array =
            context.resources.obtainTypedArray(
                if (powerSave) R.array.smartisan_battery_powersave_levels
                else R.array.smartisan_battery_levels
            )
        try {
            return array.getResourceId(level.coerceIn(1, 100) - 1, R.drawable.smartisan_battery_bg)
        } finally {
            array.recycle()
        }
    }

    internal data class Art(
        @DrawableRes val levelRes: Int,
        val levelTinted: Boolean,
        @DrawableRes val chargeBgRes: Int?,
        val chargeBgTinted: Boolean,
    )

    internal fun art(
        context: Context,
        level: Int,
        isCharging: Boolean,
        isFull: Boolean,
        isPowerSave: Boolean,
    ): Art {
        val clamped = level.coerceIn(1, 100)
        if (isFull && isCharging && !isPowerSave) {
            return Art(R.drawable.smartisan_battery_full, true, null, false)
        }
        val low = clamped <= LOW_LEVEL
        val levelRes = levelRes(context, clamped, isPowerSave)
        val levelTinted = !isPowerSave && !low
        if (!isCharging) {
            return Art(levelRes, levelTinted, null, false)
        }
        return when {
            isPowerSave -> Art(levelRes, false, R.drawable.smartisan_battery_bg_powersave, false)
            low -> Art(levelRes, false, R.drawable.smartisan_battery_bg_low, false)
            else -> Art(levelRes, true, R.drawable.smartisan_battery_bg, true)
        }
    }
}

/** Smartisan battery for the status bar, shade header and keyguard. */
@Composable
fun SmartisanBatteryIcon(
    viewModel: BatteryViewModel,
    isDarkProvider: () -> IsAreaDark,
    modifier: Modifier = Modifier,
    contentDescription: String = "",
) {
    val context = LocalContext.current
    var bounds by remember { mutableStateOf(Rect()) }
    val tint =
        if (isDarkProvider().isDarkTheme(bounds)) Color.White else Color.Black

    val pillHeight =
        with(LocalDensity.current) {
            BatteryViewModel.getStatusBarBatteryHeight(context).toDp()
        }
    val art =
        SmartisanBattery.art(
            context = context,
            level = viewModel.level ?: 1,
            isCharging = viewModel.isCharging,
            isFull = viewModel.isFull,
            isPowerSave = viewModel.isPowerSave,
        )

    Box(
        modifier =
            modifier
                .requiredHeight(pillHeight * SmartisanBattery.ASSET_TO_PILL_HEIGHT)
                .aspectRatio(SmartisanBattery.ASSET_ASPECT, matchHeightConstraintsFirst = true)
                .semantics { this.contentDescription = contentDescription }
                .onLayoutRectChanged { relativeLayoutBounds ->
                    bounds =
                        with(relativeLayoutBounds.boundsInScreen) {
                            Rect(left, top, right, bottom)
                        }
                },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(art.levelRes),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            colorFilter = if (art.levelTinted) ColorFilter.tint(tint) else null,
            modifier = Modifier.fillMaxSize(),
        )
        art.chargeBgRes?.let { bgRes ->
            val transition = rememberInfiniteTransition(label = "SmartisanBatteryCharge")
            val bgAlpha by
                transition.animateFloat(
                    initialValue = 0f,
                    targetValue = 0f,
                    animationSpec =
                        infiniteRepeatable(
                            animation =
                                keyframes {
                                    durationMillis =
                                        SmartisanBattery.FADE_IN_MS +
                                            SmartisanBattery.FADE_OUT_MS +
                                            SmartisanBattery.HOLD_MS
                                    0f at 0 using SmartisanEaseInOutCubic
                                    1f at SmartisanBattery.FADE_IN_MS using SmartisanEaseInOutCubic
                                    0f at SmartisanBattery.FADE_IN_MS + SmartisanBattery.FADE_OUT_MS
                                },
                            repeatMode = RepeatMode.Restart,
                        ),
                    label = "SmartisanBatteryChargeAlpha",
                )
            Image(
                painter = painterResource(bgRes),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                colorFilter = if (art.chargeBgTinted) ColorFilter.tint(tint) else null,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = bgAlpha },
            )
        }
    }
}

/** A11 SmartisanBattery.mEaseInOutInterpolator (cubic ease in/out). */
private val SmartisanEaseInOutCubic = Easing { x ->
    val x2 = x * 2f
    if (x2 < 1f) {
        0.5f * x2 * x2 * x2
    } else {
        val x3 = x2 - 2f
        (x3 * x3 * x3 + 2f) * 0.5f
    }
}
