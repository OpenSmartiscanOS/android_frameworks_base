package org.smartiscan.systemui

import android.content.Context
import android.graphics.Typeface
import android.util.AttributeSet
import android.widget.TextView

/**
 * Text of the Smartisan notification layout (smartiscan_notification): the theme font, which RemoteViews cannot
 * set. Created only by the SystemUI layout factory while that layout is inflated; [style] is published by the
 * adapter before any of these layouts are built.
 */
class NotificationText(context: Context, attrs: AttributeSet?) : TextView(context, attrs) {
    init {
        style?.let { s ->
            typeface = if (id in ACTIONS) s.actionFont else s.textFont
        }
    }

    companion object {
        @Volatile @JvmStatic var style: NotificationStyle? = null
        private val ACTIONS = intArrayOf(R.id.smartiscan_notification_action0, R.id.smartiscan_notification_action1,
            R.id.smartiscan_notification_action2).toSet()
    }
}

/** Theme values of the A11 notification card, decoded on the style worker (StyleRuntime). */
data class NotificationStyle(
    val scale: Float,
    val textFont: Typeface,
    val actionFont: Typeface,
    val titleColor: Int,
    val timeColor: Int,
    val textColor: Int,
    val actionColor: Int,
    val iconTint: Int,
    val iconCircle: Int,
    val iconStroke: Int,
    val cardColor: Int,
    val dividerColor: Int,
    /** The cards stacked behind a collapsed group (measured on the A11 reference: 240 grey). */
    val stackColor: Int,
    /** A11 notification_material_bg edge: 1 px #1f000000. */
    val edgeColor: Int,
)
