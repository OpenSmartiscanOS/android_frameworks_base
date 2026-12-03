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

package com.android.systemui.qs.smartisan

import android.content.Context
import android.graphics.drawable.Drawable
import android.service.quicksettings.Tile.STATE_ACTIVE
import android.service.quicksettings.Tile.STATE_UNAVAILABLE
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.compose.animation.Expandable as ComposeExpandable
import com.android.systemui.animation.Expandable
import com.android.systemui.brightness.shared.model.GammaBrightness
import com.android.systemui.brightness.ui.viewmodel.BrightnessSliderViewModel
import com.android.systemui.brightness.ui.viewmodel.Drag
import com.android.systemui.qs.panels.ui.compose.TileListener
import com.android.systemui.qs.panels.ui.viewmodel.TileUiState
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toIconProvider
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.res.R
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * Smartisan OS "开关" (toggles) page, ported from A11 SmartisanSystemUI `SmartisanQSContainer`,
 * `QSTileView`/`QSTileBaseView`, `BrightnessSeekBar` and `ToggleSeekBar`.
 *
 * Only the presentation is Smartisan; tile state, clicks and brightness all go through the A16
 * view models. Geometry is taken from SmartisanSystemUI running on houji (1200 px wide, 440 dpi):
 * every px value below is divided by 2.75 to get dp.
 */
object SmartisanQs {
    @JvmStatic
    fun isEnabled(context: Context): Boolean =
        context.resources.getBoolean(R.bool.config_smartisanQuickSettings)

    /**
     * Recolours light notification text for the white Smartisan cards. Notification.Builder keeps
     * the night-mode palette (recoverBuilder rebuilds its context without our configuration
     * override), and the framework is off limits, so the inflated views are fixed up instead.
     * Near-white text becomes dark grey, light accent colours (action buttons) are darkened.
     */
    @JvmStatic
    fun fixNotificationColors(systemUiContext: Context, root: android.view.View?) {
        // root.resources belongs to the notification's app, so the flag is read from SystemUI.
        if (root == null || !isShadeEnabled(systemUiContext)) return
        fixColors(root)
    }

    @JvmStatic
    fun isShadeEnabled(context: Context): Boolean =
        context.resources.getBoolean(R.bool.config_smartisanShade)

    private fun fixColors(root: android.view.View) {
        if (root is android.widget.TextView) {
            val tv = root
            val c = tv.currentTextColor
            if (android.graphics.Color.alpha(c) > 40 &&
                    androidx.core.graphics.ColorUtils.calculateLuminance(c) > 0.45) {
                tv.setTextColor(darkenForWhiteCard(c))
            }
            val hint = tv.currentHintTextColor
            if (android.graphics.Color.alpha(hint) > 40 &&
                    androidx.core.graphics.ColorUtils.calculateLuminance(hint) > 0.45) {
                tv.setHintTextColor(darkenForWhiteCard(hint))
            }
        }
        // The expand chevron: Smartisan has no dark pill, only a quiet grey arrow.
        if (root.id == com.android.internal.R.id.expand_button_pill) {
            root.background = null
        }
        if (root is android.widget.ImageView &&
                root.id == com.android.internal.R.id.expand_button_icon) {
            root.imageTintList = android.content.res.ColorStateList.valueOf(0x66000000)
        }
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) fixColors(root.getChildAt(i))
        }
    }

    private fun darkenForWhiteCard(color: Int): Int {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(color, hsv)
        if (hsv[1] < 0.25f) {
            // Neutral light text: primary stays strong, secondary lighter.
            val lum = androidx.core.graphics.ColorUtils.calculateLuminance(color)
            return if (lum > 0.7) 0xDE000000.toInt() else 0x99000000.toInt()
        }
        hsv[2] = hsv[2] * 0.45f
        hsv[1] = minOf(1f, hsv[1] * 1.2f)
        return android.graphics.Color.HSVToColor(android.graphics.Color.alpha(color), hsv)
    }

    /** A11 `close_drag_panel_bg_color`, the panel behind both shade pages. */
    val PanelBackground = Color(0xCCFAFAFA)

    /** A11 `qs_tile_tint_active`. */
    val TintActive = Color(0xFF3F86F3)
    /** A11 `qs_airplane_tile_tint_active`. */
    val TintAirplane = Color(0xFFE58A00)
    /** A11 `qs_tile_tint_inactive`. */
    val TintInactive = Color(0x66000000)
    /** A11 `qs_tile_tint_unavailable`. */
    val TintUnavailable = Color(0x40000000)

    val PanelHorizontalPadding: Dp = (26 / 2.75f).dp
    val PanelTopPadding: Dp = (26 / 2.75f).dp
    val TileRowHeight: Dp = (302 / 2.75f).dp
    val BrightnessTopMargin: Dp = (34 / 2.75f).dp
    val BrightnessHeight: Dp = (120 / 2.75f).dp
    /**
     * Above the navigation bar, same centre as the clear-all button: A11 83 dp margin plus half of
     * the 65 dp image, minus half of this 60 dp button.
     */
    val SettingsButtonBottomMargin: Dp = 85.5.dp
    const val COLUMNS = 4

    /** A11 `integer/brightness_seekbar_section_count`. */
    const val BRIGHTNESS_SECTIONS = 40

    internal fun isAirplane(spec: String) = spec == "airplane"

    /** On / off / unavailable artwork of one Smartisan toggle. */
    internal data class Icons(
        @DrawableRes val on: Int,
        @DrawableRes val off: Int,
        @DrawableRes val disabled: Int = off,
    )

    /** Smartisan icon base name for an A16 tile spec, or null to draw the A16 icon. */
    internal fun iconBase(spec: String): String? =
        when (spec) {
            "wifi", "internet" -> "wifi"
            "cell" -> "signal"
            "airplane" -> "airplane"
            "bt" -> "bluetooth"
            "dnd", "modes_dnd" -> "undisturb"
            "night", "reduce_brightness" -> "night_shift"
            "battery", "saver" -> "battery_save"
            "rotation" -> "auto_rotation"
            "flashlight" -> "flashlight"
            "caffeine" -> "screen_neveroff"
            "location" -> "location"
            "hotspot" -> "hotspot"
            "nfc" -> "nfc"
            "vpn" -> "vpn"
            "screenrecord" -> "screen_recording"
            "reading_mode" -> "reading_mode"
            else -> null
        }

    // Resource names are obfuscated in optimized builds, so no Resources#getIdentifier here.
    private fun icons(base: String): Icons? =
        when (base) {
            "airplane" -> Icons(R.drawable.smartisan_qs_airplane_on, R.drawable.smartisan_qs_airplane_off)
            "auto_rotation" -> Icons(R.drawable.smartisan_qs_auto_rotation_on, R.drawable.smartisan_qs_auto_rotation_off)
            "battery_save" -> Icons(R.drawable.smartisan_qs_battery_save_on, R.drawable.smartisan_qs_battery_save_off)
            "bluetooth" -> Icons(R.drawable.smartisan_qs_bluetooth_on, R.drawable.smartisan_qs_bluetooth_off)
            "flashlight" -> Icons(R.drawable.smartisan_qs_flashlight_on, R.drawable.smartisan_qs_flashlight_off)
            "hotspot" -> Icons(R.drawable.smartisan_qs_hotspot_on, R.drawable.smartisan_qs_hotspot_off)
            "location" -> Icons(R.drawable.smartisan_qs_location_on, R.drawable.smartisan_qs_location_off)
            "nfc" -> Icons(R.drawable.smartisan_qs_nfc_on, R.drawable.smartisan_qs_nfc_off)
            "night_shift" -> Icons(R.drawable.smartisan_qs_night_shift_on, R.drawable.smartisan_qs_night_shift_off)
            "reading_mode" -> Icons(R.drawable.smartisan_qs_reading_mode_on, R.drawable.smartisan_qs_reading_mode_off)
            "screen_neveroff" -> Icons(R.drawable.smartisan_qs_screen_neveroff_on, R.drawable.smartisan_qs_screen_neveroff_off)
            "screen_recording" -> Icons(R.drawable.smartisan_qs_screen_recording_on, R.drawable.smartisan_qs_screen_recording_off)
            "signal" -> Icons(R.drawable.smartisan_qs_signal_on, R.drawable.smartisan_qs_signal_off, R.drawable.smartisan_qs_signal_disable)
            "undisturb" -> Icons(R.drawable.smartisan_qs_undisturb_on, R.drawable.smartisan_qs_undisturb_off)
            "vpn" -> Icons(R.drawable.smartisan_qs_vpn_on, R.drawable.smartisan_qs_vpn_off)
            "wifi" -> Icons(R.drawable.smartisan_qs_wifi_on, R.drawable.smartisan_qs_wifi_off, R.drawable.smartisan_qs_wifi_disable)
            else -> null
        }

    @DrawableRes
    internal fun iconRes(spec: String, state: Int): Int {
        val icons = iconBase(spec)?.let { icons(it) } ?: return 0
        return when (state) {
            STATE_ACTIVE -> icons.on
            STATE_UNAVAILABLE -> icons.disabled
            else -> icons.off
        }
    }

    private fun labelRes(spec: String): Int =
        when (spec) {
            "wifi", "internet" -> R.string.smartisan_qs_label_wifi
            "cell" -> R.string.smartisan_qs_label_cell
            "airplane" -> R.string.smartisan_qs_label_airplane
            "bt" -> R.string.smartisan_qs_label_bt
            "dnd", "modes_dnd" -> R.string.smartisan_qs_label_dnd
            "night", "reduce_brightness" -> R.string.smartisan_qs_label_night
            "battery", "saver" -> R.string.smartisan_qs_label_battery
            "rotation" -> R.string.smartisan_qs_label_rotation
            "flashlight" -> R.string.smartisan_qs_label_flashlight
            "caffeine" -> R.string.smartisan_qs_label_caffeine
            "location" -> R.string.smartisan_qs_label_location
            "hotspot" -> R.string.smartisan_qs_label_hotspot
            "nfc" -> R.string.smartisan_qs_label_nfc
            "vpn" -> R.string.smartisan_qs_label_vpn
            "screenrecord" -> R.string.smartisan_qs_label_screenrecord
            "reading_mode" -> R.string.smartisan_qs_label_reading_mode
            else -> 0
        }

    /** Smartisan label for the tile; Wi-Fi shows the connected network name like A11. */
    internal fun label(context: Context, spec: String, ui: TileUiState): String {
        if ((spec == "wifi" || spec == "internet") && ui.state == STATE_ACTIVE) {
            if (ui.secondaryLabel.isNotBlank()) return ui.secondaryLabel
        }
        val id = labelRes(spec)
        return if (id != 0) context.getString(id) else ui.label
    }
}

/** Draws a (nine-patch) drawable stretched over the whole element, like View#setBackground. */
private fun DrawScope.drawStretched(drawable: Drawable) {
    drawIntoCanvas { canvas ->
        drawable.setBounds(0, 0, size.width.roundToInt(), size.height.roundToInt())
        drawable.draw(canvas.nativeCanvas)
    }
}

@Composable
private fun rememberDrawable(@DrawableRes res: Int): Drawable {
    val context = LocalContext.current
    return remember(res, context) { context.getDrawable(res)!!.mutate() }
}

/**
 * The toggles page: a 4-column grid of square tiles, the Smartisan brightness bar and, anchored at
 * the bottom, the round settings button.
 */
@Composable
fun SmartisanQsPanel(
    tiles: List<TileViewModel>,
    listening: () -> Boolean,
    brightness: BrightnessSliderViewModel?,
    modifier: Modifier = Modifier,
) {
    TileListener(tiles, listening)
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(
                    start = SmartisanQs.PanelHorizontalPadding,
                    end = SmartisanQs.PanelHorizontalPadding,
                    top = SmartisanQs.PanelTopPadding,
                )
    ) {
        tiles.chunked(SmartisanQs.COLUMNS).forEach { row ->
            Row(Modifier.fillMaxWidth().height(SmartisanQs.TileRowHeight)) {
                row.forEach { tile ->
                    SmartisanTile(tile, Modifier.weight(1f).fillMaxSize())
                }
                repeat(SmartisanQs.COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        if (brightness != null) {
            Spacer(Modifier.height(SmartisanQs.BrightnessTopMargin))
            SmartisanBrightnessBar(brightness)
        }
    }
}

@Composable
private fun SmartisanTile(tile: TileViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val resources = context.resources
    val uiState by
        produceState(tile.currentState.toUiState(resources), tile, resources) {
            tile.state.collect { value = it.toUiState(resources) }
        }
    val iconProvider by
        produceState(tile.currentState.toIconProvider(), tile) {
            tile.state.collect { value = it.toIconProvider() }
        }
    val spec = tile.spec.spec
    val active = uiState.state == STATE_ACTIVE
    val unavailable = uiState.state == STATE_UNAVAILABLE
    val airplane = SmartisanQs.isAirplane(spec)

    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val background =
        rememberDrawable(
            when {
                active && airplane && pressed -> R.drawable.smartisan_qs_tile_airplane_on_pressed
                active && airplane -> R.drawable.smartisan_qs_tile_airplane_on
                active && pressed -> R.drawable.smartisan_qs_tile_on_pressed
                active -> R.drawable.smartisan_qs_tile_on
                pressed -> R.drawable.smartisan_qs_tile_off_pressed
                else -> R.drawable.smartisan_qs_tile_off
            }
        )
    val tint =
        when {
            unavailable -> SmartisanQs.TintUnavailable
            active && airplane -> SmartisanQs.TintAirplane
            active -> SmartisanQs.TintActive
            else -> SmartisanQs.TintInactive
        }
    val label = SmartisanQs.label(context, spec, uiState)

    Box(
        modifier =
            modifier
                .drawBehind { drawStretched(background) }
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = !unavailable,
                    onClick = {
                        // Smartisan tiles toggle on tap; the A16 detail dialogs are long-press.
                        if (uiState.handlesSecondaryClick) tile.toggleClick()
                        else tile.mainClick(null)
                    },
                    onLongClick = { tile.settingsClick(null) },
                )
                .semantics {
                    contentDescription = uiState.accessibilityUiState.contentDescription
                    stateDescription = uiState.accessibilityUiState.stateDescription
                    role = Role.Button
                },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val smartisanIcon = SmartisanQs.iconRes(spec, uiState.state)
            if (smartisanIcon != 0) {
                Image(
                    painter = painterResource(smartisanIcon),
                    contentDescription = null,
                    modifier = Modifier.size(30.dp),
                )
            } else {
                // Tiles Smartisan never had: draw the A16 glyph in the Smartisan tint.
                val glyph =
                    remember(iconProvider, context) {
                        iconProvider.icon?.getDrawable(context)?.mutate()
                    }
                Box(
                    Modifier.size(30.dp).drawBehind {
                        if (glyph != null) {
                            val inset = (size.width * 0.25f).roundToInt()
                            glyph.setTint(tint.toArgb())
                            drawIntoCanvas { canvas ->
                                glyph.setBounds(
                                    inset,
                                    inset,
                                    size.width.roundToInt() - inset,
                                    size.height.roundToInt() - inset,
                                )
                                glyph.draw(canvas.nativeCanvas)
                            }
                        }
                    }
                )
            }
            Spacer(Modifier.height(4.dp))
            BasicText(
                text = label,
                style = TextStyle(color = tint, fontSize = 12.sp, textAlign = TextAlign.Center),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        }
    }
}

/**
 * A11 `BrightnessSeekBar` + `ToggleSeekBar`: a rounded bar with a sun icon and 40 tick images.
 * Ticks up to the current level are blue; at level 0 the bar and the remaining ticks turn grey.
 * Touching anywhere on the track seeks, like `vsb_touch_to_seek`.
 */
@Composable
fun SmartisanBrightnessBar(viewModel: BrightnessSliderViewModel, modifier: Modifier = Modifier) {
    val gamma = viewModel.currentBrightness.value
    if (gamma == BrightnessSliderViewModel.initialValue.value) return
    val min = viewModel.minBrightness.value
    val max = viewModel.maxBrightness.value
    val coroutineScope = rememberCoroutineScope()

    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val fraction =
        dragFraction ?: if (max > min) ((gamma - min).toFloat() / (max - min)).coerceIn(0f, 1f) else 0f
    val zero = fraction <= 0f

    val bg =
        rememberDrawable(
            if (zero) R.drawable.smartisan_qs_brightness_bg_normal
            else R.drawable.smartisan_qs_brightness_bg_active
        )
    val tickOn = rememberDrawable(R.drawable.smartisan_qs_brightness_tick_on)
    val tickOff =
        rememberDrawable(
            if (zero) R.drawable.smartisan_qs_brightness_tick_zero
            else R.drawable.smartisan_qs_brightness_tick_off
        )
    val icon =
        when {
            zero -> R.drawable.smartisan_qs_brightness_zero
            fraction < 0.5f -> R.drawable.smartisan_qs_brightness_low
            else -> R.drawable.smartisan_qs_brightness_high
        }

    fun gammaFor(f: Float) = (min + f.coerceIn(0f, 1f) * (max - min)).roundToInt()

    fun dragTo(f: Float, stop: Boolean) {
        dragFraction = if (stop) null else f.coerceIn(0f, 1f)
        val g = GammaBrightness(gammaFor(f))
        // No brightness mirror: Smartisan keeps the panel visible while dragging.
        coroutineScope.launch {
            viewModel.onDrag(if (stop) Drag.Stopped(g) else Drag.Dragging(g))
        }
    }

    val density = LocalDensity.current
    // A11 layout: icon 66 px at 39 px from the left, 12 px gap, 21 px "min" target, then ticks
    // 21 x 24 px each, then a 21 px "max" target.
    val tickWidth = (21 / 2.75f).dp
    val tickHeight = (24 / 2.75f).dp

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .height(SmartisanQs.BrightnessHeight)
                .drawBehind { drawStretched(bg) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.width((39 / 2.75f).dp))
        Image(
            painter = painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size((66 / 2.75f).dp),
        )
        Spacer(Modifier.width((12 / 2.75f).dp))
        Box(
            Modifier.width(tickWidth).fillMaxHeight().pointerInput(Unit) {
                detectTapGestures { dragTo(0f, stop = true) }
            }
        )
        Box(
            Modifier.weight(1f)
                .fillMaxHeight()
                .pointerInput(min, max) {
                    detectTapGestures { offset ->
                        dragTo(offset.x / size.width, stop = true)
                    }
                }
                .pointerInput(min, max) {
                    var current = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            current = offset.x / size.width
                            dragTo(current, stop = false)
                        },
                        onDragEnd = { dragTo(current, stop = true) },
                        onDragCancel = { dragTo(current, stop = true) },
                        onHorizontalDrag = { change, _ ->
                            current = change.position.x / size.width
                            dragTo(current, stop = false)
                        },
                    )
                }
                .semantics { contentDescription = "brightness" }
                .drawBehind {
                    val count = SmartisanQs.BRIGHTNESS_SECTIONS
                    val w = with(density) { tickWidth.toPx() }
                    val h = with(density) { tickHeight.toPx() }
                    // A11 ToggleSeekBar: offset = (track - w * count) / (count - 1).
                    val offset = ((size.width - w * count) / (count - 1)).coerceAtLeast(0f)
                    val top = (size.height - h) / 2f
                    val filled = fraction * count - 1f
                    drawIntoCanvas { canvas ->
                        for (i in 0 until count) {
                            val left = i * (offset + w)
                            val d = if (i <= filled) tickOn else tickOff
                            d.setBounds(
                                left.roundToInt(),
                                top.roundToInt(),
                                (left + w).roundToInt(),
                                (top + h).roundToInt(),
                            )
                            d.draw(canvas.nativeCanvas)
                        }
                    }
                }
        )
        Box(
            Modifier.width(tickWidth).fillMaxHeight().pointerInput(Unit) {
                detectTapGestures { dragTo(1f, stop = true) }
            }
        )
        Spacer(Modifier.width((39 / 2.75f).dp))
    }
}

/** A11 `smartisan_settings_button`: 60 dp round button that opens Settings. */
@Composable
fun SmartisanSettingsButton(onClick: (Expandable) -> Unit, modifier: Modifier = Modifier) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    ComposeExpandable(
        color = Color.Transparent,
        shape = CircleShape,
        modifier = modifier.size(60.dp),
        onClick = onClick,
        onClickLabel = stringResource(R.string.smartisan_qs_settings),
        interactionSource = interaction,
        defaultMinSize = false,
    ) {
        Image(
            painter =
                painterResource(
                    if (pressed) R.drawable.smartisan_qs_settings_button_pressed
                    else R.drawable.smartisan_qs_settings_button
                ),
            contentDescription = stringResource(R.string.smartisan_qs_settings),
            modifier = Modifier.fillMaxSize(),
        )
    }
}
