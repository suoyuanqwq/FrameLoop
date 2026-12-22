package com.maplecode.steadyrec;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.List;
import com.maplecode.steadyrec.PlaybackTarget.Target;

/** App picker and user-owned authorization flow for an audio-only recording. */
public final class AppAudioActivity extends Activity {
    private static final int AUDIO_PERMISSION = 81, CAPTURE_PERMISSION = 82;
    private static final String PREFS = "app_audio_ui", LAST_TARGET = "target";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable startTimeout = this::onStartTimeout;
    private final RecorderState.Listener audioListener = this::onAudioState;
    private final RecorderState.Listener videoListener = ignored -> render();
    private String targetPackage;
    private int request;
    private boolean listening, picking, overlaySuppressed;
    private Target renderedTarget;
    private String renderedPackage;
    private boolean resolvedTarget;
    private RecorderState dispatchOrigin;
    private Uri recent;
    private TextView selected, status, destination, feedback;
    private Button choose, record, openTarget;
    private LinearLayout recentGroup;

    @Override protected void attachBaseContext(Context base) { super.attachBaseContext(AppLanguage.wrap(base)); }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        targetPackage = saved == null ? getSharedPreferences(PREFS, MODE_PRIVATE).getString(LAST_TARGET, null)
                : saved.getString(LAST_TARGET);
        request = saved == null ? 0 : saved.getInt("request");
        buildUi();
        if (request != 0) suppressOverlay(true);
        render();
    }

    @Override protected void onStart() {
        super.onStart();
        listening = true;
        AppAudioService.addListener(audioListener);
        RecordingService.addListener(videoListener);
        resolvedTarget = false;
        onAudioState(AppAudioService.state());
    }

    @Override protected void onStop() {
        listening = false;
        AppAudioService.removeListener(audioListener);
        RecordingService.removeListener(videoListener);
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (!isChangingConfigurations() && overlaySuppressed) suppressOverlay(false);
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString(LAST_TARGET, targetPackage);
        out.putInt("request", request);
    }

    private void onAudioState(RecorderState state) {
        if (state != dispatchOrigin) {
            dispatchOrigin = null;
            main.removeCallbacks(startTimeout);
        }
        render();
    }

    private void onStartTimeout() {
        dispatchOrigin = null;
        if (listening) {
            showFeedback(R.string.app_audio_start_failed);
            render();
        }
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(getColor(R.color.steady_screen));
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(20), dp(16), dp(20), dp(24));
        scroll.addView(panel);
        Button back = button(R.string.app_audio_back, R.color.steady_control, R.color.steady_accent);
        back.setOnClickListener(v -> finish());
        add(panel, back, 0);
        TextView title = label(30, R.color.steady_text);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setAccessibilityHeading(true);
        title.setText(R.string.app_audio_title);
        add(panel, title, 12);
        TextView note = label(14, R.color.steady_muted);
        note.setText(R.string.app_audio_explain);
        add(panel, note, 6);

        LinearLayout targetGroup = group(panel, 20);
        selected = label(18, R.color.steady_text);
        selected.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        add(targetGroup, selected, 0);
        choose = button(R.string.app_audio_choose, R.color.steady_selected, R.color.steady_accent);
        choose.setOnClickListener(v -> pickApp());
        add(targetGroup, choose, 8);

        LinearLayout recordingGroup = group(panel, 12);
        status = label(15, R.color.steady_accent);
        status.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        status.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(recordingGroup, status, 0);
        destination = label(13, R.color.steady_muted);
        add(recordingGroup, destination, 6);
        record = button(R.string.app_audio_start, R.color.steady_accent, R.color.steady_on_accent);
        record.setOnClickListener(v -> onRecord());
        add(recordingGroup, record, 12);
        openTarget = button(R.string.app_audio_open_target, R.color.steady_control, R.color.steady_text);
        openTarget.setOnClickListener(v -> openSelected());
        add(recordingGroup, openTarget, 8);

        recentGroup = group(panel, 12);
        Button play = button(R.string.app_audio_play, R.color.steady_selected, R.color.steady_accent);
        play.setOnClickListener(v -> openRecent(false));
        Button share = button(R.string.app_audio_share, R.color.steady_control, R.color.steady_text);
        share.setOnClickListener(v -> openRecent(true));
        add(recentGroup, play, 0);
        add(recentGroup, share, 6);

        feedback = label(14, R.color.steady_danger);
        feedback.setBackground(rounded(R.color.steady_surface, 16, R.color.steady_outline));
        feedback.setPadding(dp(14), dp(10), dp(14), dp(10));
        feedback.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        feedback.setVisibility(TextView.GONE);
        add(panel, feedback, 12);
        setContentView(scroll);
    }

    private void render() {
        if (record == null) return;
        RecorderState audio = AppAudioService.state();
        boolean running = audio.busy();
        boolean switching = request != 0 || dispatchOrigin != null;
        boolean videoBusy = RecordingService.state().busy();
        boolean canStop = audio.phase == RecorderState.Phase.RECORDING || audio.phase == RecorderState.Phase.STARTING;
        if (!resolvedTarget || !java.util.Objects.equals(renderedPackage, targetPackage)) {
            renderedPackage = targetPackage;
            String label = PlaybackTarget.appLabel(this, targetPackage);
            renderedTarget = label == null ? null : new Target(targetPackage, label);
            resolvedTarget = true;
        }
        String name = renderedTarget == null ? null : renderedTarget.label;
        selected.setText(name == null ? getString(R.string.app_audio_no_target) : name);
        choose.setEnabled(!running && !switching && !picking);
        record.setText(canStop ? R.string.app_audio_stop : R.string.app_audio_start);
        record.setEnabled(canStop || (!running && !videoBusy && !switching && name != null));
        styleRecordButton(canStop);
        openTarget.setVisibility(audio.phase == RecorderState.Phase.RECORDING && name != null ? TextView.VISIBLE : TextView.GONE);
        recent = audio.uri == null ? AppAudioOutput.lastSaved(this) : audio.uri;
        recentGroup.setVisibility(recent == null ? View.GONE : View.VISIBLE);
        String text = audio.message;
        if (dispatchOrigin != null) text = getString(R.string.app_audio_starting);
        else if (request != 0) text = getString(R.string.app_audio_waiting);
        else if (videoBusy) text = getString(R.string.app_audio_video_busy);
        else if (text == null || text.isEmpty()) text = getString(R.string.app_audio_ready);
        status.setText(text);
        destination.setText(SaveLocation.customTree(this) == null ? getString(R.string.app_audio_destination_default)
                : getString(R.string.app_audio_destination_custom, SaveLocation.folderLabel(this)));
    }

    private void pickApp() {
        if (picking || request != 0 || AppAudioService.busy()) return;
        picking = true;
        render();
        final Context app = getApplicationContext();
        new Thread(() -> {
            List<Target> targets;
            try { targets = PlaybackTarget.availableTargets(app); }
            catch (RuntimeException unavailable) { targets = java.util.Collections.emptyList(); }
            final List<Target> results = targets;
            main.post(() -> showPicker(results));
        }, "FrameLoop app picker").start();
    }

    private void showPicker(List<Target> targets) {
        picking = false;
        if (!listening || isFinishing() || isDestroyed()) return;
        render();
        if (targets.isEmpty()) { showFeedback(R.string.app_audio_empty); return; }
        SearchableAppPicker.show(this, R.string.app_audio_choose, targets, targetPackage, target -> {
            targetPackage = target.name;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(LAST_TARGET, targetPackage).apply();
            showFeedback(0);
            render();
        });
    }

    private void onRecord() {
        showFeedback(0);
        if (AppAudioService.busy()) {
            try {
                if (startService(AppAudioService.stopIntent(this)) == null) throw new IllegalStateException("Audio service unavailable");
            }
            catch (RuntimeException unavailable) { showFeedback(R.string.app_audio_stop_failed); }
            return;
        }
        if (request != 0 || dispatchOrigin != null || RecordingService.state().busy()) return;
        if (PlaybackTarget.verifiedUid(this, targetPackage) < 0) { showFeedback(R.string.app_audio_invalid_target); return; }
        suppressOverlay(true);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            requestCapture();
        } else {
            request = AUDIO_PERMISSION;
            render();
            try { requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, AUDIO_PERMISSION); }
            catch (RuntimeException unavailable) { finishRequest(R.string.app_audio_permission_denied); }
        }
    }

    private void requestCapture() {
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        if (manager == null) { finishRequest(R.string.capture_unavailable); return; }
        request = CAPTURE_PERMISSION;
        render();
        try {
            // This token authorizes playback capture. AudioTap selects the UID independently.
            startActivityForResult(CaptureScope.consentIntent(manager, true), CAPTURE_PERMISSION);
        } catch (RuntimeException unavailable) { finishRequest(R.string.capture_unavailable); }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != AUDIO_PERMISSION || request != code) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) requestCapture();
        else finishRequest(R.string.app_audio_permission_denied);
    }

    @Override protected void onActivityResult(int code, int result, Intent grant) {
        super.onActivityResult(code, result, grant);
        if (code != CAPTURE_PERMISSION || request != code) return;
        // Each positive result may be passed to the service once, while this Activity is visible.
        request = 0;
        if (result != RESULT_OK || grant == null) { finishRequest(R.string.capture_cancelled); return; }
        if (RecordingService.state().busy() || AppAudioService.busy()) { finishRequest(R.string.start_already_busy); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            finishRequest(R.string.app_audio_permission_denied);
            return;
        }
        int uid = PlaybackTarget.verifiedUid(this, targetPackage);
        if (uid < 0) { finishRequest(R.string.app_audio_invalid_target); return; }
        Intent start = new Intent(this, AppAudioService.class).setAction(AppAudioService.ACTION_START)
                .putExtra(AppAudioService.EXTRA_PACKAGE, targetPackage).putExtra(AppAudioService.EXTRA_UID, uid)
                .putExtra(AppAudioService.EXTRA_RESULT, result).putExtra(AppAudioService.EXTRA_GRANT, grant);
        dispatchOrigin = AppAudioService.state();
        try {
            if (startForegroundService(start) == null) throw new IllegalStateException("Audio service unavailable");
            main.postDelayed(startTimeout, 5000);
            finishRequest(0);
        } catch (RuntimeException unavailable) {
            dispatchOrigin = null;
            finishRequest(R.string.app_audio_start_failed);
        }
    }

    private void finishRequest(int message) {
        request = 0;
        suppressOverlay(false);
        showFeedback(message);
        render();
    }

    private void suppressOverlay(boolean suppress) {
        overlaySuppressed = suppress;
        FloatingControlService.suppressForHomeConsent(suppress);
    }

    private void openSelected() {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(targetPackage);
            if (launch == null) throw new IllegalStateException("Target launcher unavailable");
            startActivity(launch);
        } catch (RuntimeException unavailable) { showFeedback(R.string.app_audio_open_failed); }
    }

    private void openRecent(boolean send) {
        if (recent == null) return;
        try {
            Intent intent = send ? new Intent(Intent.ACTION_SEND).setType("audio/mp4").putExtra(Intent.EXTRA_STREAM, recent)
                    : new Intent(Intent.ACTION_VIEW).setDataAndType(recent, "audio/mp4");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.setClipData(ClipData.newRawUri(getString(R.string.app_audio_play), recent));
            startActivity(send ? Intent.createChooser(intent, getText(R.string.app_audio_share)) : intent);
        } catch (RuntimeException unavailable) { showFeedback(R.string.app_audio_play_failed); }
    }

    private void showFeedback(int id) {
        feedback.setText(id == 0 ? "" : getString(id));
        feedback.setVisibility(id == 0 ? TextView.GONE : TextView.VISIBLE);
    }

    private TextView label(int sp, int color) {
        TextView view = new TextView(this);
        view.setTextColor(getColor(color));
        view.setTextSize(sp);
        return view;
    }

    private LinearLayout group(LinearLayout parent, int topMargin) {
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setBackground(rounded(R.color.steady_surface, 22, R.color.steady_outline));
        group.setPadding(dp(14), dp(12), dp(14), dp(12));
        add(parent, group, topMargin);
        return group;
    }

    private Button button(int label, int fill, int text) {
        Button view = new Button(this, null, android.R.attr.borderlessButtonStyle);
        view.setAllCaps(false);
        view.setGravity(Gravity.CENTER);
        view.setHorizontallyScrolling(false);
        view.setTextSize(15);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setMinHeight(dp(48));
        view.setMinimumHeight(dp(48));
        view.setMinWidth(0);
        view.setMinimumWidth(0);
        view.setStateListAnimator(null);
        view.setBackgroundTintList(null);
        view.setText(label);
        styleButton(view, fill, text);
        view.setPadding(dp(12), dp(8), dp(12), dp(8));
        return view;
    }

    private void styleRecordButton(boolean stop) {
        styleButton(record, stop ? R.color.steady_danger : R.color.steady_accent,
                stop ? R.color.steady_on_danger : R.color.steady_on_accent);
    }

    private void styleButton(Button button, int fill, int text) {
        int[] disabled = {-android.R.attr.state_enabled};
        StateListDrawable fills = new StateListDrawable();
        fills.addState(disabled, rounded(R.color.steady_button_disabled, 16, 0));
        fills.addState(new int[0], rounded(fill, 16, 0));
        int rippleColor = getColor(R.color.steady_ripple);
        if (fill == R.color.steady_accent || fill == R.color.steady_danger) {
            rippleColor = (rippleColor & 0xff000000) | (getColor(text) & 0x00ffffff);
        }
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), fills, null));
        button.setTextColor(new ColorStateList(new int[][] {disabled, new int[0]},
                new int[] {getColor(R.color.steady_on_button_disabled), getColor(text)}));
    }

    private GradientDrawable rounded(int fill, int radius, int outline) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(getColor(fill));
        shape.setCornerRadius(dp(radius));
        if (outline != 0) shape.setStroke(dp(1), getColor(outline));
        return shape;
    }

    private void add(LinearLayout panel, View view, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(margin);
        panel.addView(view, params);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

}
