package org.smartiscan.systemui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.TextView
import kotlin.math.abs

/**
 * A11 incoming call banner (InCallUISmartisan-17/-29, `incoming_call_heads_up_layout`, spec
 * docs/rebuild/dialer-p21-spec-b-incall.md 3.2): a #25282d panel over the top of the screen, 468 design px high
 * with rounded bottom corners, the caller photo (108, white ring), name (51 bold) and call type (39) in the middle,
 * the red decline and green answer buttons (144) at the bottom corners breathing against each other. Dragging up
 * dismisses it ([onDismiss], the call keeps ringing); tapping the panel calls [onOpen] when set (the A11 banner leaves it unset). Drawn in code, the
 * artwork of A11 is not used; all lengths are A11 design px times [scale].
 */
class CallBannerView(context: Context, private val scale: Float, regular: Typeface) : ViewGroup(context) {
    var onAnswer: (() -> Unit)? = null
    var onDecline: (() -> Unit)? = null
    var onDismiss: (() -> Unit)? = null
    var onOpen: (() -> Unit)? = null

    private val bold = Typeface.create(regular, Typeface.BOLD)
    private val panelHeight = 468f * scale
    private val shadowHeight = 36f * scale
    private val radius = 30f * scale

    private val photo = PhotoView(context)
    private val name = label(51f, bold, 0xE5FFFFFF.toInt())
    private val info = label(39f, regular, 0x80FFFFFF.toInt())
    private val decline = RoundButton(context, red = true)
    private val answer = RoundButton(context, red = false)

    // A11 is translucent over a blur (#303030 over light, #25282d over blue); opaque here so the native heads-up below stays hidden
    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF25282D.toInt() }
    private val shadowPaint = Paint()
    private val panelPath = Path()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private var breathing: ValueAnimator? = null
    private var shown = false

    init {
        setWillNotDraw(false)
        addView(photo); addView(name); addView(info); addView(decline); addView(answer)
        decline.contentDescription = context.getString(R.string.smartiscan_call_decline)
        answer.contentDescription = context.getString(R.string.smartiscan_call_answer)
        decline.setOnClickListener { onDecline?.invoke() }
        answer.setOnClickListener { onAnswer?.invoke() }
    }

    val totalHeight: Int get() = (panelHeight + shadowHeight).toInt()

    fun bind(title: CharSequence?, type: CharSequence?, avatar: Drawable?, declineIcon: Drawable?, answerIcon: Drawable?) {
        name.text = title ?: ""
        info.text = type ?: ""
        photo.avatar = avatar
        decline.glyph = declineIcon
        answer.glyph = answerIcon
    }

    private fun label(size: Float, face: Typeface, color: Int) = TextView(context).apply {
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size * scale)
        typeface = face
        setTextColor(color)
        gravity = Gravity.CENTER
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, totalHeight)
        val exact = { v: Float -> MeasureSpec.makeMeasureSpec(v.toInt(), MeasureSpec.EXACTLY) }
        photo.measure(exact(108f * scale + 6f * scale), exact(108f * scale + 6f * scale))
        decline.measure(exact(144f * scale), exact(144f * scale))
        answer.measure(exact(144f * scale), exact(144f * scale))
        val textW = exact(w - 2 * (90f + 144f + 30f) * scale)
        name.measure(textW, MeasureSpec.makeMeasureSpec((70f * scale).toInt(), MeasureSpec.EXACTLY))
        info.measure(textW, MeasureSpec.makeMeasureSpec((54f * scale).toInt(), MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        fun centre(v: View, cx: Float, cy: Float) {
            val x = (cx - v.measuredWidth / 2f).toInt(); val y = (cy - v.measuredHeight / 2f).toInt()
            v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight)
        }
        centre(photo, w / 2f, 180f * scale)
        centre(name, w / 2f, 320f * scale)
        centre(info, w / 2f, 380f * scale)
        centre(decline, (90f + 72f) * scale, 342f * scale)
        centre(answer, w - (90f + 72f) * scale, 342f * scale)
        panelPath.reset()
        val rect = RectF(0f, 0f, w.toFloat(), panelHeight)
        panelPath.addRoundRect(rect, floatArrayOf(0f, 0f, 0f, 0f, radius, radius, radius, radius), Path.Direction.CW)
        shadowPaint.shader = LinearGradient(0f, panelHeight, 0f, panelHeight + shadowHeight,
            0x40000000, 0, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, panelHeight - radius, width.toFloat(), panelHeight + shadowHeight, shadowPaint)
        canvas.drawPath(panelPath, panelPaint)
    }

    // ---- entry, exit, breathing (A11 incoming_call_heads_up_top_in / _out, C0651E) ----

    fun enter() {
        shown = true
        pivotX = width / 2f; pivotY = height / 2f
        translationY = -totalHeight.toFloat(); scaleX = 1.1f; scaleY = 1.1f
        animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(300).setInterpolator(DECELERATE_CUBIC)
            .setListener(null).withEndAction { startBreathing() }.start()
    }

    fun exit(end: () -> Unit) {
        stopBreathing()
        if (!shown) { end(); return }
        shown = false
        animate().translationY(-totalHeight.toFloat()).scaleX(1.1f).scaleY(1.1f).setDuration(400)
            .setInterpolator(ACCELERATE_CUBIC).setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) { animate().setListener(null); end() }
                override fun onAnimationCancel(a: Animator) { animate().setListener(null); end() }
            }).start()
    }

    private fun startBreathing() {
        stopBreathing()
        // 875 ms: answer 1 -> 1.1, decline 1 -> 0.9; then (after 875 ms) 1750 ms reversing: answer 0.9 + 0.2v
        val first = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 875; interpolator = DecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                answer.scaleX = 1f + .1f * f; answer.scaleY = answer.scaleX
                decline.scaleX = 1f - .1f * f; decline.scaleY = decline.scaleX
            }
        }
        val loop = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 1750; startDelay = 875
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
            repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
            addUpdateListener {
                val v = it.animatedValue as Float
                answer.scaleX = .9f + .2f * v; answer.scaleY = answer.scaleX
                decline.scaleX = .9f + .2f * (1f - v); decline.scaleY = decline.scaleX
            }
        }
        first.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: Animator) { if (shown) { breathing = loop; loop.start() } }
        })
        breathing = first
        first.startDelay = 300
        first.start()
    }

    private fun stopBreathing() {
        breathing?.let { it.removeAllListeners(); it.cancel() }
        breathing = null
    }

    // ---- touch: only upward drags (dismiss), a tap on the panel opens the call screen ----

    private var downY = 0f
    private var downX = 0f
    private var dragging = false
    private var velocity: VelocityTracker? = null

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; dragging = false; pauseBreathing(true) }
            MotionEvent.ACTION_MOVE -> if (!dragging && downY - e.rawY > slop) { dragging = true; startTracking(e); return true }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pauseBreathing(false)
        }
        return false
    }

    private fun startTracking(e: MotionEvent) {
        velocity?.recycle()
        velocity = VelocityTracker.obtain().also { it.addMovement(e) }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && downY - e.rawY > slop) { dragging = true; startTracking(e) }
                if (dragging) {
                    velocity?.addMovement(e)
                    translationY = (e.rawY - downY).coerceAtMost(0f)
                }
            }
            MotionEvent.ACTION_UP -> {
                pauseBreathing(false)
                if (!dragging) {
                    if (abs(e.rawX - downX) < slop && abs(e.rawY - downY) < slop) onOpen?.invoke()
                } else {
                    velocity?.computeCurrentVelocity(1000)
                    val vy = velocity?.yVelocity ?: 0f
                    // A11: |vy| > 2500 px/s or dragged more than half of the 468 px blur strip
                    if (vy < -2500f * scale || -translationY > 234f * scale) {
                        animate().translationY(-totalHeight.toFloat()).setDuration(150).setInterpolator(DecelerateInterpolator(1.5f))
                            .withEndAction { onDismiss?.invoke() }.start()
                    } else {
                        animate().translationY(0f).setDuration(150).setInterpolator(DecelerateInterpolator(1.5f)).start()
                    }
                }
                velocity?.recycle(); velocity = null
            }
            MotionEvent.ACTION_CANCEL -> {
                pauseBreathing(false)
                if (dragging) animate().translationY(0f).setDuration(150).start()
                velocity?.recycle(); velocity = null
            }
        }
        return true
    }

    private fun pauseBreathing(pause: Boolean) {
        val b = breathing ?: return
        if (pause && b.isRunning) b.pause() else if (!pause && b.isPaused) b.resume()
    }

    override fun onDetachedFromWindow() {
        stopBreathing()
        super.onDetachedFromWindow()
    }

    /** Round caller photo with the white ring; without a photo a grey silhouette. */
    private class PhotoView(context: Context) : View(context) {
        var avatar: Drawable? = null
            set(v) { field = v; invalidate() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val clip = Path()

        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val cx = w / 2f
            val ring = w * 3f / 114f
            val r = cx - ring / 2f
            clip.reset(); clip.addCircle(cx, cx, r, Path.Direction.CW)
            c.save(); c.clipPath(clip)
            val a = avatar
            if (a != null) {
                a.setBounds(0, 0, width, height); a.draw(c)
            } else {
                paint.style = Paint.Style.FILL; paint.color = 0xFF55585C.toInt()
                c.drawCircle(cx, cx, r, paint)
                paint.color = 0xFFD2D2D2.toInt()
                c.drawCircle(cx, cx - r * .22f, r * .36f, paint)
                c.drawOval(cx - r * .72f, cx + r * .30f, cx + r * .72f, cx + r * 1.5f, paint)
            }
            c.restore()
            paint.style = Paint.Style.STROKE; paint.strokeWidth = ring; paint.color = Color.WHITE
            c.drawCircle(cx, cx, r, paint)
        }
    }

    /** A11 hang_up_btn / answer_btn: a lit glossy disc with the handset, darker while pressed. */
    private class RoundButton(context: Context, val red: Boolean) : View(context) {
        var glyph: Drawable? = null
            set(v) { field = v; invalidate() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        init { isClickable = true }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val r = w / 2f
            val top = if (red) 0xFFE5453F.toInt() else 0xFF9BCB4A.toInt()
            val bottom = if (red) 0xFFB4181B.toInt() else 0xFF5FA21C.toInt()
            paint.style = Paint.Style.FILL
            paint.shader = LinearGradient(0f, 0f, 0f, w, top, bottom, Shader.TileMode.CLAMP)
            c.drawCircle(r, r, r, paint)
            paint.shader = null
            if (isPressed) { paint.color = 0x4D000000; c.drawCircle(r, r, r, paint) }
            glyph?.let {
                val g = (w * .5f).toInt(); val o = ((w - g) / 2f).toInt()
                it.setBounds(o, o, o + g, o + g); it.setTint(Color.WHITE); it.draw(c)
            }
        }

        override fun setPressed(pressed: Boolean) { super.setPressed(pressed); invalidate() }
    }

    companion object {
        private val DECELERATE_CUBIC = PathInterpolator(0.215f, 0.61f, 0.355f, 1f)
        private val ACCELERATE_CUBIC = PathInterpolator(0.55f, 0.055f, 0.675f, 0.19f)
    }
}
