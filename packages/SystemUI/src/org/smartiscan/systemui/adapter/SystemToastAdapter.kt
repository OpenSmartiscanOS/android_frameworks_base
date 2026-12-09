package org.smartiscan.systemui.adapter

import android.content.Context
import com.android.systemui.plugins.ToastPlugin
import org.smartiscan.systemui.SystemToast

/** U.3: the only ToastPlugin dependency; visual implementation uses public SDK APIs. */
object SystemToastAdapter {
    @JvmStatic
    fun create(context: Context, text: CharSequence, userId: Int): ToastPlugin.Toast? {
        val cached = StyleCache.state.value
        if (!cached.enabled || cached.userId != userId) return null
        val style = cached.toast ?: return null
        val presentation = SystemToast(context, text, style)
        return object : ToastPlugin.Toast {
            override fun getView() = presentation.view
            override fun getGravity() = presentation.gravity
            override fun getYOffset() = presentation.yOffset
            override fun getXOffset() = 0
            override fun getHorizontalMargin() = 0
            override fun getVerticalMargin() = 0
            override fun getInAnimation() = presentation.enter()
            override fun getOutAnimation() = presentation.exit()
        }
    }
}
