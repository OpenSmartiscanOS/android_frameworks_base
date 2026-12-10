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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import java.util.function.BiConsumer
import com.android.systemui.statusbar.notification.stack.ui.view.SharedNotificationContainer
import org.smartiscan.systemui.ShadePageTabs

/**
 * Main-thread state shared by the two existing sibling containers. Never changes native visibility,
 * alpha or parentage. Reserves the tab strip in the existing content containers. Theme/setting publication waits for the current touch stream.
 */
object ShadePagesHost {
    private var root: FrameLayout? = null
    private var tabs: ShadePageTabs? = null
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
    private var ready = false
    private var active = false
    private var tabsStyle: StyleSnapshot? = null
    private var paddedQs: View? = null
    private var nativeQsBottomPadding = 0
    private var quickSettings = false
    private var updatePosted = false
    private val accessibility = mutableMapOf<View, Int>()

    fun dump(pw: java.io.PrintWriter) {
        pw.println("shadePages active=$active switches=$quickSettings compatible=$compatible fraction=$fraction touching=$touching hasNotifications=$hasNotifications openingGesture=$openingGesture twoFinger=$twoFinger")
    }

    /** Notifications retain their empty/footer layout while the other page is displayed. */
    fun notificationQsExpansion(native: Flow<Float>): Flow<Float> =
        combine(native, mounted) { value, pages -> if (pages) 0f else value }

    fun notificationQsFullscreen(native: Flow<Boolean>): Flow<Boolean> =
        combine(native, mounted) { value, pages -> value && !pages }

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
                StyleCache.state.collect { value ->
                    if (touching) pendingStyle = value else {
                        style = value
                        refresh()
                    }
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
        switches() && child.display?.displayId == 0 && child.id == R.id.shared_notification_container

    @JvmStatic fun hideInQsContainer(child: View): Boolean =
        notifications() && child.display?.displayId == 0 && child.id == R.id.qs_frame

    private fun refresh() {
        val view = root ?: return
        ready = style.enabled && style.statusIcons.size == 23 && style.statusFont != null &&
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
            reserveContent(0)
            restoreAccessibility()
        } else {
            if (changed) quickSettings = !hasNotifications || (openingGesture && twoFinger)
            val rebuild = tabsStyle !== style
            if (rebuild) {
                tabs?.let { view.removeView(it) }
                tabs = null
            }
            if (tabs == null) {
                val scale = style.statusBarHeightPx / 120f
                val bar = ShadePageTabs(view.context, scale, style.statusFont)
                val bottom = view.rootWindowInsets?.getInsets(WindowInsets.Type.navigationBars())?.bottom ?: 0
                view.addView(bar, FrameLayout.LayoutParams(-1, (75 * scale).toInt(), Gravity.BOTTOM).apply {
                    leftMargin = (30 * scale).toInt()
                    rightMargin = leftMargin
                    bottomMargin = bottom + (30 * scale).toInt()
                })
                tabs = bar
                tabsStyle = style
                reserveContent((105 * scale).toInt())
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
            tabs?.alpha = fraction
            tabs?.translationY = view.height * (1f - fraction)
            if (changed || rebuild) applyPages()
        }
        if (changed) {
            view.invalidate()
            view.findViewById<View>(R.id.notification_container_parent)?.invalidate()
            notifyNative()
        }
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
        }
    }
}
