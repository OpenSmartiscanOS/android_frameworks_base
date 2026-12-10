package org.smartiscan.systemui

import android.graphics.Typeface
import android.graphics.drawable.Drawable

/** Created on the style worker; complete optional set, never looked up while drawing. */
data class ShadeStyle(
    val scale: Float,
    val artwork: Map<String, Drawable.ConstantState>,
    val clockFont: Typeface,
    val textFont: Typeface,
    val clockColor: Int,
    val dateColor: Int,
    val tabColor: Int,
    val panelColor: Int,
    /** Carrier name and icons of the black status row (A11 0xB3FFFFFF). */
    val statusColor: Int,
    /** A11 network_info network_name: bold. */
    val carrierFont: Typeface,
)

data class ShadeHeaderText(val clock: String, val day: String, val date: String, val amPm: String?)
