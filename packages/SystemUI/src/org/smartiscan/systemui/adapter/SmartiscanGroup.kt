package org.smartiscan.systemui.adapter

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import com.android.systemui.statusbar.notification.row.ExpandableNotificationRow
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A11 group notifications (measured on the A11 reference with the probe's group): no group header; collapsed, the
 * newest child is a normal card with up to two cards stacked behind it (each 5 px narrower on both sides and 9 px
 * lower, the stack 20 px under the card); a tap anywhere on it expands the group into ordinary cards 23 px apart.
 *
 * The native NotificationChildrenContainer keeps measuring, positioning and animating the children; while the
 * card style is active it gets the A11 numbers ([headerMargin] ... [collapsedChildren]), its own header, dividers
 * and overflow are not drawn, the summary row draws no background, and [Decor] (first child of the container)
 * draws the card backgrounds and the stack under the children. Switch off: everything native.
 */
object SmartiscanGroup {
    @JvmStatic fun active() = NotificationGeometry.active()
    private fun scale() = StyleCache.state.value.notification?.scale ?: 1f

    @JvmStatic fun headerMargin(native: Int) = if (active()) 0 else native
    /** The first expanded child gets extra + divider; A11 has nothing above it. */
    @JvmStatic fun extraExpandedHeader(native: Int) = if (active()) -gap(native) else native
    @JvmStatic fun headerHeight(native: Int) = if (active()) 0 else native
    @JvmStatic fun childPadding(native: Int) = if (active()) 0 else native
    /** Between expanded children: the card gap. */
    @JvmStatic fun gap(native: Int) = if (active()) (23f * scale()).roundToInt() else native
    /** Collapsed: room for the two stacked cards. */
    @JvmStatic fun collapsedBottom(native: Int) = if (active()) (20f * scale()).roundToInt() else native
    @JvmStatic fun collapsedChildren(native: Int) = if (active()) 1 else native

    /** NotificationChildrenContainer.updateState: keep the decor in place and redraw it. */
    @JvmStatic
    fun onState(container: ViewGroup, children: List<ExpandableNotificationRow>, expanded: Boolean) {
        val existing = (0 until container.childCount).map { container.getChildAt(it) }.firstOrNull { it is Decor } as Decor?
        if (!active()) {
            existing?.let { container.removeView(it) }
            return
        }
        val decor = existing ?: Decor(container.context).also { container.addView(it, 0) }
        decor.children = children
        decor.expanded = expanded
        decor.invalidate()
    }

    /** NotificationChildrenContainer.onLayout. */
    @JvmStatic
    fun layout(container: ViewGroup) {
        for (i in 0 until container.childCount) {
            val v = container.getChildAt(i)
            if (v is Decor) {
                v.measure(View.MeasureSpec.makeMeasureSpec(container.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(container.height, View.MeasureSpec.EXACTLY))
                v.layout(0, 0, container.width, container.height)
            }
        }
    }

    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L

    /**
     * NotificationChildrenContainer.onInterceptTouchEvent / onTouchEvent: the collapsed stack takes the touch, and a
     * tap expands the group (A11). Swipes stay with the stack scroller, which intercepts above the container.
     */
    @JvmStatic
    fun interceptTap(ev: MotionEvent, expanded: Boolean): Boolean =
        active() && !expanded && ev.actionMasked == MotionEvent.ACTION_DOWN

    @JvmStatic
    fun touch(container: ViewGroup, ev: MotionEvent, expanded: Boolean, row: ExpandableNotificationRow?): Boolean {
        if (!active() || expanded || row == null) return false
        val slop = ViewConfiguration.get(container.context).scaledTouchSlop
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = ev.x; downY = ev.y; downTime = ev.eventTime }
            MotionEvent.ACTION_UP -> if (abs(ev.x - downX) < slop && abs(ev.y - downY) < slop &&
                    ev.eventTime - downTime < ViewConfiguration.getLongPressTimeout()) {
                row.expandNotification()
            }
        }
        return true
    }

    class Decor(context: Context) : View(context) {
        var children: List<ExpandableNotificationRow> = emptyList()
        var expanded = false
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()

        private var lastKey = 0L

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        // the children move by their own animations (StackStateAnimator): redraw when one of them moved
        private val preDraw = android.view.ViewTreeObserver.OnPreDrawListener {
            var key = if (expanded) 1L else 0L
            for (c in children) key = key * 31 + c.translationY.toLong() * 7 + c.actualHeight + (c.alpha * 100).toLong()
            if (key != lastKey) { lastKey = key; invalidate() }
            true
        }

        override fun onAttachedToWindow() { super.onAttachedToWindow(); viewTreeObserver.addOnPreDrawListener(preDraw) }
        override fun onDetachedFromWindow() { viewTreeObserver.removeOnPreDrawListener(preDraw); super.onDetachedFromWindow() }

        override fun onDraw(canvas: Canvas) {
            val style = StyleCache.state.value.notification ?: return
            val s = style.scale
            val r = 10f * s
            paint.color = style.cardColor
            val visible = children.filter { it.visibility == VISIBLE && it.alpha > 0f }
            if (visible.isEmpty()) return
            if (!expanded && visible.size == 1) {
                val top = visible[0]
                val h = top.actualHeight.toFloat()
                // A11: two cards behind, each 5 px in from both sides and 9 px lower
                val behind = minOf(children.size - 1, 2)
                for (i in behind downTo 1) {
                    rect.set(5f * s * i, top.translationY + 9f * s * i, width - 5f * s * i, top.translationY + h + 9f * s * i)
                    paint.color = style.stackColor
                    canvas.drawRoundRect(rect, r, r, paint)
                    paint.color = style.dividerColor
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = s
                    canvas.drawRoundRect(rect, r, r, paint)
                    paint.style = Paint.Style.FILL
                }
                paint.color = style.cardColor
            }
            for (c in visible) {
                rect.set(0f, c.translationY, width.toFloat(), c.translationY + c.actualHeight)
                canvas.drawRoundRect(rect, r, r, paint)
            }
        }
    }
}
