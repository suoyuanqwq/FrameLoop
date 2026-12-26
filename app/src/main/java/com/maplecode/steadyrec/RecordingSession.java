package com.maplecode.steadyrec;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Handler;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.locks.LockSupport;

/** Owns projection, Surface, codecs and muxer on a single worker. UI and service never drain media. */
final class RecordingSession implements Runnable {
    private static final String TAG = "SteadySession";
    private static final long FIRST_VIDEO_US = 6_000_000L, FIRST_AUDIO_US = 1_800_000L, DRAIN_US = 3_000_000L;
    private static final long TARGET_AUDIO_START_US = 5_000_000L;
    private static final long SYSTEM_CHECK_US = 2_000_000L;
    private static final long RESUME_TIMEOUT_US = 4_000_000L, SYNC_RETRY_US = 450_000L;

    interface Events {
        void onRecording(RecordingSession owner, String detail, long startedAtMs);
        void onPaused(RecordingSession owner, long elapsedMs, boolean retry);
        void onResumed(RecordingSession owner, String detail, long startedAtMs);
        void onStopping(RecordingSession owner);
        void onHandoff(RecordingSession owner, RecordingConfig next, CaptureProjection capture,
                       RecordingControl control, long elapsedMs, Uri savedUri);
        void onFinished(RecordingSession owner, String message, String detail, Uri uri, boolean error);
    }

    private final Context app;
    private final Handler main;
    private final Events events;
    private final RecordingConfig requested;
    private final CaptureProjection capture;
    private final RecordingControl control;
    private final boolean continuation;
    private final long baseElapsedMs;
    private final int resultCode;
    private final boolean displayRequested;
    private Intent grant;
    private final Thread thread;
    private final MediaCodec.BufferInfo videoInfo = new MediaCodec.BufferInfo(), audioInfo = new MediaCodec.BufferInfo();
    private final PauseTimeline cuts = new PauseTimeline();
    private long resumeRawUs = -1L, resumeDeadlineUs, nextSyncUs;
    private boolean surfaceDetached;
    private volatile boolean screenshotRequested;
    private ImageReader screenshotReader;
    private long screenshotDeadline;
    private boolean handoff;
    private long handoffGuardUntilUs;
    private final OrientationStability orientationChange = new OrientationStability();
    private int density;
    // Worker-only state, except onStop() which sends an idempotent request.
    private VideoEncoder video;
    private AudioTap audio;
    private RecordingOutput output;
    private MuxedTracks tracks;
    private CaptureTimeline timeline;
    private final VideoStartState<MediaFormat> probeFormat = new VideoStartState<>();
    private boolean awaitingFirstVideo = true;
    private long nextInitialSyncUs;
    private long originUs, startedAtMs, stopUs, lastAudioOutputWallUs;
    private long audioFrameUs = 21_333L;
    private int activeAudioSource;
    private int targetUid = -1;
    private boolean heardTargetAudio;
    private boolean targetAudioOpened;
    private String detail = "", warning = "";
    private boolean audioOmitted, inputEnded, videoEos, audioEos, recordingReported;

    RecordingSession(Context app, Handler main, Events events, RecordingConfig requested, int resultCode, Intent grant, boolean displayRequested) {
        this.app = app;
        this.main = main;
        this.events = events;
        this.requested = requested;
        activeAudioSource = requested.audioSource;
        this.resultCode = resultCode;
        this.displayRequested = displayRequested;
        this.grant = grant;
        control = new RecordingControl();
        capture = new CaptureProjection(main, control);
        continuation = false;
        baseElapsedMs = 0L;
        thread = new Thread(this, "SteadyRecorder");
    }

    /** Continue in a new MP4 segment after the selected app's orientation changed. */
    RecordingSession(Context app, Handler main, Events events, RecordingConfig requested,
                     CaptureProjection capture, RecordingControl control, long elapsedMs) {
        this.app = app;
        this.main = main;
        this.events = events;
        this.requested = requested;
        this.activeAudioSource = requested.audioSource;
        this.capture = capture;
        this.control = control;
        this.continuation = true;
        this.baseElapsedMs = elapsedMs;
        this.resultCode = 0;
        this.displayRequested = false;
        this.grant = null;
        thread = new Thread(this, "SteadyRecorder");
    }

    void start() { control.attach(thread); thread.start(); }

    void requestStop(String reason) {
        if (control.requestStop(reason, nowUs()) && reason != null) Log.i(TAG, "Stop requested: " + reason);
    }

    void requestPause(boolean pause) { control.requestPause(pause, nowUs()); }

    boolean requestScreenshot() {
        if (control.stopped() || screenshotRequested) return false;
        screenshotRequested = true;
        LockSupport.unpark(thread);
        return true;
    }

    @Override public void run() {
        Exception failure = null;
        boolean finalized = false;
        Uri saved = null;
        boolean recovery = false;
        try {
            prepare();
            loop();
        } catch (Exception e) {
            failure = e;
            Log.w(TAG, "Capture finished with a recoverable or fatal error", e);
        } finally {
            if (handoff && failure == null && !control.stopped()) {
                // Orientation rollover is internal; the session stays RECORDING and
                // the service replaces us with the continuation segment.
            } else {
                if (!control.stopped()) requestStop(failure == null ? null : AppLanguage.text(R.string.engine_session_engine_failure));
                main.post(() -> events.onStopping(this));
            }
            finishInput();
            try {
                if (tracks != null && tracks.hasVideo()) {
                    // If UI/system stopped just before audio was ready, save the useful prefix in adaptive mode only.
                    if (tracks.expectsAudio() && !tracks.hasAudio() && !tracks.hasAudioTrack()) {
                        if (!requested.adaptive) throw new IOException(AppLanguage.text(R.string.engine_session_track_not_ready_error));
                        tracks.omitAudioBeforeStart();
                        audioOmitted = true;
                        detail = describe();
                        addWarning(AppLanguage.text(R.string.engine_session_track_not_ready_saved));
                    }
                    tracks.finish(stopUs, video.config.fps, audioFrameUs);
                    detail += "\n" + tracks.videoStats();
                    finalized = true;
                } else if (failure == null) {
                    failure = new IOException(AppLanguage.text(R.string.engine_no_video_frames));
                }
            } catch (Exception e) {
                if (failure == null) failure = e; else failure.addSuppressed(e);
                Log.w(TAG, "MP4 finalization failed", e);
            } finally {
                closeMedia();
            }
            if (output != null) {
                try {
                    if (finalized) {
                        RecordingOutput.Saved published = output.publish();
                        saved = published.uri;
                        recovery = published.recovery;
                    } else {
                        output.discard();
                    }
                } catch (Exception e) {
                    // A closed, structurally valid item is kept pending if publication fails.
                    // The next session will try to publish it again from the journal.
                    if (failure == null) failure = e; else failure.addSuppressed(e);
                    Log.w(TAG, "Unable to publish recording", e);
                }
            }
        }
        if (requested.audioSource == RecordingConfig.AUDIO_TARGET && saved != null && targetAudioOpened && !heardTargetAudio) {
            addWarning(AppLanguage.text(R.string.app_audio_no_signal));
        }
        if (handoff && failure == null && saved != null && !recovery) {
            final RecordingConfig next = video.config.withSwappedDimensions();
            final long elapsed = baseElapsedMs + stopUs / 1000L;
            final Uri savedSegment = saved;
            Log.i(TAG, "Orientation changed; continuing in a new MP4 segment");
            main.post(() -> events.onHandoff(this, next, capture, control, elapsed, savedSegment));
            return;
        }
        if (handoff) capture.close();
        boolean error = failure != null || saved == null;
        String message;
        if (error) {
            String why = friendlyError(failure);
            message = saved == null ? why : AppLanguage.text(R.string.engine_session_partial_saved, why);
        } else {
            RecordingControl.Stop ended = control.stop();
            String reason = ended == null ? null : ended.reason;
            message = recovery ? AppLanguage.text(R.string.engine_session_recovery_saved)
                    : reason == null ? AppLanguage.text(R.string.engine_session_saved)
                    : AppLanguage.text(R.string.engine_session_stopped_and_saved, reason);
        }
        if (!warning.isEmpty()) message = AppLanguage.text(R.string.engine_session_with_warning, message, warning);
        attachDiagnostics(failure);
        Log.i(TAG, (saved == null ? "No video saved: " : "Recording closed: ") + message + "; " + detail);
        final String finalMessage = message;
        final Uri finalSaved = saved;
        main.post(() -> events.onFinished(this, finalMessage, detail, finalSaved, error));
    }

    private void attachDiagnostics(Exception failure) {
        long size = capture.contentSize();
        String scope = AppLanguage.text(displayRequested ? R.string.engine_session_scope_display
                : R.string.engine_session_scope_app);
        String content = size == 0 ? "" : AppLanguage.text(R.string.engine_session_diagnostics_size, size >>> 32, (int) size);
        String visibility = capture.contentHidden() ? AppLanguage.text(R.string.engine_session_diagnostics_hidden) : "";
        detail += "\n" + AppLanguage.text(R.string.engine_session_diagnostics, scope, content, visibility, stopUs / 1_000_000.0);
        Throwable error = failure;
        while (error != null) {
            if (error instanceof MediaCodec.CodecException) {
                detail += AppLanguage.text(R.string.engine_session_diagnostics_codec,
                        ((MediaCodec.CodecException) error).getDiagnosticInfo());
                break;
            }
            Throwable next = error.getCause();
            if (next == error) break;
            error = next;
        }
    }

    private void prepare() throws IOException {
        checkStarting();
        capture.open(app, resultCode, grant);
        grant = null;
        checkStarting();
        if (requested.audioSource == RecordingConfig.AUDIO_TARGET) {
            targetUid = PlaybackTarget.verifiedUid(app, requested.audioPackage);
            if (targetUid < 0) throw new IOException(AppLanguage.text(R.string.app_audio_invalid_target));
        }
        if (isTooHot(app.getSystemService(PowerManager.class))) throw new IOException(AppLanguage.text(R.string.engine_session_too_hot_to_start));
        // For a selected landscape game, start with a landscape canvas even if the
        // picker was opened while the phone was still held in portrait. The system
        // content-resize callback below is the fallback for sensor/flexible apps.
        RecordingConfig startConfig = requested;
        int orientationHint = OrientationPolicy.UNKNOWN;
        if (!displayRequested && !continuation) {
            orientationHint = PlaybackTarget.orientationHint(app, requested.audioPackage);
            if (OrientationPolicy.shouldSwapForHint(startConfig.width, startConfig.height, orientationHint)) {
                startConfig = startConfig.withSwappedDimensions();
            }
        }
        video = VideoEncoder.open(startConfig, () -> control.stopped());
        detail = describe();
        if (!video.fpsLimitRequested) addWarning(AppLanguage.text(R.string.engine_session_encoder_fps_hint));
        if (video.config.width != startConfig.width || video.config.height != startConfig.height || video.config.fps != startConfig.fps
                || video.config.bitrate != startConfig.bitrate || video.config.rateMode != startConfig.rateMode
                || !video.config.mime.equals(startConfig.mime)) addWarning(AppLanguage.text(R.string.engine_session_encoder_adjusted));
        checkStarting();
        density = Math.max(1, app.getResources().getConfiguration().densityDpi);
        capture.attach(video.config.width, video.config.height, density, video.surface);
        if (continuation) handoffGuardUntilUs = nowUs() + 600_000L;
        else if (!displayRequested) settleInitialOrientation(orientationHint);
        checkStarting();
        detail = describe();
        output = RecordingOutput.create(app, video.config.bitrate);
        boolean wantsAudio = requested.audioSource != RecordingConfig.AUDIO_NONE;
        tracks = new MuxedTracks(output.openMuxer(), wantsAudio);
        if (probeFormat.format() != null) tracks.format(false, probeFormat.format());
        checkStarting();
        if (wantsAudio) {
            try {
                // Both sources use the same permission token. Never fall back to device-wide audio.
                audio = targetUid >= 0 ? AudioTap.openForApp(capture.projection(), targetUid, () -> control.stopped())
                        : AudioTap.open(capture.projection(), requested.audioSource, requested.adaptive, () -> control.stopped());
                targetAudioOpened = targetUid >= 0;
                audioFrameUs = audio.frameDurationUs();
                activeAudioSource = targetUid >= 0 ? RecordingConfig.AUDIO_TARGET : audio.activeSource();
                if (!audio.startupNotice().isEmpty()) addWarning(audio.startupNotice());
                lastAudioOutputWallUs = nowUs();
            } catch (IOException error) {
                checkStarting();
                disableAudio(AppLanguage.text(R.string.engine_session_reason_silent, error.getMessage()), error);
            }
        }
        originUs = audio == null ? nowUs() : audio.originUs;
        timeline = new CaptureTimeline(originUs);
        startedAtMs = SystemClock.elapsedRealtime() - baseElapsedMs;
        detail = describe();
        requestSyncFrame();
        nextInitialSyncUs = nowUs() + SYNC_RETRY_US;
        checkStarting();
    }

    /** Wait briefly before committing the MP4 orientation to a cold-starting app's final size. */
    private void settleInitialOrientation(int orientationHint) throws IOException {
        final long probeStart = nowUs();
        final long maxWaitUs = 5_500_000L;
        final long quietUs = orientationHint == OrientationPolicy.UNKNOWN ? 1_400_000L : 800_000L;
        final long noEventUs = 1_000_000L;
        long lastChange = probeStart, lastPacked = -1L;
        boolean sawSize = false, waitingForHint = false;
        while (true) {
            checkStarting();
            long now = nowUs();
            long packed = capture.contentSize();
            if (packed != 0 && packed != lastPacked) {
                int cw = (int) (packed >>> 32), ch = (int) packed;
                if (cw > 0 && ch > 0) {
                    lastPacked = packed;
                    lastChange = now;
                    sawSize = true;
                    boolean againstHint = orientationHint == OrientationPolicy.LANDSCAPE && !OrientationPolicy.isLandscape(cw, ch)
                            || orientationHint == OrientationPolicy.PORTRAIT && OrientationPolicy.isLandscape(cw, ch);
                    if (OrientationPolicy.differs(video.config.width, video.config.height, cw, ch) && !againstHint) {
                        rebuildForOrientation();
                        lastChange = now;
                        waitingForHint = false;
                    } else {
                        waitingForHint = againstHint && OrientationPolicy.differs(
                                video.config.width, video.config.height, cw, ch);
                    }
                }
            }
            dropProbeOutput();
            if (now - probeStart >= maxWaitUs) {
                // The declared hint was only a guess (the audio and video selections can
                // differ). Fall back to the actual content orientation at the deadline.
                if (lastPacked != -1L && OrientationPolicy.differs(video.config.width, video.config.height,
                        (int) (lastPacked >>> 32), (int) lastPacked)) {
                    rebuildForOrientation();
                }
                return;
            }
            if (sawSize && !waitingForHint && now - lastChange >= quietUs) return;
            if (!sawSize && now - probeStart >= noEventUs) return;
            LockSupport.parkNanos(8_000_000L);
        }
    }

    private void rebuildForOrientation() throws IOException {
        RecordingConfig changed = video.config.withSwappedDimensions();
        capture.setSurface(null);
        video.close(); // Free the hardware encoder before requesting another instance.
        video = null;
        probeFormat.clear();
        video = VideoEncoder.open(changed, control::stopped);
        capture.attach(video.config.width, video.config.height, density, video.surface);
        detail = describe();
    }

    private void dropProbeOutput() {
        if (video == null) return;
        for (int i = 0; i < 16; i++) {
            int index = video.codec.dequeueOutputBuffer(videoInfo, 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) probeFormat.setFormat(video.codec.getOutputFormat());
            if (index >= 0) {
                try {
                    if ((videoInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        throw new IllegalStateException("Video encoder ended during pre-roll");
                    }
                } finally { video.codec.releaseOutputBuffer(index, false); }
            }
        }
    }

    private void checkStarting() throws IOException {
        RecordingControl.Stop request = control.stop();
        if (request != null) {
            String message = request.reason == null ? AppLanguage.text(R.string.engine_recording_cancelled)
                    : AppLanguage.text(R.string.engine_session_cancelled_reason, request.reason);
            throw new IOException(message);
        }
    }

    private String describe() {
        return AppLanguage.text(R.string.engine_session_profile_encoder,
                video.config.describe(audioOmitted ? RecordingConfig.AUDIO_NONE : activeAudioSource),
                AppLanguage.text(video.hardware ? R.string.engine_session_hardware : R.string.engine_session_software));
    }

    private void loop() throws IOException {
        long nextSystemCheck = originUs + SYSTEM_CHECK_US;
        PowerManager power = app.getSystemService(PowerManager.class);
        final long reserve = CapturePolicy.stopFreeBytes(video.config.bitrate);
        long deadline = Long.MAX_VALUE;
        boolean checkedAudioStartup = audio == null;
        // A selected game may not start playback until the Android consent UI is dismissed.
        long audioStartTimeout = targetUid >= 0 ? TARGET_AUDIO_START_US : FIRST_AUDIO_US;
        while (true) {
            if (control.stopped() && !inputEnded) {
                finishInput();
                deadline = nowUs() + DRAIN_US;
            }
            long now = nowUs();
            if (!inputEnded && screenshotReader == null && !screenshotRequested) handlePause(now);
            if (FeatureAvailability.SCREENSHOTS && !inputEnded) handleScreenshot(now);
            if (!inputEnded && !control.stopped() && screenshotReader == null && !screenshotRequested && !cuts.paused() && orientationFlipPending(now)) {
                handoff = true;
                finishInput();
                deadline = nowUs() + DRAIN_US;
            }
            if (!inputEnded && now >= nextSystemCheck) {
                nextSystemCheck = now + SYSTEM_CHECK_US;
                if (targetUid >= 0 && audio != null && PlaybackTarget.verifiedUid(app, requested.audioPackage) != targetUid) {
                    IOException lost = new IOException(AppLanguage.text(R.string.app_audio_invalid_target));
                    disableAudio(AppLanguage.text(R.string.engine_session_reason_continue_video, lost.getMessage()), lost);
                }
                String reason = !output.hasReserve(reserve) ? AppLanguage.text(R.string.engine_session_stop_storage)
                        : isTooHot(power) ? AppLanguage.text(R.string.engine_session_stop_heat) : null;
                if (reason != null) {
                    requestStop(reason);
                    main.post(() -> events.onStopping(this));
                    continue;
                }
            }
            if (!inputEnded && awaitingFirstVideo && now >= nextInitialSyncUs) {
                requestSyncFrame();
                nextInitialSyncUs = now + SYNC_RETRY_US;
            }
            if (!inputEnded && !tracks.hasVideo() && now - originUs > FIRST_VIDEO_US) {
                throw new IOException(AppLanguage.text(R.string.engine_session_no_video));
            }
            if (!inputEnded && !cuts.paused() && !checkedAudioStartup && cuts.duration(timeline.sinceStart(now)) > audioStartTimeout) {
                checkedAudioStartup = true;
                if (!tracks.hasAudio()) {
                    disableAudio(AppLanguage.text(R.string.engine_session_audio_start_timeout_silent),
                            new IOException(AppLanguage.text(R.string.engine_session_audio_start_timeout)));
                }
            }
            // Playback capture may legitimately be silent for a while (loading, audio
            // rerouting, or a game changing its voice path). PcmInput now publishes
            // real-time silence for those gaps, so do not permanently disable a playback
            // audio track just because no encoded packet arrived for a few seconds.
            // A continuously running microphone is the only source that still has to
            // deliver PCM promptly.
            if (!inputEnded && !cuts.paused() && audio != null
                    && requested.audioSource == RecordingConfig.AUDIO_MIC
                    && now - lastAudioOutputWallUs > FIRST_VIDEO_US && tracks.hasAudio()) {
                disableAudio(AppLanguage.text(R.string.engine_session_audio_lost_silent),
                        new IOException(AppLanguage.text(R.string.engine_session_audio_lost_selected)));
            }
            if (inputEnded && (videoEos && (audio == null || audioEos) || now >= deadline)) {
                if (!videoEos || (audio != null && !audioEos)) addWarning(AppLanguage.text(R.string.engine_session_drain_timeout));
                return;
            }
            boolean progress = false;
            if (audio != null) {
                try {
                    String notice = audio.checkSources();
                    if (!notice.isEmpty()) {
                        activeAudioSource = audio.activeSource();
                        detail = describe();
                        addWarning(notice);
                        if (recordingReported && !control.stopped() && !cuts.paused()) postRecording();
                    }
                    for (int i = 0; i < 4 && audio.pump(cuts); i++) progress = true;
                } catch (IOException | RuntimeException error) {
                    String what = error instanceof IOException ? error.getMessage() : AppLanguage.text(R.string.engine_session_audio_lost);
                    disableAudio(AppLanguage.text(R.string.engine_session_reason_continue_video, what), error);
                }
                if (audio != null && !audioEos) {
                    try {
                        progress = drain(audio.codec, audioInfo, true, 0) || progress;
                    } catch (MediaCodec.CodecException error) {
                        disableAudio(AppLanguage.text(R.string.engine_session_audio_encoder_lost), error);
                    }
                }
            }
            if (!videoEos) {
                try {
                    progress = drain(video.codec, videoInfo, false, audio == null && !inputEnded ? 12_000 : 0) || progress;
                } catch (MediaCodec.CodecException codecFailure) {
                    throw new IOException(AppLanguage.text(R.string.engine_session_video_encoder_lost), codecFailure);
                }
            }
            if (!inputEnded && videoEos) throw new IOException(AppLanguage.text(R.string.engine_session_video_encoder_ended));
            if (!inputEnded && audioEos && audio != null) {
                disableAudio(AppLanguage.text(R.string.engine_session_audio_source_ended),
                        new IOException(AppLanguage.text(R.string.engine_session_audio_encoder_ended)));
            }
            if (!inputEnded && tracks.hasVideo() && !recordingReported) {
                recordingReported = true;
                postRecording();
            }
            if (!progress && (inputEnded || audio != null)) LockSupport.parkNanos(4_000_000L);
        }
    }

    private boolean drain(MediaCodec codec, MediaCodec.BufferInfo info, boolean isAudio, long waitUs) throws IOException {
        boolean handled = false;
        for (int i = 0; i < 12; i++) {
            int index = codec.dequeueOutputBuffer(info, i == 0 ? waitUs : 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break;
            handled = true;
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat format = codec.getOutputFormat();
                tracks.format(isAudio, format);
                continue;
            }
            if (index < 0) continue;
            try {
                if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    ByteBuffer data = codec.getOutputBuffer(index);
                    if (data == null || info.offset < 0 || info.size > data.capacity() - info.offset) {
                        throw new IOException(AppLanguage.text(R.string.engine_session_bad_sample));
                    }
                    long now = nowUs();
                    long rawPts = isAudio ? Math.max(0, info.presentationTimeUs) : timeline.video(info.presentationTimeUs, now);
                    if (!isAudio && awaitingFirstVideo && (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) awaitingFirstVideo = false;
                    if (isAudio) lastAudioOutputWallUs = now;
                    if (!isAudio && !inputEnded && resumeRawUs >= 0 && rawPts >= resumeRawUs
                            && (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                        // A retained inter frame cannot reference frames omitted during the pause.
                        cuts.resume(rawPts);
                        resumeRawUs = -1L;
                        startedAtMs = Math.max(1L, SystemClock.elapsedRealtime() - (baseElapsedMs + cuts.duration(timeline.sinceStart(now)) / 1000L));
                        lastAudioOutputWallUs = now; // Allow audio output a fresh watchdog window after a pause.
                        final long adjustedStart = startedAtMs;
                        final String resumeDetail = recordingDetail();
                        main.post(() -> events.onResumed(this, resumeDetail, adjustedStart));
                    }
                    long pts = cuts.sample(rawPts, rawPts + (isAudio ? audioFrameUs : 1L));
                    if (pts >= 0) {
                        if (!isAudio && !tracks.hasAudio() && tracks.expectsAudio() && !tracks.hasRoomForVideo(info.size)) {
                            disableAudio(AppLanguage.text(R.string.engine_session_audio_not_ready_silent),
                                    new IOException(AppLanguage.text(R.string.engine_session_audio_buffer_limit)));
                        }
                        tracks.sample(isAudio, data, info, pts);
                    }
                }
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                if (isAudio) audioEos = true; else videoEos = true;
                break;
            }
        }
        return handled;
    }

    private void disableAudio(String notice, Exception error) throws IOException {
        if (!requested.adaptive) {
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException(AppLanguage.text(R.string.engine_session_audio_unusable), error);
        }
        Log.w(TAG, notice, error);
        if (audio != null) { rememberTargetSignal(); audio.close(); audio = null; }
        tracks.omitAudioBeforeStart(); // after muxer start, preserve the existing prefix of the audio track
        audioOmitted = !tracks.hasAudioTrack();
        detail = describe();
        addWarning(notice);
        if (recordingReported && !control.stopped() && !cuts.paused()) postRecording();
    }

    private boolean orientationFlipPending(long now) {
        if (now < handoffGuardUntilUs) return false;
        long packed = capture.contentSize();
        if (packed == 0L) return false;
        int cw = (int) (packed >>> 32), ch = (int) packed;
        return orientationChange.changed(video.config.width, video.config.height, cw, ch, now);
    }

    /** Temporarily route the existing virtual display, never request another projection. */
    private void handleScreenshot(long now) {
        if (!screenshotRequested) return;
        if (!ScreenshotCoordinator.busy()) { restoreScreenshotSurface(); return; }
        try {
            if (screenshotReader == null) {
                screenshotReader = ImageReader.newInstance(video.config.width, video.config.height,
                        PixelFormat.RGBA_8888, 2);
                capture.setSurface(screenshotReader.getSurface());
                screenshotDeadline = now + 1_500_000L;
                return;
            }
            Image image = screenshotReader.acquireLatestImage();
            if (image != null) {
                Bitmap bitmap;
                try { bitmap = FrameImage.fromImage(image); }
                finally { image.close(); }
                restoreScreenshotSurface();
                new Thread(() -> {
                    try { ScreenshotCoordinator.finish(app, ScreenshotOutput.save(app, bitmap)); }
                    catch (Exception | OutOfMemoryError error) {
                        Log.w(TAG, "Screenshot save failed", error);
                        ScreenshotCoordinator.finish(app, R.string.screenshot_failed);
                    } finally { bitmap.recycle(); }
                }, "FrameLoop-save-screenshot").start();
            } else if (now >= screenshotDeadline) {
                restoreScreenshotSurface();
                ScreenshotCoordinator.finish(app, R.string.screenshot_failed);
            }
        } catch (Exception | OutOfMemoryError error) {
            Log.w(TAG, "Screenshot capture failed", error);
            restoreScreenshotSurface();
            ScreenshotCoordinator.finish(app, R.string.screenshot_failed);
        }
    }

    private void restoreScreenshotSurface() {
        boolean hadRequest = screenshotRequested;
        if (screenshotReader != null) {
            try {
                capture.setSurface(cuts.paused() && resumeRawUs < 0 ? null : video.surface);
                if (!cuts.paused()) requestSyncFrame();
            } catch (RuntimeException error) { Log.w(TAG, "Screenshot surface restoration failed", error); }
            try { screenshotReader.close(); } catch (RuntimeException ignored) {}
            screenshotReader = null;
        }
        if (hadRequest) screenshotRequested = false;
    }

    private void handlePause(long now) {
        RecordingControl.Pause change = control.takePause();
        if (change != null) {
            long raw = timeline.sinceStart(change.atUs);
            if (change.pause && !cuts.paused()) {
                cuts.pause(raw);
                detachVideo();
                reportPaused(raw, false);
            } else if (!change.pause && cuts.paused() && resumeRawUs < 0) {
                resumeRawUs = raw;
                resumeDeadlineUs = now + RESUME_TIMEOUT_US;
                nextSyncUs = now;
                try {
                    if (surfaceDetached) {
                        capture.setSurface(video.surface);
                        surfaceDetached = false;
                    }
                } catch (RuntimeException unavailable) {
                    Log.w(TAG, "Could not reattach recording surface", unavailable);
                    resumeRawUs = -1L;
                    reportPaused(raw, true);
                }
            }
        }
        if (resumeRawUs < 0) return;
        if (now >= resumeDeadlineUs) {
            resumeRawUs = -1L;
            detachVideo();
            reportPaused(timeline.sinceStart(now), true);
        } else if (now >= nextSyncUs) {
            nextSyncUs = now + SYNC_RETRY_US;
            requestSyncFrame();
        }
    }

    private void requestSyncFrame() {
        try {
            Bundle request = new Bundle();
            request.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            video.codec.setParameters(request);
        } catch (RuntimeException unsupported) {
            Log.d(TAG, "Encoder did not accept keyframe request", unsupported);
        }
    }

    private void detachVideo() {
        if (surfaceDetached) return;
        try {
            capture.setSurface(null);
            surfaceDetached = true;
        } catch (RuntimeException unsupported) {
            // Vendor may refuse dynamic attachment. Dropping samples still implements the pause.
            Log.d(TAG, "Could not detach recording surface", unsupported);
        }
    }

    private void reportPaused(long rawUs, boolean retry) {
        long elapsed = baseElapsedMs + cuts.duration(rawUs) / 1000L;
        main.post(() -> events.onPaused(this, elapsed, retry));
    }

    private String recordingDetail() { return detail + (warning.isEmpty() ? "" : "\n" + warning); }

    private void postRecording() {
        final String current = recordingDetail();
        final long start = startedAtMs;
        main.post(() -> events.onRecording(this, current, start));
    }

    private void finishInput() {
        if (inputEnded) return;
        inputEnded = true;
        if (screenshotRequested) {
            restoreScreenshotSurface();
            ScreenshotCoordinator.finish(app, R.string.screenshot_failed);
        }
        RecordingControl.Stop request = control.stop();
        long rawStopUs = timeline == null ? 0 : timeline.sinceStart(request == null ? nowUs() : request.atUs);
        RecordingControl.Pause pendingPause = control.pendingPause();
        if (timeline != null && request != null && pendingPause != null && pendingPause.pause && pendingPause.atUs <= request.atUs) {
            cuts.pause(timeline.sinceStart(pendingPause.atUs));
        }
        stopUs = cuts.duration(rawStopUs);
        if (audio != null) audio.end(rawStopUs);
        if (handoff) {
            try { capture.setSurface(null); } catch (RuntimeException e) { Log.w(TAG, "Detach segment surface", e); }
        } else capture.close();
        if (video != null && !videoEos) {
            try { video.codec.signalEndOfInputStream(); } catch (RuntimeException e) { Log.w(TAG, "Surface EOS signal", e); }
        }
        grant = null;
    }

    private void rememberTargetSignal() {
        if (targetUid >= 0 && audio != null && audio.hadSignal()) heardTargetAudio = true;
    }

    private void closeMedia() {
        if (video != null) video.close();
        if (audio != null) { rememberTargetSignal(); audio.close(); }
        if (tracks != null) tracks.close();
    }

    private void addWarning(String note) {
        warning = warning.isEmpty() ? note : AppLanguage.text(R.string.engine_session_warning_list, warning, note);
    }

    private static boolean isTooHot(PowerManager power) {
        try { return power != null && power.getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_CRITICAL; }
        catch (RuntimeException vendor) { return false; }
    }

    private static long nowUs() { return System.nanoTime() / 1_000L; }

    private static String friendlyError(Exception error) {
        if (error instanceof SecurityException) return AppLanguage.text(R.string.engine_session_permission_expired);
        if (error instanceof IOException && error.getMessage() != null) return error.getMessage();
        if (error instanceof MediaCodec.CodecException) return AppLanguage.text(R.string.engine_session_codec_error);
        return AppLanguage.text(R.string.engine_session_generic_error);
    }
}
