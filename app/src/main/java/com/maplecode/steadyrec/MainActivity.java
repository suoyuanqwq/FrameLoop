package com.maplecode.steadyrec;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Locale;

public final class MainActivity extends Activity {
    private static final String PREFS = "steadyrec_settings_v1";
    private static final String FORM = "form";
    private static final String PRESET = "preset", WIDTH = "width", HEIGHT = "height";
    private static final String FPS = "fps", BITRATE = "bitrate", KEY = "key";
    private static final String CODEC = "codec", RATE = "rate", AUDIO = "audio", ADAPTIVE = "adaptive";
    private static final String AUDIO_PACKAGE = "video_audio_package";
    private static final int AUDIO_MODE_COUNT = RecordingConfig.AUDIO_TARGET + 1;
    private static final String FPS_CUSTOM = "fpsCustom", BITRATE_SCHEME = "bitrateScheme";
    private static final int PRESET_NATIVE = QualityPresets.NATIVE, PRESET_1080 = QualityPresets.P1080,
            PRESET_CUSTOM = QualityPresets.CUSTOM;
    private static final int MIN_DIMENSION = RecordingConfig.MIN_DIMENSION, MAX_DIMENSION = RecordingConfig.MAX_DIMENSION;
    private static final int REQ_NONE = 0, REQ_AUDIO = 10, REQ_CAPTURE = 11, REQ_NOTIFICATIONS = 12, REQ_OVERLAY = 13, REQ_FOLDER = 14;
    private static final int CMD_NONE = 0, CMD_START = 1, CMD_STOP = 2;
    private static final long COMMAND_TIMEOUT_MS = 8_000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = this::onTick;
    private final RecorderState.Listener listener = this::onRecorderState;
    private SharedPreferences prefs;
    private ScrollView scroll, recordingScroll, parametersScroll;
    private LinearLayout recordingPage, parametersPage, recordingFooter;
    private Button recordingTab, parametersTab;
    private TextView homeSummary, homeCapability, parameterFeedback;
    private int selectedPage;
    private LinearLayout settings, dimensions, fpsCustomField, advancedPanel, notificationCard, lastActions;
    private Spinner codec, rateMode;
    private int audioSource;
    private String audioPackage, audioAppLabel;
    private Button chooseAudioApp;
    private boolean choosingAudioApp;
    private Button[] audioChoices;
    private final Runnable floatingListener = this::renderState;
    private final RecorderState.Listener appAudioListener = ignored -> renderState();
    private int resolution;
    private boolean customFps, updatingForm, formLocked, recommendationsReady;
    private EditText width, height, fps, bitrate, key;
    private Switch adaptive, floatingSwitch;
    private Button chinese, english;
    private Switch screenshotExperiment;
    private String uiLanguage;
    private boolean displayConsent;
    private TextView floatingNote;
    private boolean waitingOverlay, suppressingFloating;
    private TextView qualityValue, dimensionsNote, geometryNote, storageNote, bitrateNote, soundNote;
    private TextView statusTitle, statusMessage, statusDetail, elapsed, feedback;
    private Button primary, notificationButton, galleryLocation, folderLocation;
    private TextView saveLocationNote, capabilityNote;
    private Button detailsToggle;
    private boolean showDetails;
    private final java.util.ArrayList<View> parameterSteppers = new java.util.ArrayList<>();
    private Button matchDevice;
    private int previewGeneration;
    private final java.util.concurrent.ExecutorService capabilities = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final Runnable previewTask = this::previewDevice;
    private Button[] profileButtons, resolutionButtons, fpsButtons, bitrateButtons;
    private GradientDrawable primaryFill;
    private View[] formControls;
    private boolean listening;
    private int request = REQ_NONE, command = CMD_NONE;
    private RecordingConfig pending;
    private RecorderState state, commandOrigin;
    private RecorderState.Phase commandFrom;
    private long commandDeadline;
    private Uri lastUri;
    private int feedbackId;
    private boolean feedbackError, bitrateMigrated;

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        uiLanguage = AppLanguage.tag(this);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (savedInstanceState != null) restoreRequest(savedInstanceState);
        Bundle draft = savedInstanceState == null ? null : savedInstanceState.getBundle(FORM);
        selectedPage = savedInstanceState == null ? 0 : savedInstanceState.getInt("selectedPage", 0);
        buildUi(draft == null ? loadForm() : draft);
        bindForm();
        refreshEstimates();
        if (bitrateMigrated && feedbackId == 0) {
            feedbackId = R.string.bitrate_migrated;
            bitrateMigrated = false;
        }
        renderFeedback();
        renderState();
    }

    @Override protected void onStart() {
        super.onStart();
        try {
            lastUri = RecordingOutput.lastSaved(this);
        } catch (RuntimeException ignored) {
            lastUri = null;
        }
        listening = true;
        RecordingService.addListener(listener);
        AppAudioService.addListener(appAudioListener);
        FloatingControlService.addListener(floatingListener);
        RecorderState current = RecordingService.state();
        RecorderState previous = current.phase == RecorderState.Phase.IDLE ? RecorderResult.read(this) : null;
        onRecorderState(previous == null ? current : previous);
    }

    @Override protected void onResume() {
        super.onResume();
        if (!uiLanguage.equals(AppLanguage.tag(this))) {
            recreate();
            return;
        }
        if (waitingOverlay) finishOverlayPermission();
        refreshAudioAppLabel();
        refreshEstimates();
        renderState();
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        refreshEstimates();
    }

    @Override protected void onStop() {
        listening = false;
        RecordingService.removeListener(listener);
        AppAudioService.removeListener(appAudioListener);
        FloatingControlService.removeListener(floatingListener);
        handler.removeCallbacks(ticker);
        handler.removeCallbacks(previewTask);
        previewGeneration++;
        super.onStop();
    }

    @Override protected void onDestroy() {
        capabilities.shutdownNow();
        if (!isChangingConfigurations() && suppressingFloating) FloatingControlService.suppressForHomeConsent(false);
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBundle(FORM, snapshotForm());
        outState.putInt("selectedPage", selectedPage);
        outState.putInt("request", request);
        outState.putBoolean("displayConsent", displayConsent);
        outState.putBoolean("overlayRequest", waitingOverlay);
        if (pending != null) {
            Intent snapshot = new Intent();
            pending.putInto(snapshot);
            outState.putBundle("pending", snapshot.getExtras());
        }
        outState.putInt("command", command);
        outState.putLong("deadline", commandDeadline);
        if (commandFrom != null) outState.putString("commandFrom", commandFrom.name());
        outState.putInt("feedbackId", feedbackId);
        outState.putBoolean("feedbackError", feedbackError);
    }

    private void restoreRequest(Bundle in) {
        request = in.getInt("request", REQ_NONE);
        displayConsent = in.getBoolean("displayConsent", CaptureScope.prefersDisplay(this));
        waitingOverlay = in.getBoolean("overlayRequest");
        Bundle snapshot = in.getBundle("pending");
        if (request == REQ_AUDIO || request == REQ_CAPTURE) {
            if (snapshot != null) {
                try {
                    pending = RecordingConfig.from(new Intent().putExtras(snapshot));
                } catch (IllegalArgumentException ignored) {
                    // Never act on a system result without its validated settings.
                }
            }
            if (pending == null) request = REQ_NONE;
        }
        command = in.getInt("command", CMD_NONE);
        commandDeadline = in.getLong("deadline");
        String from = in.getString("commandFrom");
        if (from != null) commandFrom = RecorderState.Phase.valueOf(from);
        feedbackId = in.getInt("feedbackId");
        feedbackError = in.getBoolean("feedbackError");
    }

    private void buildUi(Bundle draft) {
        LinearLayout root = column();
        root.setBackgroundColor(getColor(R.color.steady_screen));
        root.setFocusableInTouchMode(true);

        android.widget.FrameLayout pages = new android.widget.FrameLayout(this);
        root.addView(pages, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        recordingScroll = pageScroll(R.id.recording_scroll);
        parametersScroll = pageScroll(R.id.settings_scroll);
        recordingPage = column();
        parametersPage = column();
        recordingPage.setPadding(dp(18), dp(14), dp(18), dp(20));
        parametersPage.setPadding(dp(18), dp(14), dp(18), dp(20));
        recordingScroll.addView(recordingPage);
        parametersScroll.addView(parametersPage);
        pages.addView(recordingScroll);
        pages.addView(parametersScroll);
        settings = recordingPage;
        scroll = recordingScroll;
        add(recordingPage, pageHeader(R.string.page_record_title), 0);
        add(parametersPage, pageHeader(R.string.page_settings_title), 0);
        LinearLayout heroShell = column();
        LinearLayout status = column();
        status.setBackground(rounded(R.color.steady_status_surface, 22));
        status.setPadding(dp(16), dp(13), dp(16), dp(14));
        statusTitle = text(0, 14, true, R.color.steady_accent);
        statusTitle.setGravity(Gravity.CENTER_VERTICAL);
        statusTitle.setPadding(dp(10), dp(4), dp(10), dp(4));
        statusTitle.setBackground(rounded(R.color.steady_selected, 24));
        statusTitle.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.addView(statusTitle, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        statusMessage = text(0, 13, false, R.color.steady_muted);
        add(status, statusMessage, 7);
        detailsToggle = secondaryButton(R.string.config_show_details);
        detailsToggle.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        detailsToggle.setOnClickListener(v -> { showDetails = !showDetails; renderState(); });
        add(status, detailsToggle, 0);
        statusDetail = text(0, 12, false, R.color.steady_muted);
        add(status, statusDetail, 4);
        elapsed = text(0, 27, true, R.color.steady_text);
        elapsed.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        add(status, elapsed, 4);
        add(heroShell, status, 14);
        add(settings, heroShell, 0);
        lastActions = row();
        Button open = secondaryButton(R.string.open_last);
        open.setOnClickListener(v -> openLast(false));
        addChoice(lastActions, open, 2);
        Button share = secondaryButton(R.string.share_last);
        share.setOnClickListener(v -> openLast(true));
        addChoice(lastActions, share, 1);
        add(status, lastActions, 4);

        LinearLayout summary = card(R.color.steady_surface);
        add(summary, text(R.string.page_current_setup, 14, true, R.color.steady_muted), 0);
        homeSummary = text(0, 18, true, R.color.steady_text);
        add(summary, homeSummary, 8);
        homeCapability = note(R.string.config_checking);
        add(summary, homeCapability, 5);
        Button editSetup = secondaryButton(R.string.page_edit_setup);
        editSetup.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        editSetup.setOnClickListener(v -> showPage(1));
        add(summary, editSetup, 4);
        settings = parametersPage;
        LinearLayout scopeCard = card(R.color.steady_surface);
        add(scopeCard, text(R.string.scope_system_title, 16, true, R.color.steady_text), 0);
        add(scopeCard, note(R.string.scope_system_note), 6);

        resolution = index(draft.getInt(PRESET, PRESET_1080), PRESET_CUSTOM + 1, PRESET_1080);
        String initialFps = draft.getString(FPS, "30");
        int parsedFps = boundedInt(initialFps, 1, 120);
        customFps = draft.getBoolean(FPS_CUSTOM, parsedFps != 30 && parsedFps != 60);

        LinearLayout quality = section(R.string.quality_section);
        LinearLayout qualityRow = row();
        int[] profileLabels = {R.string.quality_economy, R.string.quality_balanced, R.string.quality_high};
        int[] profileCaptions = {R.string.quality_economy_caption, R.string.quality_balanced_caption,
                R.string.quality_high_caption};
        QualityPresets.Profile[] profiles = QualityPresets.Profile.values();
        profileButtons = new Button[profiles.length];
        for (int i = 0; i < profiles.length; i++) {
            QualityPresets.Profile profile = profiles[i];
            Button button = choiceButton();
            button.setMinHeight(dp(66));
            setChoiceLabel(button, getText(profileLabels[i]), getText(profileCaptions[i]));
            button.setOnClickListener(v -> applyProfile(profile));
            profileButtons[i] = button;
            addChoice(qualityRow, button, 1);
        }
        add(quality, qualityRow, 8);
        qualityValue = note(0);
        add(quality, qualityValue, 8);
        capabilityNote = note(R.string.config_checking);
        add(quality, capabilityNote, 6);
        matchDevice = secondaryButton(R.string.config_match_device);
        matchDevice.setBackground(ripple(rounded(R.color.steady_selected, 14)));
        matchDevice.setOnClickListener(v -> matchDevice());
        add(quality, matchDevice, 8);


        LinearLayout sound = section(R.string.audio_label);
        audioSource = index(draft.getInt(AUDIO), AUDIO_MODE_COUNT, RecordingConfig.AUDIO_NONE);
        audioPackage = draft.getString(AUDIO_PACKAGE);
        refreshAudioAppLabel();
        String[] sourceNames = getResources().getStringArray(R.array.audio_sources);
        int[] sourceNotes = {R.string.studio_audio_none, R.string.studio_audio_mic, R.string.studio_audio_app, R.string.studio_audio_mix, R.string.video_audio_target_caption};
        audioChoices = new Button[sourceNames.length];
        for (int i = 0; i < sourceNames.length; i += 2) {
            LinearLayout soundRow = row();
            for (int j = i; j < Math.min(i + 2, sourceNames.length); j++) {
                int source = j;
                Button button = choiceButton();
                setChoiceLabel(button, sourceNames[j], getText(sourceNotes[j]));
                button.setOnClickListener(v -> {
                    audioSource = source;
                    onFormChanged();
                    if (source == RecordingConfig.AUDIO_TARGET && audioAppLabel == null) pickVideoAudioApp();
                });
                audioChoices[j] = button;
                addChoice(soundRow, button, 1);
            }
            add(sound, soundRow, 6);
        }
        soundNote = note(R.string.audio_note);
        add(sound, soundNote, 6);
        chooseAudioApp = secondaryButton(R.string.video_audio_target_choose);
        chooseAudioApp.setOnClickListener(v -> pickVideoAudioApp());
        add(sound, chooseAudioApp, 3);
        settings = recordingPage;
        LinearLayout quick = card(R.color.steady_surface);
        floatingSwitch = new Switch(this);
        floatingSwitch.setText(R.string.overlay_title);
        floatingSwitch.setTextSize(16);
        floatingSwitch.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        floatingSwitch.setMinHeight(dp(44));
        floatingSwitch.setSaveEnabled(false);
        floatingSwitch.setOnClickListener(v -> changeFloatingSetting(floatingSwitch.isChecked()));
        add(quick, floatingSwitch, 0);
        floatingNote = note(R.string.overlay_note);
        add(quick, floatingNote, 0);

        settings = parametersPage;
        LinearLayout saving = section(R.string.save_location_title);
        LinearLayout destinations = row();
        galleryLocation = choiceButton();
        galleryLocation.setText(R.string.save_location_gallery);
        galleryLocation.setOnClickListener(v -> {
            if (formLocked) return;
            SaveLocation.useGallery(this);
            showFeedback(0, false);
            renderSaveLocation();
        });
        addChoice(destinations, galleryLocation, 1);
        folderLocation = choiceButton();
        folderLocation.setText(R.string.save_location_custom);
        folderLocation.setOnClickListener(v -> chooseSaveLocation());
        addChoice(destinations, folderLocation, 1);
        add(saving, destinations, 8);
        saveLocationNote = note(0);
        add(saving, saveLocationNote, 6);

        parameterFeedback = note(0);
        parameterFeedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(parametersPage, parameterFeedback, 8);
        advancedPanel = column();
        add(parametersPage, advancedPanel, 0);
        LinearLayout common = parameterGroup(advancedPanel, R.string.config_picture_group);
        add(common, text(R.string.size_label, 15, true, R.color.steady_text), 6);
        LinearLayout sizeRow = row(), otherSizes = row();
        String[] sizeLabels = getResources().getStringArray(R.array.size_presets);
        int[] order = {QualityPresets.P720, PRESET_1080, QualityPresets.P1440, PRESET_NATIVE, PRESET_CUSTOM};
        resolutionButtons = new Button[sizeLabels.length];
        for (int choice : order) {
            Button button = choiceButton();
            button.setText(sizeLabels[choice]);
            button.setOnClickListener(v -> selectResolution(choice));
            resolutionButtons[choice] = button;
            addChoice(choice == PRESET_NATIVE || choice == PRESET_CUSTOM ? otherSizes : sizeRow, button, 1);
        }
        add(common, sizeRow, 5);
        add(common, otherSizes, 5);
        dimensions = row();
        LinearLayout widthColumn = column(), heightColumn = column();
        addChoice(dimensions, widthColumn, 1);
        addChoice(dimensions, heightColumn, 1);
        width = number(widthColumn, R.id.output_width, R.string.width_label, R.string.dimension_hint,
                draft.getString(WIDTH), false, 0, R.id.output_height);
        add(widthColumn, note(R.string.width_note), 0);
        height = number(heightColumn, R.id.output_height, R.string.height_label, R.string.dimension_hint,
                draft.getString(HEIGHT), false, 0, View.NO_ID);
        add(heightColumn, note(R.string.height_note), 0);
        add(common, dimensions, 6);
        dimensionsNote = text(0, 13, true, R.color.steady_accent);
        add(common, dimensionsNote, 6);
        geometryNote = note(0);
        add(common, geometryNote, 2);

        add(common, text(R.string.fps_label, 15, true, R.color.steady_text), 14);
        LinearLayout fpsRow = row();
        int[] fpsLabels = {R.string.fps_30, R.string.fps_60, R.string.fps_custom};
        fpsButtons = new Button[fpsLabels.length];
        for (int i = 0; i < fpsButtons.length; i++) {
            int target = i == 0 ? 30 : i == 1 ? 60 : 0;
            Button button = choiceButton();
            button.setText(fpsLabels[i]);
            button.setOnClickListener(v -> selectFps(target));
            fpsButtons[i] = button;
            addChoice(fpsRow, button, 1);
        }
        add(common, fpsRow, 5);
        fpsCustomField = column();
        fps = number(fpsCustomField, R.id.target_fps, R.string.fps_custom_label, R.string.fps_hint,
                initialFps, false, 0, View.NO_ID);
        add(common, fpsCustomField, 6);
        add(common, note(R.string.fps_note), 4);

        LinearLayout compression = parameterGroup(advancedPanel, R.string.config_compression_group);
        bitrate = number(compression, R.id.video_bitrate, R.string.bitrate_label, R.string.bitrate_hint,
                draft.getString(BITRATE), true, 0, View.NO_ID);
        storageNote = note(0);
        add(compression, storageNote, 1);
        LinearLayout bitrateRow = row();
        bitrateButtons = new Button[QualityPresets.TIER_COUNT];
        for (int i = 0; i < bitrateButtons.length; i++) {
            int tier = i;
            Button button = choiceButton();
            button.setOnClickListener(v -> applyBitrate(tier));
            bitrateButtons[i] = button;
            addChoice(bitrateRow, button, 1);
        }
        add(compression, bitrateRow, 6);
        bitrateNote = note(0);
        add(compression, bitrateNote, 4);
        codec = spinner(compression, R.id.video_codec, R.string.codec_label, R.array.video_codecs, draft.getInt(CODEC), 14);
        add(compression, note(R.string.codec_note), 3);
        rateMode = spinner(compression, R.id.bitrate_mode, R.string.rate_mode_label, R.array.rate_modes, draft.getInt(RATE), 14);
        add(compression, note(R.string.rate_mode_note), 3);
        key = number(compression, R.id.key_interval, R.string.key_label, R.string.key_hint,
                draft.getString(KEY), false, 14, View.NO_ID);
        add(compression, note(R.string.key_note), 3);
        LinearLayout compatibility = parameterGroup(advancedPanel, R.string.config_compatibility_group);
        adaptive = new Switch(this);
        adaptive.setId(R.id.adaptive);
        adaptive.setSaveEnabled(false);
        adaptive.setMinHeight(dp(48));
        adaptive.setText(R.string.adaptive_label);
        adaptive.setChecked(draft.getBoolean(ADAPTIVE));
        add(compatibility, adaptive, 8);
        add(compatibility, note(R.string.adaptive_note), 2);

        notificationCard = column();
        add(advancedPanel, notificationCard, 12);
        add(notificationCard, text(R.string.notification_section, 15, true, R.color.steady_text), 0);
        add(notificationCard, note(R.string.notification_note), 3);
        notificationButton = secondaryButton(R.string.allow_notifications);
        notificationButton.setOnClickListener(v -> requestNotifications());
        add(notificationCard, notificationButton, 4);
        settings = parametersPage;
        LinearLayout experiments = section(R.string.experiment_title);
        screenshotExperiment = new Switch(this);
        screenshotExperiment.setText(R.string.experiment_screenshot);
        screenshotExperiment.setTextSize(16);
        screenshotExperiment.setMinHeight(dp(48));
        screenshotExperiment.setSaveEnabled(false);
        screenshotExperiment.setChecked(FeatureAvailability.screenshots(this));
        screenshotExperiment.setOnCheckedChangeListener((view, enabled) -> {
            if (!enabled) {
                FeatureAvailability.setScreenshots(this, false);
                FloatingControlService.refreshLanguage();
            } else if (!FeatureAvailability.screenshots(this)) {
                screenshotExperiment.setChecked(false);
                new android.app.AlertDialog.Builder(this).setTitle(R.string.experiment_screenshot)
                        .setMessage(R.string.experiment_screenshot_warning)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.experiment_accept, (dialog, which) -> {
                            if (RecordingService.state().busy()) return;
                            FeatureAvailability.setScreenshots(this, true);
                            screenshotExperiment.setChecked(true);
                            FloatingControlService.refreshLanguage();
                        }).show();
            }
        });
        add(experiments, screenshotExperiment, 0);
        add(experiments, note(R.string.experiment_screenshot_warning), 6);

        LinearLayout language = section(R.string.language_title);
        LinearLayout languages = row();
        chinese = choiceButton();
        chinese.setText(R.string.language_cn);
        chinese.setOnClickListener(v -> selectLanguage(AppLanguage.CHINESE));
        english = choiceButton();
        english.setText(R.string.language_en);
        english.setOnClickListener(v -> selectLanguage(AppLanguage.ENGLISH));
        addChoice(languages, chinese, 1);
        addChoice(languages, english, 1);
        add(language, languages, 5);
        advancedPanel.setVisibility(View.VISIBLE);
        formControls = new View[] {width, height, fps, bitrate, codec, rateMode, key, adaptive, screenshotExperiment};

        LinearLayout footer = column();
        recordingFooter = footer;
        footer.setBackgroundColor(getColor(R.color.steady_surface));
        footer.setPadding(dp(16), dp(8), dp(16), dp(10));
        View divider = new View(this);
        divider.setBackgroundColor(getColor(R.color.steady_outline));
        footer.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        feedback = note(0);
        feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(footer, feedback, 0);
        primary = actionButton(17, 56);
        primary.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        primaryFill = rounded(R.color.steady_accent, 28);
        primary.setBackground(ripple(primaryFill));
        primary.setOnClickListener(v -> onPrimaryClick());
        add(footer, primary, 0);
        add(root, footer, 0);
        LinearLayout navigation = row();
        navigation.setGravity(Gravity.CENTER);
        navigation.setPadding(dp(18), dp(6), dp(18), dp(10));
        navigation.setBackgroundColor(getColor(R.color.steady_surface));
        recordingTab = choiceButton();
        recordingTab.setText(R.string.page_record_tab);
        recordingTab.setCompoundDrawablesWithIntrinsicBounds(0, R.drawable.ic_tab_record, 0, 0);
        recordingTab.setCompoundDrawablePadding(dp(3));
        recordingTab.setMinHeight(dp(54));
        recordingTab.setOnClickListener(v -> showPage(0));
        parametersTab = choiceButton();
        parametersTab.setText(R.string.page_settings_tab);
        parametersTab.setCompoundDrawablesWithIntrinsicBounds(0, R.drawable.ic_tab_settings, 0, 0);
        parametersTab.setCompoundDrawablePadding(dp(3));
        parametersTab.setMinHeight(dp(54));
        parametersTab.setOnClickListener(v -> showPage(1));
        addChoice(navigation, recordingTab, 1);
        addChoice(navigation, parametersTab, 1);
        add(root, navigation, 0);
        setContentView(root);
        showPage(selectedPage);
        root.requestFocus(); // Do not summon the keyboard for the first entry.
    }

    private LinearLayout parameterGroup(LinearLayout parent, int headingId) {
        LinearLayout group = column();
        group.setPadding(dp(12), dp(12), dp(12), dp(12));
        group.setBackground(rounded(R.color.steady_surface, 22));
        TextView heading = text(headingId, 16, true, R.color.steady_text);
        heading.setAccessibilityHeading(true);
        add(group, heading, 0);
        add(parent, group, 10);
        return group;
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private LinearLayout row() {
        LinearLayout view = new LinearLayout(this);
        view.setBaselineAligned(false);
        return view;
    }

    private void addChoice(LinearLayout row, View view, float weight) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        if (row.getChildCount() > 0) params.setMarginStart(dp(6));
        row.addView(view, params);
    }

    private LinearLayout card(int surface) {
        LinearLayout view = column();
        view.setPadding(dp(15), dp(11), dp(15), dp(12));
        view.setBackground(rounded(surface, 22));
        add(settings, view, 12);
        return view;
    }

    private LinearLayout section(int title) {
        TextView heading = text(title, 15, true, R.color.steady_muted);
        heading.setAccessibilityHeading(true);
        heading.setPadding(dp(8), 0, dp(8), 0);
        add(settings, heading, 17);
        LinearLayout view = column();
        view.setPadding(dp(12), dp(9), dp(12), dp(11));
        view.setBackground(rounded(R.color.steady_surface, 22));
        add(settings, view, 5);
        return view;
    }

    private void add(LinearLayout parent, View child, int marginTopDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(marginTopDp);
        parent.addView(child, params);
    }

    private TextView text(int textId, float size, boolean bold, int color) {
        TextView view = new TextView(this);
        view.setTextSize(size);
        view.setTextColor(getColor(color));
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        if (textId != 0) view.setText(textId);
        return view;
    }

    private TextView note(int textId) {
        TextView view = text(textId, 13, false, R.color.steady_muted);
        view.setLineSpacing(dp(1), 1f);
        return view;
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(getColor(color));
        background.setCornerRadius(dp(radius));
        return background;
    }

    private RippleDrawable ripple(Drawable background) {
        return new RippleDrawable(ColorStateList.valueOf(getColor(R.color.steady_ripple)), background, null);
    }

    private Button actionButton(int textSize, int minHeight) {
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        button.setAllCaps(false);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(minHeight));
        button.setMinimumHeight(dp(minHeight));
        button.setTextSize(textSize);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(4), dp(6), dp(4), dp(6));
        button.setSaveEnabled(false);
        button.setStateListAnimator(null);
        button.setBackgroundTintList(null);
        return button;
    }

    private Button choiceButton() {
        Button button = actionButton(14, 48);
        GradientDrawable idle = rounded(R.color.steady_control, 14);
        GradientDrawable selected = rounded(R.color.steady_selected, 14);
        selected.setStroke(dp(1), getColor(R.color.steady_accent));
        GradientDrawable disabled = rounded(R.color.steady_control, 14);
        GradientDrawable selectedDisabled = rounded(R.color.steady_selected, 14);
        int[] selectedState = {android.R.attr.state_selected};
        int[] selectedDisabledState = {-android.R.attr.state_enabled, android.R.attr.state_selected};
        int[] disabledState = {-android.R.attr.state_enabled};
        StateListDrawable states = new StateListDrawable();
        states.addState(selectedDisabledState, selectedDisabled);
        states.addState(disabledState, disabled);
        states.addState(selectedState, selected);
        states.addState(new int[0], idle);
        button.setBackground(ripple(states));
        button.setTextColor(new ColorStateList(new int[][] {disabledState, selectedState, new int[0]},
                new int[] {getColor(R.color.steady_muted), getColor(R.color.steady_accent), getColor(R.color.steady_text)}));
        return button;
    }

    private void setChoiceLabel(Button button, CharSequence label, CharSequence caption) {
        SpannableString text = new SpannableString(android.text.TextUtils.concat(label, "\n", caption));
        text.setSpan(new StyleSpan(Typeface.BOLD), 0, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new RelativeSizeSpan(0.86f), label.length() + 1, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        setTextIfChanged(button, text);
    }

    private Button secondaryButton(int textId) {
        Button button = actionButton(14, 48);
        button.setText(textId);
        button.setTextColor(controlColors(getColor(R.color.steady_accent), getColor(R.color.steady_muted)));
        return button;
    }

    private void label(LinearLayout parent, int label, int targetId, int marginTop) {
        TextView text = text(label, 14, true, R.color.steady_text);
        text.setLabelFor(targetId);
        add(parent, text, marginTop);
    }

    private Spinner spinner(LinearLayout parent, int id, int label, int options, int selected, int top) {
        label(parent, label, id, top);
        Spinner spinner = new Spinner(this, Spinner.MODE_DROPDOWN);
        spinner.setId(id);
        spinner.setSaveEnabled(false);
        spinner.setMinimumHeight(dp(52));
        spinner.setBackground(ripple(rounded(R.color.steady_control, 13)));
        spinner.setPadding(dp(10), dp(2), dp(8), dp(2));
        ArrayAdapter<CharSequence> adapter = ArrayAdapter.createFromResource(this, options,
                android.R.layout.simple_spinner_item);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setSelection(selected, false);
        add(parent, spinner, 0);
        return spinner;
    }

    private EditText number(LinearLayout parent, int id, int label, int hint, String value,
                            boolean decimal, int top, int nextId) {
        label(parent, label, id, top);
        EditText input = new EditText(this);
        input.setId(id);
        input.setSaveEnabled(false);
        input.setMinHeight(dp(48));
        input.setSingleLine(true);
        input.setTextSize(20);
        input.setTypeface(Typeface.MONOSPACE);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | (decimal ? InputType.TYPE_NUMBER_FLAG_DECIMAL : 0));
        input.setImeOptions(nextId == View.NO_ID ? EditorInfo.IME_ACTION_DONE : EditorInfo.IME_ACTION_NEXT);
        if (nextId != View.NO_ID) input.setNextFocusForwardId(nextId);
        input.setHint(hint);
        input.setTextColor(getColor(R.color.steady_text));
        input.setHintTextColor(getColor(R.color.steady_muted));
        input.setBackground(rounded(R.color.steady_control, 13));
        input.setPadding(dp(12), dp(8), dp(12), dp(8));
        input.setText(value);
        input.setSelectAllOnFocus(true);
        input.setGravity(Gravity.CENTER);
        LinearLayout editor = row();
        editor.setGravity(Gravity.CENTER_VERTICAL);
        Button minus = actionButton(24, 48);
        minus.setText("−");
        minus.setTextColor(getColor(R.color.steady_accent));
        minus.setBackground(ripple(rounded(R.color.steady_control, 13)));
        Button plus = actionButton(24, 48);
        plus.setText("+");
        plus.setTextColor(getColor(R.color.steady_accent));
        plus.setBackground(ripple(rounded(R.color.steady_control, 13)));
        minus.setContentDescription(getString(R.string.config_decrease, getString(label)));
        plus.setContentDescription(getString(R.string.config_increase, getString(label)));
        minus.setOnClickListener(v -> stepParameter(input, id, -1));
        plus.setOnClickListener(v -> stepParameter(input, id, 1));
        parameterSteppers.add(minus);
        parameterSteppers.add(plus);
        editor.addView(minus, new LinearLayout.LayoutParams(dp(44), dp(50)));
        LinearLayout.LayoutParams numberParams = new LinearLayout.LayoutParams(0, dp(50), 1f);
        numberParams.setMargins(dp(5), 0, dp(5), 0);
        editor.addView(input, numberParams);
        editor.addView(plus, new LinearLayout.LayoutParams(dp(44), dp(50)));
        add(parent, editor, 4);
        return input;
    }

    private void stepParameter(EditText input, int id, int direction) {
        if (formLocked) return;
        if (id == R.id.video_bitrate) {
            int n = bitrateTenths(value(input));
            if (n < 0) n = 100;
            input.setText(formatBitrate(Math.max(5, Math.min(1600, n + direction * 5))));
        } else {
            int min = id == R.id.output_width || id == R.id.output_height ? 64 : 1;
            int max = id == R.id.target_fps ? 120 : id == R.id.key_interval ? 10 : 7680;
            int n = boundedInt(value(input), min, max);
            if (n < 0) n = min;
            input.setText(Integer.toString(Math.max(min, Math.min(max, n + direction * (min == 64 ? 2 : 1)))));
        }
    }

    private void bindForm() {
        for (Spinner spinner : new Spinner[] {codec, rateMode}) {
            spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                    onFormChanged();
                }
                @Override public void onNothingSelected(AdapterView<?> parent) { }
            });
        }
        for (EditText input : new EditText[] {width, height, fps, bitrate, key}) {
            input.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
                @Override public void afterTextChanged(Editable value) {
                    input.setError(null);
                    onFormChanged();
                }
            });
        }
        adaptive.setOnCheckedChangeListener((button, checked) -> onFormChanged());
    }

    private void onFormChanged() {
        if (updatingForm) return;
        refreshEstimates();
        saveValidForm();
    }

    private Bundle loadForm() {
        Bundle form = new Bundle();
        int preset = index(prefs.getInt(PRESET, PRESET_1080), PRESET_CUSTOM + 1, PRESET_1080);
        form.putInt(PRESET, preset);
        int[] base = presetSize(preset == PRESET_CUSTOM ? PRESET_1080 : preset);
        String savedFps = prefs.getString(FPS, "30");
        int parsedFps = boundedInt(savedFps, 1, 120);
        form.putBoolean(FPS_CUSTOM, prefs.getBoolean(FPS_CUSTOM, parsedFps != 30 && parsedFps != 60));
        String widthText = prefs.getString(WIDTH, Integer.toString(base[0]));
        String heightText = prefs.getString(HEIGHT, Integer.toString(base[1]));
        form.putString(FPS, savedFps);
        form.putString(WIDTH, widthText);
        form.putString(HEIGHT, heightText);
        String savedBitrate = prefs.getString(BITRATE, null);
        int storedTenths = bitrateTenths(savedBitrate == null ? "" : savedBitrate);
        if (savedBitrate != null && storedTenths >= 0) {
            int savedWidth = boundedInt(widthText, 1, Integer.MAX_VALUE);
            int savedHeight = boundedInt(heightText, 1, Integer.MAX_VALUE);
            int savedFpsValue = boundedInt(savedFps, 1, 120);
            boolean savedHevc = index(prefs.getInt(CODEC, 0), 2, 0) == 1;
            if (savedWidth >= 0 && savedHeight >= 0 && savedFpsValue > 0) {
                int migrated = migrateSavedBitrate(prefs, savedWidth, savedHeight, savedFpsValue, savedHevc);
                if (migrated >= 0 && migrated != storedTenths) {
                    savedBitrate = formatBitrate(migrated);
                    bitrateMigrated = true;
                }
            }
        }
        if (savedBitrate == null) {
            int[] balancedSize = presetSize(PRESET_1080);
            savedBitrate = validSize(balancedSize) ? formatBitrate(QualityPresets.bitrateTenths(
                    balancedSize[0], balancedSize[1], 30, false)[QualityPresets.RECOMMENDED]) : "5";
        }
        form.putString(BITRATE, savedBitrate);
        form.putString(KEY, prefs.getString(KEY, "2"));
        form.putInt(CODEC, index(prefs.getInt(CODEC, 0), 2, 0));
        form.putInt(RATE, index(prefs.getInt(RATE, 0), 2, 0));
        form.putInt(AUDIO, index(prefs.getInt(AUDIO, 0), AUDIO_MODE_COUNT, 0));
        form.putString(AUDIO_PACKAGE, prefs.getString(AUDIO_PACKAGE, null));
        form.putBoolean(ADAPTIVE, prefs.getBoolean(ADAPTIVE, true));
        return form;
    }

    private Bundle snapshotForm() {
        Bundle draft = new Bundle();
        draft.putInt(PRESET, resolution);
        draft.putBoolean(FPS_CUSTOM, customFps);
        draft.putString(WIDTH, value(width));
        draft.putString(HEIGHT, value(height));
        draft.putString(FPS, value(fps));
        draft.putString(BITRATE, value(bitrate));
        draft.putString(KEY, value(key));
        draft.putInt(CODEC, chosen(codec, 0));
        draft.putInt(RATE, chosen(rateMode, 0));
        draft.putInt(AUDIO, audioSource);
        draft.putString(AUDIO_PACKAGE, audioPackage);
        draft.putBoolean(ADAPTIVE, adaptive.isChecked());
        return draft;
    }

    private void saveValidForm() {
        SharedPreferences.Editor edit = prefs.edit()
                .putInt(CODEC, chosen(codec, 0)).putInt(RATE, chosen(rateMode, 0))
                .putInt(AUDIO, audioSource).putString(AUDIO_PACKAGE, audioPackage).putBoolean(ADAPTIVE, adaptive.isChecked());
        if (resolution != PRESET_CUSTOM || (validDimension(dimension(width)) && validDimension(dimension(height)))) {
            edit.putInt(PRESET, resolution);
        }
        // A partially typed value is kept in the instance-state draft, but does not replace a valid saved setting.
        if (resolution == PRESET_CUSTOM && validDimension(dimension(width)) && validDimension(dimension(height))) {
            saveNumber(edit, WIDTH, value(width), MIN_DIMENSION, MAX_DIMENSION);
            saveNumber(edit, HEIGHT, value(height), MIN_DIMENSION, MAX_DIMENSION);
        }
        int selectedFps = boundedInt(value(fps), 1, 120);
        if (selectedFps > 0) edit.putString(FPS, Integer.toString(selectedFps)).putBoolean(FPS_CUSTOM, customFps);
        saveNumber(edit, KEY, value(key), 1, 10);
        int tenths = bitrateTenths(value(bitrate));
        if (tenths >= 0) edit.putString(BITRATE, formatBitrate(tenths));
        edit.apply();
    }

    private static void saveNumber(SharedPreferences.Editor edit, String key, String text, int min, int max) {
        int n = boundedInt(text, min, max);
        if (n >= 0) edit.putString(key, Integer.toString(n));
    }

    private void selectResolution(int next) {
        if (formLocked || resolution == next) return;
        if (resolution == PRESET_CUSTOM) clearEditorFocus();
        resolution = next;
        onFormChanged();
    }

    private void selectFps(int selected) {
        if (formLocked) return;
        if (selected == 0) {
            customFps = true;
        } else {
            if (customFps) clearEditorFocus();
            customFps = false;
            updatingForm = true;
            fps.setText(Integer.toString(selected));
            updatingForm = false;
        }
        onFormChanged();
    }

    private void setAdvancedOpen(boolean open) {
        if (open) showPage(1);
    }

    private ScrollView pageScroll(int id) {
        ScrollView view = new ScrollView(this);
        view.setId(id);
        view.setFillViewport(true);
        view.setVerticalScrollBarEnabled(false);
        view.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return view;
    }

    private LinearLayout pageHeader(int subtitleId) {
        LinearLayout header = column();
        TextView name = text(0, 29, true, R.color.steady_text);
        name.setText("FrameLoop");
        name.setAccessibilityHeading(true);
        add(header, name, 0);
        add(header, text(subtitleId, 15, false, R.color.steady_muted), 3);
        LinearLayout credits = row();
        credits.setGravity(Gravity.CENTER_VERTICAL);
        credits.setPadding(dp(15), dp(11), dp(12), dp(11));
        credits.setMinimumHeight(dp(68));
        credits.setBackground(ripple(rounded(R.color.steady_selected, 20)));
        credits.setClickable(true);
        credits.setFocusable(true);
        credits.setContentDescription(getString(R.string.credits_open_description));
        credits.setOnClickListener(v -> startActivity(new Intent(this, CreditsActivity.class)));
        TextView symbol = text(0, 23, true, R.color.steady_accent);
        symbol.setText("♡");
        symbol.setGravity(Gravity.CENTER);
        credits.addView(symbol, new LinearLayout.LayoutParams(dp(36), dp(36)));
        LinearLayout labels = column();
        add(labels, text(R.string.credits_page_title, 17, true, R.color.steady_accent), 0);
        add(labels, text(R.string.page_credits_caption, 12, false, R.color.steady_muted), 3);
        addChoice(credits, labels, 1);
        TextView arrow = text(0, 27, false, R.color.steady_accent);
        arrow.setText("›");
        credits.addView(arrow);
        add(header, credits, 15);
        return header;
    }

    private void showPage(int page) {
        if (recordingScroll == null) return;
        int nextPage = page == 1 ? 1 : 0;
        boolean changed = selectedPage != nextPage;
        selectedPage = nextPage;
        clearEditorFocus();
        recordingScroll.setVisibility(selectedPage == 0 ? View.VISIBLE : View.GONE);
        parametersScroll.setVisibility(selectedPage == 1 ? View.VISIBLE : View.GONE);
        recordingFooter.setVisibility(selectedPage == 0 ? View.VISIBLE : View.GONE);
        recordingTab.setSelected(selectedPage == 0);
        parametersTab.setSelected(selectedPage == 1);
        recordingTab.setCompoundDrawableTintList(ColorStateList.valueOf(getColor(selectedPage == 0 ? R.color.steady_accent : R.color.steady_muted)));
        parametersTab.setCompoundDrawableTintList(ColorStateList.valueOf(getColor(selectedPage == 1 ? R.color.steady_accent : R.color.steady_muted)));
        scroll = selectedPage == 0 ? recordingScroll : parametersScroll;
        if (changed) {
            scroll.setAlpha(0.5f);
            scroll.animate().alpha(1f).setDuration(160).start();
        }
    }

    @Override public void onBackPressed() {
        if (selectedPage != 0) showPage(0);
        else super.onBackPressed();
    }

    private void applyProfile(QualityPresets.Profile profile) {
        if (formLocked) return;
        int[] size = presetSize(profile.resolution);
        if (!validSize(size)) {
            showFeedback(R.string.error_preset_size, true);
            return;
        }
        int[] recommended = QualityPresets.bitrateTenths(size[0], size[1], profile.fps, false);
        clearEditorFocus();
        updatingForm = true;
        resolution = profile.resolution;
        codec.setSelection(0);
        rateMode.setSelection(0);
        key.setText("2");
        adaptive.setChecked(true);
        customFps = false;
        fps.setText(Integer.toString(profile.fps));
        bitrate.setText(formatBitrate(recommended[profile.bitrateTier]));
        updatingForm = false;
        onFormChanged();
    }

    private RecordingConfig videoRequest(boolean allowAdjustment) {
        int[] size = estimatedSize();
        int f = boundedInt(value(fps), 1, 120), b = bitrateTenths(value(bitrate));
        int k = boundedInt(value(key), 1, 10);
        if (!validSize(size) || f < 1 || b < 0 || k < 1) return null;
        return new RecordingConfig(size[0], size[1], f, b * 100_000,
                usesHevc() ? RecordingConfig.HEVC : RecordingConfig.AVC, chosen(rateMode, 0),
                k, RecordingConfig.AUDIO_NONE, allowAdjustment);
    }

    private void schedulePreview() {
        handler.removeCallbacks(previewTask);
        previewGeneration++;
        if (listening && !RecordingService.state().busy() && !isDestroyed() && !capabilities.isShutdown()) {
            handler.postDelayed(previewTask, 300);
        }
    }

    private void previewDevice() {
        if (!listening || RecordingService.state().busy() || isDestroyed() || capabilities.isShutdown() || capabilityNote == null) return;
        RecordingConfig request = videoRequest(adaptive.isChecked());
        if (request != null) request = orientedPreview(request);
        final int generation = previewGeneration;
        if (request == null) {
            capabilityNote.setText(R.string.config_input_needed);
            homeCapability.setText(R.string.config_input_needed);
            return;
        }
        capabilityNote.setText(R.string.config_checking);
        final RecordingConfig previewRequest = request;
        if (capabilities.isShutdown()) return;
        capabilities.execute(() -> {
            RecordingConfig actual;
            try { actual = VideoEncoder.preview(previewRequest); }
            catch (RuntimeException unavailable) { actual = null; }
            final RecordingConfig result = actual;
            handler.post(() -> {
                if (!listening || isDestroyed() || RecordingService.state().busy() || generation != previewGeneration) return;
                if (result == null) {
                    capabilityNote.setText(R.string.config_no_match);
                    capabilityNote.setTextColor(getColor(R.color.steady_danger));
                } else {
                    capabilityNote.setText(getString(R.string.config_device_result, shortVideoDescription(result)));
                    capabilityNote.setTextColor(getColor(R.color.steady_accent));
                }
                homeCapability.setText(capabilityNote.getText());
                homeCapability.setTextColor(capabilityNote.getCurrentTextColor());
            });
        });
    }

    private RecordingConfig orientedPreview(RecordingConfig c) { return c; }

    private String shortVideoDescription(RecordingConfig c) {
        return String.format(Locale.ROOT, "%d × %d · %d FPS · %.1f Mbps · %s / %s",
                c.width, c.height, c.fps, c.bitrate / 1_000_000d,
                RecordingConfig.HEVC.equals(c.mime) ? "H.265" : "H.264", c.rateMode == 1 ? "CBR" : "VBR");
    }

    private void matchDevice() {
        if (formLocked) return;
        RecordingConfig request = videoRequest(true);
        if (request != null) request = orientedPreview(request);
        if (request == null) { showFeedback(R.string.config_input_needed, true); return; }
        RecordingConfig actual;
        try { actual = VideoEncoder.preview(request); }
        catch (RuntimeException unavailable) { actual = null; }
        if (actual == null) { showFeedback(R.string.config_no_match, true); return; }
        updatingForm = true;
        resolution = PRESET_CUSTOM;
        width.setText(Integer.toString(actual.width));
        height.setText(Integer.toString(actual.height));
        fps.setText(Integer.toString(actual.fps));
        customFps = actual.fps != 30 && actual.fps != 60;
        bitrate.setText(formatBitrate(Math.max(5, Math.round(actual.bitrate / 100_000f))));
        codec.setSelection(RecordingConfig.HEVC.equals(actual.mime) ? 1 : 0);
        rateMode.setSelection(actual.rateMode);
        adaptive.setChecked(true);
        updatingForm = false;
        showFeedback(R.string.config_applied, false);
        onFormChanged();
    }

    private void refreshAudioAppLabel() {
        audioAppLabel = PlaybackTarget.verifiedUid(this, audioPackage) < 0 ? null : PlaybackTarget.appLabel(this, audioPackage);
    }

    private void renderVideoAudioSelection() {
        boolean filtered = audioSource == RecordingConfig.AUDIO_TARGET;
        chooseAudioApp.setVisibility(filtered ? View.VISIBLE : View.GONE);
        chooseAudioApp.setEnabled(filtered && !formLocked && !choosingAudioApp);
        if (filtered) {
            soundNote.setText(R.string.video_audio_target_note);
            chooseAudioApp.setText(audioAppLabel == null ? getText(R.string.video_audio_target_choose)
                    : getString(R.string.video_audio_target_selected, audioAppLabel));
        } else {
            soundNote.setText(audioSource == RecordingConfig.AUDIO_MIXED ? R.string.studio_sound_tip : R.string.audio_note);
        }
    }

    private void pickVideoAudioApp() {
        if (formLocked || choosingAudioApp) return;
        choosingAudioApp = true;
        renderVideoAudioSelection();
        Context app = getApplicationContext();
        new Thread(() -> {
            java.util.List<PlaybackTarget.Target> apps;
            try { apps = PlaybackTarget.availableTargets(app); }
            catch (RuntimeException unavailable) { apps = java.util.Collections.emptyList(); }
            final java.util.List<PlaybackTarget.Target> items = apps;
            handler.post(() -> {
                choosingAudioApp = false;
                if (isDestroyed() || isFinishing() || !listening) return;
                renderVideoAudioSelection();
                if (formLocked || audioSource != RecordingConfig.AUDIO_TARGET) return;
                if (items.isEmpty()) { showFeedback(R.string.app_audio_empty, true); return; }
                SearchableAppPicker.show(this, R.string.video_audio_target_choose, items, audioPackage, target -> {
                    if (formLocked || audioSource != RecordingConfig.AUDIO_TARGET) return;
                    audioPackage = target.name;
                    refreshAudioAppLabel();
                    showFeedback(0, false);
                    onFormChanged();
                });
            });
        }, "FrameLoop video audio picker").start();
    }

    private void applyBitrate(int tier) {
        if (formLocked) return;
        int[] values = bitrateRecommendations(estimatedSize(), boundedInt(value(fps), 1, 120));
        if (values == null) return;
        bitrate.setText(formatBitrate(values[tier]));
        if (bitrate.hasFocus()) bitrate.setSelection(bitrate.length());
    }

    private void clearEditorFocus() {
        View focus = getCurrentFocus();
        if (focus == null) return;
        InputMethodManager input = getSystemService(InputMethodManager.class);
        if (input != null) input.hideSoftInputFromWindow(focus.getWindowToken(), 0);
        focus.clearFocus();
    }

    private void refreshEstimates() {
        schedulePreview();
        boolean custom = resolution == PRESET_CUSTOM;
        dimensions.setVisibility(custom ? View.VISIBLE : View.GONE);
        fpsCustomField.setVisibility(customFps ? View.VISIBLE : View.GONE);
        for (int i = 0; i < resolutionButtons.length; i++) resolutionButtons[i].setSelected(resolution == i);
        int selectedFps = boundedInt(value(fps), 1, 120);
        fpsButtons[0].setSelected(!customFps && selectedFps == 30);
        fpsButtons[1].setSelected(!customFps && selectedFps == 60);
        fpsButtons[2].setSelected(customFps);

        int[] size = estimatedSize();
        if (validSize(size)) {
            dimensionsNote.setText(getString(custom ? R.string.size_custom : R.string.size_estimate, size[0], size[1]));
        } else {
            dimensionsNote.setText(custom ? R.string.size_custom_missing : R.string.error_preset_size);
        }
        geometryNote.setText(custom ? R.string.rotation_custom_note : R.string.rotation_note);

        int tenths = bitrateTenths(value(bitrate));
        String[] resolutionNames = getResources().getStringArray(R.array.size_presets);
        qualityValue.setText(tenths < 0 || selectedFps < 0 ? getString(R.string.quality_bitrate_invalid)
                : getString(R.string.studio_quality_summary, resolutionNames[resolution], Integer.toString(selectedFps), formatBitrate(tenths)));
        if (homeSummary != null) {
            String[] sources = getResources().getStringArray(R.array.audio_sources);
            homeSummary.setText(qualityValue.getText() + "\n" + sources[audioSource]);
        }
        for (int option = 0; option < audioChoices.length; option++) audioChoices[option].setSelected(audioSource == option);
        renderVideoAudioSelection();
        if (tenths < 0) storageNote.setText(R.string.storage_unavailable);
        else storageNote.setText(getString(R.string.storage_estimate, String.format(Locale.ROOT, "%.1f", tenths * 0.75)));
        int[] recommended = bitrateRecommendations(size, selectedFps);
        recommendationsReady = recommended != null;
        bitrateNote.setText(recommendationsReady ? R.string.bitrate_note : R.string.bitrate_note_unavailable);
        int[] bitrateLabels = {R.string.bitrate_economy, R.string.bitrate_recommended, R.string.bitrate_high};
        int matchedTier = -1;
        if (recommendationsReady) {
            for (int i = 0; i < recommended.length; i++) {
                if (recommended[i] == tenths && (matchedTier < 0 || i == QualityPresets.RECOMMENDED)) matchedTier = i;
            }
        }
        for (int i = 0; i < bitrateButtons.length; i++) {
            CharSequence amount = recommendationsReady
                    ? getString(R.string.bitrate_amount, formatBitrate(recommended[i])) : getText(R.string.bitrate_placeholder);
            setChoiceLabel(bitrateButtons[i], getText(bitrateLabels[i]), amount);
            bitrateButtons[i].setSelected(i == matchedTier);
            bitrateButtons[i].setEnabled(recommendationsReady && !formLocked);
        }
        QualityPresets.Profile[] profiles = QualityPresets.Profile.values();
        for (int i = 0; i < profiles.length; i++) {
            QualityPresets.Profile profile = profiles[i];
            profileButtons[i].setSelected(recommendationsReady && resolution == profile.resolution
                    && selectedFps == profile.fps && tenths == recommended[profile.bitrateTier]
                    && !usesHevc() && chosen(rateMode, 0) == 0 && adaptive.isChecked());
        }
    }

    private int[] bitrateRecommendations(int[] size, int selectedFps) {
        if (!validSize(size) || selectedFps < 1) return null;
        return QualityPresets.bitrateTenths(size[0], size[1], selectedFps, usesHevc());
    }

    private boolean usesHevc() { return chosen(codec, 0) == 1; }

    private int[] estimatedSize() {
        return resolution == PRESET_CUSTOM ? new int[] {dimension(width), dimension(height)} : presetSize(resolution);
    }

    private static boolean validSize(int[] size) { return validDimension(size[0]) && validDimension(size[1]); }

    private static String formatBitrate(int tenths) {
        return tenths % 10 == 0 ? Integer.toString(tenths / 10) : (tenths / 10) + "." + (tenths % 10);
    }

    private int[] presetSize(int preset) { return presetSize(this, preset); }

    @SuppressWarnings("deprecation")
    private static int[] presetSize(Context context, int preset) {
        android.view.WindowManager manager = context.getSystemService(android.view.WindowManager.class);
        if (manager == null) throw new IllegalArgumentException(context.getString(R.string.error_preset_size));
        int w, h;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Rect bounds = manager.getMaximumWindowMetrics().getBounds();
            w = bounds.width();
            h = bounds.height();
        } else {
            DisplayMetrics pixels = new DisplayMetrics();
            manager.getDefaultDisplay().getRealMetrics(pixels);
            w = pixels.widthPixels;
            h = pixels.heightPixels;
        }
        return QualityPresets.estimateSize(w, h, preset);
    }

    static RecordingConfig configForFloating(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, MODE_PRIVATE);
        int preset = index(prefs.getInt(PRESET, PRESET_1080), PRESET_CUSTOM + 1, PRESET_1080);
        int[] size = preset == PRESET_CUSTOM
                ? new int[] {boundedInt(prefs.getString(WIDTH, ""), MIN_DIMENSION, MAX_DIMENSION),
                             boundedInt(prefs.getString(HEIGHT, ""), MIN_DIMENSION, MAX_DIMENSION)}
                : presetSize(context, preset);
        if (!validSize(size)) size = presetSize(context, PRESET_1080);
        if (!validSize(size)) throw new IllegalArgumentException(context.getString(R.string.error_preset_size));
        int fps = boundedInt(prefs.getString(FPS, "30"), 1, 120);
        if (fps < 1) fps = 30;
        boolean hevc = prefs.getInt(CODEC, 0) == 1;
        int rate = migrateSavedBitrate(prefs, size[0], size[1], fps, hevc);
        if (rate < 0) rate = QualityPresets.bitrateTenths(size[0], size[1], fps, hevc)[QualityPresets.RECOMMENDED];
        int interval = boundedInt(prefs.getString(KEY, "2"), 1, 10);
        return new RecordingConfig(size[0], size[1], fps, rate * 100_000,
                hevc ? RecordingConfig.HEVC : RecordingConfig.AVC, index(prefs.getInt(RATE, 0), 2, 0),
                interval < 1 ? 2 : interval, index(prefs.getInt(AUDIO, 0), AUDIO_MODE_COUNT, 0),
                prefs.getBoolean(ADAPTIVE, true), prefs.getString(AUDIO_PACKAGE, null));
    }

    /** Apply the phone-bitrate scheme once to old suggested values, never to arbitrary manual values. */
    private static int migrateSavedBitrate(SharedPreferences preferences, int width, int height, int fps, boolean hevc) {
        String raw = preferences.getString(BITRATE, null);
        int saved = bitrateTenths(raw == null ? "" : raw);
        if (saved < 0) return -1;
        if (preferences.getInt(BITRATE_SCHEME, 1) >= 2) return saved;
        int next = QualityPresets.migrateLegacyBitrateTenths(saved, width, height, fps, hevc);
        SharedPreferences.Editor edit = preferences.edit().putInt(BITRATE_SCHEME, 2);
        if (next != saved) edit.putString(BITRATE, formatBitrate(next));
        edit.apply();
        return next;
    }

    private RecordingConfig validateForm() {
        int[] size = estimatedSize();
        if (resolution == PRESET_CUSTOM) {
            if (!validDimension(size[0])) return invalid(width, R.string.error_dimension);
            if (!validDimension(size[1])) return invalid(height, R.string.error_dimension);
        } else if (!validSize(size)) {
            showFeedback(R.string.error_preset_size, true);
            setAdvancedOpen(true);
            resolutionButtons[resolution].requestFocus();
            return null;
        }
        int selectedFps = boundedInt(value(fps), 1, 120);
        if (selectedFps < 0) return invalid(fps, R.string.error_fps);
        int tenths = bitrateTenths(value(bitrate));
        if (tenths < 0) return invalid(bitrate, R.string.error_bitrate);
        int interval = boundedInt(value(key), 1, 10);
        if (interval < 0) return invalid(key, R.string.error_key);
        String mime = usesHevc() ? RecordingConfig.HEVC : RecordingConfig.AVC;
        int mode = chosen(rateMode, 0) == 1 ? RecordingConfig.RATE_CBR : RecordingConfig.RATE_VBR;
        int source = audioSource;
        if (source == RecordingConfig.AUDIO_TARGET && PlaybackTarget.verifiedUid(this, audioPackage) < 0) {
            showPage(1);
            showFeedback(R.string.video_audio_target_required, true);
            pickVideoAudioApp();
            return null;
        }
        try {
            return new RecordingConfig(size[0], size[1], selectedFps, tenths * 100_000,
                    mime, mode, interval, source, adaptive.isChecked(), audioPackage);
        } catch (IllegalArgumentException invalid) {
            showFeedback(R.string.error_config, true);
            return null;
        }
    }

    private RecordingConfig invalid(EditText field, int messageId) {
        setAdvancedOpen(true);
        field.requestFocus();
        field.setError(getString(messageId));
        field.post(() -> {
            if (!isDestroyed()) field.requestRectangleOnScreen(new Rect(0, 0, field.getWidth(), field.getHeight()), true);
        });
        return null;
    }

    private static String value(EditText field) { return field.getText().toString(); }
    private static int chosen(Spinner spinner, int fallback) {
        return index(spinner.getSelectedItemPosition(), spinner.getCount(), fallback);
    }
    private static int index(int n, int count, int fallback) { return n >= 0 && n < count ? n : fallback; }
    private static boolean validDimension(int n) { return n >= MIN_DIMENSION && n <= MAX_DIMENSION; }
    private static int dimension(EditText field) { return boundedInt(value(field), MIN_DIMENSION, MAX_DIMENSION); }

    private static int boundedInt(String text, int min, int max) {
        String input = text.trim();
        if (input.isEmpty()) return -1;
        int out = 0;
        for (int i = 0; i < input.length(); i++) {
            int d = Character.digit(input.charAt(i), 10);
            if (d < 0) return -1;
            out = out * 10 + d;
            if (out > max) return -1;
        }
        return out >= min ? out : -1;
    }

    private static int bitrateTenths(String text) {
        String input = text.trim();
        int whole = 0, fraction = -1;
        boolean separator = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (!separator && (c == '.' || c == ',' || c == '．' || c == '，' || c == '\u066b')) {
                separator = true;
                continue;
            }
            int d = Character.digit(c, 10);
            if (d < 0) return -1;
            if (separator) {
                if (fraction >= 0) return -1;
                fraction = d;
            } else {
                whole = whole * 10 + d;
                if (whole > 160) return -1;
            }
        }
        if (separator && fraction < 0) return -1;
        int tenths = whole * 10 + Math.max(0, fraction);
        return tenths >= 5 && tenths <= 1600 ? tenths : -1;
    }

    private void onPrimaryClick() {
        if (ScreenshotCoordinator.busy() && !RecordingService.state().busy()) {
            showFeedback(R.string.screenshot_wait, false);
            return;
        }
        onRecorderState(RecordingService.state());
        if (request != REQ_NONE || command != CMD_NONE) return;
        showFeedback(0, false);
        if (state != null && state.busy()) {
            if (state.canStop()) requestStop();
            return;
        }
        if (AppAudioService.busy()) { showFeedback(R.string.app_audio_active, true); return; }
        RecordingConfig config = validateForm();
        if (config == null) return;
        RecordingConfig supported;
        try { supported = VideoEncoder.preview(orientedPreview(config)); }
        catch (RuntimeException unavailable) { supported = null; }
        if (supported == null) {
            showPage(1);
            showFeedback(R.string.config_no_match, true);
            capabilityNote.setText(R.string.config_no_match);
            matchDevice.setVisibility(View.VISIBLE);
            capabilityNote.post(() -> {
                if (!isDestroyed()) capabilityNote.requestRectangleOnScreen(
                        new Rect(0, 0, capabilityNote.getWidth(), capabilityNote.getHeight() + matchDevice.getHeight() + dp(16)), true);
            });
            return;
        }
        saveValidForm();
        clearEditorFocus();
        scroll.smoothScrollTo(0, 0);
        if (config.audioSource != RecordingConfig.AUDIO_NONE && !hasAudioPermission()) {
            pending = config;
            request = REQ_AUDIO;
            renderState();
            try {
                requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
            } catch (RuntimeException denied) {
                cancelRequest(audioDenialMessage(config), true);
            }
        } else {
            requestCapture(config);
        }
    }

    private boolean hasAudioPermission() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean canRequestNotifications() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED;
    }

    private void requestNotifications() {
        if (!canRequestNotifications() || request != REQ_NONE || command != CMD_NONE || (state != null && state.busy())) return;
        showFeedback(0, false);
        request = REQ_NOTIFICATIONS;
        renderState();
        try {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        } catch (RuntimeException unavailable) {
            cancelRequest(R.string.notification_request_failed, false);
        }
    }

    private void requestCapture(RecordingConfig config) {
        pending = config;
        request = REQ_CAPTURE;
        renderState();
        try {
            MediaProjectionManager projection = getSystemService(MediaProjectionManager.class);
            if (projection == null) throw new IllegalStateException("No MediaProjectionManager");
            displayConsent = CaptureScope.prefersDisplay(this);
            startActivityForResult(CaptureScope.consentIntent(projection, displayConsent), REQ_CAPTURE);
        } catch (RuntimeException unavailable) {
            cancelRequest(R.string.capture_unavailable, true);
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != request) return;
        boolean granted = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        if (code == REQ_AUDIO) {
            RecordingConfig config = pending;
            if (config != null && granted && hasAudioPermission()) requestCapture(config);
            else cancelRequest(audioDenialMessage(config), true);
        } else if (code == REQ_NOTIFICATIONS) {
            cancelRequest(granted && !canRequestNotifications() ? 0 : R.string.notification_denied, false);
        }
    }

    private void changeFloatingSetting(boolean enable) {
        showFeedback(0, false);
        if (!enable || FloatingControls.permitted(this)) {
            applyFloatingSetting(enable);
            renderState();
            return;
        }
        Intent settings = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
        waitingOverlay = true;
        renderState();
        try {
            startActivityForResult(settings, REQ_OVERLAY);
        } catch (RuntimeException rejected) {
            waitingOverlay = false;
            showFeedback(R.string.overlay_settings_failed, true);
            renderState();
        }
    }

    private void applyFloatingSetting(boolean enable) {
        try {
            FloatingControlService.setRunning(this, enable);
        } catch (RuntimeException unavailable) {
            showFeedback(R.string.studio_overlay_failed, true);
        }
    }

    private void finishOverlayPermission() {
        if (!waitingOverlay) return;
        waitingOverlay = false;
        boolean allowed = FloatingControls.permitted(this);
        if (allowed) applyFloatingSetting(true);
        if (!allowed) showFeedback(R.string.overlay_denied, false);
    }

    private void chooseSaveLocation() {
        if (formLocked) return;
        showFeedback(0, false);
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        Uri previous = SaveLocation.customTree(this);
        if (previous != null) picker.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, previous);
        request = REQ_FOLDER;
        renderState();
        try {
            startActivityForResult(picker, REQ_FOLDER);
        } catch (RuntimeException unavailable) {
            cancelRequest(R.string.save_location_picker_failed, true);
        }
    }

    private void selectLanguage(String language) {
        if (formLocked || language.equals(uiLanguage)) return;
        AppLanguage.select(this, language);
        FloatingControlService.refreshLanguage();
        // LocaleManager recreates the Activity on Android 13+. Older versions need an explicit rebuild.
        if (Build.VERSION.SDK_INT < 33) recreate();
    }

    private void renderSaveLocation() {
        boolean custom = SaveLocation.customTree(this) != null;
        galleryLocation.setSelected(!custom);
        folderLocation.setSelected(custom);
        galleryLocation.setEnabled(!formLocked);
        folderLocation.setEnabled(!formLocked);
        saveLocationNote.setText(custom ? getString(R.string.save_location_custom_note, SaveLocation.folderLabel(this))
                : getString(R.string.save_location_gallery_note));
    }

    @Override protected void onActivityResult(int code, int result, Intent grant) {
        super.onActivityResult(code, result, grant);
        if (code == REQ_FOLDER) {
            if (request != REQ_FOLDER) return;
            request = REQ_NONE;
            if (result == RESULT_OK) {
                try {
                    if (grant == null) throw new IllegalArgumentException("Missing folder selection");
                    SaveLocation.choose(this, grant);
                } catch (RuntimeException unavailable) {
                    showFeedback(R.string.save_location_permission_failed, true);
                }
            }
            renderState();
            return;
        }
        if (code == REQ_OVERLAY) {
            finishOverlayPermission();
            renderState();
            return;
        }
        if (code != REQ_CAPTURE || request != REQ_CAPTURE) return;
        RecordingConfig config = pending;
        pending = null;
        request = REQ_NONE;
        if (result != RESULT_OK || grant == null || config == null) {
            cancelRequest(R.string.capture_cancelled, false);
            return;
        }
        if (config.audioSource != RecordingConfig.AUDIO_NONE && !hasAudioPermission()) {
            cancelRequest(audioDenialMessage(config), true);
            return;
        }
        RecorderState current = RecordingService.state();
        if (AppAudioService.busy()) { cancelRequest(R.string.app_audio_active, true); return; }
        if (config.audioSource == RecordingConfig.AUDIO_TARGET && PlaybackTarget.verifiedUid(this, config.audioPackage) < 0) {
            cancelRequest(R.string.video_audio_target_required, true);
            return;
        }
        if (current != null && current.busy()) {
            onRecorderState(current);
            cancelRequest(R.string.start_already_busy, true);
            return;
        }
        // Do not postpone this to a listener, UI animation, or the next onResume: the mic foreground
        // service must be started in the visible, user-initiated screen-consent flow.
        Intent intent = new Intent(this, RecordingService.class).setAction(RecordingService.ACTION_START)
                .putExtra(RecordingService.EXTRA_GRANT, grant).putExtra(RecordingService.EXTRA_RESULT, result);
        config.putInto(intent);
        intent.putExtra(CaptureScope.EXTRA_DISPLAY, displayConsent);
        setCommand(CMD_START, current);
        try {
            if (startForegroundService(intent) == null) throw new IllegalStateException("Missing recording service");
        } catch (RuntimeException failed) {
            clearCommand();
            showFeedback(R.string.start_failed, true);
        }
        onRecorderState(RecordingService.state());
    }

    private void requestStop() {
        Intent intent = RecordingService.stopIntent(this, R.string.stop_source_home);
        setCommand(CMD_STOP, state);
        try {
            if (startService(intent) == null) throw new IllegalStateException("Missing recording service");
        } catch (RuntimeException failed) {
            clearCommand();
            showFeedback(R.string.stop_failed, true);
        }
        onRecorderState(RecordingService.state());
    }

    private static int audioDenialMessage(RecordingConfig config) {
        if (config != null && config.audioSource == RecordingConfig.AUDIO_MIXED) return R.string.audio_denied_mix;
        return config != null && (config.audioSource == RecordingConfig.AUDIO_PLAYBACK || config.audioSource == RecordingConfig.AUDIO_TARGET)
                ? R.string.audio_denied_playback : R.string.audio_denied_mic;
    }

    private void cancelRequest(int message, boolean error) {
        request = REQ_NONE;
        pending = null;
        showFeedback(message, error);
        renderState();
    }

    private void setCommand(int command, RecorderState origin) {
        this.command = command;
        commandOrigin = origin;
        commandFrom = origin == null ? RecorderState.Phase.IDLE : origin.phase;
        commandDeadline = SystemClock.elapsedRealtime() + COMMAND_TIMEOUT_MS;
    }

    private void clearCommand() {
        command = CMD_NONE;
        commandOrigin = null;
        commandFrom = null;
        commandDeadline = 0;
    }

    private void onRecorderState(RecorderState next) {
        state = next;
        if (next != null) {
            if (command == CMD_START && (next.phase != commandFrom || (commandOrigin != null && next != commandOrigin))) {
                clearCommand();
            } else if (command == CMD_STOP && !next.canStop()) {
                clearCommand();
            }
            if ((next.phase == RecorderState.Phase.SAVED || next.phase == RecorderState.Phase.ERROR) && next.uri != null) {
                lastUri = next.uri;
            }
        }
        renderState();
    }

    private void renderState() {
        RecorderState.Phase phase = state == null ? RecorderState.Phase.IDLE : state.phase;
        boolean busy = state != null && state.busy();
        boolean waiting = request != REQ_NONE;
        boolean showConsent = waitingOverlay || waiting;
        if (showConsent != suppressingFloating) {
            suppressingFloating = showConsent;
            FloatingControlService.suppressForHomeConsent(showConsent);
        }
        formLocked = busy || command != CMD_NONE || waiting || waitingOverlay;
        renderSaveLocation();
        chinese.setEnabled(!formLocked);
        english.setEnabled(!formLocked);
        chinese.setSelected(AppLanguage.CHINESE.equals(uiLanguage));
        english.setSelected(AppLanguage.ENGLISH.equals(uiLanguage));
        for (View control : formControls) control.setEnabled(!formLocked);
        for (View control : parameterSteppers) control.setEnabled(!formLocked);
        for (Button[] choices : new Button[][] {profileButtons, resolutionButtons, fpsButtons}) {
            for (Button button : choices) button.setEnabled(!formLocked);
        }
        for (Button button : bitrateButtons) button.setEnabled(!formLocked && recommendationsReady);
        matchDevice.setEnabled(!formLocked);
        notificationCard.setVisibility(canRequestNotifications() ? View.VISIBLE : View.GONE);
        notificationButton.setEnabled(!formLocked);
        boolean floatingEnabled = FloatingControlService.running();
        floatingSwitch.setChecked(floatingEnabled);
        floatingSwitch.setEnabled(!waitingOverlay && request == REQ_NONE);
        floatingNote.setText(waitingOverlay ? R.string.overlay_request_hint
                : floatingEnabled ? R.string.studio_overlay_on : R.string.overlay_note);
        for (Button choice : audioChoices) choice.setEnabled(!formLocked);
        renderVideoAudioSelection();
        lastActions.setVisibility(lastUri != null ? View.VISIBLE : View.GONE);

        int title = R.string.state_idle, button = R.string.start_recording;
        boolean stop = false, enabled = !formLocked;
        if (command == CMD_STOP || phase == RecorderState.Phase.STOPPING) {
            title = R.string.state_stopping;
            button = R.string.stopping_button;
        } else if (state != null && state.canStop()) {
            title = phase == RecorderState.Phase.PAUSED ? R.string.pause_state_paused
                    : phase == RecorderState.Phase.PAUSING ? R.string.pause_state_pausing
                    : phase == RecorderState.Phase.RESUMING ? R.string.pause_state_resuming : R.string.state_recording;
            button = R.string.stop_recording;
            enabled = !waiting;
            stop = true;
        } else if (command == CMD_START || phase == RecorderState.Phase.STARTING) {
            title = R.string.state_starting;
            button = R.string.starting_button;
        } else if (waiting) {
            title = request == REQ_FOLDER ? R.string.save_location_waiting
                    : request == REQ_CAPTURE ? R.string.state_wait_capture : R.string.state_wait_permission;
            button = R.string.waiting_button;
        } else if (phase == RecorderState.Phase.SAVED) {
            title = R.string.state_saved;
        } else if (phase == RecorderState.Phase.ERROR) {
            title = R.string.state_error;
        }
        if (!busy && !waiting && AppAudioService.busy()) {
            enabled = false;
            button = R.string.app_audio_active;
        }
        setTextIfChanged(statusTitle, getText(title));
        boolean live = phase == RecorderState.Phase.RECORDING || phase == RecorderState.Phase.ERROR;
        statusTitle.setTextColor(getColor(live ? R.color.steady_danger : R.color.steady_accent));
        boolean showServiceText = !waiting && (command == CMD_NONE || command == CMD_STOP);
        boolean matchingLanguage = state != null && uiLanguage.equals(state.language);
        String message = showServiceText && matchingLanguage ? state.message : null;
        if ((message == null || message.isEmpty()) && title == R.string.state_idle) {
            message = getString(R.string.state_idle_message);
        }
        showText(statusMessage, message);
        String detail = showServiceText && matchingLanguage ? state.detail : null;
        detailsToggle.setVisibility(detail == null || detail.isEmpty() ? View.GONE : View.VISIBLE);
        detailsToggle.setText(showDetails ? R.string.config_hide_details : R.string.config_show_details);
        showText(statusDetail, showDetails ? detail : null);
        setTextIfChanged(primary, getText(button));
        primary.setEnabled(enabled);
        primaryFill.setColor(getColor(!enabled ? R.color.steady_button_disabled
                : stop ? R.color.steady_danger : R.color.steady_accent));
        primary.setTextColor(controlColors(getColor(stop ? R.color.steady_on_danger : R.color.steady_on_accent),
                getColor(R.color.steady_on_button_disabled)));
        updateElapsed();
        scheduleTick();
    }

    private void updateElapsed() {
        if (state == null || !state.canStop()) {
            showText(elapsed, null);
            return;
        }
        long seconds = (state.phase == RecorderState.Phase.RECORDING && state.startedAtMs > 0
                ? Math.max(0L, SystemClock.elapsedRealtime() - state.startedAtMs) : state.pausedElapsedMs) / 1000;
        showText(elapsed, String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60));
    }

    private void scheduleTick() {
        handler.removeCallbacks(ticker);
        if (!listening) return;
        long now = SystemClock.elapsedRealtime();
        long delay = Long.MAX_VALUE;
        if (command != CMD_NONE) delay = Math.max(1, commandDeadline - now);
        if (state != null && state.phase == RecorderState.Phase.RECORDING && state.startedAtMs > 0) {
            delay = Math.min(delay, 1000 - Math.max(0L, now - state.startedAtMs) % 1000);
        }
        if (delay != Long.MAX_VALUE) handler.postDelayed(ticker, delay);
    }

    private void onTick() {
        if (!listening) return;
        if (command != CMD_NONE && SystemClock.elapsedRealtime() >= commandDeadline) {
            onRecorderState(RecordingService.state());
            if (command != CMD_NONE) {
                clearCommand();
                showFeedback(R.string.service_no_response, true);
                renderState();
            }
        } else {
            updateElapsed();
            scheduleTick();
        }
    }

    private void openLast(boolean share) {
        if (lastUri == null) return;
        showFeedback(0, false);
        try {
            Intent video = new Intent(share ? Intent.ACTION_SEND : Intent.ACTION_VIEW);
            if (share) video.setType("video/mp4").putExtra(Intent.EXTRA_STREAM, lastUri);
            else video.setDataAndType(lastUri, "video/mp4");
            video.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            video.setClipData(ClipData.newRawUri(getString(R.string.open_last), lastUri));
            startActivity(share ? Intent.createChooser(video, getText(R.string.share_title)) : video);
        } catch (RuntimeException unavailable) {
            showFeedback(share ? R.string.share_unavailable : R.string.open_unavailable, true);
        }
    }

    private void showFeedback(int id, boolean error) {
        feedbackId = id;
        feedbackError = error;
        renderFeedback();
    }

    private void renderFeedback() {
        feedback.setTextColor(getColor(feedbackError ? R.color.steady_danger : R.color.steady_muted));
        showText(feedback, feedbackId == 0 ? null : getString(feedbackId));
        if (parameterFeedback != null) {
            parameterFeedback.setTextColor(getColor(feedbackError ? R.color.steady_danger : R.color.steady_muted));
            showText(parameterFeedback, feedbackId == 0 ? null : getString(feedbackId));
        }
    }

    private static void showText(TextView view, String text) {
        boolean visible = text != null && !text.isEmpty();
        view.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (visible) setTextIfChanged(view, text);
    }

    private static void setTextIfChanged(TextView view, CharSequence text) {
        if (!android.text.TextUtils.equals(view.getText(), text)) view.setText(text);
    }

    private static ColorStateList controlColors(int normal, int disabled) {
        return new ColorStateList(new int[][] {new int[] {-android.R.attr.state_enabled}, new int[0]},
                new int[] {disabled, normal});
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
