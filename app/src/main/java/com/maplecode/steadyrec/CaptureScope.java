package com.maplecode.steadyrec;

import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;

/** Requests system-owned scope selection; does not infer scope from undocumented token extras. */
final class CaptureScope {
    static final String EXTRA_DISPLAY = "com.maplecode.steadyrec.capture.preferDisplay";
    private CaptureScope() {}

    /** Selection is always left to Android. The returned grant does not disclose its scope. */
    static boolean prefersDisplay(Context c) { return Build.VERSION.SDK_INT < 34; }

    static Intent consentIntent(MediaProjectionManager manager, boolean display) {
        if (Build.VERSION.SDK_INT < 34) return manager.createScreenCaptureIntent();
        return manager.createScreenCaptureIntent(display ? MediaProjectionConfig.createConfigForDefaultDisplay()
                : MediaProjectionConfig.createConfigForUserChoice());
    }
}
