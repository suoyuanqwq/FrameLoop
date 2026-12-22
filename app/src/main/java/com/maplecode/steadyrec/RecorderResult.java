package com.maplecode.steadyrec;

import android.content.Context;
import android.content.SharedPreferences;

/** A bounded local record of the last stop; no app name, captured content, URI or account data. */
final class RecorderResult {
    private static final String PREFS = "steady_last_result";
    private RecorderResult() {}

    static void save(Context c, boolean error, String message, String detail) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("error", error).putString("language", AppLanguage.tag(c))
                .putString("message", message).putString("detail", detail).apply();
    }

    static RecorderState read(Context c) {
        SharedPreferences prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String message = prefs.getString("message", null);
        if (message == null) return null;
        RecorderState.Phase phase = prefs.getBoolean("error", false) ? RecorderState.Phase.ERROR : RecorderState.Phase.SAVED;
        return new RecorderState(phase, message, prefs.getString("detail", ""), 0, null, prefs.getString("language", AppLanguage.CHINESE));
    }
}
