package com.maplecode.steadyrec;

import android.app.LocaleManager;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;
import android.os.LocaleList;

/** A single language preference for UI, background capture and process-local messages. */
final class AppLanguage {
    static final String CHINESE = "zh-CN", ENGLISH = "en";
    private static final String PREFS = "frameloop_language", KEY = "selected";
    private static volatile Context resourceContext;
    private AppLanguage() {}

    static String tag(Context c) {
        if (Build.VERSION.SDK_INT >= 33) {
            LocaleManager manager = c.getSystemService(LocaleManager.class);
            if (manager != null) {
                LocaleList list = manager.getApplicationLocales();
                if (!list.isEmpty()) return "en".equals(list.get(0).getLanguage()) ? ENGLISH : CHINESE;
            }
            return CHINESE;
        }
        return ENGLISH.equals(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, CHINESE))
                ? ENGLISH : CHINESE;
    }

    static Context wrap(Context c) {
        Configuration config = new Configuration();
        config.setLocales(LocaleList.forLanguageTags(tag(c)));
        return c.createConfigurationContext(config);
    }

    static void refresh(Context app) { resourceContext = wrap(app.getApplicationContext()); }

    static void select(Context app, String target) {
        String language = ENGLISH.equals(target) ? ENGLISH : CHINESE;
        if (Build.VERSION.SDK_INT >= 33) {
            LocaleManager manager = app.getSystemService(LocaleManager.class);
            if (manager != null) manager.setApplicationLocales(LocaleList.forLanguageTags(language));
        } else {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, language).apply();
        }
        refresh(app);
    }

    static boolean ready() { return resourceContext != null; }

    static String text(int id, Object... args) {
        Context context = resourceContext;
        if (context == null) throw new IllegalStateException("AppLanguage is not initialized");
        Resources resources = context.getResources();
        return args.length == 0 ? resources.getString(id) : resources.getString(id, args);
    }
}
