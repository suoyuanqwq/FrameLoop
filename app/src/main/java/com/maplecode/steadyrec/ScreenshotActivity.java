package com.maplecode.steadyrec;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.TextView;

/** A visible consent trampoline. Grants exist only in memory, never saved instance state. */
public final class ScreenshotActivity extends Activity {
    private static final String TOKEN = "screenshot_token";
    private static final int REQUEST = 93;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static long sequence, activeToken, dispatchToken;
    private static boolean requested, dispatched;
    private static Intent pendingGrant;
    private long token;
    private boolean resumed;

    static void launch(Context context) {
        if (!FeatureAvailability.screenshots(context) || !ScreenshotCoordinator.busy()) return;
        if (RecordingService.state().busy() || AppAudioService.busy()) {
            ScreenshotCoordinator.finish(context, R.string.screenshot_wait);
            return;
        }
        long next = ++sequence;
        activeToken = next;
        requested = dispatched = false;
        pendingGrant = null;
        Context app = context.getApplicationContext();
        try {
            context.startActivity(new Intent(context, ScreenshotActivity.class)
                    .putExtra(TOKEN, next).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            MAIN.postDelayed(() -> {
                if (activeToken == next && !requested && !dispatched) release(app, R.string.screenshot_start_failed);
            }, 5000);
        } catch (RuntimeException error) { release(app, R.string.screenshot_start_failed); }
    }

    /** Consumed exactly once by the service; a redelivered Intent is not a fresh grant. */
    static boolean claimDispatch(long value) {
        if (value == 0 || value != dispatchToken) return false;
        dispatchToken = 0;
        return true;
    }

    private static void release(Context context, int message) {
        activeToken = dispatchToken = 0;
        pendingGrant = null;
        requested = dispatched = false;
        ScreenshotCoordinator.finish(context, message);
    }

    @Override protected void attachBaseContext(Context base) { super.attachBaseContext(AppLanguage.wrap(base)); }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        token = getIntent().getLongExtra(TOKEN, 0);
        if (token == 0 || token != activeToken) { finish(); return; }
        TextView prompt = new TextView(this);
        prompt.setText(R.string.screenshot_consent);
        prompt.setGravity(Gravity.CENTER);
        prompt.setPadding(32, 32, 32, 32);
        setContentView(prompt);
    }

    @Override protected void onPostResume() {
        super.onPostResume();
        resumed = true;
        advance();
    }

    @Override protected void onPause() { resumed = false; super.onPause(); }

    private void advance() {
        if (!resumed || isFinishing() || token != activeToken || dispatched) return;
        if (!ScreenshotCoordinator.busy()) {
            activeToken = 0;
            pendingGrant = null;
            finish();
            return;
        }
        if (pendingGrant != null) {
            Intent grant = pendingGrant;
            pendingGrant = null;
            dispatched = true;
            dispatchToken = token;
            try {
                startForegroundService(new Intent(this, ScreenshotService.class)
                        .setAction(ScreenshotService.ACTION_CAPTURE).putExtra(TOKEN, token)
                        .putExtra(ScreenshotService.EXTRA_RESULT, RESULT_OK)
                        .putExtra(ScreenshotService.EXTRA_GRANT, grant));
                final long sent = token;
                MAIN.postDelayed(() -> {
                    if (dispatchToken == sent) release(getApplicationContext(), R.string.screenshot_start_failed);
                }, 5000);
                activeToken = 0;
                finish();
            } catch (RuntimeException error) {
                release(this, R.string.screenshot_start_failed);
                finish();
            }
        } else if (!requested) {
            try {
                MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
                if (manager == null) throw new IllegalStateException("No projection manager");
                requested = true;
                startActivityForResult(CaptureScope.consentIntent(manager, true), REQUEST);
            } catch (RuntimeException error) {
                release(this, R.string.screenshot_start_failed);
                finish();
            }
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent grant) {
        super.onActivityResult(request, result, grant);
        if (request != REQUEST || token != activeToken || dispatched || !requested || pendingGrant != null) return;
        if (result != RESULT_OK || grant == null) {
            release(this, R.string.screenshot_cancelled);
            finish();
            return;
        }
        pendingGrant = grant;
        advance();
    }

    @Override protected void onDestroy() {
        if (token != 0 && token == activeToken && !isChangingConfigurations() && !dispatched) {
            release(this, R.string.screenshot_cancelled);
        }
        super.onDestroy();
    }
}
