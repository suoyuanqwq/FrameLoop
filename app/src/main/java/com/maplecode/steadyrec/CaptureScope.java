package com.maplecode.steadyrec;

import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;

/** A request for system app selection or full-display capture. Android still owns consent. */
final class CaptureScope {
    static final String EXTRA_DISPLAY = "com.maplecode.steadyrec.capture.preferDisplay";
    private static final String PREFS = "steady_projection", DISPLAY = "entire_display";
    private CaptureScope() {}

    static boolean prefersDisplay(Context c) {
        return Build.VERSION.SDK_INT < 34 || c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(DISPLAY, false);
    }

    static void setPrefersDisplay(Context c, boolean display) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(DISPLAY, display).apply();
    }

    static Intent consentIntent(MediaProjectionManager manager, boolean display) {
        if (Build.VERSION.SDK_INT < 34) return manager.createScreenCaptureIntent();
        return manager.createScreenCaptureIntent(display ? MediaProjectionConfig.createConfigForDefaultDisplay()
                : MediaProjectionConfig.createConfigForUserChoice());
    }
}
