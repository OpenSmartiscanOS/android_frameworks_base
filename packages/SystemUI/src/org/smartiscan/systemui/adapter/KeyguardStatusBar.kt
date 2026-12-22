package org.smartiscan.systemui.adapter

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.res.R
import com.android.systemui.statusbar.notification.icon.ui.viewmodel.NotificationIconContainerStatusBarViewModel
import com.android.systemui.statusbar.policy.Clock
import javax.inject.Inject
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * P1.4: A11 shows the normal status bar on the lockscreen (clock and notification icons on the left). The A16
 * shade window covers the status bar window, so while the A11 lockscreen is active the keyguard status bar
 * shows a themed Clock and its own notification icons in place of the carrier text.
 */
class KeyguardStatusBar @Inject constructor(
    private val iconsViewModel: NotificationIconContainerStatusBarViewModel,
    @Background private val bgContext: CoroutineContext,
    @Application private val scope: CoroutineScope,
) {
    private var job: Job? = null
    private val drawables = HashMap<String, Pair<Icon, Drawable>>() // main thread

    fun bind(bar: ViewGroup, carrier: View) {
        job?.cancel()
        val row = bar.findViewById<LinearLayout>(org.smartiscan.systemui.R.id.smartiscan_keyguard_clock) ?: return
        val clock = row.getChildAt(0) as Clock
        val icons = row.getChildAt(1) as LinearLayout
        job = scope.launch {
            launch {
                // A11 wallpaper-only mode hides the status bar (Utils.hideStatusBar).
                // Only on changes: native KeyguardStatusBarViewController owns the alpha otherwise.
                KeyguardUi.pure.drop(1).collect { pure ->
                    bar.animate().alpha(if (pure) 0f else 1f).setDuration(200).start()
                }
            }
            combine(KeyguardCache.state, StyleCache.state, iconsViewModel.icons) { k, _, data -> k.active to data }
                .collect { (active, data) ->
                    row.visibility = if (active) View.VISIBLE else View.GONE
                    updateHeight(bar)
                    carrier.visibility = if (active) View.GONE else View.VISIBLE
                    (bar as? com.android.systemui.statusbar.phone.KeyguardStatusBarView)?.smartiscanRefreshVisibilities()
                    if (!active) { icons.removeAllViews(); drawables.clear(); return@collect }
                    val visible = data.visibleIcons.take(data.iconLimit.coerceAtLeast(0))
                    val loaded = withContext(bgContext) {
                        visible.map { info ->
                            val cached = drawables[info.notifKey]
                            info.notifKey to (if (cached != null && cached.first === info.sourceIcon) cached.second
                                else info.sourceIcon.loadDrawable(bar.context))
                        }
                    }
                    drawables.keys.retainAll(visible.map { it.notifKey }.toSet())
                    visible.zip(loaded).forEach { (info, d) -> d.second?.let { drawables[info.notifKey] = info.sourceIcon to it } }
                    val tint = StyleCache.iconColor(true) ?: clock.currentTextColor
                    // A11 reference: ~27 px glyphs, 12-16 px apart, 14 px after the clock (design px).
                    val scale = org.smartiscan.ui.Design.scale(bar.context)
                    val size = (ICON_BOX * scale).toInt()
                    val margin = (ICON_GAP * scale).toInt()
                    icons.removeAllViews()
                    for ((_, d) in loaded) {
                        val drawable = d?.constantState?.newDrawable(bar.resources)?.mutate() ?: continue
                        drawable.setTint(tint)
                        icons.addView(ImageView(bar.context).apply {
                            setImageDrawable(drawable)
                            scaleType = ImageView.ScaleType.FIT_CENTER
                        }, LinearLayout.LayoutParams(size, size).apply { marginEnd = margin })
                    }
                }
        }
    }

    private fun updateHeight(bar: ViewGroup) {
        val lp = bar.layoutParams ?: return
        val h = height(com.android.systemui.util.Utils.getStatusBarHeaderHeightKeyguard(bar.context))
        if (lp.height != h) bar.layoutParams = lp.apply { height = h }
    }

    fun unbind() {
        job?.cancel()
        job = null
    }

    companion object {
        private const val ICON_BOX = 32f
        private const val ICON_GAP = 8f

        /** KeyguardStatusBarView height: the A11 status bar height (StyleRuntime) while active. */
        @JvmStatic
        fun height(nativeHeight: Int): Int {
            if (!KeyguardCache.state.value.active) return nativeHeight
            return maxOf(nativeHeight, StyleCache.state.value.statusBarHeightPx)
        }

        /** From KeyguardStatusBarView.onFinishInflate: the hidden clock row, left of the system icons. */
        @JvmStatic
        fun inflate(bar: RelativeLayout) {
            val context: Context = bar.context
            val row = LinearLayout(context).apply {
                id = org.smartiscan.systemui.R.id.smartiscan_keyguard_clock
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = View.GONE
            }
            val clock = Clock(context, null).apply {
                setTextAppearance(R.style.TextAppearance_StatusBar_Default)
                isSingleLine = true
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPaddingRelative(context.resources.getDimensionPixelSize(R.dimen.status_bar_left_clock_starting_padding), 0,
                    context.resources.getDimensionPixelSize(R.dimen.status_bar_left_clock_end_padding), 0)
            }
            row.addView(clock, LinearLayout.LayoutParams(-2, -1))
            row.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }, LinearLayout.LayoutParams(-2, -1))
            bar.addView(row, RelativeLayout.LayoutParams(-2, -1).apply {
                // Home status bar: status_bar_contents paddingStart.
                marginStart = context.resources.getDimensionPixelSize(R.dimen.status_bar_padding_start)
                addRule(RelativeLayout.ALIGN_PARENT_START)
                addRule(RelativeLayout.START_OF, R.id.status_icon_area)
            })
            StatusBarStyles.bindClocks(clock)
        }
    }
}
