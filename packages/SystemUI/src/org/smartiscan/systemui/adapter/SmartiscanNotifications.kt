package org.smartiscan.systemui.adapter

import android.app.Notification
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.service.notification.StatusBarNotification
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import com.android.systemui.statusbar.notification.row.ExpandableNotificationRow
import com.android.systemui.statusbar.notification.row.NotifRemoteViewsFactory
import javax.inject.Inject
import kotlin.math.roundToInt
import org.smartiscan.systemui.NotificationStyle
import org.smartiscan.systemui.NotificationText
import org.smartiscan.systemui.R

/**
 * A11 notification content for the standard styles (A11 framework NotificationSmtEx.applySmartisanStandardTemplate,
 * smartisan_notification_template_*), built by SystemUI from the notification's public fields as RemoteViews of
 * its own layout, so inflation, reapply, the cache and click handling stay native (P1.3 stage 5, scheme B).
 * Media (A11 media templates) is drawn too; custom content, messaging/conversation, call and the new progress
 * style keep the A16 templates.
 *
 * Geometry in A11 design px (1080 wide): row 150 high; icon 90 at (30, 30); text column from 150, 30 from the
 * right; title line 23 from the top (title 33.75, "·" 18.75 with 15 on each side, time 30); text 31.25 under it,
 * 25 at the bottom; expanded parts under the text; actions 120 high, 31.25 bold.
 */
object SmartiscanNotifications {
    class Views(val contracted: RemoteViews, val expanded: RemoteViews?, val headsUp: RemoteViews)

    /** Background inflation thread. Null: native templates. */
    @JvmStatic
    fun create(sbn: StatusBarNotification, builder: Notification.Builder, systemUi: Context, minimized: Boolean): Views? {
        val cache = StyleCache.state.value
        val style = cache.notification ?: return null
        if (!cache.enabled || minimized) return null
        val n = sbn.notification
        if (sbn.packageName == SmartiscanCallBanner.DIALER && n.isStyle(Notification.CallStyle::class.java)) {
            return callViews(sbn, systemUi, style)
        }
        if (!isStandard(n, builder, sbn.packageName)) return null
        val e = n.extras
        val title = e.getCharSequence(Notification.EXTRA_TITLE_BIG) ?: e.getCharSequence(Notification.EXTRA_TITLE)
        val text = e.getCharSequence(Notification.EXTRA_TEXT)
        if (title.isNullOrEmpty() && text.isNullOrEmpty()) return null
        if (builder.style is Notification.MediaStyle) {
            // A11 keeps the large icon (cover) of media notifications
            val icon = largeIcon(n, systemUi, style) ?: iconBitmap(sbn, systemUi, style)
            val big = media(systemUi, style, n, title, text, icon, expanded = true)
            return Views(media(systemUi, style, n, title, text, icon, expanded = false), big, big)
        }
        val icon = iconBitmap(sbn, systemUi, style)
        val contracted = base(systemUi, style, n, title, text, icon)
        val big = expanded(systemUi, style, n, title, text, icon)
        return Views(contracted, big, big ?: base(systemUi, style, n, title, text, icon))
    }

    /**
     * The dialer's call notifications as A11 cards (spec dialer-p21-spec-b-incall.md 3.4): name, Incoming call /
     * Current call with the call timer, the small call icon; the CallStyle buttons are not drawn (A11 has none,
     * the incoming call buttons are on the banner [SmartiscanCallBanner]). Always the collapsed card.
     */
    private fun callViews(sbn: StatusBarNotification, systemUi: Context, style: NotificationStyle): Views? {
        val n = sbn.notification
        val e = n.extras
        val person = e.getParcelable(Notification.EXTRA_CALL_PERSON, android.app.Person::class.java)
        val title = person?.name ?: e.getCharSequence(Notification.EXTRA_TITLE) ?: return null
        val v = base(systemUi, style, n, title, e.getCharSequence(Notification.EXTRA_TEXT), iconBitmap(sbn, systemUi, style))
        return Views(v, null, v)
    }

    private fun isStandard(n: Notification, builder: Notification.Builder, pkg: String): Boolean {
        @Suppress("DEPRECATION")
        if (n.contentView != null || n.bigContentView != null || n.headsUpContentView != null) return false
        val style = builder.style
        if (style != null && style !is Notification.BigTextStyle && style !is Notification.InboxStyle &&
            style !is Notification.BigPictureStyle && style.javaClass != Notification.MediaStyle::class.java) return false
        if (n.category == Notification.CATEGORY_CALL) return false
        // inline reply needs the native action list and remote input view. Our own apps (org.smartiscan.*) are the
        // exception: A11 cards have no inline reply (the reply is on the lock screen pop-up), the card skips those actions,
        // and the A16 native templates would strip the bold of the verification code (cleanUpSpansAndNewLines)
        if (!pkg.startsWith("org.smartiscan.") && n.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true) return false
        return true
    }

    private fun px(s: NotificationStyle, v: Float) = (v * s.scale).roundToInt()

    private fun base(ctx: Context, s: NotificationStyle, n: Notification, title: CharSequence?, text: CharSequence?,
            icon: Bitmap?): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.smartiscan_notification)
        icon(v, s, icon)
        column(v, s)
        header(v, s, n, title, hasText = !text.isNullOrEmpty())
        val sub = n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
        body(v, s, R.id.smartiscan_notification_text, text ?: sub)
        progress(v, s, n)
        return v
    }

    private fun expanded(ctx: Context, s: NotificationStyle, n: Notification, title: CharSequence?,
            text: CharSequence?, icon: Bitmap?): RemoteViews? {
        val e = n.extras
        val bigText = e.getCharSequence(Notification.EXTRA_BIG_TEXT)
        val lines = e.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        val picture = picture(ctx, e)
        val actions = n.actions.orEmpty().filter { it.actionIntent != null && it.remoteInputs.isNullOrEmpty() }.take(3)
        val hasBig = !bigText.isNullOrEmpty() || !lines.isNullOrEmpty() || picture != null
        if (!hasBig && actions.isEmpty()) return null
        val summary = e.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)
        val v = RemoteViews(ctx.packageName, R.layout.smartiscan_notification)
        icon(v, s, icon)
        column(v, s)
        header(v, s, n, e.getCharSequence(Notification.EXTRA_TITLE_BIG) ?: title, hasText = true)
        when {
            !bigText.isNullOrEmpty() -> {
                body(v, s, R.id.smartiscan_notification_text, bigText)
                v.setInt(R.id.smartiscan_notification_text, "setMaxLines", Int.MAX_VALUE)
            }
            !lines.isNullOrEmpty() -> {
                // A11 inbox: inbox_text0..6, single lines; the summary (or the text) stays on the first line
                body(v, s, R.id.smartiscan_notification_text, summary ?: text)
                v.setViewVisibility(R.id.smartiscan_notification_lines, View.VISIBLE)
                lines.take(LINES.size).forEachIndexed { i, line -> body(v, s, LINES[i], line) }
            }
            else -> body(v, s, R.id.smartiscan_notification_text, summary ?: text)
        }
        if (picture != null) {
            // A11 big_picture: 13dp above, 16dp below, centerCrop, at most 284dp high
            v.setViewVisibility(R.id.smartiscan_notification_picture, View.VISIBLE)
            v.setImageViewIcon(R.id.smartiscan_notification_picture, picture)
            v.setViewLayoutMargin(R.id.smartiscan_notification_picture, RemoteViews.MARGIN_TOP, 32.5f * s.scale, TypedValue.COMPLEX_UNIT_PX)
            v.setInt(R.id.smartiscan_notification_picture, "setMaxHeight", px(s, 710f))
        }
        progress(v, s, n)
        if (actions.isNotEmpty()) {
            // A11 notification_material_action_list: 48dp, 12.5dp bold #9a000000, no background
            v.setViewVisibility(R.id.smartiscan_notification_actions, View.VISIBLE)
            v.setViewLayoutHeight(R.id.smartiscan_notification_actions, 120f * s.scale, TypedValue.COMPLEX_UNIT_PX)
            v.setViewLayoutMargin(R.id.smartiscan_notification_actions, RemoteViews.MARGIN_TOP, 15f * s.scale, TypedValue.COMPLEX_UNIT_PX)
            actions.forEachIndexed { i, a ->
                val id = ACTIONS[i]
                v.setViewVisibility(id, View.VISIBLE)
                v.setTextViewText(id, a.title)
                v.setTextColor(id, s.actionColor)
                v.setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_PX, 31.25f * s.scale)
                v.setOnClickPendingIntent(id, a.actionIntent)
            }
            v.setViewPadding(R.id.smartiscan_notification_column, 0, 0, 0, 0)
        }
        return v
    }

    /**
     * A11 smartisan_notification_template_material_media (collapsed: up to 3 compact actions, 36x48dp, 12dp apart,
     * 38dp from the end) and _big_media (2 px #14000000 divider, up to 5 actions in equal cells, 36dp from both
     * sides). Action glyphs take the action colour.
     */
    private fun media(ctx: Context, s: NotificationStyle, n: Notification, title: CharSequence?, text: CharSequence?,
            icon: Bitmap?, expanded: Boolean): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.smartiscan_notification)
        icon(v, s, icon)
        column(v, s)
        header(v, s, n, title, hasText = !text.isNullOrEmpty())
        body(v, s, R.id.smartiscan_notification_text, text)
        val actions = n.actions.orEmpty()
        if (!expanded) {
            val indices = n.extras.getIntArray(Notification.EXTRA_COMPACT_ACTIONS)
            val compact = if (indices == null) actions.take(3)
                else indices.toList().mapNotNull { i -> actions.getOrNull(i) }
            val shown = compact.filter { it.actionIntent != null }.take(MEDIA_COMPACT.size)
            if (shown.isEmpty()) return v
            v.setViewVisibility(R.id.smartiscan_notification_media_compact, View.VISIBLE)
            v.setViewLayoutMargin(R.id.smartiscan_notification_media_compact, RemoteViews.MARGIN_END, 95f * s.scale, TypedValue.COMPLEX_UNIT_PX)
            shown.forEachIndexed { i, a -> mediaButton(v, s, MEDIA_COMPACT[i], a, if (i == 0) 0f else 30f) }
            // the text gives way to the buttons
            v.setViewLayoutMargin(R.id.smartiscan_notification_column, RemoteViews.MARGIN_END,
                (95f + shown.size * 120f) * s.scale, TypedValue.COMPLEX_UNIT_PX)
            return v
        }
        val shown = actions.filter { it.actionIntent != null }.take(MEDIA_BIG.size)
        if (shown.isEmpty()) return v
        v.setViewVisibility(R.id.smartiscan_notification_media_divider, View.VISIBLE)
        v.setViewLayoutHeight(R.id.smartiscan_notification_media_divider, 2f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setInt(R.id.smartiscan_notification_media_divider, "setBackgroundColor", s.dividerColor)
        v.setViewLayoutMargin(R.id.smartiscan_notification_media_divider, RemoteViews.MARGIN_TOP, 25f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setViewLayoutMargin(R.id.smartiscan_notification_media_divider, RemoteViews.MARGIN_START, -150f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setViewLayoutMargin(R.id.smartiscan_notification_media_divider, RemoteViews.MARGIN_END, -30f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setViewVisibility(R.id.smartiscan_notification_media_big, View.VISIBLE)
        v.setViewLayoutMargin(R.id.smartiscan_notification_media_big, RemoteViews.MARGIN_START, (90f - 150f) * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setViewLayoutMargin(R.id.smartiscan_notification_media_big, RemoteViews.MARGIN_END, (90f - 30f) * s.scale, TypedValue.COMPLEX_UNIT_PX)
        shown.forEachIndexed { i, a -> mediaButton(v, s, MEDIA_BIG[i], a, 0f) }
        v.setViewPadding(R.id.smartiscan_notification_column, 0, 0, 0, 0)
        return v
    }

    private fun mediaButton(v: RemoteViews, s: NotificationStyle, id: Int, a: Notification.Action, start: Float) {
        v.setViewVisibility(id, View.VISIBLE)
        v.setImageViewIcon(id, a.getIcon())
        v.setInt(id, "setColorFilter", s.actionColor)
        v.setViewLayoutWidth(id, 90f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setViewLayoutHeight(id, 120f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setViewLayoutMargin(id, RemoteViews.MARGIN_START, start * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setOnClickPendingIntent(id, a.actionIntent)
        v.setContentDescription(id, a.title)
    }

    private fun largeIcon(n: Notification, ctx: Context, s: NotificationStyle): Bitmap? {
        val d = n.getLargeIcon()?.loadDrawable(ctx) ?: return null
        val size = (90f * s.scale).roundToInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, size, size)
        d.draw(Canvas(out))
        return out
    }

    private fun icon(v: RemoteViews, s: NotificationStyle, icon: Bitmap?) {
        val id = R.id.smartiscan_notification_icon
        if (icon == null) { v.setViewVisibility(id, View.GONE); return }
        v.setImageViewBitmap(id, icon)
        v.setViewLayoutWidth(id, 90f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setViewLayoutHeight(id, 90f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setViewLayoutMargin(id, RemoteViews.MARGIN_START, 30f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setViewLayoutMargin(id, RemoteViews.MARGIN_TOP, 30f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        // the row is at least 150 high (A11 notification_min_height 60dp): 30 + 90 + 30
        v.setViewLayoutMargin(id, RemoteViews.MARGIN_BOTTOM, 30f * s.scale, TypedValue.COMPLEX_UNIT_PX)
    }

    private fun column(v: RemoteViews, s: NotificationStyle) {
        val id = R.id.smartiscan_notification_column
        v.setViewLayoutMargin(id, RemoteViews.MARGIN_START, 150f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setViewLayoutMargin(id, RemoteViews.MARGIN_END, 30f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setViewPadding(id, 0, 0, 0, px(s, 25f))
    }

    private fun header(v: RemoteViews, s: NotificationStyle, n: Notification, title: CharSequence?, hasText: Boolean) {
        // A11: 23 from the top (9dp); only a title: 26 more so that it sits in the middle (header_line_padding_top)
        v.setViewLayoutMargin(R.id.smartiscan_notification_header, RemoteViews.MARGIN_TOP,
            (if (hasText) 23f else 49f) * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setTextViewText(R.id.smartiscan_notification_title, title ?: "")
        v.setTextColor(R.id.smartiscan_notification_title, s.titleColor)
        v.setTextViewTextSize(R.id.smartiscan_notification_title, TypedValue.COMPLEX_UNIT_PX, 33.75f * s.scale)
        // the time follows the title; the title gives way (A11 header_line marginEnd 38dp)
        v.setInt(R.id.smartiscan_notification_title, "setMaxWidth", px(s, 1020f - 150f - 30f - 220f))
        // an updated notification is reapplied to the old views: the unused time views must be hidden explicitly
        v.setViewVisibility(R.id.smartiscan_notification_time_divider, View.GONE)
        v.setViewVisibility(R.id.smartiscan_notification_time, View.GONE)
        v.setViewVisibility(R.id.smartiscan_notification_chronometer, View.GONE)
        val chrono = n.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER)
        val showWhen = n.`when` != 0L && n.extras.getBoolean(Notification.EXTRA_SHOW_WHEN, true)
        if (!showWhen && !chrono) return
        v.setViewVisibility(R.id.smartiscan_notification_time_divider, View.VISIBLE)
        v.setTextColor(R.id.smartiscan_notification_time_divider, s.textColor)
        v.setTextViewTextSize(R.id.smartiscan_notification_time_divider, TypedValue.COMPLEX_UNIT_PX, 18.75f * s.scale)
        // 15 (time_divider margin) + 4: the A11 marquee title is 4 px wider than its text (measured)
        v.setViewLayoutMargin(R.id.smartiscan_notification_time_divider, RemoteViews.MARGIN_START, 19f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setViewLayoutMargin(R.id.smartiscan_notification_time_divider, RemoteViews.MARGIN_END, 15f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        val id = if (chrono) R.id.smartiscan_notification_chronometer else R.id.smartiscan_notification_time
        v.setViewVisibility(id, View.VISIBLE)
        v.setTextColor(id, s.timeColor)
        v.setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_PX, 30f * s.scale)
        if (chrono) {
            val base = n.`when` + (android.os.SystemClock.elapsedRealtime() - System.currentTimeMillis())
            v.setChronometer(id, base, null, true)
            v.setChronometerCountDown(id, n.extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN))
        } else {
            v.setLong(id, "setTime", n.`when`)
            v.setBoolean(id, "setShowRelativeTime", true)
        }
    }

    private fun body(v: RemoteViews, s: NotificationStyle, id: Int, text: CharSequence?) {
        if (text.isNullOrEmpty()) return
        v.setViewVisibility(id, View.VISIBLE)
        v.setTextViewText(id, text)
        v.setTextColor(id, s.textColor)
        v.setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_PX, 31.25f * s.scale)
        v.setViewLayoutMargin(id, RemoteViews.MARGIN_TOP, 11f * s.scale, TypedValue.COMPLEX_UNIT_PX)
    }

    private fun progress(v: RemoteViews, s: NotificationStyle, n: Notification) {
        val e = n.extras
        val max = e.getInt(Notification.EXTRA_PROGRESS_MAX)
        val indeterminate = e.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)
        if (max <= 0 && !indeterminate) return
        // A11 part_line2 progress: 12dp high, 2dp above
        val id = R.id.smartiscan_notification_progress
        v.setViewVisibility(id, View.VISIBLE)
        v.setProgressBar(id, max, e.getInt(Notification.EXTRA_PROGRESS), indeterminate)
        v.setViewLayoutHeight(id, 30f * s.scale, TypedValue.COMPLEX_UNIT_PX)
        v.setViewLayoutMargin(id, RemoteViews.MARGIN_TOP, 5f * s.scale, TypedValue.COMPLEX_UNIT_PX)
    }

    private fun picture(ctx: Context, e: android.os.Bundle): Icon? {
        e.getParcelable(Notification.EXTRA_PICTURE_ICON, Icon::class.java)?.let { return it }
        return e.getParcelable(Notification.EXTRA_PICTURE, Bitmap::class.java)?.let { Icon.createWithBitmap(it) }
    }

    /**
     * A11 NotificationSmtEx.bindSmartisanIconGroup: the app's launcher icon (here the theme icon first, as on the
     * desktop), the small icon for system packages; a white monochrome icon (BitmapUtil.isWhiteDrawable) is
     * tinted #5c89f2 on a white circle with a 1.7 px #0d000000 ring, 25 px padding (smartisan_notification_icon_bg).
     */
    private fun iconBitmap(sbn: StatusBarNotification, ctx: Context, s: NotificationStyle): Bitmap? {
        val size = (90f * s.scale).roundToInt().coerceAtLeast(1)
        val pkg = sbn.packageName
        // A11 getNotificationAppIcon: ApplicationInfo.icon, 0 (no icon, or a system package) = the small icon
        val drawable: Drawable? = if (pkg in SMALL_ICON_PACKAGES) null else try {
            org.smartiscan.sdk.theme.ThemeManager.from(ctx).getAppIcon(pkg)?.mutate()
                ?: ctx.packageManager.getApplicationInfo(pkg, 0).takeIf { it.icon != 0 }
                    ?.loadIcon(ctx.packageManager)
        } catch (e: PackageManager.NameNotFoundException) { null }
        // the small icon without the notification colour tint (A11 checks the glyph itself)
        val d = drawable ?: sbn.notification.smallIcon?.loadDrawable(sbn.packageContextOrNull(ctx))
            ?.mutate()?.apply { setTintList(null) } ?: return null
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        if (isWhite(d)) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val stroke = 1.7f * s.scale
            p.color = s.iconCircle
            c.drawCircle(size / 2f, size / 2f, size / 2f, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = stroke
            p.color = s.iconStroke
            c.drawCircle(size / 2f, size / 2f, size / 2f - stroke / 2f, p)
            val pad = (25f * s.scale).roundToInt()
            d.setBounds(pad, pad, size - pad, size - pad)
            d.setTint(s.iconTint)
            d.draw(c)
        } else {
            d.setBounds(0, 0, size, size)
            d.draw(c)
        }
        return out
    }

    private fun StatusBarNotification.packageContextOrNull(ctx: Context): Context = try {
        ctx.createPackageContext(packageName, 0)
    } catch (e: PackageManager.NameNotFoundException) { ctx }

    /** A11 BitmapUtil.isWhiteDrawable: the mean colour of the visible pixels has S <= 0.01 and V >= 0.99. */
    private fun isWhite(d: Drawable): Boolean {
        val b = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, 16, 16)
        d.draw(Canvas(b))
        var r = 0L; var g = 0L; var bl = 0L; var n = 0
        for (y in 0 until 16) for (x in 0 until 16) {
            val p = b.getPixel(x, y)
            if (Color.alpha(p) < 128) continue
            r += Color.red(p); g += Color.green(p); bl += Color.blue(p); n++
        }
        b.recycle()
        if (n == 0) return false
        val hsv = FloatArray(3)
        Color.RGBToHSV((r / n).toInt(), (g / n).toInt(), (bl / n).toInt(), hsv)
        return hsv[1] <= 0.01f && hsv[2] >= 0.99f
    }

    /** A11 NotificationSmtBase.NOTIFICATION_WHITE_LIST (system packages keep their small icon). */
    private val SMALL_ICON_PACKAGES = setOf("android", "com.android.systemui", "com.android.phone",
        "com.android.server.telecom", "com.android.dialer", "com.android.messaging", "com.android.email",
        "com.android.providers.downloads")

    private val LINES = intArrayOf(R.id.smartiscan_notification_line0, R.id.smartiscan_notification_line1,
        R.id.smartiscan_notification_line2, R.id.smartiscan_notification_line3, R.id.smartiscan_notification_line4,
        R.id.smartiscan_notification_line5, R.id.smartiscan_notification_line6)
    private val ACTIONS = intArrayOf(R.id.smartiscan_notification_action0, R.id.smartiscan_notification_action1,
        R.id.smartiscan_notification_action2)
    private val MEDIA_COMPACT = intArrayOf(R.id.smartiscan_notification_media_c0, R.id.smartiscan_notification_media_c1,
        R.id.smartiscan_notification_media_c2)
    private val MEDIA_BIG = intArrayOf(R.id.smartiscan_notification_media0, R.id.smartiscan_notification_media1,
        R.id.smartiscan_notification_media2, R.id.smartiscan_notification_media3, R.id.smartiscan_notification_media4)
}

/**
 * A11 card geometry for the native notification stack, read where A16 reads its dimens (one call per place):
 * side margins 30 (notification_horizontal_padding 24dp / 2), 23 between cards (notification_divider_height 9dp),
 * every card fully rounded 20 (notification_material_bg.9.png 24 px at xxhdpi × 400/480, fitted on the A11
 * screen) inside a 1 px #1f000000 outer line (theme system.notification.edge.color), white (theme
 * system.notification.card.color). Native values while the switch is off or the card style is missing.
 */
object NotificationGeometry {
    private fun style(): org.smartiscan.systemui.NotificationStyle? {
        val s = StyleCache.state.value
        return if (s.enabled) s.notification else null
    }
    @JvmStatic fun active() = style() != null
    @JvmStatic fun sidePadding(native: Int): Int = style()?.let { (30f * it.scale).roundToInt() } ?: native
    @JvmStatic fun gap(native: Int): Int = style()?.let { (23f * it.scale).roundToInt() } ?: native
    @JvmStatic fun radius(native: Int): Int = style()?.let { (RADIUS * it.scale).roundToInt() } ?: native
    @JvmStatic fun radius(native: Float): Float = style()?.let { RADIUS * it.scale } ?: native
    internal const val RADIUS = 20f
    @JvmStatic fun cardColor(native: Int): Int = style()?.cardColor ?: native

    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val edgePath = android.graphics.Path()
    private val edgeRect = android.graphics.RectF()

    /**
     * Draws the card background like A11 notification_material_bg.9.png: the fill 1 px inside the bounds and a
     * 1 px #1f000000 line on the outermost pixel, over whatever is behind the card (main thread, draw only).
     * Native setBounds + draw while the switch is off.
     */
    @JvmStatic fun drawBackground(canvas: Canvas, d: android.graphics.drawable.Drawable,
            l: Int, t: Int, r: Int, b: Int, radii: FloatArray) {
        val s = style()
        if (s == null || r - l < 3 || b - t < 3) { d.setBounds(l, t, r, b); d.draw(canvas); return }
        d.setBounds(l + 1, t + 1, r - 1, b - 1)
        d.draw(canvas)
        drawEdge(canvas, l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat(), radii, s)
    }

    /** The same card shape filled with [paint] (group stack and group rows). */
    internal fun drawCard(canvas: Canvas, rect: android.graphics.RectF, radii: FloatArray, paint: Paint,
            s: org.smartiscan.systemui.NotificationStyle) {
        if (rect.width() < 3 || rect.height() < 3) return
        edgePath.reset()
        edgeRect.set(rect.left + 1, rect.top + 1, rect.right - 1, rect.bottom - 1)
        edgePath.addRoundRect(edgeRect, radii, android.graphics.Path.Direction.CW)
        canvas.drawPath(edgePath, paint)
        drawEdge(canvas, rect.left, rect.top, rect.right, rect.bottom, radii, s)
    }

    private fun drawEdge(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, radii: FloatArray,
            s: org.smartiscan.systemui.NotificationStyle) {
        edgePaint.color = s.edgeColor
        edgePaint.strokeWidth = 1f
        edgeRect.set(l + .5f, t + .5f, r - .5f, b - .5f)
        edgePath.reset()
        edgePath.addRoundRect(edgeRect, radii, android.graphics.Path.Direction.CW)
        canvas.drawPath(edgePath, edgePaint)
    }

    private var reinflate: Runnable? = null
    private var last: org.smartiscan.systemui.NotificationStyle? = null

    /** ViewConfigCoordinator: rebuild every row when the card style comes, goes or changes (main thread). */
    @JvmStatic fun observe(callback: Runnable) { reinflate = callback; last = style() }

    private var relayout: Runnable? = null
    private val filters = mutableListOf<Runnable>()

    /** Notification filters whose result depends on the card style (MediaCoordinator: media cards in the list). */
    @JvmStatic fun observeFilter(callback: Runnable) { filters += callback }

    /** NotificationStackScrollLayout.initView: reload the stack dimens when the card style changes. */
    @JvmStatic fun observeLayout(callback: Runnable) { relayout = callback }

    internal fun onPublished() {
        val now = style()
        if (now == last) return
        last = now
        relayout?.run()
        filters.forEach { it.run() }
        reinflate?.run()
    }
}

/** Creates NotificationText for the Smartisan layout (the RemoteViews class filter would refuse it). */
class SmartiscanNotificationViewFactory @Inject constructor() : NotifRemoteViewsFactory {
    override fun instantiate(row: ExpandableNotificationRow, layoutType: Int, parent: View?, name: String,
            context: Context, attrs: AttributeSet): View? =
        if (name == NotificationText::class.java.name) NotificationText(context, attrs) else null
}
