package com.relaybell.mbcast;

import android.accessibilityservice.AccessibilityService;
import android.os.Build;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

/**
 * 輕量無障礙服務：提供免 Root 之 Android 系統級立即熄屏休眠 (GLOBAL_ACTION_LOCK_SCREEN)
 */
public class ScreenSleepService extends AccessibilityService {

    private static final String TAG = "MbcastSleepService";
    private static volatile ScreenSleepService instance = null;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "ScreenSleepService connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 不監聽任何內容，零效能消耗
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    public static boolean isEnabled() {
        return instance != null;
    }

    public static boolean lockScreenNow() {
        ScreenSleepService svc = instance;
        if (svc == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                boolean ok = svc.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
                Log.i(TAG, "GLOBAL_ACTION_LOCK_SCREEN result=" + ok);
                return ok;
            } catch (Exception e) {
                Log.w(TAG, "lockScreenNow error", e);
            }
        }
        return false;
    }
}

