package org.smartiscan.notification.probe;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.widget.TextView;

/** Public-API acceptance producer, manually installed; never in PRODUCT_PACKAGES. */
public class MainActivity extends Activity {
    private NotificationManager manager;
    private MediaSession media;
    private boolean playing = true;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        TextView label = new TextView(this);
        label.setText("Notification acceptance probe");
        label.setPadding(32, 160, 32, 32);
        setContentView(label);
        manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                "normal", "Acceptance", NotificationManager.IMPORTANCE_DEFAULT));
        manager.createNotificationChannel(new NotificationChannel(
                "heads_up", "Heads-up acceptance", NotificationManager.IMPORTANCE_HIGH));
        schedule(getIntent());
    }

    @Override public void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        schedule(intent);
    }

    private void schedule(Intent intent) {
        int delay = Math.max(0, Math.min(5000, intent.getIntExtra("delay", 0)));
        new android.os.Handler(getMainLooper()).postDelayed(() -> handle(intent), delay);
    }

    private Notification.Builder builder(String channel, String title, String text) {
        Intent intent = new Intent(this, MainActivity.class).putExtra("action", "opened");
        return new Notification.Builder(this, channel)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title).setContentText(text)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(PendingIntent.getActivity(this, 0, intent,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true);
    }

    private void handle(Intent intent) {
        String action = intent.getStringExtra("action");
        if ("clear".equals(action)) {
            manager.cancelAll();
            if (media != null) { media.release(); media = null; }
        } else if ("normal".equals(action)) {
            manager.notify(1, builder("normal", "普通通知", "点按打开，向左右滑动清除")
                    .setStyle(new Notification.BigTextStyle()
                            .bigText("普通通知展开内容。保留原生点击、焦点、展开与滑动行为。"))
                    .build());
        } else if ("many".equals(action)) {
            for (int n = 0; n < 12; n++) {
                manager.notify(100 + n, builder("normal", "滚动测试 " + n,
                        "通知列表滚动与上下边界检查").setGroup("scroll-" + n).build());
            }
        } else if ("group".equals(action)) {
            for (int n = 0; n < 3; n++) {
                manager.notify(10 + n, builder("normal", "分组子项 " + n, "分组展开/收起验收")
                        .setGroup("acceptance-group").build());
            }
            manager.notify(9, builder("normal", "分组通知", "三个子项")
                    .setGroup("acceptance-group").setGroupSummary(true)
                    .setStyle(new Notification.InboxStyle().addLine("子项 0")
                            .addLine("子项 1").addLine("子项 2")).build());
        } else if ("heads_up".equals(action)) {
            manager.notify(20, builder("heads_up", "悬浮通知", "悬浮点击、展开与滑走验收")
                    .setCategory(Notification.CATEGORY_MESSAGE).build());
        } else if ("media".equals(action)) {
            if (media != null) media.release();
            media = new MediaSession(this, "acceptance");
            media.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() { playing = true; showMedia(); }
                @Override public void onPause() { playing = false; showMedia(); }
            });
            media.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "媒体通知验收")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "Acceptance").build());
            media.setActive(true);
            playing = true;
            showMedia();
        } else if ("toggle_media".equals(action) && media != null) {
            playing = !playing;
            showMedia();
        }
    }

    private void showMedia() {
        media.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        1000, playing ? 1f : 0f).build());
        PendingIntent toggle = PendingIntent.getActivity(this, 1,
                new Intent(this, MainActivity.class).putExtra("action", "toggle_media"),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        manager.notify(30, builder("normal", "媒体通知验收", playing ? "播放状态" : "暂停状态")
                .addAction(new Notification.Action.Builder(
                        playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        playing ? "暂停" : "播放", toggle).build())
                .setStyle(new Notification.MediaStyle().setMediaSession(media.getSessionToken())
                        .setShowActionsInCompactView(0))
                .setCategory(Notification.CATEGORY_TRANSPORT).build());
    }

    @Override public void onDestroy() {
        if (media != null) media.release();
        super.onDestroy();
    }
}
