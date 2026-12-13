package org.smartiscan.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.view.inputmethod.InputMethodManager
import kotlin.math.roundToInt

/**
 * A11 power key menu (framework-smartisanos-res smartisan_power_menu_item, SmartisanGlobalActions) and the shutdown
 * verification pages (SystemUI com.android.systemui.shutdown.*), one full screen view for the host's window.
 *
 * Spec: docs/rebuild/powermenu-p15-spec.md. The view owns the black window background (set on itself, see
 * below), the screenshot (scale 0.93, mask 0.6 to 0.85), the bottom panel with the three long buttons, the optional
 * advanced reboot submenu and the three verification pages. The host owns the window, the screenshot, the actions
 * and the credential check ([PowerMenuCallbacks], [ShutdownVerifyHost]).
 *
 * Window expectations: full screen incl. the cutout, pixel format TRANSLUCENT (the page slide-out after a cancel
 * shows the app below, as A11's separate verification window did), focusable without NOT_FOCUSABLE so the password
 * page gets the keyboard, soft input mode adjustResize. Pass Back to [onBackPressed]; this view also takes
 * KEYCODE_BACK from [dispatchKeyEvent].
 */
class PowerMenuView(
    context: Context,
    private val style: PowerMenuStyle,
    private val callbacks: PowerMenuCallbacks,
) : FrameLayout(context) {
    private val art = PowerArt(style, resources)
    private val mainHandler = Handler(Looper.getMainLooper())
    private fun px(v: Float) = (v * style.scale).roundToInt()

    /** A11 text sizes are whole pixels at 1080 first (Design.textPx without the font scale). */
    private fun tpx(v: Float) = Math.round(Math.round(v) * style.scale).toFloat()

    private val holder = FrameLayout(context)
    private val screenshotView = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val mask = View(context).apply { setBackgroundColor(Color.BLACK); alpha = 0f }
    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isClickable = true
        clipChildren = false
        clipToPadding = false
    }
    private val titleBar = FrameLayout(context)
    private val titleText = TextView(context)
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(PowerMenuMetrics.PANEL_COLOR)
        clipChildren = false
        clipToPadding = false
    }
    private val verifyLayer = FrameLayout(context)

    private var rotationAtShow = 0
    private var advanced: List<RebootTarget> = emptyList()
    private var submenu = false
    private var pendingEnter = false
    private var shown = false
    private var entering = false
    private var exiting = false
    private var actionPlaying = false
    private var closed = false
    private var enterAnim: AnimatorSet? = null
    private var exitAnim: AnimatorSet? = null
    private var lastActivity = 0L
    private var wasLandscape: Boolean? = null
    private var irregularTop = false

    private var verifyPage: VerifyPage? = null
    private var verifyHost: ShutdownVerifyHost? = null
    private var verifyClosing = false
    private var slideAnim: Animator? = null

    /** Draw the pattern invisibly on the verification page (LockPatternUtils.isVisiblePatternEnabled == false). */
    var patternStealth = false

    init {
        setBackgroundColor(Color.BLACK)
        isClickable = true
        clipChildren = false
        holder.addView(screenshotView, LayoutParams(-1, -1))
        holder.addView(mask, LayoutParams(-1, -1))
        addView(holder, LayoutParams(-1, -1))
        buildTitleBar()
        panel.addView(titleBar, LinearLayout.LayoutParams(-1, px(120f)))
        panel.addView(content, LinearLayout.LayoutParams(-1, -2))
        panel.visibility = INVISIBLE
        addView(panel, LayoutParams(-1, -2, Gravity.BOTTOM))
        addView(verifyLayer, LayoutParams(-1, -1))
        // The root click is the A11 background window click: outside of the panel closes the menu.
        setOnClickListener { outsideTap() }
    }

    // --- public API ---

    /**
     * Shows the menu: black background, [screenshot] (current orientation, null = black), enter animation (screenshot
     * to 0.93, mask 0.6 to 0.85, 450 ms; panel slides up). [rotation] is Surface.ROTATION_*; the view closes without
     * animation when the screen orientation changes afterwards (spec 3.2). [advancedTargets] empty = no submenu (A11).
     * The enter animation starts at the first layout; the long press haptic of A11 (always, ignoring the touch
     * feedback setting) fires then. Call once, after the view is added to the window.
     */
    fun show(screenshot: Bitmap?, rotation: Int, advancedTargets: List<RebootTarget>) {
        if (shown || closed) return
        shown = true
        rotationAtShow = rotation
        advanced = advancedTargets.toList()
        screenshotView.setImageBitmap(screenshot)
        screenshotView.scaleX = 1f
        screenshotView.scaleY = 1f
        mask.alpha = PowerMenuMetrics.MASK_ALPHA_START
        showMainPanel()
        panel.visibility = INVISIBLE
        pendingEnter = true
        requestLayout()
    }

    /**
     * Closes the menu. With [animate] the A11 exit animation runs (screenshot back to scale 1 in 450 ms with
     * Decelerate(1.5), mask to 0 in 550 ms, panel slides down) and [PowerMenuCallbacks.onDismissed] follows; without,
     * onDismissed is called at once. Works in every state (also during the enter animation and with a verification
     * page up, which closes without animation as A11's handleClose).
     */
    fun dismiss(animate: Boolean) {
        if (closed) return
        if (!animate || verifyPage != null || actionPlaying || !shown) {
            finish()
            return
        }
        if (exiting) return
        startExit()
    }

    /**
     * A11 startActionAnimator: the panel slides down and the whole screenshot layer fades out in 550 ms, then [then]
     * runs (A11: 550 ms after the click) and the host calls shutdown / reboot. [then] runs even if the window is
     * dismissed or removed in the meantime. The view stays black afterwards, the host keeps the window until the
     * device goes down.
     */
    fun playAction(then: Runnable) {
        if (actionPlaying) return
        if (closed) {
            then.run()
            return
        }
        actionPlaying = true
        cancelEnter()
        exitAnim?.cancel()
        exiting = false
        hideKeyboard()
        useLayer(true)
        holder.animate().cancel()
        holder.animate().alpha(0f).setDuration(PowerMenuMetrics.FADE_MS)
            .setInterpolator(AccelerateDecelerateInterpolator()).withEndAction { useLayer(false) }.start()
        slidePanelOut()
        mainHandler.postDelayed(then, PowerMenuMetrics.ACTION_DELAY_MS)
    }

    /**
     * Opens the verification page of [kind] ([VERIFY_PIN] / [VERIFY_PATTERN] / [VERIFY_PASSWORD]) over the screen:
     * it slides up from the bottom in 300 ms (real screen height), 500 ms later the panel is gone and the background
     * black. [pinLength] > 0: the PIN is submitted when that many digits are entered (native auto confirm); 0:
     * the keypad shows a confirm key from 4 digits (up to 16 digits). Ignored when a page is already up.
     */
    fun showVerify(kind: Int, pinLength: Int, host: ShutdownVerifyHost) {
        if (closed || verifyPage != null || actionPlaying) return
        val events = object : VerifyEvents {
            override fun cancel() = cancelVerify()
            override fun verified() = verifiedVerify()
            override fun activity() = userActivity()
        }
        val page: VerifyPage = when (kind) {
            VERIFY_PATTERN -> ShutdownPatternPage(context, style, host, events, irregularTop, patternStealth)
            VERIFY_PASSWORD -> ShutdownPasswordPage(context, style, host, events, irregularTop)
            else -> ShutdownPinPage(context, style, host, events, irregularTop, pinLength)
        }
        verifyPage = page
        verifyHost = host
        verifyClosing = false
        verifyLayer.addView(page, LayoutParams(-1, -1))
        val h = (if (height > 0) height else resources.displayMetrics.heightPixels).toFloat()
        page.translationY = h
        enterAnim?.cancel()
        entering = false
        // A11 postDelayed(500): the menu panel slides away, the screenshot layer goes black.
        postDelayed({
            if (verifyPage != null && !verifyClosing) {
                holder.alpha = 0f
                slidePanelOut()
            }
        }, PowerMenuMetrics.MENU_HIDE_DELAY_MS)
        post { slidePage(page, h, 0f, 0L) { page.onShown() } }
    }

    /**
     * A11 back handling: the verification page slides out (cancel), the submenu returns to the main panel, otherwise the
     * menu closes with the exit animation. Ignored during the enter animation and the action animation. Returns whether
     * the key was consumed (false only when nothing is shown).
     */
    fun onBackPressed(): Boolean {
        if (closed || !shown) return false
        if (verifyPage != null) {
            cancelVerify()
            return true
        }
        userCancel()
        return true
    }

    /**
     * Cancels the verification page as the Cancel button does (Home / recents while the page is up, spec 7.3). No effect
     * without a page.
     */
    fun cancelVerify() {
        val page = verifyPage ?: return
        if (verifyClosing || closed) return
        verifyClosing = true
        page.disableInput()
        page.hideKeyboard()
        // A11 reply what=1: the menu and the background are destroyed at once, the page slides down over the app.
        holder.visibility = GONE
        panel.visibility = GONE
        setBackgroundColor(Color.TRANSPARENT)
        val delay = if (page is ShutdownPasswordPage) PowerMenuMetrics.CANCEL_DELAY_PASSWORD_MS else PowerMenuMetrics.CANCEL_DELAY_MS
        mainHandler.postDelayed({
            if (closed) return@postDelayed
            page.preDismiss()
            val h = (if (height > 0) height else resources.displayMetrics.heightPixels).toFloat()
            slidePage(page, 0f, h, 0L) {
                verifyHost?.onVerifyCancelled()
                finish()
            }
        }, delay)
    }

    // --- menu panel ---

    private fun buildTitleBar() {
        titleBar.background = art.get(PowerArt.P + "title_bar_bg") ?: ColorDrawable(0xF5FFFFFF.toInt())
        titleText.apply {
            typeface = style.bold
            setTextSize(TypedValue.COMPLEX_UNIT_PX, tpx(33.75f))
            setTextColor(PowerMenuMetrics.TITLE_COLOR)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        titleBar.addView(titleText, LayoutParams(-1, -1).apply { leftMargin = px(15f); rightMargin = px(15f) })
        val divider = View(context)
        divider.background = art.get("widget.titlebar.divider") ?: ColorDrawable(0x14000000)
        titleBar.addView(divider, LayoutParams(-1, maxOf(1, px(1.675f)), Gravity.BOTTOM))
    }

    private fun showMainPanel() {
        submenu = false
        titleText.setText(R.string.smartiscan_power_menu_title)
        panel.accessibilityPaneTitle = titleText.text
        content.removeAllViews()
        val off = longButton(context.getString(R.string.smartiscan_power_off), true)
        off.setOnClickListener { if (!blocked()) callbacks.onShutdownClicked() }
        val reboot = longButton(context.getString(R.string.smartiscan_power_reboot), false)
        reboot.setOnClickListener { if (!blocked()) callbacks.onRebootClicked() }
        if (advanced.isNotEmpty()) {
            reboot.setOnLongClickListener {
                if (blocked()) false else { showSubmenu(); true }
            }
        }
        val cancel = longButton(context.getString(R.string.smartiscan_power_cancel), false)
        cancel.setOnClickListener { userCancel() }
        addButton(off, 60f, 45f)
        addButton(reboot, 0f, 45f)
        addButton(cancel, 0f, 105f)
    }

    private fun showSubmenu() {
        submenu = true
        titleText.setText(R.string.smartiscan_power_reboot_menu_title)
        panel.accessibilityPaneTitle = titleText.text
        content.removeAllViews()
        advanced.forEachIndexed { i, target ->
            val label = when (target) {
                RebootTarget.RECOVERY -> R.string.smartiscan_power_reboot_recovery
                RebootTarget.BOOTLOADER -> R.string.smartiscan_power_reboot_bootloader
                RebootTarget.FASTBOOTD -> R.string.smartiscan_power_reboot_fastbootd
            }
            val b = longButton(context.getString(label), false)
            b.setOnClickListener { if (!blocked()) callbacks.onAdvancedReboot(target) }
            addButton(b, if (i == 0) 60f else 0f, 45f)
        }
        val cancel = longButton(context.getString(R.string.smartiscan_power_cancel), false)
        cancel.setOnClickListener { if (!blocked()) showMainPanel() }
        addButton(cancel, 0f, 105f)
    }

    private fun addButton(b: TextView, top: Float, bottom: Float) {
        content.addView(b, LinearLayout.LayoutParams(-1, px(120f)).apply {
            leftMargin = px(30f); rightMargin = px(30f); topMargin = px(top); bottomMargin = px(bottom)
        })
    }

    /**
     * A11 LongButton.Shrink: 120 design px high, 42.5 px bold white text with the 0.1 px / dy -2 shadow; the red or gray
     * `widget.button.shrink.*` 9-patch with its outer shadow. A11 leaves the gray button text white (spec 5.2).
     */
    private fun longButton(text: String, red: Boolean): TextView {
        val b = TextView(context)
        b.text = text
        b.typeface = style.bold
        b.gravity = Gravity.CENTER
        b.maxLines = 1
        b.ellipsize = TextUtils.TruncateAt.END
        b.isClickable = true
        b.isFocusable = true
        b.setTextColor(Color.WHITE)
        var size = tpx(42.5f)
        val p = android.graphics.Paint()
        p.textSize = size
        // ShadowButton.limitMaxSizeIfNeed: wider than 300dp = 750 design px caps the size at 50.
        if (p.measureText(text) > px(750f)) size = minOf(size, px(50f).toFloat())
        b.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
        b.setShadowLayer(0.1f, 0f, -2f * style.scale, PowerMenuMetrics.BUTTON_SHADOW)
        val target = art.get("widget.button.shrink." + if (red) "red" else "gray") ?: plainButton(red)
        b.background = ShadowedBackground(art.get("widget.button.shrink.shadow"), target)
        return b
    }

    private fun plainButton(red: Boolean): Drawable {
        fun shape(c: Int) = GradientDrawable().apply { setColor(c); cornerRadius = px(20f).toFloat() }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), shape(if (red) 0xFFDF4F46.toInt() else 0xFFABACB1.toInt()))
            addState(intArrayOf(), shape(if (red) 0xFFE66157.toInt() else 0xFFBABBBF.toInt()))
        }
    }

    private fun blocked() = closed || actionPlaying || verifyPage != null

    /** Cancel button or Back: ignored while an animation runs (A11 mInAnim); the submenu returns to the main panel. */
    private fun userCancel() {
        if (blocked() || entering || exiting) return
        if (submenu) showMainPanel() else dismiss(true)
    }

    private fun outsideTap() {
        if (blocked() || entering || exiting) return
        dismiss(true)
    }

    // --- animations ---

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (pendingEnter && panel.height > 0 && width > 0) {
            pendingEnter = false
            post { startEnter() }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val land = w > h
        val before = wasLandscape
        wasLandscape = land
        // A11 locks the orientation; A16 does not, so the menu goes away on rotation (spec 3.2).
        if (before != null && before != land && shown && !closed && !actionPlaying) post { dismiss(false) }
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        irregularTop = insets.displayCutout != null
        return super.onApplyWindowInsets(insets)
    }

    private fun useLayer(on: Boolean) {
        val t = if (on) LAYER_TYPE_HARDWARE else LAYER_TYPE_NONE
        screenshotView.setLayerType(t, null)
        mask.setLayerType(t, null)
        holder.setLayerType(if (on) LAYER_TYPE_HARDWARE else LAYER_TYPE_NONE, null)
    }

    @Suppress("DEPRECATION")
    private fun startEnter() {
        if (closed || exiting || actionPlaying) return
        entering = true
        panel.visibility = VISIBLE
        panel.translationY = panel.height.toFloat()
        panel.alpha = 0f
        performHapticFeedback(
            HapticFeedbackConstants.LONG_PRESS,
            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING or HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING,
        )
        useLayer(true)
        val set = AnimatorSet()
        set.playTogether(
            ObjectAnimator.ofFloat(screenshotView, SCALE_X, 1f, PowerMenuMetrics.SCREENSHOT_SCALE),
            ObjectAnimator.ofFloat(screenshotView, SCALE_Y, 1f, PowerMenuMetrics.SCREENSHOT_SCALE),
            ObjectAnimator.ofFloat(mask, ALPHA, PowerMenuMetrics.MASK_ALPHA_START, PowerMenuMetrics.MASK_ALPHA_END),
        )
        set.duration = PowerMenuMetrics.ANIM_MS
        set.interpolator = AccelerateInterpolator(0.15f)
        set.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(a: Animator) { cancelled = true }
            override fun onAnimationEnd(a: Animator) {
                if (cancelled) return
                entering = false
                useLayer(false)
            }
        })
        enterAnim = set
        set.start()
        panel.animate().cancel()
        panel.animate().translationY(0f).alpha(1f).setDuration(PowerMenuMetrics.ANIM_MS)
            .setInterpolator(AccelerateDecelerateInterpolator()).start()
    }

    private fun cancelEnter() {
        pendingEnter = false
        enterAnim?.cancel()
        enterAnim = null
        entering = false
    }

    private fun slidePanelOut() {
        panel.animate().cancel()
        panel.animate().translationY(panel.height.toFloat()).alpha(0f).setDuration(PowerMenuMetrics.ANIM_MS)
            .setInterpolator(AccelerateDecelerateInterpolator()).start()
    }

    private fun startExit() {
        exiting = true
        cancelEnter()
        hideKeyboard()
        useLayer(true)
        val from = screenshotView.scaleX
        val maskFrom = mask.alpha
        val set = AnimatorSet()
        val sx = ObjectAnimator.ofFloat(screenshotView, SCALE_X, from, 1f)
        val sy = ObjectAnimator.ofFloat(screenshotView, SCALE_Y, from, 1f)
        for (a in arrayOf(sx, sy)) {
            a.duration = PowerMenuMetrics.ANIM_MS
            a.interpolator = DecelerateInterpolator(1.5f)
        }
        val m = ObjectAnimator.ofFloat(mask, ALPHA, maskFrom, 0f)
        m.duration = PowerMenuMetrics.FADE_MS
        m.interpolator = AccelerateDecelerateInterpolator()
        set.playTogether(sx, sy, m)
        set.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(a: Animator) { cancelled = true }
            override fun onAnimationEnd(a: Animator) {
                if (!cancelled) finish()
            }
        })
        exitAnim = set
        set.start()
        slidePanelOut()
    }

    private fun finish() {
        if (closed) return
        closed = true
        pendingEnter = false
        enterAnim?.cancel()
        exitAnim?.cancel()
        slideAnim?.cancel()
        panel.animate().cancel()
        holder.animate().cancel()
        verifyPage?.release()
        hideKeyboard()
        screenshotView.setImageDrawable(null)
        callbacks.onDismissed()
    }

    // --- verification ---

    private fun slidePage(page: VerifyPage, from: Float, to: Float, delay: Long, end: () -> Unit) {
        slideAnim?.cancel()
        page.setLayerType(LAYER_TYPE_HARDWARE, null)
        val a = ObjectAnimator.ofFloat(page, TRANSLATION_Y, from, to)
        a.duration = PowerMenuMetrics.SLIDE_MS
        a.startDelay = delay
        a.interpolator = DecelerateInterpolator(1.5f)
        a.addUpdateListener { page.onSlide(page.translationY) }
        a.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) { cancelled = true }
            override fun onAnimationEnd(animation: Animator) {
                page.setLayerType(LAYER_TYPE_NONE, null)
                if (!cancelled) end()
            }
        })
        slideAnim = a
        a.start()
    }

    private fun verifiedVerify() {
        val page = verifyPage ?: return
        if (verifyClosing || closed) return
        verifyClosing = true
        page.disableInput()
        page.hideKeyboard()
        page.preDismiss()
        holder.alpha = 0f
        panel.visibility = GONE
        val h = (if (height > 0) height else resources.displayMetrics.heightPixels).toFloat()
        val host = verifyHost
        // A11: the page slides up and out, 550 ms later the shutdown (black screen in between).
        slidePage(page, 0f, -h, 0L) {
            mainHandler.postDelayed({ host?.onVerified() }, PowerMenuMetrics.VERIFIED_SHUTDOWN_DELAY_MS)
        }
    }

    private fun hideKeyboard() {
        try {
            val imm = context.getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(windowToken, 0)
        } catch (e: Exception) {
        }
    }

    // --- input ---

    private fun userActivity() {
        val now = SystemClock.uptimeMillis()
        if (now - lastActivity >= 1000L) {
            lastActivity = now
            callbacks.onUserActivity()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        userActivity()
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        userActivity()
        if (event.keyCode == KeyEvent.KEYCODE_BACK && shown && !closed) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) onBackPressed()
            return true
        }
        if (verifyPage?.handleKey(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        enterAnim?.cancel()
        exitAnim?.cancel()
        slideAnim?.cancel()
        verifyPage?.release()
    }

    companion object {
        /** [showVerify] kind: PIN page (A11 ShutDownEncryptionEasyPasswordView). */
        const val VERIFY_PIN = 1

        /** [showVerify] kind: pattern page. */
        const val VERIFY_PATTERN = 2

        /** [showVerify] kind: password page. */
        const val VERIFY_PASSWORD = 3

        private const val P = PowerArt.P

        private val KEYBOARD_KEYS: List<String> = (0..9).map { "${P}sm_keyboard_$it" } +
            listOf("${P}sm_keyboard_delete", "${P}sm_keyboard_blank")
        private val DOT_KEYS = listOf("${P}easy_password_dot_empty", "${P}easy_password_dot_full", "${P}easy_password_dot_error")
        private val PATTERN_KEYS = listOf("keyguard.pattern.bg", "keyguard.pattern.dot_on", "keyguard.pattern.dot_wrong")

        /**
         * Keys without which the host falls back to the native menu: the panel title bar and the three long button
         * images (reused widget.button.shrink.*).
         */
        val REQUIRED_KEYS: List<String> = listOf("${P}title_bar_bg", "widget.button.shrink.red",
            "widget.button.shrink.gray", "widget.button.shrink.shadow")

        /**
         * Keys without which the host skips the verification (shuts down at once, never locks the user out of power
         * off): keypad and dots, backgrounds, password field, pattern cancel button and the pattern art.
         */
        val VERIFY_KEYS: List<String> = KEYBOARD_KEYS + DOT_KEYS + listOf("${P}common_bg", "${P}password_input_text_bg",
            "${P}pattern_cancel_btn") + PATTERN_KEYS

        /**
         * Every theme key the view reads; the host loads them into [PowerMenuStyle.art] (missing keys are fine): the
         * system.power.* keys, plus reused widget.button.shrink.*, widget.titlebar.divider, widget.button.small.highlight,
         * keyguard.pattern.* and system.shade.status.background.
         */
        val THEME_KEYS: List<String> = (REQUIRED_KEYS + VERIFY_KEYS + listOf("${P}sm_keypad_shadow", "widget.titlebar.divider",
            "widget.button.small.highlight", "system.shade.status.background")).distinct()
    }
}

/**
 * A background with a shadow around it (A11 smartisanos.widget.ShadowDrawable): the shadow is outset by its own padding
 * and drawn first, projected onto the nearest ancestor so the view bounds do not clip it.
 */
internal class ShadowedBackground(private val shadow: Drawable?, private val target: Drawable) : Drawable(), Drawable.Callback {
    private val insetLR: Int
    private val insetTB: Int

    init {
        val p = Rect()
        shadow?.getPadding(p)
        insetLR = p.left
        insetTB = p.top
        shadow?.callback = this
        target.callback = this
    }

    override fun onBoundsChange(bounds: Rect) {
        target.bounds = bounds
        shadow?.setBounds(bounds.left - insetLR, bounds.top - insetTB, bounds.right + insetLR, bounds.bottom + insetTB)
    }

    override fun getPadding(padding: Rect): Boolean {
        if (!target.getPadding(padding)) padding.set(0, 0, 0, 0)
        return true
    }

    override fun isStateful(): Boolean = target.isStateful || (shadow?.isStateful ?: false)

    override fun onStateChange(state: IntArray): Boolean {
        var changed = target.setState(state)
        changed = (shadow?.setState(state) ?: false) || changed
        return changed
    }

    override fun draw(canvas: Canvas) {
        shadow?.draw(canvas)
        target.draw(canvas)
    }

    override fun isProjected(): Boolean = true

    override fun setAlpha(alpha: Int) {
        target.alpha = alpha
        shadow?.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        target.colorFilter = colorFilter
        shadow?.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun invalidateDrawable(who: Drawable) = invalidateSelf()

    override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) = scheduleSelf(what, `when`)

    override fun unscheduleDrawable(who: Drawable, what: Runnable) = unscheduleSelf(what)
}
