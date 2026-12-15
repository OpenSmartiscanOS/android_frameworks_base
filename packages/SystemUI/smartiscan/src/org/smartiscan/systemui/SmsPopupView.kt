package org.smartiscan.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * A11 lock screen new-message pop-up (SmartisanSystemUI `PopUpStatusBar`, layout `pop_up_dialog.xml`; spec
 * docs/rebuild/mms-p23-spec-a-app.md 9.3 and reference capture /SSD/bak/spec/p23-a11/20-lockscreen-notif).
 *
 * A white card of 832 x 642 design px (title band with the message icon and the red sender, body with the text and
 * the page dots, a bottom band "pull down to handle"), the round close button on its top right corner, a dimmed
 * screen behind. Pulling the card down (or tapping the bottom band) turns the hint into the action row (reply,
 * mark as read, copy the code, call); the reply action turns it into an input line with a send button.
 * Everything is drawn in code (the A11 artwork is not used). All lengths are design px (1080 wide) times [scale].
 */
class SmsPopupView(context: Context, private val scale: Float, private val regular: Typeface) : FrameLayout(context) {
    /** One action of the row. [kind] picks the icon. */
    class Action(val kind: Int, val label: CharSequence, val run: () -> Unit)

    var onClose: (() -> Unit)? = null
    var onSend: ((String) -> Unit)? = null
    /** Asks the window to become focusable (true) for the input method, or not (false). */
    var onFocusRequest: ((Boolean) -> Unit)? = null

    private val bold = Typeface.create(regular, Typeface.BOLD)
    private val card = Card(context)
    private var dim = 0f
    private val dimPaint = Paint().apply { color = 0xFF000000.toInt() }
    private var exiting = false

    init {
        setWillNotDraw(false)
        clipChildren = false // the close sign overhangs the card
        addView(card)
        card.pivotY = 0f
    }

    private fun d(v: Float) = v * scale

    /** Texts: [pages] newest first (spans are kept, the verification code is bold). */
    fun bind(title: CharSequence?, pages: List<CharSequence>, actions: List<Action>, replyAction: Action?, hint: CharSequence,
            sendLabel: CharSequence, replyHint: CharSequence, closeLabel: CharSequence) {
        card.bind(title, pages, actions, replyAction, hint, sendLabel, replyHint, closeLabel)
    }

    // ---- enter / exit (A11: root scale 0.9 -> 1; close = scale to 0 with fade around the close button, 300 ms accelerate-decelerate) ----

    fun enter() {
        card.pivotX = card.width / 2f; card.pivotY = card.height / 2f
        card.scaleX = 0.9f; card.scaleY = 0.9f; card.alpha = 0f
        card.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(250).setInterpolator(DecelerateInterpolator(1.5f)).start()
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 250
            addUpdateListener { dim = it.animatedValue as Float; invalidate() }
        }.start()
    }

    fun exit(end: () -> Unit) {
        if (exiting) return
        exiting = true
        card.animate().cancel()
        card.pivotX = card.width - d(11f); card.pivotY = d(12f)
        card.animate().scaleX(0f).scaleY(0f).alpha(0f).setDuration(300).setInterpolator(AccelerateDecelerateInterpolator())
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) { card.animate().setListener(null); end() }
                override fun onAnimationCancel(a: Animator) { card.animate().setListener(null); end() }
            }).start()
        val from = dim
        ValueAnimator.ofFloat(from, 0f).apply {
            duration = 300
            addUpdateListener { dim = it.animatedValue as Float; invalidate() }
        }.start()
    }

    override fun onDraw(c: Canvas) {
        dimPaint.alpha = (0x59 * dim).toInt()
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = MeasureSpec.getSize(wSpec); val h = MeasureSpec.getSize(hSpec)
        setMeasuredDimension(w, h)
        card.measure(MeasureSpec.makeMeasureSpec(d(CARD_W).toInt(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(d(CARD_H).toInt(), MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val x = ((r - l) - card.measuredWidth) / 2
        val y = d(CARD_TOP).toInt()
        card.layout(x, y, x + card.measuredWidth, y + card.measuredHeight)
    }

    /** A tap outside the card closes the pop-up; the card (and the close sign overhanging it) handles its own touches. */
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP) onClose?.invoke()
        return true
    }

    override fun dispatchKeyEventPreIme(event: android.view.KeyEvent): Boolean {
        if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
            if (card.replying) card.endReply() else onClose?.invoke()
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    // ---- the card ----

    private inner class Card(context: Context) : ViewGroup(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val clip = Path()
        private val slop = ViewConfiguration.get(context).scaledTouchSlop

        private val title = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, d(45f)); typeface = bold; setTextColor(0xFFCD6363.toInt())
            setSingleLine(); ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER; includeFontPadding = false
        }
        private val icon = object : View(context) {
            override fun onDraw(c: Canvas) = drawMessageIcon(c, width.toFloat(), height.toFloat())
        }
        private val body = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, d(36f)); typeface = regular; setTextColor(0xFF444444.toInt())
            gravity = Gravity.CENTER; maxLines = 5; ellipsize = TextUtils.TruncateAt.END; includeFontPadding = false
            setLineSpacing(d(6f), 1f)
        }
        private val hintView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, d(37f)); typeface = bold; setTextColor(0xFFB3B3B3.toInt())
            gravity = Gravity.CENTER; setSingleLine(); includeFontPadding = false
        }
        private val close = object : View(context) {
            override fun onDraw(c: Canvas) = drawClose(c, width.toFloat(), isPressed)
            override fun setPressed(p: Boolean) { super.setPressed(p); invalidate() }
        }.apply { isClickable = true; setOnClickListener { onClose?.invoke() } }
        private val edit = EditText(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, d(38f)); typeface = regular; setTextColor(0xFF000000.toInt())
            background = null; maxLines = 1; setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(0, 0, 0, 0); includeFontPadding = false; visibility = GONE
            setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEND) { send(); true } else false }
        }
        private val sendView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, d(38f)); typeface = bold; setTextColor(0xFF4FA518.toInt())
            gravity = Gravity.CENTER; visibility = GONE; isClickable = true; setOnClickListener { send() }
        }
        private val items = ArrayList<ActionItem>()

        private var pages: List<CharSequence> = emptyList()
        private var page = 0
        private var pull = 0f // 0 hint, 1 actions
        private var replyP = 0f
        var replying = false
        private var replyAction: Action? = null
        private var pullAnim: ValueAnimator? = null

        init {
            clipChildren = false
            addView(title); addView(icon); addView(body); addView(hintView)
            addView(edit); addView(sendView); addView(close)
            setWillNotDraw(false)
        }

        fun bind(t: CharSequence?, pg: List<CharSequence>, actions: List<Action>, reply: Action?, hint: CharSequence,
                sendLabel: CharSequence, replyHint: CharSequence, closeLabel: CharSequence) {
            title.text = t ?: ""
            val n = pg.size.coerceAtLeast(1)
            pages = pg.ifEmpty { listOf("") }
            if (page >= n) page = 0
            body.text = pages[page]
            hintView.text = hint
            sendView.text = sendLabel
            edit.hint = replyHint
            close.contentDescription = closeLabel
            replyAction = reply
            for (i in items) removeView(i)
            items.clear()
            val all = ArrayList<Action>()
            if (reply != null) all += Action(KIND_REPLY, reply.label) { startReply() }
            all += actions
            for (a in all) {
                val v = ActionItem(context, a)
                items += v; addView(v)
            }
            applyPull()
            requestLayout(); invalidate()
        }

        private fun send() {
            val s = edit.text.toString().trim()
            if (s.isEmpty()) return
            onSend?.invoke(s)
        }

        private fun startReply() {
            if (replying || replyAction == null) return
            replying = true
            onFocusRequest?.invoke(true)
            edit.visibility = VISIBLE; sendView.visibility = VISIBLE
            ValueAnimator.ofFloat(replyP, 1f).apply {
                duration = 250; interpolator = DecelerateInterpolator()
                addUpdateListener { replyP = it.animatedValue as Float; applyPull(); invalidate() }
            }.start()
            edit.post { edit.requestFocus(); (context.getSystemService(android.view.inputmethod.InputMethodManager::class.java))?.showSoftInput(edit, 0) }
        }

        fun endReply() {
            if (!replying) return
            replying = false
            (context.getSystemService(android.view.inputmethod.InputMethodManager::class.java))?.hideSoftInputFromWindow(edit.windowToken, 0)
            onFocusRequest?.invoke(false)
            ValueAnimator.ofFloat(replyP, 0f).apply {
                duration = 200
                addUpdateListener { replyP = it.animatedValue as Float; applyPull(); invalidate() }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(a: Animator) { if (!replying) { edit.visibility = GONE; sendView.visibility = GONE } }
                })
            }.start()
        }

        fun replyText(): String = edit.text.toString()

        private fun applyPull() {
            val actions = pull * (1f - replyP)
            hintView.alpha = (1f - pull) * (1f - replyP)
            for (i in items) { i.alpha = actions; i.isEnabled = actions > .5f; i.visibility = if (actions > 0f) VISIBLE else INVISIBLE }
            edit.alpha = replyP; sendView.alpha = replyP
        }

        private fun animatePull(to: Float) {
            pullAnim?.cancel()
            pullAnim = ValueAnimator.ofFloat(pull, to).apply {
                duration = 250; interpolator = DecelerateInterpolator()
                addUpdateListener { pull = it.animatedValue as Float; applyPull() }
                start()
            }
        }

        // ---- layout, drawing ----

        override fun onMeasure(w: Int, h: Int) {
            setMeasuredDimension(MeasureSpec.getSize(w), MeasureSpec.getSize(h))
            fun ex(v: Float) = MeasureSpec.makeMeasureSpec(v.toInt(), MeasureSpec.EXACTLY)
            val cw = d(CARD_W)
            title.measure(MeasureSpec.makeMeasureSpec((cw - d(180f)).toInt(), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(d(64f).toInt(), MeasureSpec.EXACTLY))
            icon.measure(ex(d(60f)), ex(d(52f)))
            body.measure(ex(cw - d(120f)), MeasureSpec.makeMeasureSpec((BODY_H * scale - d(70f)).toInt(), MeasureSpec.AT_MOST))
            hintView.measure(ex(cw), ex(d(BAND_H)))
            close.measure(ex(d(CLOSE_D)), ex(d(CLOSE_D)))
            val n = items.size.coerceAtLeast(1)
            for (i in items) i.measure(ex((cw - d(40f)) / n), ex(d(BAND_H)))
            edit.measure(ex(cw - d(38f + 30f + 150f + 70f)), MeasureSpec.makeMeasureSpec(d(60f).toInt(), MeasureSpec.AT_MOST))
            sendView.measure(ex(d(130f)), ex(d(90f)))
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val cw = (r - l).toFloat()
            // title row: icon + gap + name centred as one group
            val group = d(60f) + d(18f) + title.measuredWidth
            val gx = (cw - group) / 2f
            val ty = (d(TITLE_H) - d(52f)) / 2f
            icon.layout(gx.toInt(), ty.toInt(), (gx + d(60f)).toInt(), (ty + d(52f)).toInt())
            val tx = gx + d(60f) + d(18f)
            title.layout(tx.toInt(), ((d(TITLE_H) - title.measuredHeight) / 2f).toInt(), (tx + title.measuredWidth).toInt(), ((d(TITLE_H) + title.measuredHeight) / 2f).toInt())
            val by = d(TITLE_H); val bh = d(BODY_H)
            val bt = by + (bh - body.measuredHeight) / 2f - (if (pages.size > 1) d(14f) else 0f)
            body.layout(d(60f).toInt(), bt.toInt(), (d(60f) + body.measuredWidth).toInt(), (bt + body.measuredHeight).toInt())
            val band = d(TITLE_H + BODY_H)
            hintView.layout(0, band.toInt(), cw.toInt(), (band + d(BAND_H)).toInt())
            val n = items.size.coerceAtLeast(1)
            val iw = (cw - d(40f)) / n
            items.forEachIndexed { i, v -> val x = d(20f) + iw * i; v.layout(x.toInt(), band.toInt(), (x + iw).toInt(), (band + d(BAND_H)).toInt()) }
            val ey = band + (d(BAND_H) - edit.measuredHeight) / 2f
            edit.layout(d(38f + 40f).toInt(), ey.toInt(), (d(38f + 40f) + edit.measuredWidth).toInt(), (ey + edit.measuredHeight).toInt())
            sendView.layout((cw - d(30f) - sendView.measuredWidth).toInt(), (band + (d(BAND_H) - sendView.measuredHeight) / 2f).toInt(),
                (cw - d(30f)).toInt(), (band + (d(BAND_H) + sendView.measuredHeight) / 2f).toInt())
            // the close sign overhangs the top right corner (reference: centre 11 px inside the right edge, 12 px below the top)
            val cd = d(CLOSE_D)
            close.layout((cw - d(11f) - cd / 2f).toInt(), (d(12f) - cd / 2f).toInt(), (cw - d(11f) + cd / 2f).toInt(), (d(12f) + cd / 2f).toInt())
            clip.reset()
            clip.addRoundRect(RectF(0f, 0f, cw, d(CARD_H)), d(RADIUS), d(RADIUS), Path.Direction.CW)
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            c.save(); c.clipPath(clip)
            paint.style = Paint.Style.FILL
            paint.color = 0xFFF7F7F7.toInt(); c.drawRect(0f, 0f, w, d(TITLE_H), paint)
            paint.color = 0xFFFFFFFF.toInt(); c.drawRect(0f, d(TITLE_H), w, d(TITLE_H + BODY_H), paint)
            paint.color = 0xFFFAFAFA.toInt(); c.drawRect(0f, d(TITLE_H + BODY_H), w, d(CARD_H), paint)
            paint.color = 0xFFE6E6E6.toInt()
            c.drawRect(0f, d(TITLE_H), w, d(TITLE_H) + 2f, paint)
            c.drawRect(0f, d(TITLE_H + BODY_H), w, d(TITLE_H + BODY_H) + 2f, paint)
            if (replyP > 0f) { // input pill
                paint.color = Color_white(replyP); val y = d(TITLE_H + BODY_H)
                val r = RectF(d(38f), y + d(18f), w - d(30f + 150f), y + d(BAND_H) - d(18f))
                c.drawRoundRect(r, r.height() / 2f, r.height() / 2f, paint)
                paint.style = Paint.Style.STROKE; paint.strokeWidth = 2f; paint.color = (((0xFFCFCFCF.toInt()) and 0x00FFFFFF) or ((0xFF * replyP).toInt() shl 24))
                c.drawRoundRect(r, r.height() / 2f, r.height() / 2f, paint)
                paint.style = Paint.Style.FILL
            }
            // fade at the foot of the text (A11 pop_up_dialog_text_cover)
            if (pages.size > 1) {
                val cy = d(TITLE_H + BODY_H) - d(28f)
                val dot = d(6f); val gap = d(24f)
                val x0 = w / 2f - gap * (pages.size - 1) / 2f
                for (i in pages.indices) { paint.color = if (i == page) 0xFF8C8C8C.toInt() else 0xFFD9D9D9.toInt(); c.drawCircle(x0 + gap * i, cy, dot, paint) }
            }
            c.restore()
        }

        private fun Color_white(a: Float) = ((0xFF * a).toInt() shl 24) or 0xFFFFFF

        // ---- touch: pull down (hint -> actions), swipe sideways (pages) ----

        private var downX = 0f
        private var downY = 0f
        private var mode = 0 // 1 pulling, 2 paging
        private var pullStart = 0f

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            if (replying) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; mode = 0; pullStart = pull; pullAnim?.cancel() }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.x - downX; val dy = e.y - downY
                    if (mode == 0 && abs(dy) > slop && abs(dy) > abs(dx)) { mode = 1; return true }
                    if (mode == 0 && abs(dx) > slop && abs(dx) > abs(dy) && pages.size > 1) { mode = 2; return true }
                }
            }
            return false
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; mode = 0; pullStart = pull; return true }
                MotionEvent.ACTION_MOVE -> if (mode == 0) { // no child took the touch: the intercept check does not run for it
                    val dx = e.x - downX; val dy = e.y - downY
                    if (abs(dy) > slop && abs(dy) > abs(dx)) mode = 1
                    else if (abs(dx) > slop && abs(dx) > abs(dy) && pages.size > 1) mode = 2
                } else if (mode == 1) {
                    pull = (pullStart + (e.y - downY) / d(PULL_PX)).coerceIn(0f, 1f); applyPull()
                } else if (mode == 2) body.translationX = (e.x - downX) * .6f
                MotionEvent.ACTION_UP -> {
                    if (mode == 1) animatePull(if (pull > .4f) 1f else 0f)
                    else if (mode == 2) {
                        val dx = e.x - downX
                        if (abs(dx) > d(120f)) turnPage(if (dx < 0) 1 else -1) else body.animate().translationX(0f).setDuration(150).start()
                    } else if (abs(e.x - downX) < slop && abs(e.y - downY) < slop && e.y > d(TITLE_H + BODY_H)) {
                        animatePull(if (pull > .5f) 0f else 1f) // tap on the bottom band
                    }
                    mode = 0
                }
                MotionEvent.ACTION_CANCEL -> { if (mode == 1) animatePull(if (pull > .4f) 1f else 0f); body.animate().translationX(0f).setDuration(150).start(); mode = 0 }
            }
            return true
        }

        private fun turnPage(dir: Int) {
            val n = page + dir
            if (n !in pages.indices) { body.animate().translationX(0f).setDuration(150).start(); return }
            page = n
            body.animate().translationX(-dir * d(200f)).alpha(0f).setDuration(120).withEndAction {
                body.text = pages[page]
                body.translationX = dir * d(200f)
                body.animate().translationX(0f).alpha(1f).setDuration(150).start()
                invalidate()
            }.start()
        }
    }

    // ---- icons ----

    private inner class ActionItem(context: Context, val action: Action) : View(context) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()
        private var down = false

        init { isClickable = true; contentDescription = action.label; setOnClickListener { action.run() } }

        override fun setPressed(pressed: Boolean) { super.setPressed(pressed); down = pressed; invalidate() }

        override fun onDraw(c: Canvas) {
            val cx = width / 2f; val cy = height / 2f
            val col = if (down) 0xFF222222.toInt() else 0xFF6E6E6E.toInt()
            p.style = Paint.Style.STROKE; p.strokeWidth = d(5f); p.color = col; p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND
            val s = d(30f)
            path.reset()
            when (action.kind) {
                KIND_REPLY -> { // speech bubble with a tail
                    c.drawRoundRect(cx - s, cy - s * .8f, cx + s, cy + s * .5f, s * .35f, s * .35f, p)
                    path.moveTo(cx - s * .4f, cy + s * .5f); path.lineTo(cx - s * .6f, cy + s * 1.0f); path.lineTo(cx, cy + s * .5f); c.drawPath(path, p)
                }
                KIND_READ -> { // check mark in a circle
                    c.drawCircle(cx, cy, s, p)
                    path.moveTo(cx - s * .45f, cy); path.lineTo(cx - s * .1f, cy + s * .38f); path.lineTo(cx + s * .5f, cy - s * .35f); c.drawPath(path, p)
                }
                KIND_CALL -> { // handset
                    path.moveTo(cx - s * .8f, cy - s * .55f); path.cubicTo(cx - s * .9f, cy + s * .2f, cx - s * .1f, cy + s * 1.0f, cx + s * .8f, cy + s * .55f)
                    path.lineTo(cx + s * .6f, cy + s * .1f); path.lineTo(cx + s * .2f, cy + s * .2f); path.cubicTo(cx - s * .1f, cy + s * .1f, cx - s * .3f, cy - s * .1f, cx - s * .35f, cy - s * .4f)
                    path.lineTo(cx - s * .3f, cy - s * .8f); path.close(); c.drawPath(path, p)
                }
                KIND_OPEN -> {
                    val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = bold; textSize = d(36f); color = col }
                    val label = action.label.toString()
                    c.drawText(label, cx - tp.measureText(label) / 2f, cy - (tp.descent() + tp.ascent()) / 2f, tp)
                }
                else -> { // copy: label with two sheets
                    val label = action.label.toString()
                    val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = bold; textSize = d(36f); color = col }
                    val tw = tp.measureText(label); val iw = d(40f); val gap = d(10f)
                    val x0 = cx - (iw + gap + tw) / 2f
                    p.strokeWidth = d(4f)
                    c.drawRoundRect(x0 + d(8f), cy - d(18f), x0 + iw, cy + d(18f), d(5f), d(5f), p)
                    c.drawRoundRect(x0, cy - d(10f), x0 + iw - d(8f), cy + d(24f) - d(0f), d(5f), d(5f), p)
                    c.drawText(label, x0 + iw + gap, cy - (tp.descent() + tp.ascent()) / 2f, tp)
                }
            }
        }
    }

    private fun drawMessageIcon(c: Canvas, w: Float, h: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = 0xFFEDEDED.toInt(); c.drawRoundRect(RectF(0f, 0f, w, h * .86f), h * .4f, h * .4f, p)
        val tail = Path().apply { moveTo(w * .1f, h * .8f); lineTo(w * .02f, h); lineTo(w * .32f, h * .84f); close() }
        c.drawPath(tail, p)
        p.color = 0xFF7DC42B.toInt()
        for (i in -1..1) c.drawCircle(w / 2f + i * w * .19f, h * .43f, w * .055f, p)
    }

    private fun drawClose(c: Canvas, w: Float, pressed: Boolean) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val r = w / 2f
        p.color = 0x33000000; c.drawCircle(r, r + d(2f), r - d(1f), p)
        p.color = if (pressed) 0xFFE2E2E2.toInt() else 0xFFF8F8F8.toInt(); c.drawCircle(r, r, r - d(2f), p)
        p.style = Paint.Style.STROKE; p.strokeWidth = d(5f); p.color = 0xFF6F6F6F.toInt(); p.strokeCap = Paint.Cap.ROUND
        val k = d(12f)
        c.drawLine(r - k, r - k, r + k, r + k, p); c.drawLine(r + k, r - k, r - k, r + k, p)
    }

    fun replyText(): String = card.replyText()

    companion object {
        const val KIND_REPLY = 0
        const val KIND_READ = 1
        const val KIND_COPY = 2
        const val KIND_CALL = 3
        const val KIND_OPEN = 4
        // reference capture, 1080 x 2280: card x 124..956, y 708..1350; title band 128, body 385, bottom band 129
        private const val CARD_W = 832f
        private const val CARD_H = 642f
        private const val CARD_TOP = 708f
        private const val TITLE_H = 128f
        private const val BODY_H = 385f
        private const val BAND_H = 129f
        private const val RADIUS = 42f
        private const val CLOSE_D = 66f
        private const val PULL_PX = 130f
    }
}
