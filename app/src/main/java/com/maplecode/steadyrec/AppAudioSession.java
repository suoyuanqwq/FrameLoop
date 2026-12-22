package com.maplecode.steadyrec;

import android.content.Context;
import android.content.Intent;
import android.media.MediaCodec;
import android.media.MediaMuxer;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/** An audio-only projection, filtered to one UID before audio reaches the AAC encoder. */
final class AppAudioSession implements Runnable {
    interface Events {
        void onRecording(AppAudioSession session, long startedAtMs);
        void onStopping(AppAudioSession session);
        void onFinished(AppAudioSession session, String message, Uri uri, boolean error);
    }

    private static final String TAG = "FrameLoopAppAudio";
    private static final long SECOND_US = 1_000_000L;
    private static final long DRAIN_US = 2 * SECOND_US;
    private final Context context;
    private final Handler main;
    private final Events events;
    private final int resultCode, uid;
    private final String target;
    private Intent grant;
    private final Thread worker = new Thread(this, "FrameLoop-AppAudio");
    private final AtomicReference<Stop> stop = new AtomicReference<>();
    private final PauseTimeline timeline = new PauseTimeline();
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private MediaProjection projection;
    private AppAudioOutput output;
    private AudioTap audio;
    private MediaMuxer muxer;
    private int track = -1;
    private long lastPts = -1;
    private boolean muxerStarted, encodedEos;

    private static final class Stop {
        final int reason;
        final long timeUs = AudioTap.nowUs();
        Stop(int reason) { this.reason = reason; }
    }

    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override public void onStop() { requestStop(R.string.engine_session_share_ended); }
    };

    AppAudioSession(Context context, Handler main, Events events, int resultCode, Intent grant, String target, int uid) {
        this.context = context;
        this.main = main;
        this.events = events;
        this.resultCode = resultCode;
        this.grant = grant;
        this.target = target;
        this.uid = uid;
    }

    void start() { worker.start(); }

    void requestStop(int reason) {
        if (stop.compareAndSet(null, new Stop(reason))) {
            main.post(() -> events.onStopping(this));
            LockSupport.unpark(worker);
        }
    }

    @Override public void run() {
        Exception failure = null;
        boolean valid = false;
        boolean heard = false;
        AppAudioOutput.Saved saved = null;
        try {
            prepare();
            capture();
        } catch (IOException | RuntimeException error) {
            failure = error;
            Log.w(TAG, "Audio recording interrupted", error);
        } finally {
            requestStop(0);
            heard = audio != null && audio.hadSignal();
            try {
                if (muxerStarted && lastPts >= 0) {
                    muxer.stop();
                    valid = true;
                }
            } catch (RuntimeException error) {
                if (failure == null) failure = error;
                Log.w(TAG, "Unable to finish M4A", error);
            } finally {
                release();
            }
            if (output != null) {
                try {
                    if (valid) saved = output.publish();
                    else output.discard();
                } catch (IOException | RuntimeException error) {
                    failure = error;
                    Log.w(TAG, "Unable to publish M4A", error);
                }
            }
        }
        final Uri uri = saved == null ? null : saved.uri;
        final String message = completion(saved, failure, heard);
        final boolean error = saved == null || failure != null || saved.recovery;
        main.post(() -> events.onFinished(this, message, uri, error));
    }

    private void prepare() throws IOException {
        if (stop.get() != null) return;
        MediaProjectionManager manager = context.getSystemService(MediaProjectionManager.class);
        if (manager == null) throw error(R.string.capture_unavailable);
        projection = manager.getMediaProjection(resultCode, grant);
        grant = null;
        if (projection == null) throw error(R.string.service_consent_missing);
        projection.registerCallback(projectionCallback, main);
        if (stop.get() != null) return;
        checkTarget();
        output = AppAudioOutput.create(context);
        muxer = output.openMuxer();
        if (stop.get() != null) return;
        audio = AudioTap.openForApp(projection, uid, () -> stop.get() != null);
        if (stop.get() == null) {
            long startedAt = SystemClock.elapsedRealtime();
            main.post(() -> events.onRecording(this, startedAt));
        }
    }

    private void capture() throws IOException {
        if (audio == null) return;
        long nextCheck = AudioTap.nowUs() + SECOND_US;
        long drainDeadline = 0;
        while (!encodedEos) {
            long now = AudioTap.nowUs();
            Stop requested = stop.get();
            if (requested != null && drainDeadline == 0) {
                audio.end(Math.max(0, requested.timeUs - audio.originUs));
                drainDeadline = now + DRAIN_US;
            }
            if (drainDeadline != 0 && now >= drainDeadline) throw error(R.string.app_audio_encoder_timeout);
            if (requested == null && now >= nextCheck) {
                checkTarget();
                if (!output.hasReserve()) requestStop(R.string.engine_session_stop_storage);
                nextCheck = now + SECOND_US;
            }
            if (requested == null) audio.checkSources();
            boolean progress = false;
            for (int i = 0; i < 8 && audio.pump(timeline); i++) progress = true;
            if (!drain() && !progress) LockSupport.parkNanos(this, 3_000_000L);
        }
        if (stop.get() == null) throw error(R.string.app_audio_input_failed);
    }

    private boolean drain() throws IOException {
        boolean progress = false;
        for (int i = 0; i < 16; i++) {
            int index = audio.codec.dequeueOutputBuffer(info, 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break;
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxerStarted) throw error(R.string.app_audio_bad_sample);
                track = muxer.addTrack(audio.codec.getOutputFormat());
                muxer.start();
                muxerStarted = true;
                progress = true;
                continue;
            }
            if (index < 0) continue;
            progress = true;
            int flags = info.flags;
            try {
                if (info.size > 0 && (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    ByteBuffer sample = audio.codec.getOutputBuffer(index);
                    if (!muxerStarted || sample == null || info.offset < 0 || info.size > sample.capacity() - info.offset) {
                        throw error(R.string.app_audio_bad_sample);
                    }
                    info.presentationTimeUs = Math.max(lastPts + 1, info.presentationTimeUs);
                    info.flags = flags & ~MediaCodec.BUFFER_FLAG_END_OF_STREAM;
                    muxer.writeSampleData(track, sample, info);
                    lastPts = info.presentationTimeUs;
                }
            } finally {
                audio.codec.releaseOutputBuffer(index, false);
            }
            if ((flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                encodedEos = true;
                break;
            }
        }
        return progress;
    }

    private void checkTarget() throws IOException {
        if (PlaybackTarget.verifiedUid(context, target) != uid) throw error(R.string.app_audio_invalid_target);
    }

    private void release() {
        grant = null;
        if (audio != null) audio.close();
        if (muxer != null) {
            try { muxer.release(); }
            catch (RuntimeException error) { Log.w(TAG, "Muxer release failed", error); }
        }
        if (projection != null) {
            try { projection.unregisterCallback(projectionCallback); }
            catch (RuntimeException error) { Log.w(TAG, "Callback removal failed", error); }
            try { projection.stop(); }
            catch (RuntimeException error) { Log.w(TAG, "Projection release failed", error); }
        }
    }

    private String completion(AppAudioOutput.Saved saved, Exception failure, boolean heard) {
        if (failure != null) {
            String text = failure instanceof IOException && failure.getMessage() != null ? failure.getMessage()
                    : AppLanguage.text(failure instanceof SecurityException ? R.string.app_audio_permission_denied : R.string.app_audio_capture_failed);
            return saved == null ? text : AppLanguage.text(saved.recovery ? R.string.app_audio_recovered_partial
                    : R.string.app_audio_partial, text);
        }
        if (saved == null) return AppLanguage.text(R.string.app_audio_no_samples);
        String text = AppLanguage.text(saved.recovery ? R.string.app_audio_recovered : R.string.app_audio_saved);
        int reason = stop.get().reason;
        if (reason != 0) text = AppLanguage.text(R.string.app_audio_result_detail, text, AppLanguage.text(reason));
        if (!heard) text = AppLanguage.text(R.string.app_audio_result_detail, text, AppLanguage.text(R.string.app_audio_no_signal));
        return text;
    }

    private static IOException error(int id) { return new IOException(AppLanguage.text(id)); }
}
