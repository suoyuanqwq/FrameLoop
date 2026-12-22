package com.maplecode.steadyrec;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** A short-lived, explicit user entry point for microphone and projection consent. */
public final class FloatingCaptureActivity extends Activity {
    private static final String TAG = "SteadyFloatCapture";
    private static final String TOKEN = "floating_capture_token", PHASE = "floating_capture_phase", CONFIG = "floating_capture_config";
    private static final int AUDIO_REQUEST = 81, SCREEN_REQUEST = 82;
    private static final int INITIAL = 0, WAIT_AUDIO = 1, READY_SCREEN = 2, WAIT_SCREEN = 3, READY_START = 4, DISPATCH = 5;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ConsentHandoff<Intent> CONSENT = new ConsentHandoff<>();
    private static long sequence, activeToken;
    private static boolean awaitingActivity;
    private static Activity owner;

    private final RecorderState.Listener recorderListener = this::onRecorderState;
    private final Runnable dispatchTimeout = () -> finishWith(R.string.floating_capture_timeout);
    private long token;
    private int phase;
    private final Runnable consentTimeout = () -> {
        if (phase == READY_START) {
            CONSENT.clear(token);
            finishWith(R.string.floating_capture_not_visible);
        }
    };
    private boolean resumed, dispatchObserved;
    private RecorderState beforeDispatch;
    private RecordingConfig config;
    private boolean displayConsent;
    private TextView subtitle;
    private Button cancel;

    static boolean inProgress() { return activeToken != 0; }

    static void launch(Context context) {
        if (inProgress() || !FloatingControlService.running() || !FloatingControls.permitted(context)) return;
        final long launch = ++sequence;
        activeToken = launch;
        awaitingActivity = true;
        try {
            // Use the direct tap on the visible overlay to launch; only then hide the overlay for consent.
            Intent intent = new Intent(context, FloatingCaptureActivity.class)
                    .putExtra(TOKEN, launch).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            FloatingControlService.refreshCaptureVisibility();
            Context app = context.getApplicationContext();
            MAIN.postDelayed(() -> {
                if (activeToken == launch && awaitingActivity) {
                    release(launch);
                    toast(app, R.string.floating_open_capture_failed);
                }
            }, 4000);
        } catch (RuntimeException rejected) {
            Log.w(TAG, "Cannot open floating capture", rejected);
            release(launch);
            toast(context.getApplicationContext(), R.string.floating_open_capture_failed);
        }
    }

    private static void release(long launch) {
        if (activeToken != launch) return;
        CONSENT.clear(launch);
        activeToken = 0;
        awaitingActivity = false;
        owner = null;
        FloatingControlService.refreshCaptureVisibility();
    }

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        token = getIntent().getLongExtra(TOKEN, 0);
        if (token == 0 || token != activeToken || (owner != null && owner != this)) {
            finish();
            return;
        }
        owner = this;
        awaitingActivity = false;
        buildPrompt();
        try {
            if (saved != null) {
                phase = saved.getInt(PHASE, INITIAL);
                displayConsent = saved.getBoolean("displayConsent", CaptureScope.prefersDisplay(this));
                Bundle snapshot = saved.getBundle(CONFIG);
                if (snapshot != null) config = RecordingConfig.from(new Intent().putExtras(snapshot));
            }
            if (config == null) config = MainActivity.configForFloating(this);
            if (phase != DISPATCH && config.audioSource == RecordingConfig.AUDIO_TARGET
                    && PlaybackTarget.verifiedUid(this, config.audioPackage) < 0) {
                finishWith(R.string.video_audio_target_required);
                return;
            }
            // Rotation can recreate the Activity between the result and foreground dispatch.
            // Never save the grant in a Bundle; only the live launch may use the in-process handoff.
            if (phase == READY_START) {
                if (CONSENT.has(token)) MAIN.postDelayed(consentTimeout, 4000);
                else phase = READY_SCREEN;
            } else if (phase == DISPATCH) {
                waitForDispatch();
                RecorderState current = RecordingService.state();
                if (current != null && (current.busy() || current.phase == RecorderState.Phase.SAVED)) finish();
            }
        } catch (RuntimeException invalid) {
            Log.w(TAG, "Cannot use saved recording settings", invalid);
            if (invalid instanceof IllegalArgumentException && AppLanguage.text(R.string.engine_audio_target_required).equals(invalid.getMessage())) {
                finishWith(R.string.video_audio_target_required);
            } else finishWith(R.string.floating_settings_invalid);
        }
    }

    @Override protected void onPostResume() {
        super.onPostResume();
        resumed = true;
        advance();
    }

    @Override protected void onPause() {
        resumed = false;
        super.onPause();
    }

    private void advance() {
        if (!resumed || isFinishing() || owner != this || config == null) return;
        if (phase == READY_START) {
            dispatchRecording();
            return;
        }
        if (phase == INITIAL) {
            if (recordingBusy()) {
                finishWith(R.string.start_already_busy);
                return;
            }
            if (config.audioSource != RecordingConfig.AUDIO_NONE && !audioAllowed()) {
                phase = WAIT_AUDIO;
                try {
                    requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, AUDIO_REQUEST);
                } catch (RuntimeException rejected) {
                    Log.w(TAG, "Cannot request audio permission", rejected);
                    finishWith(audioDenied());
                }
                return;
            }
            phase = READY_SCREEN;
        }
        if (phase != READY_SCREEN) return;
        if (recordingBusy()) {
            finishWith(R.string.start_already_busy);
            return;
        }
        try {
            MediaProjectionManager projection = getSystemService(MediaProjectionManager.class);
            if (projection == null) throw new IllegalStateException("Missing projection manager");
            phase = WAIT_SCREEN;
            displayConsent = CaptureScope.prefersDisplay(this);
            startActivityForResult(CaptureScope.consentIntent(projection, displayConsent), SCREEN_REQUEST);
        } catch (RuntimeException rejected) {
            Log.w(TAG, "Cannot request projection permission", rejected);
            finishWith(R.string.capture_unavailable);
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != AUDIO_REQUEST || phase != WAIT_AUDIO || isFinishing() || owner != this) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED && audioAllowed()) {
            phase = READY_SCREEN;
            advance();
        } else {
            finishWith(audioDenied());
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent grant) {
        super.onActivityResult(request, result, grant);
        if (request != SCREEN_REQUEST || phase != WAIT_SCREEN || isFinishing() || owner != this) return;
        if (result != RESULT_OK || grant == null || config == null) {
            finishWith(R.string.capture_cancelled);
            return;
        }
        CONSENT.store(token, grant);
        phase = READY_START;
        // Single-app selection can bring the selected app up immediately. Do not wait solely
        // for this temporary Activity to regain focus before dispatching the approved request.
        dispatchRecording();
    }

    private void dispatchRecording() {
        if (config.audioSource != RecordingConfig.AUDIO_NONE && !audioAllowed()) {
            finishWith(audioDenied());
            return;
        }
        if (recordingBusy()) {
            finishWith(R.string.start_already_busy);
            return;
        }
        if (phase != READY_START || owner != this || isFinishing()) return;
        Intent approved = CONSENT.take(token);
        if (approved == null) {
            finishWith(R.string.capture_cancelled);
            return;
        }
        MAIN.removeCallbacks(consentTimeout);
        phase = DISPATCH; // Never submit a second start after the first has been accepted.
        Intent start = new Intent(this, RecordingService.class).setAction(RecordingService.ACTION_START)
                .putExtra(RecordingService.EXTRA_GRANT, approved).putExtra(RecordingService.EXTRA_RESULT, RESULT_OK);
        config.putInto(start);
        start.putExtra(CaptureScope.EXTRA_DISPLAY, displayConsent);
        try {
            // Dispatch from the consent Activity, not from the background overlay service.
            beforeDispatch = RecordingService.state();
            if (startForegroundService(start) == null) throw new IllegalStateException("Missing recording service");
            waitForDispatch();
        } catch (RuntimeException rejected) {
            Log.w(TAG, "Cannot start recording", rejected);
            if (!resumed && (rejected instanceof SecurityException || (Build.VERSION.SDK_INT >= 31
                    && rejected instanceof android.app.ForegroundServiceStartNotAllowedException))) {
                // The start was rejected synchronously; the grant has not reached RecordingService.
                // Retry once the consent Activity resumes, if the platform requires it.
                phase = READY_START;
                CONSENT.store(token, approved);
                MAIN.postDelayed(consentTimeout, 4000);
            } else {
                finishWith(R.string.start_failed);
            }
        }
    }

    private void waitForDispatch() {
        cancel.setEnabled(false);
        subtitle.setText(R.string.floating_capture_dispatching);
        RecordingService.addListener(recorderListener);
        MAIN.postDelayed(dispatchTimeout, 4000);
    }

    private void onRecorderState(RecorderState recorder) {
        if (phase != DISPATCH || dispatchObserved || recorder == beforeDispatch || owner != this || isFinishing()) return;
        if (!recorder.busy() && recorder.phase != RecorderState.Phase.ERROR) return;
        dispatchObserved = true;
        MAIN.removeCallbacks(dispatchTimeout);
        // Keep the consent Activity alive through the foreground transition, then reveal the original task.
        if (recorder.phase == RecorderState.Phase.ERROR && recorder.message != null && !recorder.message.isEmpty()) {
            Toast.makeText(getApplicationContext(), recorder.message, Toast.LENGTH_SHORT).show();
        }
        finish();
    }

    private static boolean recordingBusy() {
        RecorderState recorder = RecordingService.state();
        return AppAudioService.busy() || (recorder != null && recorder.busy());
    }

    private boolean audioAllowed() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private int audioDenied() {
        if (config != null && config.audioSource == RecordingConfig.AUDIO_MIXED) return R.string.audio_denied_mix;
        if (config != null && (config.audioSource == RecordingConfig.AUDIO_PLAYBACK
                || config.audioSource == RecordingConfig.AUDIO_TARGET)) return R.string.audio_denied_playback;
        return R.string.audio_denied_mic;
    }

    private void finishWith(int message) {
        if (isFinishing()) return;
        toast(getApplicationContext(), message);
        finish();
    }

    private static void toast(Context context, int message) {
        Toast.makeText(context, AppLanguage.text(message), Toast.LENGTH_SHORT).show();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putInt(PHASE, phase);
        out.putBoolean("displayConsent", displayConsent);
        if (config != null) {
            Intent snapshot = new Intent();
            config.putInto(snapshot);
            out.putBundle(CONFIG, snapshot.getExtras());
        }
        super.onSaveInstanceState(out);
    }

    @Override protected void onDestroy() {
        MAIN.removeCallbacks(dispatchTimeout);
        MAIN.removeCallbacks(consentTimeout);
        RecordingService.removeListener(recorderListener);
        if (owner == this) {
            owner = null;
            if (!isChangingConfigurations()) release(token);
        }
        super.onDestroy();
    }

    private void buildPrompt() {
        FrameLayout root = new FrameLayout(this);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(16), dp(20), dp(10));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(getColor(R.color.steady_surface));
        shape.setCornerRadius(dp(22));
        shape.setStroke(dp(1), getColor(R.color.steady_outline));
        card.setBackground(shape);
        TextView title = new TextView(this);
        title.setText(R.string.floating_capture_title);
        title.setTextColor(getColor(R.color.steady_text));
        title.setTextSize(17);
        title.setAccessibilityHeading(true);
        card.addView(title);
        subtitle = new TextView(this);
        subtitle.setText(R.string.floating_capture_waiting);
        subtitle.setTextColor(getColor(R.color.steady_muted));
        subtitle.setTextSize(14);
        subtitle.setPadding(0, dp(6), 0, 0);
        card.addView(subtitle);
        cancel = new Button(this);
        cancel.setText(R.string.floating_capture_cancel);
        cancel.setAllCaps(false);
        cancel.setTextColor(getColor(R.color.steady_accent));
        cancel.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(-2, -2);
        cancelParams.gravity = Gravity.END;
        card.addView(cancel, cancelParams);
        FrameLayout.LayoutParams position = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        position.setMargins(dp(16), dp(12), dp(16), dp(16));
        root.addView(card, position);
        setContentView(root);
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
}
