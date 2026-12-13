package org.smartiscan.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.animation.AccelerateInterpolator
import android.view.animation.AnticipateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** One pinned task as the lockscreen shows it (A11 PinnedTaskInfo: taskId, resIndex, icon). Oldest first. */
class KeyguardPinItem(val taskId: Int, val colorIndex: Int /* 0..6 */, val icon: Drawable?)

interface KeyguardPinCallbacks {
    /** Entering the card state for [taskId]: the host puts the task into [KeyguardPinView.cardHost]. */
    fun onOpenTask(taskId: Int)

    /** Close button pressed, after the close animation; the task stays pinned. */
    fun onCloseCard(taskId: Int)

    /** Nail tapped, after the unpin animation. The host must remove the pin and call setItems(...) afterwards. */
    fun onUnpin(taskId: Int)

    /** [KeyguardPinView.STATE_INDICATOR] / [KeyguardPinView.STATE_SELECTOR] / [KeyguardPinView.STATE_CARD]. */
    fun onStateChanged(state: Int)
}

/** [scale] = device short side / 1080; [art] = the keyguard.pinned.* theme drawables ([KeyguardPinView.THEME_KEYS]). */
class KeyguardPinStyle(val scale: Float, val art: Map<String, Drawable.ConstantState>)

/**
 * A11 KeyguardSmartisan PinRootView (com.smartisanos.keyguard.pin: PinRootView, SelectorAnimHelper,
 * PinnedAnimHelper, PinnedNailButtonHelper, layouts pinned_stack / pinned_nail_window / pinned_loading_bg_w|b).
 * UI only: the pinned task itself is hosted by the caller inside [cardHost].
 *
 * Added full screen (MATCH_PARENT, at 0,0 of the shade window). All sizes are A11 design pixels at 1080 width times
 * [KeyguardPinStyle.scale]. Touches: feed every event of a stream to [dispatchTouchEvent] (or [onTouchEvent]) after
 * [wantsTouch] said yes for the ACTION_DOWN. In the indicator state the view gives the stream back when the finger
 * moved beyond half the touch slop (A11 mTouchSlopSquare) or left the indicator box before the 200 ms hold: that event
 * returns false, [touchGivenUp] is invoked once with it, and every later event of the stream returns false.
 */
class KeyguardPinView(
    context: Context,
    private val style: KeyguardPinStyle,
    private val callbacks: KeyguardPinCallbacks,
) : FrameLayout(context) {
    companion object {
        const val STATE_INDICATOR = 0
        const val STATE_SELECTOR = 1
        const val STATE_CARD = 2

        private const val K_NAIL_UP = "keyguard.pinned.nail_up_"
        private const val K_NAIL_DOWN = "keyguard.pinned.nail_down_"
        private const val K_CLOSE_NORMAL = "keyguard.pinned.close_normal"
        private const val K_CLOSE_PRESSED = "keyguard.pinned.close_pressed"
        private const val K_FRAME = "keyguard.pinned.outer_frame"
        private const val K_LOADING_W = "keyguard.pinned.loading_w"
        private const val K_LOADING_B = "keyguard.pinned.loading_b"

        /** Theme keys this view reads (the host loads them into [KeyguardPinStyle.art]). dialog_icon is for the host's risk dialog. */
        val THEME_KEYS: List<String> =
            (0..6).map { "$K_NAIL_UP$it" } + (0..6).map { "$K_NAIL_DOWN$it" } +
                listOf(K_CLOSE_NORMAL, K_CLOSE_PRESSED, K_FRAME, K_LOADING_W, K_LOADING_B)

        /** pinned_indicator_0..6 (oval solid colours). */
        private val INDICATOR_COLORS = intArrayOf(
            0xFF7AE7F5.toInt(), 0xFF5C89F2.toInt(), 0xFFB6D92B.toInt(), 0xFFFFA826.toInt(),
            0xFFA659DE.toInt(), 0xFFE65449.toInt(), 0xFFFFD633.toInt(),
        )

        /** ARC_ANGLES_WHEN_PINNED_NUM_VARY: total arc when 1..5 tasks are pinned. */
        private val ARC_ANGLES = floatArrayOf(0f, 15f, 30f, 45f, 60f)

        private const val HOLD_MS = 200L           // MSG 1001
        private const val SELECTOR_TIMEOUT_MS = 5000L // SELECTOR_NO_OP_TIME_OUT, MSG 1002
        private const val CLOSE_DONE_MS = 500L     // animToHidePinView posts the callback after 500 ms
        private const val RAD_TO_DEG = 57.29578f
    }

    // ---- design values (A11 400dpi / xxhdpi, 1080 wide), px at design size ----
    private val s = style.scale
    private fun px(v: Float) = (v * s).roundToInt()

    private val dotSize = px(18f)               // pinned_indicator_child_size
    private val dotMargin = px(9f)              // pinned_indicator_child_margin
    private val boxPadOthers = px(114f)         // pinned_indicator_padding_others
    private val boxPadTop = px(21f)             // pinned_indicator_padding_top
    private val boxMarginBottom = px(101f)      // pinned_indicator_margin_bottom
    private val innerRadius = px(666f)          // pinned_inner_radius = select min radius
    private val midRadius = px(875f)            // pinned_middle_radius
    private val outerRadius = px(1450f)         // pinned_outer_radius
    private val iconSize = px(90f)              // pinned_icon_size
    private val iconDistance = px(78f)          // pinned_icon_distance_to_indicator_point
    private val iconSelectedTranslation = px(125f) // pinned_icon_selected_translation
    private val cardCorner = 47f * s            // pinned_stack_view_corner_radius
    private val nailSize = px(160f)             // pin_btn_size
    private val nailMarginTop = px(136f)        // pin_btn_margin_top
    private val closeSize = px(90f)             // pinned_close_btn_size
    private val closeMargin = px(24f)           // pinned_close_btn_margin

    private val touchSlopSquare = ViewConfiguration.get(context).scaledTouchSlop.let { (it * it) / 4 }

    // ---- children (z order bottom to top) ----
    private val dim = View(context).apply { setBackgroundColor(0x4D000000); alpha = 0f; visibility = GONE } // pin_view_bg
    private val dotLayer = FrameLayout(context).apply { clipChildren = false }
    private val iconLayer = FrameLayout(context).apply { clipChildren = false }

    /** pinned_stack.xml root: card + loading + close button. Initial alpha 0 / translationY 4000 px as in A11. */
    private val cardLayer = FrameLayout(context).apply { visibility = GONE }
    private val cardGroup = FrameLayout(context)

    /** The A11 card rect (margins 81/216/81/135, corner 47, clipped). The host adds its TaskView here, MATCH_PARENT. */
    val cardHost: FrameLayout = FrameLayout(context).apply {
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cardCorner)
            }
        }
    }
    private val frameView = OuterFrame(context).apply { visibility = GONE }
    private val loading = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
    private val spinner = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY }
    private val hint1 = TextView(context)
    private val hint2 = TextView(context)
    private val closeBtn = View(context)
    private val nail = NailView(context).apply { visibility = GONE }

    /** The loading view is the white variant; set true for the A11 black one (camera / gallery). */
    var darkLoading: Boolean = false
        set(value) { field = value; applyLoadingStyle() }

    /** Invoked once when the indicator-state touch is given back to the lockscreen (see class doc). */
    var touchGivenUp: ((MotionEvent) -> Unit)? = null

    var state: Int = STATE_INDICATOR
        private set

    // ---- model ----
    private var items: List<KeyguardPinItem> = emptyList()
    private var dots: List<View> = emptyList()
    private var icons: List<View> = emptyList()
    private var currentItem: KeyguardPinItem? = null
    private var selected = -1              // PinRootView.mSelectedTaskIndex
    private var selIcon = -1               // SelectorAnimHelper.mSelectedIconIndex
    private var retired = false            // after onUnpin until the next setItems
    private var closeAnimating = false
    private var nailEnabled = false
    private var contentShown = false
    private var flingEnded = false

    // ---- geometry (view coordinates) ----
    private var boxL = 0
    private var boxT = 0
    private var boxW = 0
    private var boxH = 0
    private var circleCx = 0
    private var circleCy = 0
    private var angleGap = 0f
    private var angles = FloatArray(0)             // mAnglesToPortraitRadius
    private var axis = emptyArray<FloatArray>()    // mIndicatorAxis: dot centres
    private var dotLeftTop = emptyArray<IntArray>()
    private var indTr = emptyArray<FloatArray>()   // mIndicatorTranslations
    private var expTr = emptyArray<FloatArray>()   // mIconExpandedTranslations
    private var selTr = emptyArray<FloatArray>()   // mIconSelectedTranslations
    private var flingTr = emptyArray<FloatArray>() // mIconFlingTranslations

    // ---- touch ----
    private val tracker: VelocityTracker = VelocityTracker.obtain()
    private var touching = false
    private var downX = 0f
    private var downY = 0f
    private var curX = 0f
    private var curY = 0f
    private var downInPin = false
    private var downInMiddleArc = false
    private var slideInMiddleArc = false
    private var ignoreFollowing = false
    private var givenUp = false
    private var touchingTime = 0L
    private var distToCenter = 0f

    // ---- springs (SelectorAnimHelper.initAnimations) ----
    private val allSprings = ArrayList<PinSpring>()
    private val expandSprings = ArrayList<PinSpring>()
    private var sAlpha: PinSpring? = null
    private var sRotation: PinSpring? = null
    private var sScale = emptyList<PinSpring>()
    private var sTx = emptyList<PinSpring>()
    private var sTy = emptyList<PinSpring>()
    private var sIndicator: PinSpring? = null
    private var sBackground: PinSpring? = null
    private var sFollower: PinSpring? = null
    private var frameScheduled = false
    private var lastFrameNs = 0L
    private var flingFinalWidth = 0f

    private val cardAnims = ArrayList<Animator>()
    private var dotAnim: Animator? = null

    private val holdRunnable = Runnable { switchToSelector() }
    private val hideSelectorRunnable = Runnable { if (state == STATE_SELECTOR) collapseSelector() }
    private var pendingFling: Runnable? = null
    private var pendingClose: Runnable? = null

    init {
        clipChildren = false
        addView(dim, LayoutParams(-1, -1))
        addView(dotLayer, LayoutParams(-1, -1))
        addView(iconLayer, LayoutParams(-1, -1))

        cardGroup.addView(cardHost, LayoutParams(-1, -1))
        cardGroup.addView(frameView, LayoutParams(-1, -1))
        cardLayer.addView(cardGroup, LayoutParams(-1, -1).apply {
            leftMargin = px(81f); topMargin = px(216f); rightMargin = px(81f); bottomMargin = px(135f)
        })
        loading.addView(spinner, LinearLayout.LayoutParams(px(144f), px(144f)))
        loading.addView(hint1, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (62.5f * s).roundToInt() })
        loading.addView(hint2, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (12.5f * s).roundToInt() })
        hint1.setTextSize(TypedValue.COMPLEX_UNIT_PX, 57f * s)
        hint2.setTextSize(TypedValue.COMPLEX_UNIT_PX, 45f * s)
        hint1.text = context.getString(R.string.smartiscan_kg_pin_hint_opening)
        hint2.text = context.getString(R.string.smartiscan_kg_pin_hint_show_here)
        cardLayer.addView(loading, LayoutParams(-2, -2, Gravity.CENTER))
        cardLayer.addView(closeBtn, LayoutParams(closeSize, closeSize, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = closeMargin
        })
        addView(cardLayer, LayoutParams(-1, -1))
        addView(nail, LayoutParams(nailSize, nailSize, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = nailMarginTop })

        closeBtn.background = buildCloseBackground()
        frameView.drawable = art(K_FRAME)
        applyLoadingStyle()
        resetCardTransforms(direct = false)
    }

    // =====================================================================================================
    // Public API
    // =====================================================================================================

    /** Oldest first; empty = nothing shown and no touches. A11 refreshPinnedTasks + resetToIndicatorState. */
    fun setItems(items: List<KeyguardPinItem>) {
        hardReset()
        this.items = items.take(5).toList()
        retired = false
        buildChildren()
        computeGeometry()
        positionChildren()
        dotLayer.visibility = VISIBLE
        requestLayout()
    }

    /** The task has drawn: hide the loading view (A11 onContentLoaded / onVisibilityChanged(true)). */
    fun setContentShown() {
        if (state != STATE_CARD) return
        contentShown = true
        loading.visibility = GONE
        stopSpinner()
        cardHost.background = null
        frameView.visibility = VISIBLE
    }

    /** Host-initiated close (task died / keyguard gone): back to the indicator, no onCloseCard. */
    fun closeCard(animate: Boolean) {
        if (state != STATE_CARD) return
        if (animate && closePinView(notify = false)) return
        hardReset()
    }

    /** A11 resetToIndicatorState: drop selector / card without callbacks other than onStateChanged. */
    fun resetToIndicator() {
        hardReset()
    }

    /** A11 onLockScreenSlide: the nail follows the unlock swipe. */
    fun onLockScreenSlide(offsetPx: Int) {
        if (nail.visibility == VISIBLE) nail.translationY = -offsetPx.toFloat()
    }

    /**
     * Restore the card without the selector (A11 pinStackDirectly, e.g. the task is still open after screen on).
     * No onOpenTask: the caller already knows and puts the task into [cardHost] itself. [animateNail] plays the nail drop.
     */
    fun openCard(taskId: Int, animateNail: Boolean = false) {
        val idx = items.indexOfFirst { it.taskId == taskId }
        if (idx < 0 || retired) return
        if (state != STATE_INDICATOR) hardReset()
        computeGeometry()
        selected = idx
        currentItem = items[idx]
        removeCallbacks(hideSelectorRunnable)
        hideDots()
        hideIcons()
        prepareCard(items[idx], direct = true)
        if (animateNail) animNailDown() else { nail.visibility = VISIBLE; nail.isDown = true }
        nailEnabled = true
        nail.isClickable = true
        nail.setOnClickListener { unpin() }
        setState(STATE_CARD)
    }

    /** True when an ACTION_DOWN at ([x], [y]) (view coordinates) belongs to this view. */
    fun wantsTouch(x: Float, y: Float): Boolean {
        if (items.isEmpty() || retired || visibility != VISIBLE || alpha < 0.99f) return false
        return when (state) {
            STATE_INDICATOR -> x >= boxL && x < boxL + boxW && y >= boxT && y < boxT + boxH
            else -> true
        }
    }

    // =====================================================================================================
    // Children
    // =====================================================================================================

    private fun art(key: String): Drawable? = style.art[key]?.newDrawable(resources)?.mutate()

    private fun buildCloseBackground(): Drawable {
        val normal = art(K_CLOSE_NORMAL)
        val pressed = art(K_CLOSE_PRESSED)
        if (normal == null || pressed == null) {
            // missing theme art: plain translucent disc
            return GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x33000000) }
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    private fun applyLoadingStyle() {
        val dark = darkLoading
        spinner.setImageDrawable(art(if (dark) K_LOADING_B else K_LOADING_W))
        hint1.setTextColor(if (dark) 0x33FFFFFF else 0x33000000)
        hint2.setTextColor(if (dark) 0x1FFFFFFF else 0x1F000000)
        if (!contentShown && state == STATE_CARD) cardHost.background = stackBackground()
    }

    /** pinned_stack_view_bg_w / _b */
    private fun stackBackground(): Drawable = GradientDrawable().apply {
        cornerRadius = cardCorner
        setColor(if (darkLoading) 0xCC000000.toInt() else 0xE5FFFFFF.toInt())
    }

    private fun buildChildren() {
        dotLayer.removeAllViews()
        iconLayer.removeAllViews()
        val d = ArrayList<View>()
        val ic = ArrayList<View>()
        for (item in items) {
            d.add(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(INDICATOR_COLORS[item.colorIndex.coerceIn(0, 6)])
                }
            })
            ic.add(View(context).apply {
                background = item.icon?.constantState?.newDrawable(resources)?.mutate() ?: item.icon
                    ?: GradientDrawable().apply { cornerRadius = 20f * s; setColor(0x66FFFFFF) }
                alpha = 0f; scaleX = 0f; scaleY = 0f
                visibility = GONE
            })
        }
        dots = d
        icons = ic
        for (v in dots) dotLayer.addView(v, LayoutParams(dotSize, dotSize, Gravity.TOP or Gravity.LEFT))
        for (v in icons) iconLayer.addView(v, LayoutParams(iconSize, iconSize, Gravity.TOP or Gravity.LEFT))
        buildSprings()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (items.isNotEmpty()) {
            computeGeometry()
            positionChildren()
        }
    }

    /** initIndicatorViews / resetIndicatorPositionToIndicator / initSelectorParams / initIconTranslationParams */
    private fun computeGeometry() {
        val n = items.size
        if (n == 0 || width == 0 || height == 0) return
        val total = n * dotSize + (n - 1) * dotMargin * 2
        boxW = boxPadOthers * 2 + total
        boxH = boxPadTop + boxPadOthers + dotSize
        boxL = (width - boxW) / 2
        boxT = height - boxMarginBottom - boxH
        val left0 = (boxW - total) / 2
        val centerX = boxL + boxW / 2
        val centerY = boxT + boxH / 2
        circleCx = centerX
        circleCy = centerY + (cos(Math.toRadians((ARC_ANGLES.last() / 2f).toDouble())) * innerRadius).toInt()

        val arc = ARC_ANGLES[min(n, ARC_ANGLES.size) - 1]
        val mini = arc / (if (n == 1) 1 else n - 1)
        angleGap = (if (n == 1) 15f else mini) / 2f
        angles = FloatArray(n) { it * mini - arc / 2f }
        dotLeftTop = Array(n) { i -> intArrayOf(boxL + (dotSize + dotMargin * 2) * i + left0, boxT + boxPadTop) }
        axis = Array(n) { i -> floatArrayOf((dotLeftTop[i][0] + dotSize / 2).toFloat(), (dotLeftTop[i][1] + dotSize / 2).toFloat()) }

        indTr = Array(n) { FloatArray(2) }
        expTr = Array(n) { FloatArray(2) }
        selTr = Array(n) { FloatArray(2) }
        flingTr = Array(n) { FloatArray(2) }
        val finalX = width / 2f
        val finalY = height / 2f
        for (i in 0 until n) {
            val rad = Math.toRadians(angles[i].toDouble())
            val indEndX = circleCx + (sin(rad) * innerRadius).toFloat()
            val indEndY = circleCy - (cos(rad) * innerRadius).toFloat()
            indTr[i][0] = indEndX - axis[i][0]
            indTr[i][1] = indEndY - axis[i][1]
            val iconEndX = (sin(rad) * iconDistance).toFloat() + indEndX
            val iconEndY = indEndY - (cos(rad) * iconDistance).toFloat()
            expTr[i][0] = iconEndX - axis[i][0]
            expTr[i][1] = iconEndY - axis[i][1]
            selTr[i][0] = expTr[i][0] + (iconSelectedTranslation * sin(rad) / 2.0).toFloat()
            selTr[i][1] = expTr[i][1] - (iconSelectedTranslation * cos(rad) / 2.0).toFloat()
            flingTr[i][0] = finalX - axis[i][0]
            flingTr[i][1] = finalY - axis[i][1]
        }
    }

    private fun positionChildren() {
        if (dotLeftTop.size != dots.size) return
        for (i in dots.indices) {
            (dots[i].layoutParams as LayoutParams).apply { leftMargin = dotLeftTop[i][0]; topMargin = dotLeftTop[i][1] }
            (icons[i].layoutParams as LayoutParams).apply {
                leftMargin = (axis[i][0] - iconSize / 2f).toInt()
                topMargin = (axis[i][1] - iconSize / 2f).toInt()
            }
        }
    }

    private fun showDots() { for (v in dots) v.visibility = VISIBLE }
    private fun hideDots() { for (v in dots) v.visibility = GONE }
    private fun showIcons() { for (v in icons) v.visibility = VISIBLE }
    private fun hideIcons() { for (v in icons) v.visibility = GONE }

    // =====================================================================================================
    // State
    // =====================================================================================================

    private fun setState(newState: Int) {
        if (state == newState) return
        state = newState
        callbacks.onStateChanged(newState)
    }

    /** Back to a pristine indicator state without any callback besides onStateChanged. */
    private fun hardReset() {
        removeCallbacks(holdRunnable)
        removeCallbacks(hideSelectorRunnable)
        pendingFling?.let { removeCallbacks(it) }
        pendingFling = null
        pendingClose?.let { removeCallbacks(it) }
        pendingClose = null
        for (a in cardAnims.toList()) a.cancel()
        cardAnims.clear()
        dotAnim?.cancel()
        dotAnim = null
        for (sp in allSprings) sp.reset()
        resetSpringParams()
        closeAnimating = false
        nailEnabled = false
        ignoreFollowing = true
        touching = false
        selected = -1
        selIcon = -1
        currentItem = null
        flingEnded = false
        dim.alpha = 0f
        dim.visibility = GONE
        for (v in dots) { v.translationX = 0f; v.translationY = 0f; v.alpha = 1f; v.scaleX = 1f; v.scaleY = 1f; v.visibility = VISIBLE }
        for (i in icons.indices) {
            icons[i].apply {
                visibility = GONE; alpha = 0f; scaleX = 0f; scaleY = 0f
                translationX = 0f; translationY = 0f
                rotation = if (i < angles.size) angles[i] else 0f
            }
        }
        removeScaledIcon()
        cardLayer.visibility = GONE
        resetCardTransforms(direct = false)
        resetNail()
        nail.visibility = GONE
        stopSpinner()
        setState(STATE_INDICATOR)
    }

    private fun resetNail() {
        nail.animate().cancel()
        nail.alpha = 1f; nail.scaleX = 1f; nail.scaleY = 1f
        nail.rotation = 0f; nail.translationX = 0f; nail.translationY = 0f
        nail.isDown = false
        nail.setOnClickListener(null)
        nail.isClickable = false
    }

    private fun resetCardTransforms(direct: Boolean) {
        cardLayer.scaleX = 1f; cardLayer.scaleY = 1f; cardLayer.rotation = 0f; cardLayer.translationX = 0f
        cardLayer.alpha = if (direct) 1f else 0f            // pinned_stack.xml: alpha 0, translationY 4000px
        cardLayer.translationY = if (direct) 0f else 4000f
        cardGroup.scaleX = 1f; cardGroup.scaleY = 1f; cardGroup.rotation = 0f
        cardGroup.translationX = 0f; cardGroup.translationY = 0f; cardGroup.alpha = 1f
        closeBtn.alpha = 1f; closeBtn.scaleX = 1f; closeBtn.scaleY = 1f
    }

    /** initPinnedTaskView + nail setup of switchToStackPinState / pinStackDirectly. */
    private fun prepareCard(item: KeyguardPinItem, direct: Boolean) {
        removeScaledIcon()
        resetCardTransforms(direct)
        cardLayer.visibility = VISIBLE
        contentShown = false
        cardHost.background = stackBackground()
        frameView.visibility = GONE
        closeBtn.visibility = VISIBLE
        closeBtn.setOnClickListener { closePinView(notify = true) }
        if (direct) {
            loading.visibility = GONE
        } else {
            loading.visibility = VISIBLE
            startSpinner()
        }
        val c = item.colorIndex.coerceIn(0, 6)
        nail.setArt(art("$K_NAIL_UP$c"), art("$K_NAIL_DOWN$c"), INDICATOR_COLORS[c])
        resetNail()
        nail.visibility = GONE
    }

    private var spinnerAnim: Animator? = null

    private fun startSpinner() {
        if (spinnerAnim != null) return
        // A11 pinned_loading_progress: rotate 0 -> 1080 over the ProgressBar default 4000 ms, linear, repeating
        val a = ObjectAnimator.ofFloat(spinner, ROTATION, 0f, 1080f).apply {
            duration = 4000
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
        }
        spinnerAnim = a
        a.start()
    }

    private fun stopSpinner() {
        spinnerAnim?.cancel()
        spinnerAnim = null
        spinner.rotation = 0f
    }

    private fun removeScaledIcon() {
        scaledIcon?.let { cardLayer.removeView(it) }
        scaledIcon = null
    }

    private var scaledIcon: View? = null

    // =====================================================================================================
    // Touch (PinRootView.handleTouchEvent)
    // =====================================================================================================

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        // The selector and the close animation own the whole stream; indicator and card let children see it first.
        return state == STATE_SELECTOR || closeAnimating
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            givenUp = false
            ignoreFollowing = false
            downInPin = wantsTouch(e.x, e.y)
            if (!downInPin) return false
            downX = e.x; downY = e.y
        }
        if (givenUp || !downInPin) return false
        if (items.isEmpty() || retired) return false
        if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP) return true
        curX = e.x
        curY = e.y
        if (closeAnimating) return true
        if (state == STATE_CARD) return true // eat everything the task and the buttons did not take

        if (action != MotionEvent.ACTION_DOWN && state == STATE_INDICATOR &&
            !(curX >= boxL && curX < boxL + boxW && curY >= boxT && curY < boxT + boxH)
        ) {
            return giveUp(e)
        }
        if (state == STATE_SELECTOR) delayHideSelector()
        touchingTime = e.eventTime - e.downTime
        distToCenter = hypot(curX - circleCx, curY - circleCy)

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                tracker.clear()
                tracker.addMovement(e)
                touching = true
                downInMiddleArc = distToCenter < midRadius
                slideInMiddleArc = false
                if (state == STATE_INDICATOR) {
                    postDelayed(holdRunnable, HOLD_MS)
                } else if (state == STATE_SELECTOR) {
                    onTouchExpanded()
                }
            }
            MotionEvent.ACTION_UP -> {
                touching = false
                tracker.addMovement(e)
                if (!ignoreFollowing) {
                    if (state == STATE_INDICATOR) {
                        removeCallbacks(holdRunnable)
                        switchToSelector()
                    } else if (state == STATE_SELECTOR) {
                        onTouchExpanded()
                        if (selected == -1) {
                            removeCallbacks(hideSelectorRunnable)
                            collapseSelector()
                        } else {
                            openSelected()
                        }
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                touching = false
                removeCallbacks(holdRunnable)
                if (state == STATE_SELECTOR) {
                    if (selected != -1) {
                        selected = -1
                        animToSelected(-1, 0f, 0f)
                    }
                    removeCallbacks(hideSelectorRunnable)
                    collapseSelector()
                }
            }
            MotionEvent.ACTION_MOVE -> if (!ignoreFollowing) {
                tracker.addMovement(e)
                if (!downInMiddleArc && !slideInMiddleArc) slideInMiddleArc = distToCenter < midRadius
                val dx = curX - downX
                val dy = curY - downY
                if (state == STATE_INDICATOR) {
                    if (dx * dx + dy * dy > touchSlopSquare) return giveUp(e)
                } else if (state == STATE_SELECTOR) {
                    onTouchExpanded()
                }
            }
        }
        return true
    }

    private fun giveUp(e: MotionEvent): Boolean {
        givenUp = true
        touching = false
        removeCallbacks(holdRunnable)
        touchGivenUp?.invoke(e)
        return false
    }

    private fun delayHideSelector() {
        removeCallbacks(hideSelectorRunnable)
        postDelayed(hideSelectorRunnable, SELECTOR_TIMEOUT_MS)
    }

    /** PinRootView.onTouchExpanded */
    private fun onTouchExpanded() {
        val outer = if (downInMiddleArc || slideInMiddleArc) outerRadius else midRadius
        val dist = distToCenter
        if (dist < innerRadius) {
            if (selected != -1) {
                selected = -1
                animToSelected(-1, 0f, dist)
            }
            animToExpanding(dist / innerRadius)
            return
        }
        if (dist <= outer) {
            val index = chooseIcon()
            if (index != selected && index != -1) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            selected = index
            var touchAngle = 0f
            if (index != -1) {
                touchAngle = acos(((-curY + circleCy) / dist).coerceIn(-1f, 1f)) * RAD_TO_DEG
                if (curX < circleCx) touchAngle = -touchAngle
            }
            animToSelected(selected, if (selected != -1) touchAngle - angles[selected] else 0f, dist)
            return
        }
        if (selected != -1) {
            selected = -1
            animToSelected(-1, 0f, dist)
        }
    }

    private fun chooseIcon(): Int {
        val dist = hypot(curX - circleCx, curY - circleCy)
        if (dist >= outerRadius || dist <= innerRadius) return -1
        var touchAngle = acos(((-curY + circleCy) / dist).coerceIn(-1f, 1f)) * RAD_TO_DEG
        if (curX < circleCx) touchAngle = -touchAngle
        for (i in angles.indices) if (abs(angles[i] - touchAngle) <= angleGap) return i
        return -1
    }

    // =====================================================================================================
    // Selector (PinRootView.switchToSelectorState / SelectorAnimHelper)
    // =====================================================================================================

    private fun switchToSelector() {
        if (state != STATE_INDICATOR || items.isEmpty() || width == 0) return
        computeGeometry()
        positionChildren()
        for (sp in allSprings) sp.reset()
        resetSpringParams()
        selIcon = -1
        delayHideSelector()
        parent?.requestDisallowInterceptTouchEvent(true)
        dim.visibility = VISIBLE
        showIcons()
        for (i in icons.indices) icons[i].rotation = angles[i]
        if (touching) {
            animToExpanding(hypot(curX - circleCx, curY - circleCy) / innerRadius)
        } else {
            animToFullyExpanded()
        }
        setState(STATE_SELECTOR)
    }

    private fun resetSpringParams() {
        for (sp in sTx + sTy) { sp.stiffness = 1000f; sp.dampingRatio = 0.75f }
    }

    private fun buildSprings() {
        allSprings.clear()
        expandSprings.clear()
        val n = items.size
        sAlpha = PinSpring(1500f, 0.5f, 0.01f) { v -> val a = v.coerceIn(0f, 1f); for (ic in icons) ic.alpha = a }
        sRotation = PinSpring(1000f, 0.25f, 0.01f) { v ->
            for (i in icons.indices) if (i < angles.size) icons[i].rotation = (angles[i] - 22.5f) + 22.5f * v
        }
        sScale = List(n) { i -> PinSpring(1000f, 0.75f, 0.01f) { v -> icons[i].scaleX = v; icons[i].scaleY = v } }
        sTx = List(n) { i ->
            PinSpring(1000f, 0.75f, 0.001f) { v -> if (i < expTr.size) icons[i].translationX = unitX(i) * v }
        }
        sTy = List(n) { i ->
            PinSpring(1000f, 0.75f, 0.001f) { v -> if (i < expTr.size) icons[i].translationY = expTr[i][1] * v }
        }
        sIndicator = PinSpring(1000f, 0.75f, 0.01f) { v ->
            for (i in dots.indices) if (i < indTr.size) {
                dots[i].translationX = indTr[i][0] * v
                dots[i].translationY = indTr[i][1] * v
            }
        }
        sBackground = PinSpring(10000f, 1f, 0.01f) { v -> dim.alpha = v.coerceIn(0f, 1f) }
        expandSprings.add(sAlpha!!)
        expandSprings.add(sRotation!!)
        expandSprings.addAll(sScale)
        expandSprings.addAll(sTx)
        expandSprings.addAll(sTy)
        expandSprings.add(sIndicator!!)
        expandSprings.add(sBackground!!)
        sFollower = PinSpring(400f, 0.9f, 0.001f) { v -> applyFollower(v) }
        allSprings.addAll(expandSprings)
        allSprings.add(sFollower!!)
    }

    /** mIconExpandedTranslations[i][0], or 1 when it is below 1 px (A11 divides by it). */
    private fun unitX(i: Int) = if (abs(expTr[i][0]) >= 1f) expTr[i][0] else 1f
    private fun unitY(i: Int) = if (abs(expTr[i][1]) >= 1f) expTr[i][1] else 1f

    private fun kick() {
        if (frameScheduled) return
        frameScheduled = true
        lastFrameNs = System.nanoTime()
        postOnAnimation { onFrame() }
    }

    private fun onFrame() {
        frameScheduled = false
        val now = System.nanoTime()
        val dt = ((now - lastFrameNs) / 1e9f).coerceIn(0f, 0.05f)
        lastFrameNs = now
        val ended = ArrayList<PinSpring>()
        for (sp in allSprings) if (sp.running && sp.step(dt)) ended.add(sp)
        for (sp in ended) {
            val cb = sp.onEnd
            sp.onEnd = null
            cb?.invoke()
        }
        if (allSprings.any { it.running }) kick()
    }

    private fun go(sp: PinSpring, target: Float) {
        sp.animateTo(target)
        kick()
    }

    private fun animToFullyExpanded() { for (sp in expandSprings) go(sp, 1f) }

    private fun animToExpanding(progress: Float) { for (sp in expandSprings) go(sp, progress) }

    private fun animToSelected(index: Int, touchAngle: Float, dist: Float) {
        if (index != selIcon) {
            resetSelectedIcon()
            selIcon = index
            if (selIcon != -1) go(sScale[selIcon], 1.5f) // ICON_SCALE_SELECTED
        }
        val i = selIcon
        if (i == -1 || i >= expTr.size) return
        val push = max(dist - innerRadius, 0f).toDouble().pow(0.7)
        val rad = Math.toRadians(touchAngle.toDouble())
        val tx = selTr[i][0] + (push * sin(rad)).toFloat()
        val ty = selTr[i][1] - (push * cos(rad)).toFloat()
        go(sTx[i], tx / unitX(i))
        go(sTy[i], ty / unitY(i))
    }

    private fun resetSelectedIcon() {
        val i = selIcon
        if (i == -1 || i >= sScale.size) return
        go(sScale[i], 1f)
        go(sTx[i], 1f)
        go(sTy[i], 1f)
    }

    /** switchToIndicatorState from the selector: spring everything back, then reset when the background spring rests. */
    private fun collapseSelector() {
        if (state != STATE_SELECTOR) return
        removeCallbacks(hideSelectorRunnable)
        collapseSprings(excludeSelected = false)
        sBackground?.onEnd = { onCollapsed() }
    }

    private fun collapseSprings(excludeSelected: Boolean) {
        val skip = HashSet<PinSpring>()
        if (excludeSelected && selIcon != -1) {
            skip.add(sTx[selIcon]); skip.add(sTy[selIcon]); skip.add(sScale[selIcon])
        }
        for (sp in expandSprings) if (sp !in skip) go(sp, 0f)
    }

    private fun onCollapsed() {
        if (state != STATE_SELECTOR || touching) return
        hideIcons()
        for (v in dots) { v.translationX = 0f; v.translationY = 0f }
        for (i in icons.indices) {
            icons[i].translationX = 0f; icons[i].translationY = 0f; icons[i].scaleX = 1f; icons[i].scaleY = 1f
        }
        for (sp in allSprings) sp.reset()
        resetSpringParams()
        dim.visibility = GONE
        selected = -1
        selIcon = -1
        setState(STATE_INDICATOR)
    }

    // ---- fling into the card (switchToStackPinState + animToFling) ----

    private fun openSelected() {
        val idx = selected
        if (idx !in items.indices) { collapseSelector(); return }
        val item = items[idx]
        removeCallbacks(hideSelectorRunnable)
        currentItem = item
        prepareCard(item, direct = false)
        callbacks.onOpenTask(item.taskId)
        tracker.computeCurrentVelocity(1000)
        val vx = tracker.xVelocity
        val vy = tracker.yVelocity
        flingEnded = false
        flingFinalWidth = width.toFloat()
        if (touchingTime >= 50) flingWithMotion(vx, vy) else flingToFinal()
        setState(STATE_CARD)
    }

    private fun flingWithMotion(vx: Float, vy: Float) {
        val i = selIcon
        if (i == -1) return
        val ax = sTx[i]
        ax.stiffness = 100f; ax.dampingRatio = 0.99f   // resetIconTranslationAnimParamToSpring
        val fx = flingTr[i][0] + ax.value + (vx / 1000f) * 50f
        go(ax, fx / unitX(i))
        val ay = sTy[i]
        ay.stiffness = 100f; ay.dampingRatio = 0.99f
        val fy = flingTr[i][1] + ay.value + (vy / 1000f) * 50f
        go(ay, fy / unitY(i))
        val r = Runnable { pendingFling = null; flingToFinal() }
        pendingFling = r
        postDelayed(r, 100)
    }

    private fun flingToFinal() {
        val i = selIcon
        if (i == -1 || state != STATE_CARD && state != STATE_SELECTOR) return
        animNailDown()
        val ax = sTx[i]
        ax.stiffness = 600f; ax.dampingRatio = 0.7f    // resetIconTranslationAnimParamToClick
        go(ax, flingTr[i][0] / unitX(i))
        val ay = sTy[i]
        ay.stiffness = 600f; ay.dampingRatio = 0.7f
        go(ay, flingTr[i][1] / unitY(i))
        ay.onEnd = { onFlingEnd() }
        go(sScale[i], 5f) // ICON_SCALE_FLING_END
        collapseSprings(excludeSelected = true)
        sBackground?.onEnd = { onFlingEnd() }
        val f = sFollower!!
        f.value = 0f
        f.velocity = 0f
        applyFollower(0f)
        go(f, 1f)
    }

    private fun onFlingEnd() {
        if (flingEnded || state != STATE_CARD) return
        flingEnded = true
        val i = selIcon
        if (i != -1) { sTx[i].stiffness = 1000f; sTx[i].dampingRatio = 0.75f; sTy[i].stiffness = 1000f; sTy[i].dampingRatio = 0.75f }
        hideDots()
        hideIcons()
        dim.visibility = GONE
        if (currentItem != null) {
            nailEnabled = true
            nail.isClickable = true
            nail.setOnClickListener { unpin() }
        }
    }

    /** mFlingFollowerAnim: the card grows out of the selected icon. */
    private fun applyFollower(v: Float) {
        val i = selIcon
        if (i == -1 || flingFinalWidth <= 0f) return
        val w = iconSize * 1.5f + (flingFinalWidth - iconSize * 1.5f) * v
        val sc = w / flingFinalWidth
        cardLayer.scaleX = sc
        cardLayer.scaleY = sc
        cardLayer.alpha = max(v, 0f).pow(1.5f).coerceIn(0f, 1f)
        if (v == 1f) {
            cardLayer.translationX = 0f
            cardLayer.translationY = 0f
        } else {
            val ic = icons[i]
            val cx = ic.x + ic.width / 2f
            val cy = ic.y + ic.height / 2f
            cardLayer.translationX = cx - width / 2f
            cardLayer.translationY = cy - height / 2f
        }
    }

    // =====================================================================================================
    // Card animations (PinnedAnimHelper)
    // =====================================================================================================

    private val nailDownInterp = PathInterpolator(0.21f, 0f, 0.21f, 1f)

    /** createNailDownAnim: alpha 0->1, translationY -144->0, scale 2->1, 230 ms. */
    private fun animNailDown() {
        nail.visibility = VISIBLE
        nail.isDown = false
        val set = AnimatorSet()
        set.playTogether(
            ObjectAnimator.ofFloat(nail, ALPHA, 0f, 1f),
            ObjectAnimator.ofFloat(nail, TRANSLATION_Y, -144f * s, 0f),
            ObjectAnimator.ofFloat(nail, SCALE_X, 2f, 1f),
            ObjectAnimator.ofFloat(nail, SCALE_Y, 2f, 1f),
        )
        set.duration = 230
        set.interpolator = nailDownInterp
        track(set)
        set.start()
        nail.postDelayed({ if (state == STATE_CARD) nail.isDown = true }, 30)
    }

    private fun track(a: Animator) {
        cardAnims.add(a)
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) { cardAnims.remove(animation) }
        })
    }

    /** Close button: A11 closePinView + animToHidePinView (+ switchToIndicatorState 500 ms later). Returns false if not possible. */
    private fun closePinView(notify: Boolean): Boolean {
        if (state != STATE_CARD || closeAnimating) return false
        val item = currentItem ?: return false
        val sel = selected
        if (sel !in dots.indices || sel >= axis.size) return false
        closeAnimating = true
        nail.visibility = GONE
        closeBtn.visibility = GONE
        loading.visibility = GONE
        stopSpinner()
        showDots()

        val iconView = View(context).apply {
            background = item.icon?.constantState?.newDrawable(resources)?.mutate() ?: item.icon
                ?: GradientDrawable().apply { cornerRadius = 20f * s; setColor(0x66FFFFFF) }
            alpha = 0f
            translationZ = 1f
        }
        scaledIcon = iconView
        cardLayer.addView(iconView, LayoutParams(iconSize, iconSize, Gravity.CENTER))
        val indicator = dots[sel]
        indicator.alpha = 0f

        val fromX = width / 2f
        val toX = axis[sel][0]
        val fromY = if (cardGroup.height > 0) cardGroup.top + cardGroup.height / 2f
        else px(216f) + (height - px(216f) - px(135f)) / 2f
        val toY = axis[sel][1]
        val pathA = PathInterpolator(0.21f, 0f, 0.21f, 1f)
        val pathB = PathInterpolator(0.33f, 0f, 0.66f, 1f)
        fun f(v: View, p: android.util.Property<View, Float>, from: Float, to: Float, dur: Long, ip: TimeInterpolator, delay: Long = 0) =
            ObjectAnimator.ofFloat(v, p, from, to).apply { duration = dur; interpolator = ip; startDelay = delay }
        val anticipate = AnticipateInterpolator(2f)
        val set = AnimatorSet()
        set.playTogether(
            f(cardGroup, SCALE_X, 1f, 0f, 200, pathA),
            f(cardGroup, SCALE_Y, 1f, 0f, 200, pathA),
            f(cardGroup, ALPHA, 1f, 0f, 250, pathB),
            f(iconView, SCALE_X, 5f, 3f, 200, pathB),
            f(iconView, SCALE_Y, 5f, 3f, 200, pathB),
            f(iconView, ALPHA, 0f, 1f, 250, pathB),
            f(cardGroup, TRANSLATION_X, 0f, toX - fromX, 400, anticipate, 100),
            f(cardGroup, TRANSLATION_Y, 0f, toY - fromY, 400, anticipate, 100),
            f(iconView, TRANSLATION_X, 0f, toX - fromX, 400, anticipate, 100),
            f(iconView, TRANSLATION_Y, 0f, toY - fromY, 400, anticipate, 100),
            f(iconView, SCALE_X, 3f, 0f, 230, pathB, 300),
            f(iconView, SCALE_Y, 3f, 0f, 230, pathB, 300),
        )
        track(set)
        set.start()

        // indicator dot pops back: value 2 -> 1 with the A11 CustomSpringInterpolator, delayed 500 ms, 600 ms
        val dotAnimator = ValueAnimator.ofFloat(2f, 1f).apply {
            interpolator = PinSpringInterpolator()
            startDelay = 500
            duration = 600
            addUpdateListener {
                val v = it.animatedValue as Float
                indicator.alpha = mapClamped(v, 2f, 1.5f, 0f, 1f)
                indicator.scaleX = v
                indicator.scaleY = v
            }
        }
        dotAnim?.cancel()
        dotAnim = dotAnimator
        dotAnimator.start()

        val done = Runnable {
            pendingClose = null
            if (state == STATE_CARD) {
                val taskId = item.taskId
                finishCardToIndicator()
                if (notify) callbacks.onCloseCard(taskId)
            }
        }
        pendingClose = done
        postDelayed(done, CLOSE_DONE_MS)
        return true
    }

    /** switchToIndicatorState from the card state (the dot animation keeps running). */
    private fun finishCardToIndicator() {
        for (a in cardAnims.toList()) a.cancel()
        cardAnims.clear()
        removeScaledIcon()
        cardLayer.visibility = GONE
        resetCardTransforms(direct = false)
        resetNail()
        nail.visibility = GONE
        stopSpinner()
        selected = -1
        selIcon = -1
        currentItem = null
        flingEnded = false
        showDots()
        for (v in dots) { v.translationX = 0f; v.translationY = 0f }
        hideIcons()
        for (sp in allSprings) sp.reset()
        resetSpringParams()
        dim.alpha = 0f
        dim.visibility = GONE
        closeAnimating = false
        nailEnabled = false
        setState(STATE_INDICATOR)
    }

    /** Nail tapped: A11 unpinTask / animNailUpAndHidePinView, then onUnpin. */
    private fun unpin() {
        if (closeAnimating || !nailEnabled || state != STATE_CARD) return
        val item = currentItem ?: return
        closeAnimating = true
        closeBtn.visibility = GONE
        nail.isDown = false
        val h = height.toFloat()
        val dec = DecelerateInterpolator(1f)
        val acc15 = AccelerateInterpolator(1.5f)
        val acc = AccelerateInterpolator(1f)
        fun f(v: View, p: android.util.Property<View, Float>, from: Float, to: Float, dur: Long, ip: TimeInterpolator, delay: Long = 0) =
            ObjectAnimator.ofFloat(v, p, from, to).apply { duration = dur; interpolator = ip; startDelay = delay }
        val a = AnimatorSet().apply {
            playTogether(
                f(nail, SCALE_X, 1.1f, 1f, 300, dec),
                f(nail, SCALE_Y, 1.1f, 1f, 300, dec),
                f(nail, TRANSLATION_X, 0f, 30f * s, 300, dec),
                f(nail, TRANSLATION_Y, 0f, -64f * s, 300, dec),
                f(nail, ROTATION, 0f, 30f, 300, acc15),
                f(cardGroup, SCALE_X, 1f, 1.01f, 150, acc15, 100),
                f(cardGroup, SCALE_Y, 1f, 1.01f, 150, acc15, 100),
            )
        }
        val b = AnimatorSet().apply {
            playTogether(
                f(nail, ROTATION, 30f, 90f, 300, acc),
                f(nail, TRANSLATION_Y, -64f * s, h - 64f * s, 300, acc),
                f(cardGroup, ROTATION, 0f, 10f, 300, acc),
                f(cardLayer, TRANSLATION_Y, 0f, h, 300, acc),
            )
        }
        val all = AnimatorSet()
        all.play(b).after(a)
        all.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) { cancelled = true }
            override fun onAnimationEnd(animation: Animator) {
                cardAnims.remove(animation)
                if (cancelled || state != STATE_CARD) return
                // A11: removeAllViews(); PinManager.unpinTask(task). Nothing is shown until the host sets the new items.
                cardLayer.visibility = GONE
                resetCardTransforms(direct = false)
                resetNail()
                nail.visibility = GONE
                removeScaledIcon()
                hideDots()
                hideIcons()
                for (sp in allSprings) sp.reset()
                resetSpringParams()
                closeAnimating = false
                nailEnabled = false
                selected = -1
                selIcon = -1
                currentItem = null
                retired = true
                setState(STATE_INDICATOR)
                callbacks.onUnpin(item.taskId)
            }
        })
        cardAnims.add(all)
        all.start()
    }

    // =====================================================================================================
    // Small views and helpers
    // =====================================================================================================

    /** Nail: pinned_nail_N selector, selected = the "down" image. Plain coloured disc without theme art. */
    private class NailView(context: Context) : View(context) {
        private var up: Drawable? = null
        private var down: Drawable? = null
        var isDown: Boolean = false
            set(value) { field = value; refresh() }

        fun setArt(up: Drawable?, down: Drawable?, fallbackColor: Int) {
            val plain = { GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fallbackColor) } }
            this.up = up ?: plain()
            this.down = down ?: up ?: plain()
            refresh()
        }

        private fun refresh() { background = if (isDown) down else up }
    }

    /**
     * pinned_task_outer_frame.9 as A11 PinnedTaskView.drawOuterFrame: the nine-patch is laid over the *whole screen*
     * (design px) and scaled with the task into the card rect.
     */
    private inner class OuterFrame(context: Context) : View(context) {
        var drawable: Drawable? = null
        override fun onDraw(canvas: Canvas) {
            val d = drawable ?: return
            val sw = this@KeyguardPinView.width.toFloat()
            val sh = this@KeyguardPinView.height.toFloat()
            if (sw <= 0f || sh <= 0f || width <= 0 || height <= 0) return
            val save = canvas.save()
            canvas.scale(width / sw, height / sh)
            canvas.scale(s, s)
            d.setBounds(0, 0, (sw / s).roundToInt(), (sh / s).roundToInt())
            d.draw(canvas)
            canvas.restoreToCount(save)
        }
    }

    /** PinnedAnimHelper.CustomSpringInterpolator */
    private class PinSpringInterpolator : TimeInterpolator {
        private val factor = 0.91f
        override fun getInterpolation(ratio: Float): Float {
            if (ratio == 0f || ratio == 1f) return ratio
            val p = Math.pow(2.0, (-10f * ratio).toDouble())
            return (p * sin((ratio - factor / 4.0) * 2.0 * Math.PI / factor) + 1.0).toFloat()
        }
    }

    private fun mapClamped(value: Float, fromLow: Float, fromHigh: Float, toLow: Float, toHigh: Float): Float {
        val t = (value - fromLow) / (fromHigh - fromLow)
        return t.coerceIn(0f, 1f) * (toHigh - toLow) + toLow
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(holdRunnable)
        removeCallbacks(hideSelectorRunnable)
        stopSpinner()
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (state == STATE_CARD && !contentShown && loading.visibility == VISIBLE) startSpinner()
    }
}
