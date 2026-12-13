package org.smartiscan.systemui.adapter

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.UserHandle
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.android.systemui.dagger.SysUISingleton
import com.android.wm.shell.taskview.TaskView
import com.android.wm.shell.taskview.TaskViewFactory
import java.util.Optional
import java.util.concurrent.Executor
import javax.inject.Inject
import org.smartiscan.sdk.keyguard.KeyguardPinManager
import org.smartiscan.sdk.keyguard.PinnedTask
import org.smartiscan.sdk.theme.ThemeManager
import org.smartiscan.systemui.KeyguardPinCallbacks
import org.smartiscan.systemui.KeyguardPinItem
import org.smartiscan.systemui.KeyguardPinStyle
import org.smartiscan.systemui.KeyguardPinView
import org.smartiscan.ui.Design

/**
 * KeyguardSmartisan-12 pin to the lockscreen. [KeyguardPinView] (smartiscan module) draws the A11 indicator,
 * selector, card, nail and close button; this hosts the pinned task in the card through a WM Shell [TaskView].
 * system_server (smartiscan_pin + the frameworks/base keyguard pin hook, HOOKS.md) lets that one task show and
 * run over the keyguard while the card is open. Pinning itself goes through the SDK (KeyguardPinManager).
 */
@SysUISingleton
class SmartiscanKeyguardPin @Inject constructor(
    private val taskViewFactory: Optional<TaskViewFactory>,
    private val shadeWindow: com.android.systemui.statusbar.NotificationShadeWindowController,
) {
    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { main.post(it) }
    private val worker: Handler by lazy {
        Handler(HandlerThread(TAG).apply { start() }.looper)
    }

    private var layer: PinLayer? = null
    private var pinView: KeyguardPinView? = null
    private var tasks: List<PinnedTask> = emptyList()
    private var taskView: TaskView? = null
    private var shownPinnedId = -1
    private var listening = false
    private var keyguardShown = false

    private var lastState = KeyguardPinView.STATE_INDICATOR

    /** (from, to) of the pin view state: the lockscreen hides its time and blurs (A11 PinnedStateCallback). */
    var stateListener: ((Int, Int) -> Unit)? = null

    val isCardShown: Boolean get() = taskView != null || pinView?.state == KeyguardPinView.STATE_CARD

    private val pinListener = KeyguardPinManager.Listener { refresh() }

    private val callbacks = object : KeyguardPinCallbacks {
        override fun onOpenTask(taskId: Int) = openTask(taskId)
        override fun onCloseCard(taskId: Int) = releaseTask()
        override fun onUnpin(taskId: Int) {
            releaseTask()
            val ctx = layer?.context ?: return
            worker.post {
                KeyguardPinManager.from(ctx).unpinTask(taskId)
                refreshNow(ctx)
            }
        }
        override fun onStateChanged(state: Int) {
            val from = lastState
            lastState = state
            if (from != state) stateListener?.invoke(from, state)
        }
    }

    /** The shade window layer the pin view lives in (top of the A11 lockscreen layers). */
    fun attach(layer: PinLayer) {
        this.layer = layer
        layer.pin = this
        val ctx = layer.context
        worker.post {
            val art = mutableMapOf<String, Drawable.ConstantState>()
            val theme = ThemeManager.from(ctx)
            for (key in KeyguardPinView.THEME_KEYS) theme.getDrawable(key)?.constantState?.let { art[key] = it }
            main.post {
                if (this.layer !== layer) return@post
                val v = KeyguardPinView(ctx, KeyguardPinStyle(Design.scale(ctx), art), callbacks)
                v.touchGivenUp = { e -> layer.giveBack(e) }
                pinView = v
                layer.addView(v, FrameLayout.LayoutParams(-1, -1))
                layer.visibility = if (keyguardShown) View.VISIBLE else View.GONE
                refresh()
            }
            if (!listening) listening = KeyguardPinManager.from(ctx).addListener(mainExecutor, pinListener)
        }
    }

    fun detach() {
        releaseTask()
        val ctx = layer?.context
        if (ctx != null && listening) {
            listening = false
            worker.post { KeyguardPinManager.from(ctx).removeListener(pinListener) }
        }
        pinView = null
        layer?.pin = null
        layer = null
    }

    /** The lockscreen (A11 main page) shows or goes away. */
    fun setKeyguardShown(shown: Boolean, unlocked: Boolean = false) {
        if (unlocked) { lastCardId = -1; reopenId = -1 }
        if (keyguardShown == shown) return
        keyguardShown = shown
        if (!shown) {
            lastCardId = if (!unlocked && pinView?.state == KeyguardPinView.STATE_CARD) shownPinnedId else -1
            // A11 PinTaskHelper: the card goes when the keyguard goes (unlock, occluded, off).
            releaseTask()
            pinView?.resetToIndicator()
        }
        layer?.visibility = if (shown) View.VISIBLE else View.GONE
        if (shown) {
            refresh()
            if (reopenId > 0) reopen()
        }
    }

    /** A11 onScreenTurnedOff: back to the indicator; the open task comes back on screen on (getCurrentOpenTask). */
    fun onScreenOff() {
        reopenId = if (pinView?.state == KeyguardPinView.STATE_CARD) shownPinnedId else lastCardId
        lastCardId = -1
        releaseTask()
        pinView?.resetToIndicator()
    }

    /** A11 pinStackDirectly: the task that was open when the screen went off is shown again, without the selector. */
    fun onScreenOn() {
        if (keyguardShown) reopen()
    }

    private fun reopen() {
        val id = reopenId
        reopenId = -1
        val v = pinView ?: return
        if (id <= 0 || tasks.none { it.taskId == id }) return
        v.openCard(id, animateNail = false)
        openTask(id)
    }

    private var reopenId = -1
    /** Card open when the lockscreen went away for a reason other than unlocking (screen off follows). */
    private var lastCardId = -1

    /** A11 onLockScreenSlide: the nail follows the unlock swipe. */
    fun onLockScreenSlide(offsetPx: Int) {
        pinView?.onLockScreenSlide(offsetPx)
    }

    private fun refresh() {
        val ctx = layer?.context ?: return
        worker.post { refreshNow(ctx) }
    }

    /** Worker thread: the pinned tasks and their icons. */
    private fun refreshNow(ctx: Context) {
        val list = KeyguardPinManager.from(ctx).getPinnedTasks()
        val pm = ctx.packageManager
        val items = list.map { t ->
            val icon = try {
                pm.getActivityIcon(t.component)
            } catch (e: Exception) {
                null
            }
            KeyguardPinItem(t.taskId, t.colorIndex, icon)
        }
        main.post {
            val v = pinView ?: return@post
            val ids = list.map { it.taskId }
            if (ids == tasks.map { it.taskId } && list.map { it.colorIndex } == tasks.map { it.colorIndex }) {
                tasks = list
                return@post
            }
            // A changed list while the card is open (task id refresh) keeps the card; refreshed when it closes.
            if (v.state == KeyguardPinView.STATE_CARD || taskView != null) return@post
            tasks = list
            v.setItems(items)
        }
    }

    // ---- the task in the card ----------------------------------------------------------------------------

    /** The view entered the card state for the pinned task [pinnedTaskId] (A11 switchToStackPinState). */
    private fun openTask(pinnedTaskId: Int) {
        val v = pinView ?: return
        if (!taskViewFactory.isPresent) {
            Log.w(TAG, "no TaskViewFactory, cannot show a pinned task")
            v.closeCard(true)
            return
        }
        releaseTask()
        val ctx = v.context
        shownPinnedId = pinnedTaskId
        worker.post {
            val pm = KeyguardPinManager.from(ctx)
            val pinned = pm.getPinnedTasks().firstOrNull { it.taskId == pinnedTaskId }
            val launchId = if (pinned == null) -1 else pm.showOverKeyguard(pinnedTaskId)
            main.post {
                if (shownPinnedId != pinnedTaskId) return@post
                if (pinned == null || launchId < 0) {
                    // A11 getLaunchTaskId == -1: cannot be opened.
                    Log.w(TAG, "pinned task $pinnedTaskId cannot be opened")
                    shownPinnedId = -1
                    v.closeCard(true)
                    if (launchId >= 0) worker.post { pm.clearOverKeyguard() }
                    return@post
                }
                createTaskView(ctx, v, pinned, launchId)
            }
        }
    }

    private fun createTaskView(ctx: Context, v: KeyguardPinView, pinned: PinnedTask, launchId: Int) {
        taskViewFactory.get().create(ctx, mainExecutor) { tv ->
            if (pinView !== v || shownPinnedId != pinned.taskId) {
                tv.release()
                return@create
            }
            taskView = tv
            tv.setListener(mainExecutor, object : TaskView.Listener {
                override fun onInitialized() {
                    tv.post { start(ctx, tv, pinned, launchId) }
                }

                override fun onTaskCreated(taskId: Int, name: ComponentName?) {
                    Log.i(TAG, "card shows task $taskId ($name)")
                    if (taskView === tv) v.setContentShown()
                    hideNavigationBar()
                    worker.post { KeyguardPinManager.from(ctx).onTaskShownOverKeyguard(pinned.taskId, taskId) }
                }

                override fun onTaskRemovalStarted(taskId: Int) {
                    Log.i(TAG, "card task $taskId removed")
                    // A11 onTaskRemoved for the open card ("应用已关闭"): back to the indicator.
                    if (taskView === tv) {
                        releaseTask()
                        v.closeCard(true)
                    }
                }

                override fun onBackPressedOnTaskRoot(taskId: Int) {
                    // Back on the root of the pinned task closes the card (it stays pinned).
                    if (taskView === tv) {
                        releaseTask()
                        v.closeCard(true)
                    }
                }
            })
            // A11 PinnedTaskView: launchBound = the full screen, viewBound = the card. The task keeps its
            // full-screen layout and the view shows it scaled into the card.
            val full = fullScreen(ctx)
            tv.pivotX = 0f
            tv.pivotY = 0f
            tv.setSmartiscanTaskBounds(full)
            val host = v.cardHost
            val fit = {
                if (host.width > 0 && host.height > 0) {
                    tv.scaleX = host.width / full.width().toFloat()
                    tv.scaleY = host.height / full.height().toFloat()
                }
            }
            host.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fit() }
            host.addView(tv, FrameLayout.LayoutParams(full.width(), full.height()))
            fit()
            // A11 pinned_nail_window is its own window above the task: the nail (pin_btn 160 at margin top 136,
            // overlapping the card top) keeps its touches instead of the task below it.
            val sc = Design.scale(ctx)
            val cx = full.width() / 2
            tv.setObscuredTouchRect(android.graphics.Rect(cx - (80 * sc).toInt(), (136 * sc).toInt(),
                cx + (80 * sc).toInt(), ((136 + 160) * sc).toInt()))
            shadeWindow.setSmartiscanKeepAwake(true)
        }
    }

    private fun start(ctx: Context, tv: TaskView, pinned: PinnedTask, launchId: Int) {
        val options = ActivityOptions.makeCustomAnimation(ctx, 0, 0)
        if (launchId > 0) {
            // A11 ActivityStackView.startTask: the existing task (state kept) moves into the card.
            Log.i(TAG, "move task $launchId into the card")
            tv.startTask(launchId, options, fullScreen(ctx))
            return
        }
        val intent = pinned.intent ?: Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(pinned.component)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivityAsUser(ctx, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ActivityOptions.makeBasic().setPendingIntentCreatorBackgroundActivityStartMode(
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle(),
            UserHandle.of(pinned.userId))
        options.setPendingIntentBackgroundActivityStartMode(
            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        Log.i(TAG, "start pinned ${pinned.component} in a new task")
        tv.startActivity(pi, null, options, fullScreen(ctx))
    }

    /** The task leaves the card and the lockscreen; it stays pinned and in recents. */
    private fun releaseTask() {
        val tv = taskView
        taskView = null
        val hadTask = tv != null || shownPinnedId != -1
        shownPinnedId = -1
        if (tv != null) {
            tv.moveToFullscreen()
            // Keep the surface until the task has left it (a destroyed surface hides the task instead).
            main.postDelayed({
                hideNavigationBar()
                // Release first: a surface destroyed while the view still owns the task hides it.
                tv.release()
                (tv.parent as? ViewGroup)?.removeView(tv)
            }, 600)
        }
        shadeWindow.setSmartiscanKeepAwake(false)
        if (hadTask) main.postDelayed({ refresh() }, 1200) // after the close and dot animations
        if (hadTask) {
            val ctx = layer?.context ?: return
            worker.post { KeyguardPinManager.from(ctx).clearOverKeyguard() }
        }
    }

    /**
     * Full-screen layer over the A11 lockscreen. A touch stream goes to [KeyguardPinView] when it wants the
     * ACTION_DOWN; when the indicator gives the stream back (the finger moved), the rest goes to the lockscreen
     * page view, starting with a synthesized ACTION_DOWN. Other streams pass through to the views below.
     */
    class PinLayer(context: Context) : FrameLayout(context) {
        internal var pin: SmartiscanKeyguardPin? = null
        private var mine = false
        private var forwarding = false
        private var down: MotionEvent? = null

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            val v = pin?.pinView
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                forwarding = false
                down?.recycle()
                down = MotionEvent.obtain(ev)
                mine = v != null && v.wantsTouch(ev.x - v.left, ev.y - v.top)
            }
            if (!mine) return false
            if (forwarding) {
                forward(ev)
                return true
            }
            super.dispatchTouchEvent(ev)
            return true
        }

        internal fun giveBack(e: MotionEvent) {
            if (forwarding) return
            forwarding = true
            down?.let { d ->
                forward(d)
            }
            // The event that made the view give up: forwarded here, its own dispatch then returns true.
            forward(e)
        }

        private fun forward(ev: MotionEvent) {
            val host = SmartiscanKeyguardTouch.host ?: return
            val loc = IntArray(2)
            val mineLoc = IntArray(2)
            host.getLocationOnScreen(loc)
            getLocationOnScreen(mineLoc)
            val e = MotionEvent.obtain(ev)
            e.offsetLocation((mineLoc[0] - loc[0]).toFloat(), (mineLoc[1] - loc[1]).toFloat())
            host.dispatchTouchEvent(e)
            e.recycle()
        }
    }

    /**
     * The A11 lockscreen has no navigation bar (StatusBarKeyguardViewManager.isNavBarVisible); the task moving
     * in and out of the card makes the shade window request it again, so hide it once more.
     */
    private fun hideNavigationBar() {
        if (!keyguardShown) return
        shadeWindow.windowRootView?.windowInsetsController
            ?.hide(android.view.WindowInsets.Type.navigationBars())
    }

    private fun fullScreen(ctx: Context): android.graphics.Rect =
        android.graphics.Rect(ctx.getSystemService(android.view.WindowManager::class.java)!!
            .maximumWindowMetrics.bounds)

    companion object {
        private const val TAG = "SmartiscanKeyguardPin"
    }
}
