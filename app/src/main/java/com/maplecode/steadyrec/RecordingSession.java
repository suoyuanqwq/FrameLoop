package com.maplecode.steadyrec;

import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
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

    private static final class PauseRequest {
        final boolean pause;
        final long atUs;
        PauseRequest(boolean pause, long atUs) { this.pause = pause; this.atUs = atUs; }
    }

    interface Events {
        void onRecording(RecordingSession owner, String detail, long startedAtMs);
        void onPaused(RecordingSession owner, long elapsedMs, boolean retry);
        void onResumed(RecordingSession owner, String detail, long startedAtMs);
        void onStopping(RecordingSession owner);
        void onHandoff(RecordingSession owner, RecordingConfig next, MediaProjection projection,
                       VirtualDisplay display, long elapsedMs);
        void onFinished(RecordingSession owner, String message, String detail, Uri uri, boolean error);
    }

    private static final class Stop {
        final String reason;
        final long atUs;
        Stop(String reason, long atUs) { this.reason = reason; this.atUs = atUs; }
    }

    private final Context app;
    private final Handler main;
    private final Events events;
    private final RecordingConfig requested;
    private final MediaProjection inheritedProjection;
    private final VirtualDisplay inheritedDisplay;
    private final long baseElapsedMs;
    private final int resultCode;
    private final boolean displayRequested;
    private final long launchedUs = nowUs();
    private Intent grant;
    private final Thread thread;
    private final MediaCodec.BufferInfo videoInfo = new MediaCodec.BufferInfo(), audioInfo = new MediaCodec.BufferInfo();
    private volatile Stop stop;
    private volatile PauseRequest pauseRequest;
    private final PauseTimeline cuts = new PauseTimeline();
    private long resumeRawUs = -1L, resumeDeadlineUs, nextSyncUs;
    private boolean surfaceDetached;
    private volatile long capturedSize;
    private volatile boolean captureHidden;
    private boolean handoff;
    private long handoffGuardUntilUs;
    private int density;
    // Worker-only state, except onStop() which sends an idempotent request.
    private MediaProjection projection;
    private VirtualDisplay display;
    private VideoEncoder video;
    private AudioTap audio;
    private RecordingOutput output;
    private MuxedTracks tracks;
    private CaptureTimeline timeline;
    private long originUs, startedAtMs, stopUs, lastAudioOutputWallUs;
    private long audioFrameUs = 21_333L;
    private int activeAudioSource;
    private int targetUid = -1;
    private boolean heardTargetAudio;
    private boolean targetAudioOpened;
    private String detail = "", warning = "";
    private boolean callbackRegistered, audioOmitted, inputEnded, videoEos, audioEos, recordingReported;

    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override public void onCapturedContentResize(int width, int height) {
            if (width > 0 && height > 0) capturedSize = ((long) width << 32) | (height & 0xffffffffL);
        }
        @Override public void onCapturedContentVisibilityChanged(boolean visible) { captureHidden = !visible; }
        @Override public void onStop() {
            requestStop(AppLanguage.text(R.string.engine_session_share_ended));
            events.onStopping(RecordingSession.this);
        }
        // Keep output size fixed: a running MP4 video track cannot change dimensions.
    };

    RecordingSession(Context app, Handler main, Events events, RecordingConfig requested, int resultCode, Intent grant, boolean displayRequested) {
        this.app = app;
        this.main = main;
        this.events = events;
        this.requested = requested;
        activeAudioSource = requested.audioSource;
        this.resultCode = resultCode;
        this.displayRequested = displayRequested;
        this.grant = grant;
        inheritedProjection = null;
        inheritedDisplay = null;
        baseElapsedMs = 0L;
        thread = new Thread(this, "SteadyRecorder");
    }

    /** Continue in a new MP4 segment after the selected app's orientation changed. */
    RecordingSession(Context app, Handler main, Events events, RecordingConfig requested,
                     MediaProjection projection, VirtualDisplay display, long elapsedMs) {
        this.app = app;
        this.main = main;
        this.events = events;
        this.requested = requested;
        this.activeAudioSource = requested.audioSource;
        this.inheritedProjection = projection;
        this.inheritedDisplay = display;
        this.baseElapsedMs = elapsedMs;
        this.resultCode = 0;
        this.displayRequested = false;
        this.grant = null;
        thread = new Thread(this, "SteadyRecorder");
    }

    void start() { thread.start(); }

    synchronized void requestStop(String reason) {
        if (stop == null) {
            stop = new Stop(reason, nowUs());
            if (reason != null) Log.i(TAG, "Stop requested: " + reason + "; elapsedMs=" + (stop.atUs - launchedUs) / 1000L);
        }
        LockSupport.unpark(thread);
    }

    void requestPause(boolean pause) {
        pauseRequest = new PauseRequest(pause, nowUs());
        LockSupport.unpark(thread);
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
            if (handoff && stop == null) {
                // Orientation rollover is internal; the session stays RECORDING and
                // the service replaces us with the continuation segment.
            } else {
                if (stop == null) requestStop(failure == null ? null : AppLanguage.text(R.string.engine_session_engine_failure));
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
        if (handoff && failure == null && saved != null && stop == null) {
            final RecordingConfig next = video.config.withSwappedDimensions();
            final long elapsed = baseElapsedMs + stopUs / 1000L;
            final MediaProjection keptProjection = projection;
            final VirtualDisplay keptDisplay = display;
            Log.i(TAG, "Orientation changed; continuing in a new MP4 segment");
            main.post(() -> events.onHandoff(this, next, keptProjection, keptDisplay, elapsed));
            return;
        }
        if (handoff) releaseKeptCapture();
        boolean error = failure != null || saved == null;
        String message;
        if (error) {
            String why = friendlyError(failure);
            message = saved == null ? why : AppLanguage.text(R.string.engine_session_partial_saved, why);
        } else {
            String reason = stop.reason;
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
        long size = capturedSize;
        String scope = AppLanguage.text(displayRequested ? R.string.engine_session_scope_display
                : R.string.engine_session_scope_app);
        String content = size == 0 ? "" : AppLanguage.text(R.string.engine_session_diagnostics_size, size >>> 32, (int) size);
        String visibility = captureHidden ? AppLanguage.text(R.string.engine_session_diagnostics_hidden) : "";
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
        if (inheritedProjection != null) {
            projection = inheritedProjection;
            display = inheritedDisplay;
        } else {
            MediaProjectionManager manager = app.getSystemService(MediaProjectionManager.class);
            if (manager == null) throw new IOException(AppLanguage.text(R.string.engine_session_projection_unavailable));
            Intent approval = grant;
            grant = null;
            projection = manager.getMediaProjection(resultCode, approval);
            if (projection == null) throw new IOException(AppLanguage.text(R.string.engine_session_projection_expired));
        }
        projection.registerCallback(callback, main);
        callbackRegistered = true;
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
        if (!displayRequested) {
            orientationHint = PlaybackTarget.orientationHint(app, requested.audioPackage);
            if (OrientationPolicy.shouldSwapForHint(startConfig.width, startConfig.height, orientationHint)) {
                startConfig = startConfig.withSwappedDimensions();
            }
        }
        video = VideoEncoder.open(startConfig, () -> stop != null);
        detail = describe();
        if (!video.fpsLimitRequested) addWarning(AppLanguage.text(R.string.engine_session_encoder_fps_hint));
        if (video.config.width != startConfig.width || video.config.height != startConfig.height || video.config.fps != startConfig.fps
                || video.config.bitrate != startConfig.bitrate || video.config.rateMode != startConfig.rateMode
                || !video.config.mime.equals(startConfig.mime)) addWarning(AppLanguage.text(R.string.engine_session_encoder_adjusted));
        checkStarting();
        density = Math.max(1, app.getResources().getConfiguration().densityDpi);
        if (inheritedDisplay != null) {
            // Reuse the single VirtualDisplay allowed by this MediaProjection token.
            try {
                display.resize(video.config.width, video.config.height, density);
                display.setSurface(video.surface);
            } catch (RuntimeException rejected) {
                throw new IOException(AppLanguage.text(R.string.engine_session_no_display), rejected);
            }
            capturedSize = ((long) video.config.width << 32) | (video.config.height & 0xffffffffL);
            handoffGuardUntilUs = nowUs() + 600_000L;
        } else {
            display = projection.createVirtualDisplay("SteadyRec", video.config.width, video.config.height, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, video.surface, null, null);
            if (display == null) throw new IOException(AppLanguage.text(R.string.engine_session_no_display));
            if (!displayRequested) settleInitialOrientation(orientationHint);
        }
        checkStarting();
        detail = describe();
        output = RecordingOutput.create(app, video.config.bitrate);
        boolean wantsAudio = requested.audioSource != RecordingConfig.AUDIO_NONE;
        tracks = new MuxedTracks(output.openMuxer(), wantsAudio);
        checkStarting();
        if (wantsAudio) {
            try {
                // Both sources use the same permission token. Never fall back to device-wide audio.
                audio = targetUid >= 0 ? AudioTap.openForApp(projection, targetUid, () -> stop != null)
                        : AudioTap.open(projection, requested.audioSource, requested.adaptive, () -> stop != null);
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
            long packed = capturedSize;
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
        VideoEncoder old = video;
        VideoEncoder next = VideoEncoder.open(old.config.withSwappedDimensions(), () -> stop != null);
        if (display == null) { next.close(); throw new IOException(AppLanguage.text(R.string.engine_session_no_display)); }
        try {
            display.setSurface(null);
            display.resize(next.config.width, next.config.height, density);
            display.setSurface(next.surface);
        } catch (RuntimeException rejected) {
            next.close();
            throw new IOException(AppLanguage.text(R.string.engine_session_no_display), rejected);
        }
        video = next;
        old.close();
        detail = describe();
    }

    private void dropProbeOutput() {
        if (video == null) return;
        for (int i = 0; i < 16; i++) {
            int index;
            try { index = video.codec.dequeueOutputBuffer(videoInfo, 0); }
            catch (RuntimeException ignored) { return; }
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            if (index >= 0) video.codec.releaseOutputBuffer(index, false);
        }
    }

    private void releaseKeptCapture() {
        if (display != null) {
            try { display.release(); } catch (RuntimeException e) { Log.w(TAG, "Kept display release", e); }
            display = null;
        }
        if (projection != null) {
            try { projection.stop(); } catch (RuntimeException e) { Log.w(TAG, "Kept projection stop", e); }
            projection = null;
        }
    }

    private void checkStarting() throws IOException {
        Stop request = stop;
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
            if (stop != null && !inputEnded) {
                finishInput();
                deadline = nowUs() + DRAIN_US;
            }
            long now = nowUs();
            if (!inputEnded) handlePause(now);
            if (!inputEnded && stop == null && !cuts.paused() && orientationFlipPending(now)) {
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
                        if (recordingReported && stop == null && !cuts.paused()) postRecording();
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
        if (recordingReported && stop == null && !cuts.paused()) postRecording();
    }

    private boolean orientationFlipPending(long now) {
        if (now < handoffGuardUntilUs) return false;
        long packed = capturedSize;
        if (packed == 0L) return false;
        int cw = (int) (packed >>> 32), ch = (int) packed;
        return OrientationPolicy.differs(video.config.width, video.config.height, cw, ch);
    }

    private void handlePause(long now) {
        PauseRequest change = pauseRequest;
        if (change != null) {
            pauseRequest = null; // only one UI transition can be outstanding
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
                        display.setSurface(video.surface);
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
            try {
                Bundle request = new Bundle();
                request.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                video.codec.setParameters(request);
            } catch (RuntimeException unsupported) {
                // Periodic encoder keyframes can still resume the recording.
                Log.d(TAG, "Encoder did not accept manual keyframe request", unsupported);
            }
        }
    }

    private void detachVideo() {
        if (surfaceDetached) return;
        try {
            display.setSurface(null);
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
        Stop request = stop;
        long rawStopUs = timeline == null ? 0 : timeline.sinceStart(request == null ? nowUs() : request.atUs);
        PauseRequest pendingPause = pauseRequest;
        if (timeline != null && request != null && pendingPause != null && pendingPause.pause && pendingPause.atUs <= request.atUs) {
            cuts.pause(timeline.sinceStart(pendingPause.atUs));
        }
        stopUs = cuts.duration(rawStopUs);
        if (audio != null) audio.end(rawStopUs);
        if (handoff) {
            // Keep the single authorized projection and virtual display alive so the
            // next segment can continue without asking the user for permission again.
            if (display != null) {
                try { display.setSurface(null); } catch (RuntimeException e) { Log.w(TAG, "Detach segment surface", e); }
            }
            if (projection != null && callbackRegistered) {
                try { projection.unregisterCallback(callback); } catch (RuntimeException e) { Log.w(TAG, "Unregister handoff callback", e); }
                callbackRegistered = false;
            }
        } else {
            if (display != null) {
                try { display.release(); } catch (RuntimeException e) { Log.w(TAG, "VirtualDisplay release", e); }
                display = null;
            }
            if (projection != null) {
                if (callbackRegistered) {
                    try { projection.unregisterCallback(callback); } catch (RuntimeException e) { Log.w(TAG, "Unregister callback", e); }
                }
                try { projection.stop(); } catch (RuntimeException e) { Log.w(TAG, "Projection release", e); }
                projection = null;
            }
        }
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
