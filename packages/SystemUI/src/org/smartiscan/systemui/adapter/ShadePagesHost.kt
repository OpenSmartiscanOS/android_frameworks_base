package org.smartiscan.systemui.adapter

import android.content.res.Configuration
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.res.R
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import java.util.function.BiConsumer
import com.android.systemui.statusbar.notification.stack.ui.view.SharedNotificationContainer
import org.smartiscan.systemui.ShadePageTabs
import org.smartiscan.systemui.ShadeHeader
import org.smartiscan.systemui.ShadeBackdrop
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * Main-thread state shared by the two existing sibling containers. Keeps notification visibility,
 * alpha and parentage intact. Header motion/tint and content insets restore current native values.
 * Theme/setting publication waits for the current touch stream.
 */
object ShadePagesHost {
    private var root: FrameLayout? = null
    private var tabs: ShadePageTabs? = null
    private var header: ShadeHeader? = null
    private var backdrop: ShadeBackdrop? = null
    private var footer: View? = null
    private var carrier: android.widget.TextView? = null
    private var broom: android.widget.ImageView? = null
    private var clearAllVisible = false
    private var clearAll: View.OnClickListener? = null
    private var nativeHeader: View? = null
    private var nativeHeaderRowHeight = 0
    private var nativeHeaderAlpha = 1f
    private var refreshNativeHeader: Runnable? = null
    private var launchClock: Runnable? = null
    private var notificationScroll = 0
    private var nativeUpdate: BiConsumer<Boolean, Boolean>? = null
    private var style = StyleSnapshot()
    private var pendingStyle: StyleSnapshot? = null
    private var touchDownTime = -1L
    private var touching = false
    private var openingGesture = false
    private var twoFinger = false
    private var hasNotifications = false
    private var fraction = 0f
    private var compatible = false
    private val mounted = MutableStateFlow(false)
    val mountedState = mounted.asStateFlow()
    private val publishedStyle = MutableStateFlow(StyleSnapshot())
    val presentation = publishedStyle.asStateFlow()
    private var ready = false
    private var active = false
    private var tabsStyle: StyleSnapshot? = null
    private var paddedQs: View? = null
    private var nativeQsBottomPadding = 0
    private var quickSettings = false
    private var updatePosted = false
    private val accessibility = mutableMapOf<View, Int>()

    fun dump(pw: java.io.PrintWriter) {
        pw.println("shadePages active=$active switches=$quickSettings compatible=$compatible fraction=$fraction notificationScroll=$notificationScroll headerTop=$headerTop touching=$touching hasNotifications=$hasNotifications openingGesture=$openingGesture twoFinger=$twoFinger")
    }

    /** Notifications retain their empty/footer layout while the other page is displayed. */
    fun notificationQsExpansion(native: Flow<Float>): Flow<Float> =
        combine(native, mounted) { value, pages -> if (pages) 0f else value }

    fun notificationQsFullscreen(native: Flow<Boolean>): Flow<Boolean> =
        combine(native, mounted) { value, pages -> value && !pages }

    private val headerTop: Int
        get() = maxOf(style.statusBarHeightPx,
            root?.rootWindowInsets?.getInsets(WindowInsets.Type.statusBars())?.top ?: 0,
            root?.rootWindowInsets?.displayCutout?.safeInsetTop ?: 0)
    private val headerHeight: Int
        get() = headerTop + ((style.shade?.scale ?: 0f) * 200).roundToInt()

    /** A11 has no gap between the header and the first card (StackScrollAlgorithm scrim top padding). */
    @JvmStatic fun scrimTopPadding(native: Float): Float = if (active) 0f else native

    /** Native FooterView: its clear-all state and action, used by the A11 broom; the footer itself is hidden. */
    @JvmStatic fun clearAllVisible(visible: Boolean) {
        clearAllVisible = visible
        updateBroom()
    }
    @JvmStatic fun clearAllListener(listener: View.OnClickListener?) { clearAll = listener }

    /**
     * A11 SmartisanDismissView: the broom, bottom centre 83dp (207.5 design px) above the panel bottom, on the
     * notifications page while something can be cleared; it shows and scales with the panel expansion.
     */
    private fun updateBroom() {
        val b = broom ?: return
        val shown = active && !quickSettings && clearAllVisible
        b.visibility = if (shown) View.VISIBLE else View.INVISIBLE
        b.alpha = fraction
        b.scaleX = fraction
        b.scaleY = fraction
    }

    @JvmStatic fun notificationTop(native: Float): Float =
        if (active) headerHeight.toFloat() else native

    @JvmStatic fun notificationScrolled(position: Int) {
        notificationScroll = position.coerceAtLeast(0)
        updateHeaderMotion()
    }

    fun bindHeader(view: View, refresh: Runnable, clock: Runnable) {
        if (view.context.display?.displayId != 0) return
        nativeHeader = view
        view.findViewById<View>(R.id.clock)?.let { clock ->
            nativeHeaderRowHeight = clock.height
            clock.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                nativeHeaderRowHeight = bottom - top
                updateHeaderMotion()
            }
        }
        refreshNativeHeader = refresh
        launchClock = clock
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> alignRowEnd() }
    }

    /** View inside the native status row of the two pages (StatusIconStyle tints it with the A11 row colour). */
    @JvmStatic fun inStatusRow(view: View): Boolean {
        if (!active) return false
        val header = nativeHeader ?: return false
        var p: android.view.ViewParent? = view.parent
        while (p != null) { if (p === header) return true; p = p.parent }
        return false
    }

    /**
     * A11 status_bar_contents marginRight: irregular_status_bar_margin_right 72 + battery margin 7 = 79 design px
     * from the battery to the screen edge, as on the home status bar (StatusBarGeometry). The native system icon
     * group moves by translationX only; 0 again outside the two pages.
     */
    private fun alignRowEnd() {
        val header = nativeHeader as? android.view.ViewGroup ?: return
        val group = header.findViewById<View>(R.id.shade_header_system_icons) ?: return
        val battery = header.findViewById<View>(R.id.battery_meter_composable_view)
            ?.takeIf { it.isShown } ?: header.findViewById<View>(R.id.batteryRemainingIcon)?.takeIf { it.isShown }
        val scale = style.shade?.scale
        if (!active || battery == null || scale == null || header.width == 0) {
            if (group.translationX != 0f) group.translationX = 0f
            return
        }
        val r = android.graphics.Rect(0, 0, battery.width, battery.height)
        header.offsetDescendantRectToMyCoords(battery, r)
        // offsetDescendantRectToMyCoords uses left/top only, without translationX
        val untranslated = r.right.toFloat()
        val target = header.width - 79f * scale
        val dx = (target - untranslated).roundToInt().toFloat()
        if (group.translationX != dx) group.translationX = dx
    }

    fun headerForeground(native: Int) = if (active) style.shade?.statusColor ?: native else native

    /** The native clock and date of the status row give way to the carrier names (A11); TextAppearance restores. */
    @JvmStatic fun hideRowText(view: android.widget.TextView) {
        if (active) view.setTextColor(android.graphics.Color.TRANSPARENT)
    }

    /** Battery tint marker of the two-page status row (SmartiscanBattery uses the A11 row colour). */
    @JvmField val STATUS_ROW = com.android.systemui.statusbar.phone.domain.interactor.IsAreaDark { true }

    fun headerProgress(native: Float) = if (active) 0f else native
    fun headerScrollY(native: Int) = if (active) 0 else native
    fun headerAlpha(view: View, alpha: Float) {
        nativeHeaderAlpha = alpha
        if (!active) view.alpha = alpha else updateHeaderMotion()
    }

    private fun updateHeaderMotion() {
        val offset = if (quickSettings) -((root?.height ?: 0) * (1f - fraction))
            else -((root?.height ?: 0) * (1f - fraction)).coerceAtMost(headerHeight.toFloat()) - notificationScroll
        val opacity = if (quickSettings) 1f else
            ((headerHeight + offset) / headerHeight.coerceAtLeast(1)).coerceIn(0f, 1f)
        header?.translationY = offset
        header?.alpha = opacity
        carrier?.translationY = offset
        carrier?.alpha = opacity
        alignRowEnd()
        nativeHeader?.let {
            it.translationY = if (active) offset + (if (nativeHeaderRowHeight > 0) (headerTop - nativeHeaderRowHeight).coerceAtLeast(0) / 2f else 0f) else 0f
            it.alpha = if (active) opacity else nativeHeaderAlpha
        }
    }

    /** A11 NetworkNameGroup: one name per SIM, divider between. */
    private fun carrierText(names: List<String>) = names.joinToString(" | ")

    private fun removeDecoration(view: FrameLayout) {
        carrier?.let { view.removeView(it) }
        carrier = null
        broom?.let { view.removeView(it) }
        broom = null
        header?.let { view.removeView(it) }
        backdrop?.let { view.removeView(it) }
        footer?.let { view.removeView(it) }
        footer = null
        header = null
        backdrop = null
    }

    @JvmStatic fun isReady() = ready
    @JvmStatic fun isActive() = active
    @JvmStatic fun notifications() = active && !quickSettings
    @JvmStatic fun switches() = active && quickSettings

    @JvmStatic fun attach(view: FrameLayout) {
        if (view.context.display?.displayId != 0) return
        fraction = 0f
        compatible = false
        root = view
        view.repeatWhenAttached {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                launch {
                    StyleCache.state.collect { value ->
                        if (touching) pendingStyle = value else {
                            style = value
                            refresh()
                        }
                    }
                }
                launch {
                    ShadeClockCache.state.collect { header?.updateText(it) }
                }
                launch {
                    ShadeCarrierCache.state.collect { carrier?.text = carrierText(it) }
                }
            }
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { refresh() }
            override fun onViewDetachedFromWindow(v: View) {
                if (root !== view) return
                active = false
                mounted.value = false
                ready = false
                reserveContent(0)
                restoreAccessibility()
                tabs?.let { view.removeView(it) }
                tabs = null
                removeDecoration(view)
                updateHeaderMotion()
                touching = false
                pendingStyle = null
            }
        })
    }

    @JvmStatic fun bindNative(callback: BiConsumer<Boolean, Boolean>) {
        nativeUpdate = callback
    }

    @JvmStatic fun panel(expansion: Float, eligible: Boolean, notificationsPresent: Boolean) {
        fraction = expansion
        compatible = eligible
        hasNotifications = notificationsPresent
        refresh()
    }

    /** Called before dispatch, then after UP/CANCEL; switching only occurs outside dispatch. */
    @JvmStatic fun touch(event: MotionEvent, before: Boolean) {
        if (before && event.actionMasked == MotionEvent.ACTION_DOWN
                && event.downTime != touchDownTime) {
            touchDownTime = event.downTime
            touching = true
            openingGesture = fraction == 0f
            twoFinger = false
        }
        if (before && openingGesture && event.pointerCount > 1) {
            twoFinger = true
            if (active && !quickSettings) {
                quickSettings = true
                applyPages()
                notifyNative()
            }
        }
        if (!before && (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL)) {
            touching = false
            root?.post {
                if (!touching) pendingStyle?.let { style = it; pendingStyle = null; refresh() }
            }
        }
    }

    @JvmStatic fun hideInWindow(child: View): Boolean =
        active && child.display?.displayId == 0 && (child.id == R.id.scrim_behind ||
            child.id == R.id.scrim_notifications ||
            (quickSettings && child.id == R.id.shared_notification_container))

    @JvmStatic fun hideInQsContainer(child: View): Boolean =
        notifications() && child.display?.displayId == 0 && child.id == R.id.qs_frame

    private fun refresh() {
        val view = root ?: return
        publishedStyle.value = style
        ready = style.enabled && style.shade != null && style.qs != null && style.statusIcons.size == 23 && style.statusFont != null &&
            style.lightIconColor != null && style.darkIconColor != null && compatible &&
            view.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT &&
            view.resources.configuration.smallestScreenWidthDp < 600
        val next = ready && fraction > 0f
        val changed = next != active
        active = next
        mounted.value = active
        if (!active) {
            quickSettings = false
            tabs?.let { view.removeView(it) }
            tabs = null
            tabsStyle = null
            removeDecoration(view)
            reserveContent(0)
            restoreAccessibility()
        } else {
            if (changed) quickSettings = !hasNotifications || (openingGesture && twoFinger)
            val rebuild = tabsStyle !== style
            if (rebuild) {
                tabs?.let { view.removeView(it) }
                tabs = null
                removeDecoration(view)
            }
            if (tabs == null) {
                val shade = checkNotNull(style.shade)
                val scale = shade.scale
                val background = ShadeBackdrop(view.context, shade).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    addView(View(context).apply {
                        setBackgroundColor(android.graphics.Color.BLACK)
                    }, FrameLayout.LayoutParams(-1, headerTop))
                }
                val panel = view.findViewById<View>(R.id.notification_panel)
                view.addView(background, view.indexOfChild(panel).coerceAtLeast(0),
                    FrameLayout.LayoutParams(-1, -1))
                backdrop = background
                val top = ShadeHeader(view.context, shade)
                top.updateText(ShadeClockCache.state.value)
                top.onSearch = { pendingEntry("搜索", "Search") }
                top.onWeather = { pendingEntry("天气", "Weather") }
                top.onClockLongPress = { launchClock?.run() }
                view.addView(top, FrameLayout.LayoutParams(-1, (200 * scale).roundToInt()).apply {
                    topMargin = headerTop
                })
                header = top
                // A11 notification_panel_status_bar: carrier names on the left instead of the clock and date
                // (irregular_status_bar_margin_left 192 + network_name marginLeft 6; network_name_text_size 12dp =
                // 30 px at 400 dpi; bold; 0xB3FFFFFF), group at most network_name_group_max_width 432.
                val names = android.widget.TextView(view.context).apply {
                    typeface = shade.carrierFont
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 30 * scale)
                    setTextColor(shade.statusColor)
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    maxWidth = (432 * scale).roundToInt()
                    includeFontPadding = false
                    text = carrierText(ShadeCarrierCache.state.value)
                }
                view.addView(names, FrameLayout.LayoutParams(-2, headerTop).apply {
                    leftMargin = (198 * scale).roundToInt()
                })
                carrier = names
                val close = View(view.context).apply {
                    this.background = shade.artwork.getValue("system.shade.footer.background")
                        .newDrawable(resources).mutate()
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                view.addView(close, FrameLayout.LayoutParams(-1, (217.5f * scale).roundToInt(),
                    Gravity.BOTTOM).apply { bottomMargin = -(37.5f * scale).roundToInt() })
                footer = close
                shade.clearAll?.let { art ->
                    val b = android.widget.ImageView(view.context).apply {
                        setImageDrawable(art.newDrawable(resources).mutate())
                        isClickable = true
                        contentDescription = context.getString(R.string.accessibility_clear_all)
                        setOnClickListener { v -> clearAll?.onClick(v) }
                    }
                    view.addView(b, FrameLayout.LayoutParams(-2, -2,
                        Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                        bottomMargin = (207.5f * scale).roundToInt()
                    })
                    broom = b
                }
                val bar = ShadePageTabs(view.context, shade)
                val bottom = view.rootWindowInsets?.getInsets(WindowInsets.Type.navigationBars())?.bottom ?: 0
                view.addView(bar, FrameLayout.LayoutParams(-1, (75 * scale).toInt(), Gravity.BOTTOM).apply {
                    leftMargin = (30 * scale).toInt()
                    rightMargin = leftMargin
                    bottomMargin = maxOf(bottom, (73 * scale).roundToInt())
                })
                tabs = bar
                tabsStyle = style
                notifyNative()
                reserveContent((180 * scale).roundToInt())
                bar.onPageSelected = { qs ->
                    view.post {
                        if (active && quickSettings != qs) {
                            quickSettings = qs
                            applyPages()
                            notifyNative()
                        }
                    }
                }
            }
            backdrop?.expansion = fraction
            updateBroom()
            footer?.alpha = fraction
            footer?.translationY = view.height * (1f - fraction)
            tabs?.alpha = fraction
            tabs?.translationY = view.height * (1f - fraction)
            if (changed || rebuild) applyPages()
        }
        updateHeaderMotion()
        if (changed || (active && tabsStyle !== style)) {
            view.invalidate()
            view.findViewById<View>(R.id.notification_container_parent)?.invalidate()
            notifyNative()
        }
    }

    private fun pendingEntry(chinese: String, english: String) {
        val context = root?.context ?: return
        val text = if (context.resources.configuration.locales[0].language == "zh")
            "$chinese：待实现" else "$english: not implemented yet"
        android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun reserveContent(inset: Int) {
        val view = root ?: return
        view.findViewById<SharedNotificationContainer>(R.id.shared_notification_container)
            ?.setSmartiscanBottomInset(inset)
        val qs = view.findViewById<View>(R.id.qs_frame) ?: return
        if (inset != 0 && paddedQs !== qs) {
            paddedQs = qs
            nativeQsBottomPadding = qs.paddingBottom
        }
        if (paddedQs === qs) {
            val bottom = nativeQsBottomPadding + inset
            if (qs.paddingBottom != bottom) {
                qs.setPadding(qs.paddingLeft, qs.paddingTop, qs.paddingRight, bottom)
            }
            if (inset == 0) paddedQs = null
        }
    }

    private fun applyPages() {
        val view = root ?: return
        tabs?.select(quickSettings)
        updateBroom()
        updateHeaderMotion()
        accessibility(view.findViewById(R.id.shared_notification_container), quickSettings)
        accessibility(view.findViewById(R.id.qs_frame), !quickSettings)
        view.invalidate()
        view.findViewById<View>(R.id.notification_container_parent)?.invalidate()
    }

    private fun accessibility(view: View?, hide: Boolean) {
        if (view == null) return
        if (hide) {
            accessibility.putIfAbsent(view, view.importantForAccessibility)
            view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        } else accessibility.remove(view)?.let { view.importantForAccessibility = it }
    }

    private fun restoreAccessibility() {
        accessibility.forEach { (view, value) -> view.importantForAccessibility = value }
        accessibility.clear()
    }

    private fun notifyNative() {
        if (updatePosted) return
        updatePosted = true
        root?.post {
            updatePosted = false
            nativeUpdate?.accept(active, quickSettings)
            refreshNativeHeader?.run()
            updateHeaderMotion()
        }
    }
}
