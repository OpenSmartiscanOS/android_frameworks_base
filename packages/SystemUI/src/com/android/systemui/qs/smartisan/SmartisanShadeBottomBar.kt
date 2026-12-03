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
import android.content.Context
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.android.systemui.res.R
import com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout

/**
 * Bottom of the Smartisan OS shade, ported from A11 `close_drag_panel.xml`
 * (`NotificationWidgetSwitchGroup` / `SwitchItem`) and `smartisan_notification_dismiss_all.xml`:
 * the 「通知 | 开关」 tabs in the drag handle, and the round clear-all button above them on the
 * notifications page. The toggles page draws its settings button in compose at the same spot.
 *
 * Visibility, alpha and the selected tab are driven by `ShadeHeaderController` so the bar follows
 * the shade exactly like the header.
 */
class SmartisanShadeBottomBar
@JvmOverloads
constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = (v * density).toInt()

    private val handle = View(context)
    private val notificationsTab: Tab
    private val togglesTab: Tab
    private val clearAll = ImageView(context)
    private var navInset = 0
    private var togglesSelected = false

    private class Tab(context: Context, val title: TextView, val icon: ImageView) :
        LinearLayout(context)

    init {
        clipChildren = false
        clipToPadding = false

        handle.setBackgroundResource(R.drawable.smartisan_shade_handle)
        addView(handle, LayoutParams(LayoutParams.MATCH_PARENT, 0, Gravity.BOTTOM))

        val tabs = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        notificationsTab =
            makeTab(R.string.smartisan_tab_notifications) {
                context.getSystemService(StatusBarManager::class.java)?.expandNotificationsPanel()
            }
        togglesTab =
            makeTab(R.string.smartisan_tab_toggles) {
                context.getSystemService(StatusBarManager::class.java)?.expandSettingsPanel()
            }
        tabs.addView(notificationsTab, LinearLayout.LayoutParams(0, dp(30f), 1f))
        tabs.addView(togglesTab, LinearLayout.LayoutParams(0, dp(30f), 1f))
        addView(
            tabs,
            LayoutParams(LayoutParams.MATCH_PARENT, dp(30f), Gravity.BOTTOM).apply {
                leftMargin = dp(12f)
                rightMargin = dp(12f)
            },
        )

        clearAll.setImageResource(R.drawable.smartisan_clear_all)
        clearAll.contentDescription = context.getString(R.string.accessibility_clear_all)
        clearAll.setOnTouchListener { v, event ->
            (v as ImageView).setImageResource(
                if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN)
                    R.drawable.smartisan_clear_all_pressed
                else R.drawable.smartisan_clear_all
            )
            false
        }
        clearAll.setOnClickListener {
            rootView
                .findViewById<NotificationStackScrollLayout>(R.id.notification_stack_scroller)
                ?.clearAllNotifications(/* hideSilentSection= */ true)
        }
        addView(
            clearAll,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or
                Gravity.CENTER_HORIZONTAL),
        )
        updateTabs()
        relayoutForInsets()
    }

    private fun makeTab(titleRes: Int, onClick: () -> Unit): Tab {
        val title =
            TextView(context).apply {
                setText(titleRes)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(0x66000000)
                isSingleLine = true
            }
        val icon = ImageView(context)
        return Tab(context, title, icon).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(icon, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8f) })
            addView(title)
            isClickable = true
            contentDescription = title.text
            setOnClickListener { onClick() }
        }
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val nav = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
        if (nav != navInset) {
            navInset = nav
            relayoutForInsets()
        }
        return insets
    }

    /**
     * A11 geometry: tabs end at the top of the navigation bar, the handle starts 12 dp above the
     * tabs, and the round button's centre is 115 dp above the navigation bar (83 dp margin + half
     * of the 65 dp image).
     */
    private fun relayoutForInsets() {
        (getChildAt(1).layoutParams as LayoutParams).bottomMargin = navInset
        (handle.layoutParams as LayoutParams).height = navInset + dp(30f + 12f + 45f)
        (clearAll.layoutParams as LayoutParams).bottomMargin = navInset + dp(83f)
        requestLayout()
    }

    /** Called by ShadeHeaderController with the QQS <-> QS expansion. */
    fun setQsExpansion(fraction: Float) {
        val toggles = fraction >= 0.5f
        if (toggles != togglesSelected) {
            togglesSelected = toggles
            updateTabs()
        }
    }

    private fun updateTabs() {
        bindTab(
            notificationsTab,
            selected = !togglesSelected,
            bg = R.drawable.smartisan_tab_notifications,
            bgChecked = R.drawable.smartisan_tab_notifications_checked,
            icon = R.drawable.smartisan_tab_notifications_icon,
            iconChecked = R.drawable.smartisan_tab_notifications_icon_checked,
        )
        bindTab(
            togglesTab,
            selected = togglesSelected,
            bg = R.drawable.smartisan_tab_toggles,
            bgChecked = R.drawable.smartisan_tab_toggles_checked,
            icon = R.drawable.smartisan_tab_toggles_icon,
            iconChecked = R.drawable.smartisan_tab_toggles_icon_checked,
        )
        clearAll.visibility = if (togglesSelected) View.GONE else View.VISIBLE
    }

    private fun bindTab(tab: Tab, selected: Boolean, bg: Int, bgChecked: Int, icon: Int,
        iconChecked: Int) {
        tab.setBackgroundResource(if (selected) bgChecked else bg)
        tab.icon.setImageResource(if (selected) iconChecked else icon)
        tab.isSelected = selected
    }

    companion object {
        @JvmStatic
        fun isEnabled(context: Context): Boolean =
            context.resources.getBoolean(R.bool.config_smartisanShade)
    }
}
