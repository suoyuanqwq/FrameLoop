package com.maplecode.steadyrec;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

/** Serializes screenshot requests and always restores the floating UI after completion/timeout. */
final class ScreenshotCoordinator {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static boolean active;
    private static Context owner;
    private static final Runnable WATCHDOG = () -> {
        if (active) finishInternal(owner, AppLanguage.text(R.string.screenshot_timeout));
    };

    private ScreenshotCoordinator() {}
    static boolean busy() { return active; }

    static boolean begin(Context context) {
        if (!FeatureAvailability.screenshots(context) || active) return false;
        active = true;
        owner = context.getApplicationContext();
        FloatingControlService.refreshCaptureVisibility();
        MAIN.removeCallbacks(WATCHDOG);
        MAIN.postDelayed(WATCHDOG, 30_000L);
        return true;
    }

    static void finish(Context context, int message) {
        finish(context, AppLanguage.text(message));
    }

    static void finish(Context context, String message) {
        Context app = context.getApplicationContext();
        MAIN.post(() -> {
            if (!active) return;
            finishInternal(app, message);
        });
    }

    private static void finishInternal(Context context, String message) {
        active = false;
        owner = null;
        MAIN.removeCallbacks(WATCHDOG);
        FloatingControlService.refreshCaptureVisibility();
        if (context != null && message != null) Toast.makeText(context, message, Toast.LENGTH_LONG).show();
    }
}
