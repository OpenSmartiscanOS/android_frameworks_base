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

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.android.internal.policy.SystemBarUtils
import com.android.systemui.res.R
import kotlin.math.roundToInt

/**
 * Smartisan OS shade header, ported from A11 `SmartisanStatusBarExpandedHeader`
 * (`status_bar_expanded_header.xml`): under a black status bar strip, a 71 dp row with a large
 * light clock, AM/PM above weekday + date, and a search button behind a thin divider.
 *
 * The status bar strip itself only paints black; carrier name, status icons and battery are the
 * A16 shade header views, positioned into the strip by `res/xml/smartisan_shade_header.xml`.
 */
object SmartisanShadeHeader {
    /** A11 `status_bar_header_inner_height`. */
    val RowHeight: Dp = 71.dp

    private const val TAG = "SmartisanShadeHeader"

    /** A11 `TextAppearance.StatusBar.Expanded.Clock` / `.Date` colors. */
    private const val CLOCK_COLOR = 0x80000000.toInt()
    private const val DATE_COLOR = 0x66000000

    /** Total header height in px: status bar strip plus the clock row. */
    @JvmStatic
    fun heightPx(context: Context): Int =
        SystemBarUtils.getStatusBarHeight(context) +
            (RowHeight.value * context.resources.displayMetrics.density).roundToInt()

    internal fun launchSearch(context: Context, collapse: () -> Unit) {
        // A11: GLOBAL_SEARCH into Smartisan quick search, keeping the voice-type extra.
        val intent =
            Intent("android.search.action.GLOBAL_SEARCH")
                .setComponent(
                    ComponentName(
                        "com.smartisanos.quicksearch",
                        "com.android.quicksearchbox.SearchActivity",
                    )
                )
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("VoiceType", 1)
        start(context, intent, collapse)
    }

    internal fun launchClock(context: Context, collapse: () -> Unit) {
        val intent =
            Intent()
                .setComponent(
                    ComponentName("com.smartisanos.clock", "com.smartisanos.clock.activity.ClockActivity")
                )
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("show_tab_at", 0)
        start(context, intent, collapse)
    }

    private fun start(context: Context, intent: Intent, collapse: () -> Unit) {
        try {
            collapse()
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot start ${intent.component}", e)
        }
    }

    internal fun textClock(
        context: Context,
        format12: String,
        format24: String,
        sizeSp: Float,
        color: Int,
        weight: Int,
    ): TextClock =
        TextClock(context).apply {
            format12Hour = format12
            format24Hour = format24
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            typeface = Typeface.create(null as Typeface?, weight, false)
            includeFontPadding = true
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            isSingleLine = true
        }

    internal fun clockColor() = CLOCK_COLOR

    internal fun dateColor() = DATE_COLOR
}

@Composable
fun SmartisanShadeHeaderContent(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    // A11 GenericUtil.collapsePanels before launching from the header.
    val collapse: () -> Unit = {
        context.getSystemService(StatusBarManager::class.java)?.collapsePanels()
    }
    val density = LocalDensity.current
    val statusBarHeight =
        remember(context) { with(density) { SystemBarUtils.getStatusBarHeight(context).toDp() } }
    val headerBg = remember(context) { context.getDrawable(R.drawable.smartisan_header_bg)!! }
    val shadow = remember(context) { context.getDrawable(R.drawable.smartisan_header_shadow)!! }

    Column(modifier = modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(statusBarHeight).drawBehind { drawRect(Color.Black) })
        Row(
            modifier =
                Modifier.fillMaxWidth().height(SmartisanShadeHeader.RowHeight).drawBehind {
                    drawIntoCanvas { canvas ->
                        headerBg.setBounds(0, 0, size.width.roundToInt(), size.height.roundToInt())
                        headerBg.draw(canvas.nativeCanvas)
                        // notification_header_panel_shadow under the header (header_panel.xml).
                        val shadowHeight = shadow.intrinsicHeight.coerceAtLeast(1)
                        shadow.setBounds(
                            0,
                            size.height.roundToInt(),
                            size.width.roundToInt(),
                            size.height.roundToInt() + shadowHeight,
                        )
                        shadow.draw(canvas.nativeCanvas)
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Large clock: 40 sp, weight 300, padding 20 dp left / 4 dp top. Long press opens Clock.
            AndroidView(
                factory = { ctx ->
                    SmartisanShadeHeader.textClock(
                            ctx,
                            format12 = "h:mm",
                            format24 = "H:mm",
                            sizeSp = 40f,
                            color = SmartisanShadeHeader.clockColor(),
                            weight = 300,
                        )
                        .apply {
                            setOnLongClickListener {
                                SmartisanShadeHeader.launchClock(ctx, collapse)
                                true
                            }
                        }
                },
                modifier =
                    Modifier.padding(start = 20.dp, top = 4.dp).wrapContentSize().fillMaxHeight(),
            )
            Column(
                modifier = Modifier.padding(start = 11.dp, top = 4.dp).weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                AndroidView(
                    factory = { ctx ->
                        SmartisanShadeHeader.textClock(
                            ctx,
                            format12 = "a",
                            format24 = "",
                            sizeSp = 12f,
                            color = SmartisanShadeHeader.dateColor(),
                            weight = 400,
                        )
                    },
                    modifier = Modifier.padding(end = 4.dp),
                )
                Row {
                    AndroidView(
                        factory = { ctx ->
                            SmartisanShadeHeader.textClock(
                                ctx,
                                format12 = "EEE",
                                format24 = "EEE",
                                sizeSp = 12f,
                                color = SmartisanShadeHeader.dateColor(),
                                weight = 400,
                            )
                        }
                    )
                    AndroidView(
                        factory = { ctx ->
                            SmartisanShadeHeader.textClock(
                                ctx,
                                format12 = "MM.dd",
                                format24 = "MM.dd",
                                sizeSp = 12f,
                                color = SmartisanShadeHeader.dateColor(),
                                weight = 400,
                            )
                        },
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
            Image(
                painter = painterResource(R.drawable.smartisan_header_search_line),
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.size(width = 2.dp, height = 30.dp),
            )
            val interaction = remember { MutableInteractionSource() }
            val pressed by interaction.collectIsPressedAsState()
            Image(
                painter =
                    painterResource(
                        if (pressed) R.drawable.smartisan_header_search_pressed
                        else R.drawable.smartisan_header_search
                    ),
                contentDescription = context.getString(android.R.string.search_go),
                contentScale = ContentScale.FillBounds,
                modifier =
                    Modifier.size(width = 48.dp, height = 30.dp)
                        .combinedClickable(
                            interactionSource = interaction,
                            indication = null,
                            onClick = { SmartisanShadeHeader.launchSearch(context, collapse) },
                        ),
            )
        }
    }
}
