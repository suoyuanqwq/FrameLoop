package com.maplecode.steadyrec;

import android.app.Application;
import android.content.res.Configuration;

public final class FrameLoopApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        AppLanguage.refresh(this);
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        AppLanguage.refresh(this);
        FloatingControlService.refreshLanguage();
    }
}
