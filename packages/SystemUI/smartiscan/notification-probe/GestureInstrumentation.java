package org.smartiscan.notification.probe;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;

/** Public UiAutomation input for the two-finger shade acceptance case. */
public class GestureInstrumentation extends Instrumentation {
    private Bundle options;
    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        options = arguments != null ? arguments : new Bundle();
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            // Connect before constructing timestamped input. A cold UiAutomation connection
            // can exceed the native status-bar long-press timeout.
            getUiAutomation();
            int width = getTargetContext().getResources().getDisplayMetrics().widthPixels;
            int height = getTargetContext().getResources().getDisplayMetrics().heightPixels;
            String gesture = options.getString("gesture", "two-finger");
            boolean two = gesture.equals("two-finger");
            boolean up = options.getString("direction", "down").equals("up");
            int count = two ? 2 : 1;
            float startY = up ? height * .88f : 6;
            float endY = up ? 6 : height * .8f;
            long down = SystemClock.uptimeMillis();
            inject(down, MotionEvent.ACTION_DOWN, 1, width, startY);
            if (two) inject(down,
                    MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    2, width, startY);
            for (int n = 1; n <= 30; n++) {
                SystemClock.sleep(30);
                float progress = n / 30f;
                if (gesture.equals("reverse")) {
                    progress = n <= 15 ? n / 20f : (30 - n) / 20f;
                }
                inject(down, MotionEvent.ACTION_MOVE, count, width,
                        startY + (endY - startY) * progress);
                if (gesture.equals("hold") && n == 15) SystemClock.sleep(4000);
            }
            if (two) inject(down,
                    MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    2, width, endY);
            inject(down, MotionEvent.ACTION_UP, 1, width,
                    gesture.equals("reverse") ? startY : endY);
            result.putString("result", gesture + " gesture injected");
            finish(Activity.RESULT_OK, result);
        } catch (RuntimeException failure) {
            result.putString("error", failure.toString());
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void inject(long down, int action, int count, int width, float y) {
        MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coordinates = new MotionEvent.PointerCoords[count];
        for (int n = 0; n < count; n++) {
            properties[n] = new MotionEvent.PointerProperties();
            properties[n].id = n;
            properties[n].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coordinates[n] = new MotionEvent.PointerCoords();
            coordinates[n].x = width * (n == 0 ? .4f : .6f);
            coordinates[n].y = y;
            coordinates[n].pressure = 1;
            coordinates[n].size = .05f;
        }
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                count, properties, coordinates, 0, 0, 1, 1, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            if (!getUiAutomation().injectInputEvent(event, true)) {
                throw new IllegalStateException("Input injection failed");
            }
        } finally {
            event.recycle();
        }
    }
}
