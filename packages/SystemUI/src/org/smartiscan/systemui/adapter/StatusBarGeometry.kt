package org.smartiscan.systemui.adapter

import android.view.Surface
import android.view.View

/** Main-thread publication and lifecycle callbacks; height lookup only reads memory. */
object StatusBarGeometry {
    private var portraitHeight = 0
    private var portraitContentEnd = 0
    private val listeners = linkedSetOf<Runnable>()

    internal fun publish(style: StyleSnapshot) {
        val next = if (style.enabled && style.statusIcons.size == 23 &&
            style.statusFont != null && style.lightIconColor != null &&
            style.darkIconColor != null) style.statusBarHeightPx else 0
        val nextEnd = if (next != 0) style.statusBarContentEndPx else 0
        if (next == portraitHeight && nextEnd == portraitContentEnd) return
        portraitHeight = next
        portraitContentEnd = nextEnd
        listeners.toList().forEach { it.run() }
    }

    @JvmStatic fun height(nativeHeight: Int, rotation: Int): Int =
        if (rotation == Surface.ROTATION_0 || rotation == Surface.ROTATION_180)
            maxOf(nativeHeight, portraitHeight) else nativeHeight

    /** Native container paddings are already inside this inset. Keep cutout/privacy minima. */
    fun contentEnd(nativeInset: Int, innerPadding: Int, rotation: Int): Int =
        if (rotation == Surface.ROTATION_0 || rotation == Surface.ROTATION_180)
            maxOf(nativeInset, portraitContentEnd - innerPadding) else nativeInset

    @JvmStatic fun addListener(callback: Runnable) {
        if (listeners.add(callback)) callback.run()
    }
    @JvmStatic fun removeListener(callback: Runnable) { listeners.remove(callback) }

    @JvmStatic fun observe(view: View, callback: Runnable) {
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { addListener(callback) }
            override fun onViewDetachedFromWindow(v: View) { removeListener(callback) }
        })
        if (view.isAttachedToWindow) addListener(callback)
    }
}
