package com.maplecode.steadyrec;

import android.content.Context;

/** Explicit opt-in for the unfinished screenshot permission flow. Default is always off. */
final class FeatureAvailability {
    private FeatureAvailability() {}
    static boolean screenshots(Context context) {
        return context.getSharedPreferences("frameloop_experiments", Context.MODE_PRIVATE)
                .getBoolean("screenshots", false);
    }
    static void setScreenshots(Context context, boolean enabled) {
        context.getSharedPreferences("frameloop_experiments", Context.MODE_PRIVATE)
                .edit().putBoolean("screenshots", enabled).apply();
    }
}
