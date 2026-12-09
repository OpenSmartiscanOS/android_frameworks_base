package org.smartiscan.systemui.probe;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;
import android.widget.Toast;
import org.smartiscan.sdk.theme.ThemeManager;

/** Manually built acceptance probe; never included in PRODUCT_PACKAGES. */
public class MainActivity extends Activity {
    private TextView page;
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        TextView v = new TextView(this);
        page = v;
        v.setText("SystemUI acceptance probe");
        v.setTextColor(0xffffffff);
        v.setBackgroundColor(0xff182d43);
        v.setPadding(40, 180, 40, 40);
        setContentView(v);
        new Thread(() -> {
            ThemeManager manager = ThemeManager.from(this);
            Log.i("P13_PROBE", "permission=" + checkSelfPermission("org.smartiscan.permission.ACCESS_RUNTIME")
                + " theme=" + manager.getCurrent()
                + " battery57=" + (manager.getDrawable("system.statusbar.battery.normal.level_57") != null)
                + " standardToast=" + (manager.getDrawable("system.toast.background") != null));
        }, "P13PermissionProbe").start();
        handle(getIntent());
    }
    @Override public void onNewIntent(Intent intent) { super.onNewIntent(intent); handle(intent); }
    private void handle(Intent intent) {
        if (intent.hasExtra("light")) {
            boolean light = intent.getBooleanExtra("light", false);
            page.setBackgroundColor(light ? 0xffffffff : 0xff182d43);
            page.setTextColor(light ? 0xff000000 : 0xffffffff);
            int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS;
            getWindow().getInsetsController().setSystemBarsAppearance(light ? mask : 0, mask);
        }
        String text = intent.getStringExtra("toast");
        if (text != null) Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }
}
