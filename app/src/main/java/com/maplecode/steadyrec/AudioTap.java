package com.maplecode.steadyrec;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.util.Log;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.function.BooleanSupplier;

/** PCM producers never touch the codec; mixing and the sole AAC encoder stay on the muxer worker. */
final class AudioTap implements AutoCloseable {
    private static final String TAG = "SteadyAudio";
    private static final int AAC_SAMPLES = 1024;
    private static final long READER_STOP_GRACE_US = 120_000L;
    private static final int[] RATES = {48_000, 44_100};
    final MediaCodec codec;
    final long originUs;
    private final PcmInput playback, microphone;
    private final int sampleRate, channels;
    private final PcmMixer mixer;
    private final boolean adaptive;
    private final String startupNotice;
    private int activeSource, heldInput = -1;
    private long nextFrame, endPtsUs, stopUs, readerStopDeadlineUs;
    private boolean ending, eosQueued, closed;
    private boolean monitorSignal, hadSignal;

    private AudioTap(PcmInput playback, PcmInput microphone, MediaCodec codec, int sampleRate, int channels,
                     int source, boolean adaptive, long originUs, String notice) {
        this.playback = playback;
        this.microphone = microphone;
        this.codec = codec;
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.adaptive = adaptive;
        this.originUs = originUs;
        activeSource = source;
        startupNotice = notice;
        mixer = source == RecordingConfig.AUDIO_MIXED
                ? new PcmMixer(sampleRate, channels, playback.pcm, playback.channels, microphone.pcm) : null;
    }

    private static final class InputException extends IOException {
        final boolean microphone;
        InputException(boolean microphone, Exception cause) {
            super(AppLanguage.text(microphone ? R.string.engine_audio_mic_start_failed
                    : R.string.engine_audio_playback_start_failed), cause);
            this.microphone = microphone;
        }
    }

    static AudioTap open(MediaProjection projection, int source, boolean adaptive, BooleanSupplier cancelled) throws IOException {
        int[] counts = source == RecordingConfig.AUDIO_MIC ? new int[]{1} : new int[]{2, 1};
        IOException last = null;
        for (int count : counts) for (int rate : RATES) {
            if (cancelled.getAsBoolean()) throw new IOException(AppLanguage.text(R.string.engine_recording_cancelled));
            try {
                return openProfile(projection, source, adaptive, rate, count,
                        source == RecordingConfig.AUDIO_MIXED && count == 1
                                ? AppLanguage.text(R.string.engine_audio_mono_mix) : "");
            } catch (IOException error) {
                Log.w(TAG, logSource(source) + " rejected " + rate + " Hz, " + count + " channel(s)", error);
                last = error;
            }
        }
        if (source == RecordingConfig.AUDIO_MIXED) {
            String reason = last instanceof InputException ? last.getMessage() : AppLanguage.text(R.string.engine_audio_aac_unsupported);
            if (adaptive) {
                int first = last instanceof InputException && !((InputException) last).microphone
                        ? RecordingConfig.AUDIO_MIC : RecordingConfig.AUDIO_PLAYBACK;
                int second = first == RecordingConfig.AUDIO_MIC ? RecordingConfig.AUDIO_PLAYBACK : RecordingConfig.AUDIO_MIC;
                for (int fallback : new int[]{first, second}) {
                    String notice = AppLanguage.text(R.string.engine_audio_both_fallback,
                            reason, RecordingConfig.audioName(fallback));
                    int[] fallbackCounts = fallback == RecordingConfig.AUDIO_MIC ? new int[]{1} : new int[]{2, 1};
                    for (int count : fallbackCounts) for (int rate : RATES) {
                        if (cancelled.getAsBoolean()) throw new IOException(AppLanguage.text(R.string.engine_recording_cancelled));
                        try {
                            return openProfile(projection, fallback, true, rate, count, notice);
                        } catch (IOException error) {
                            Log.w(TAG, "Single-source fallback rejected: " + logSource(fallback) + " " + rate + " Hz, " + count + " channel(s)", error);
                            last = error;
                        }
                    }
                }
            }
            throw new IOException(AppLanguage.text(R.string.engine_audio_both_start_failed, reason), last);
        }
        throw new IOException(AppLanguage.text(R.string.engine_audio_single_start_failed,
                RecordingConfig.audioName(source)), last);
    }

    static AudioTap openForApp(MediaProjection projection, int uid, BooleanSupplier cancelled) throws IOException {
        if (uid < 0) throw new IllegalArgumentException("Invalid target UID");
        IOException last = null;
        for (int channels : new int[]{2, 1}) for (int rate : RATES) {
            if (cancelled.getAsBoolean()) throw new IOException(AppLanguage.text(R.string.engine_recording_cancelled));
            try {
                AudioTap tap = openProfile(projection, RecordingConfig.AUDIO_PLAYBACK, false, rate, channels, "", uid);
                tap.monitorSignal = true;
                return tap;
            } catch (IOException failed) {
                last = failed;
                Log.w(TAG, "Filtered playback rejected " + rate + " Hz, " + channels + " channel(s)", failed);
            }
        }
        throw new IOException(AppLanguage.text(R.string.app_audio_input_failed), last);
    }

    private static AudioTap openProfile(MediaProjection projection, int source, boolean adaptive,
                                        int rate, int channels, String notice) throws IOException {
        return openProfile(projection, source, adaptive, rate, channels, notice, null);
    }

    private static AudioTap openProfile(MediaProjection projection, int source, boolean adaptive,
                                        int rate, int channels, String notice, Integer targetUid) throws IOException {
        PcmInput play = null, mic = null;
        MediaCodec codec = null;
        boolean codecStarted = false, ok = false;
        try {
            boolean both = source == RecordingConfig.AUDIO_MIXED;
            if (targetUid != null) play = PcmInput.openForApp(projection, targetUid, rate, channels);
            else if (source != RecordingConfig.AUDIO_MIC) play = openInput(projection, false, rate, channels, both);
            if (source != RecordingConfig.AUDIO_PLAYBACK) mic = openInput(projection, true, rate, 1, both);
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            f.setInteger(MediaFormat.KEY_BIT_RATE, channels == 2 ? 160_000 : 96_000);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096);
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            codecStarted = true;
            long originUs = nowUs();
            if (play != null) startInput(play, false, originUs);
            if (mic != null) startInput(mic, true, originUs);
            AudioTap result = new AudioTap(play, mic, codec, rate, channels, source, adaptive, originUs, notice);
            if (!notice.isEmpty()) Log.w(TAG, notice);
            ok = true;
            return result;
        } catch (RuntimeException e) {
            throw new IOException(AppLanguage.text(R.string.engine_audio_aac_start), e);
        } finally {
            if (!ok) {
                if (play != null) play.end();
                if (mic != null) mic.end();
                if (play != null) play.close();
                if (mic != null) mic.close();
                if (codec != null) VideoEncoder.releaseCodec(codec, codecStarted);
            }
        }
    }

    private static PcmInput openInput(MediaProjection projection, boolean mic, int rate, int channels, boolean mixed) throws InputException {
        try { return PcmInput.open(projection, mic, rate, channels, mixed); }
        catch (IOException | RuntimeException e) { throw new InputException(mic, e); }
    }

    private static void startInput(PcmInput input, boolean mic, long originUs) throws InputException {
        try { input.start(originUs); }
        catch (IOException | RuntimeException e) { throw new InputException(mic, e); }
    }

    int activeSource() { return activeSource; }
    String startupNotice() { return startupNotice; }
    boolean hadSignal() { return hadSignal; }

    /** Returns a one-time downgrade notice; an unrecoverable or strict-mode failure is thrown. */
    String checkSources() throws IOException {
        IOException play = playback == null ? null : playback.failure;
        IOException mic = microphone == null ? null : microphone.failure;
        if (play == null && mic == null) return "";
        if (mixer == null) throw play != null ? play : mic;
        if (play != null && mic != null) throw new IOException(AppLanguage.text(R.string.engine_audio_both_stopped), play);
        IOException failure = play != null ? play : mic;
        if (!adaptive) {
            throw new IOException(AppLanguage.text(R.string.engine_audio_both_interrupted, failure.getMessage()), failure);
        }
        int remaining = play == null ? RecordingConfig.AUDIO_PLAYBACK : RecordingConfig.AUDIO_MIC;
        if (activeSource == remaining) return "";
        activeSource = remaining;
        return AppLanguage.text(R.string.engine_audio_source_remains, failure.getMessage(),
                RecordingConfig.audioName(remaining));
    }

    boolean pump(PauseTimeline cuts) throws IOException {
        if (eosQueued) return false;
        return mixer == null ? pumpSingle(playback != null ? playback : microphone, cuts) : pumpMixed(cuts);
    }

    private boolean pumpSingle(PcmInput input, PauseTimeline cuts) throws IOException {
        boolean done = input.done;
        PcmQueue.Slot slot = input.pcm.beginRead();
        if (slot == null) return ending && done && queueEos();
        ByteBuffer bytes = encoderBuffer(slot.size);
        if (bytes == null) return false;
        endPtsUs = slot.ptsUs + CaptureTimeline.framesToUs(slot.size / input.bytesPerFrame, sampleRate);
        if (cuts.sample(slot.ptsUs, endPtsUs) < 0) writeSilence(bytes, slot.size);
        else {
            slot.data.clear();
            slot.data.limit(slot.size);
            if (monitorSignal && !hadSignal) hadSignal = AppAudioRules.hasSignal(slot.data, slot.size);
            bytes.put(slot.data);
        }
        queuePcm(slot.size, slot.ptsUs);
        input.pcm.commitRead();
        return true;
    }

    private boolean pumpMixed(PauseTimeline cuts) throws IOException {
        long now = nowUs();
        // Allow readers to publish the final partial chunk, but don't hold up EOS for a stuck vendor call.
        if (ending && (!playback.done || !microphone.done) && now < readerStopDeadlineUs) return false;
        long available = Math.max(playback.lastPcmFrame, microphone.lastPcmFrame);
        long elapsed = ending ? stopUs : now - originUs;
        int frames = mixer.framesReady(nextFrame, elapsed, ending, available);
        if (frames == 0) return ending && queueEos();
        int size = frames * channels * 2;
        ByteBuffer bytes = encoderBuffer(size);
        if (bytes == null) return false;
        long pts = CaptureTimeline.framesToUs(nextFrame, sampleRate);
        endPtsUs = CaptureTimeline.framesToUs(nextFrame + frames, sampleRate);
        // Drain both PCM queues to keep their clocks running. When paused, submit only silence
        // and keep no encoded audio packets covering the cut in the final recording.
        mixer.render(bytes, nextFrame, frames);
        if (cuts.sample(pts, endPtsUs) < 0) {
            bytes.clear();
            writeSilence(bytes, size);
        }
        queuePcm(size, pts);
        nextFrame += frames;
        return true;
    }

    private ByteBuffer encoderBuffer(int size) throws IOException {
        if (!acquireInput()) return null;
        ByteBuffer bytes = codec.getInputBuffer(heldInput);
        if (bytes == null || bytes.capacity() < size) throw new IOException(AppLanguage.text(R.string.engine_audio_aac_buffer));
        bytes.clear();
        return bytes;
    }

    private static void writeSilence(ByteBuffer buffer, int size) {
        while (size >= Long.BYTES) { buffer.putLong(0L); size -= Long.BYTES; }
        while (size-- > 0) buffer.put((byte) 0);
    }

    private boolean acquireInput() {
        if (heldInput < 0) heldInput = codec.dequeueInputBuffer(0);
        return heldInput >= 0;
    }

    private void queuePcm(int size, long ptsUs) {
        codec.queueInputBuffer(heldInput, 0, size, ptsUs, 0);
        heldInput = -1;
    }

    private boolean queueEos() {
        if (!acquireInput()) return false;
        codec.queueInputBuffer(heldInput, 0, 0, endPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        heldInput = -1;
        eosQueued = true;
        return true;
    }

    void end(long stopUs) {
        this.stopUs = stopUs;
        readerStopDeadlineUs = nowUs() + READER_STOP_GRACE_US;
        ending = true;
        if (playback != null) playback.end();
        if (microphone != null) microphone.end();
    }

    long frameDurationUs() { return CaptureTimeline.framesToUs(AAC_SAMPLES, sampleRate); }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (!ending) end(nowUs() - originUs);
        if (playback != null) playback.close();
        if (microphone != null) microphone.close();
        VideoEncoder.releaseCodec(codec, true);
    }

    static long nowUs() { return System.nanoTime() / 1_000L; }

    private static String logSource(int source) {
        return source == RecordingConfig.AUDIO_MIXED ? "mixed"
                : source == RecordingConfig.AUDIO_MIC ? "microphone" : "playback";
    }
}
