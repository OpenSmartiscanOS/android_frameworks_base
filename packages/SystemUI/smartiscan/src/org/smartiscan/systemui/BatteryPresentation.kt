package org.smartiscan.systemui

/** Primitive snapshot from the host; contains no SystemUI or Binder dependencies. */
data class BatteryPresentation(
    val level: Int,
    val charging: Boolean,
    val plugged: Boolean,
    val full: Boolean,
    val powerSave: Boolean,
) {
    val displayLevel: Int get() = level.coerceIn(1, 100)
    val showPlug: Boolean get() = plugged && full
    val family: String get() = if (powerSave) "power_save" else "normal"
    val levelKey: String get() = if (showPlug) "system.statusbar.battery.full"
        else "system.statusbar.battery.$family.level_$displayLevel"
    val backgroundKey: String get() = when {
        powerSave -> "system.statusbar.battery.power_save.background"
        displayLevel <= 10 -> "system.statusbar.battery.low.background"
        else -> "system.statusbar.battery.normal.background"
    }
}
