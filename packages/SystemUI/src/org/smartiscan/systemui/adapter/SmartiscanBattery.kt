package org.smartiscan.systemui.adapter

import android.graphics.Rect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.systemui.common.ui.compose.load
import com.android.systemui.statusbar.phone.domain.interactor.IsAreaDark
import com.android.systemui.statusbar.pipeline.battery.ui.viewmodel.BatteryViewModel
import org.smartiscan.systemui.BatteryPresentation
import org.smartiscan.systemui.BatteryView

/** Host bridge. No settings, file reads or IPC. */
@Composable
fun SmartiscanBattery(
    viewModel: BatteryViewModel,
    modifier: Modifier,
    isDarkProvider: () -> IsAreaDark,
): Boolean {
    val cache by StyleCache.state.collectAsStateWithLifecycle()
    val level = viewModel.level
    if (!cache.enabled || level == null) return false
    val rawStatus by StyleCache.batteryStatus.collectAsStateWithLifecycle()
    val status = rawStatus ?: return false
    val powerSave by viewModel.interactor.powerSave.collectAsStateWithLifecycle(false)
    val state = BatteryPresentation(level, status.charging, status.plugged, status.full, powerSave)
    if (state.powerSave && state.showPlug && cache.powerSaveColor == null) return false
    val levelArt = cache.battery[state.levelKey] ?: return false
    val fillArt = cache.battery[state.backgroundKey] ?: return false
    val context = LocalContext.current
    val art = remember(levelArt, fillArt, context) {
        Pair(levelArt.newDrawable(context.resources).mutate(),
            fillArt.newDrawable(context.resources).mutate())
    }
    var bounds by remember { mutableStateOf(Rect()) }
    val area = isDarkProvider()
    val themeTint = if (area === ShadePagesHost.STATUS_ROW) cache.shade?.statusColor
        else StyleCache.iconColor(area.isDarkTheme(bounds))
    if (!state.powerSave && state.displayLevel > 10 && themeTint == null) return false
    val tint = themeTint ?: 0
    val description = viewModel.contentDescription.load() ?: ""
    AndroidView(
        factory = { BatteryView(it) },
        modifier = modifier.onLayoutRectChanged {
            bounds = with(it.boundsInScreen) { Rect(left, top, right, bottom) }
        },
        update = { it.bind(state, art.first, art.second, description, tint, cache.powerSaveColor) },
    )
    return true
}
