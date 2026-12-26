package com.maplecode.steadyrec;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.AudioTimestamp;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.os.Process;
import android.util.Log;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.locks.LockSupport;

/** One AudioRecord, read on its own worker into a preallocated SPSC queue. */
final class PcmInput implements AutoCloseable {
    private static final String TAG = "SteadyAudio";
    private static final int QUEUE_SLOTS = 16;
    private static final long NO_PROGRESS_US = 1_000_000L;
    final PcmQueue pcm;
    final int channels, bytesPerFrame;
    private final AudioRecord record;
    private final boolean microphone, mixed, watchReadProgress;
    private final int rate, chunkBytes;
    private final Thread reader, consumer;
    private final ByteBuffer staging;
    private final AudioTimestamp timestamp = new AudioTimestamp();
    private boolean started, closed;
    private long originUs, startUs;
    private volatile boolean ending;
    volatile boolean done;
    volatile IOException failure;
    volatile long lastPcmFrame;

    private PcmInput(AudioRecord record, boolean microphone, int rate, int channels, boolean mixed,
                     boolean watchReadProgress) {
        this.record = record;
        this.microphone = microphone;
        this.rate = rate;
        this.channels = channels;
        this.mixed = mixed;
        this.watchReadProgress = watchReadProgress;
        bytesPerFrame = channels * 2;
        chunkBytes = (rate / 100) * bytesPerFrame;
        pcm = new PcmQueue(QUEUE_SLOTS, chunkBytes);
        staging = mixed || !microphone ? ByteBuffer.allocateDirect(chunkBytes) : null;
        consumer = Thread.currentThread();
        reader = new Thread(this::readPcm, microphone ? "SteadyMicInput" : "SteadyPlaybackInput");
    }

    static PcmInput open(MediaProjection projection, boolean microphone, int rate, int channels, boolean mixed) throws IOException {
        return open(projection, microphone, rate, channels, mixed, null);
    }

    static PcmInput openForApp(MediaProjection projection, int targetUid, int rate, int channels) throws IOException {
        if (targetUid < 0 || targetUid == Process.myUid()) throw new IllegalArgumentException("Invalid playback UID");
        return open(projection, false, rate, channels, false, targetUid);
    }

    private static PcmInput open(MediaProjection projection, boolean microphone, int rate, int channels,
                                 boolean mixed, Integer targetUid) throws IOException {
        int mask = channels == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
        int min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) throw new IOException(AppLanguage.text(R.string.engine_pcm_unsupported));
        AudioRecord.Builder builder = new AudioRecord.Builder()
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate).setChannelMask(mask).build())
                .setBufferSizeInBytes(Math.max(min * 2, rate * channels * 2 / 5));
        if (microphone) {
            builder.setAudioSource(MediaRecorder.AudioSource.MIC);
        } else {
            AudioPlaybackCaptureConfiguration.Builder capture = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN);
            if (targetUid != null) capture.addMatchingUid(targetUid);
            builder.setAudioPlaybackCaptureConfig(capture.build());
        }
        AudioRecord record = builder.build();
        boolean ok = false;
        try {
            if (record.getState() != AudioRecord.STATE_INITIALIZED || record.getSampleRate() != rate
                    || record.getChannelCount() != channels || record.getAudioFormat() != AudioFormat.ENCODING_PCM_16BIT) {
                throw new IOException(AppLanguage.text(R.string.engine_pcm_init_failed));
            }
            PcmInput result = new PcmInput(record, microphone, rate, channels, mixed, mixed && microphone);
            ok = true;
            return result;
        } finally {
            if (!ok) releaseRecord(record);
        }
    }

    void start(long originUs) throws IOException {
        this.originUs = originUs;
        startUs = AudioTap.nowUs();
        record.startRecording();
        if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            throw new IOException(AppLanguage.text(R.string.engine_pcm_start_failed));
        }
        reader.start();
        started = true;
    }

    private void readPcm() {
        if (!microphone) {
            readPlayback();
            return;
        }
        final AudioClock singleClock = mixed ? null : new AudioClock(rate);
        final PcmSourceClock mixedClock = mixed ? new PcmSourceClock(rate, originUs, startUs) : null;
        long frames = 0L, nextTimestampUs = 0L, fullSinceUs = 0L;
        long lastReadUs = AudioTap.nowUs(), nextSilenceCheckUs = lastReadUs + 250_000L, silencedSinceUs = 0L;
        boolean timestampSeen = false, canCheckSilenced = watchReadProgress;
        int size = 0;
        PcmQueue.Slot slot = null;
        try {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO); }
            catch (RuntimeException e) { Log.d(TAG, "Default audio thread priority", e); }
            while (!ending) {
                if (slot == null) slot = pcm.beginWrite();
                if (slot == null) {
                    long now = AudioTap.nowUs();
                    if (fullSinceUs == 0L) fullSinceUs = now;
                    else if (now - fullSinceUs >= 120_000L) throw new IOException(AppLanguage.text(R.string.engine_pcm_queue_full));
                    LockSupport.parkNanos(3_000_000L);
                    continue;
                }
                fullSinceUs = 0L;
                ByteBuffer data = mixed ? staging : slot.data;
                data.clear();
                // AudioRecord writes to offset zero of a direct ByteBuffer regardless of position.
                int n = record.read(data, chunkBytes - size, AudioRecord.READ_NON_BLOCKING);
                long now = AudioTap.nowUs();
                if (n < 0 || n % bytesPerFrame != 0 || n > chunkBytes - size) {
                    throw new IOException(AppLanguage.text(R.string.engine_pcm_read_failed, n));
                }
                if (canCheckSilenced && now >= nextSilenceCheckUs) {
                    nextSilenceCheckUs = now + 250_000L;
                    try {
                        AudioRecordingConfiguration active = record.getActiveRecordingConfiguration();
                        // Only an explicit system signal counts. All-zero PCM (e.g. a source app opts out) is valid.
                        if (active != null && active.isClientSilenced()) {
                            if (silencedSinceUs == 0L) silencedSinceUs = now;
                        } else {
                            silencedSinceUs = 0L;
                        }
                    } catch (RuntimeException vendor) {
                        canCheckSilenced = false;
                        silencedSinceUs = 0L;
                        Log.d(TAG, "Recording configuration unavailable", vendor);
                    }
                    if (silencedSinceUs != 0L && now - silencedSinceUs >= NO_PROGRESS_US) {
                        throw new IOException(AppLanguage.text(R.string.engine_pcm_silenced));
                    }
                }
                if (n == 0) {
                    if (watchReadProgress && now - lastReadUs >= NO_PROGRESS_US) throw new IOException(AppLanguage.text(R.string.engine_pcm_empty));
                    LockSupport.parkNanos(3_000_000L);
                    continue;
                }
                lastReadUs = now;
                int count = n / bytesPerFrame;
                if (now >= nextTimestampUs) {
                    try {
                        if (record.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                            long hardwareUs = timestamp.nanoTime / 1_000L;
                            timestampSeen |= mixed ? mixedClock.observe(now, hardwareUs, timestamp.framePosition)
                                    : singleClock.observe(startUs, now, hardwareUs, timestamp.framePosition);
                        }
                        nextTimestampUs = now + (timestampSeen ? 500_000L : 25_000L);
                    } catch (RuntimeException vendor) {
                        // A vendor may lack timestamps without losing the underlying PCM stream.
                        nextTimestampUs = Long.MAX_VALUE;
                        Log.w(TAG, "Capture timestamp unavailable: " + logSource(), vendor);
                    }
                }
                if (mixed) {
                    mixedClock.estimate(now, frames + size / bytesPerFrame + count);
                    if (size == 0) slot.data.clear();
                    data.limit(n);
                    slot.data.put(data);
                }
                size += n;
                if (!mixed || size == chunkBytes) {
                    long pts = mixed ? mixedClock.ptsUs(frames) : singleClock.pts(originUs, startUs, now, frames, count);
                    publish(slot, size, pts);
                    frames += size / bytesPerFrame;
                    size = 0;
                    slot = null;
                }
            }
        } catch (IOException | RuntimeException e) {
            if (!ending) {
                String reason = e instanceof IOException ? e.getMessage() : AppLanguage.text(R.string.engine_pcm_interrupted);
                int source = microphone ? RecordingConfig.AUDIO_MIC : RecordingConfig.AUDIO_PLAYBACK;
                failure = new IOException(AppLanguage.text(R.string.engine_pcm_source_failure,
                        RecordingConfig.audioName(source), reason), e);
                Log.w(TAG, failure.getMessage(), e);
            }
        } finally {
            if (mixed && size > 0 && failure == null) publish(slot, size, mixedClock.ptsUs(frames));
            done = true; // PCM is complete even if vendor stop/release is slow.
            LockSupport.unpark(consumer);
            stopAndRelease();
        }
    }

    private void readPlayback() {
        PlaybackTimeline timeline = new PlaybackTimeline(rate, channels, chunkBytes / bytesPerFrame, originUs, startUs);
        PcmQueue.Slot slot = null;
        long fullSinceUs = 0L, nextTimestampUs = 0L;
        boolean timestampSeen = false;
        try {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO); }
            catch (RuntimeException e) { Log.d(TAG, "Default audio thread priority", e); }
            while (!ending) {
                if (slot == null) {
                    slot = pcm.beginWrite();
                    if (slot != null) slot.data.clear();
                }
                long now = AudioTap.nowUs();
                if (slot == null) {
                    if (fullSinceUs == 0L) fullSinceUs = now;
                    else if (now - fullSinceUs >= 120_000L)
                        throw new IOException(AppLanguage.text(R.string.engine_pcm_queue_full));
                    LockSupport.parkNanos(3_000_000L);
                    continue;
                }
                fullSinceUs = 0L;
                boolean readProgress = false;
                if (!timeline.hasPending()) {
                    staging.clear();
                    int n = record.read(staging, chunkBytes, AudioRecord.READ_NON_BLOCKING);
                    now = AudioTap.nowUs();
                    // Check errors BEFORE considering silence, including ERROR_DEAD_OBJECT.
                    if (n < 0 || n % bytesPerFrame != 0 || n > chunkBytes)
                        throw new IOException(AppLanguage.text(R.string.engine_pcm_read_failed, n));
                    if (n > 0) {
                        readProgress = true;
                        if (now >= nextTimestampUs) {
                            try {
                                if (record.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS)
                                    timestampSeen |= timeline.observe(now, timestamp.nanoTime / 1_000L, timestamp.framePosition);
                                nextTimestampUs = now + (timestampSeen ? 500_000L : 25_000L);
                            } catch (RuntimeException vendor) {
                                nextTimestampUs = Long.MAX_VALUE;
                                Log.w(TAG, "Capture timestamp unavailable: playback", vendor);
                            }
                        }
                        timeline.accept(staging, n);
                    }
                }
                int bytes = timeline.fill(slot.data, now);
                if (bytes > 0) {
                    publish(slot, bytes, timeline.emittedPtsUs());
                    slot = null;
                } else if (!timeline.hasPending()) {
                    // Drain real batches immediately, including blocks clipped as stale.
                    // Only empty reads need polling; deadlines remain absolute.
                    if (!readProgress) LockSupport.parkNanos(3_000_000L);
                } else {
                    LockSupport.parkNanos(1_000_000L);
                }
            }
        } catch (IOException | RuntimeException e) {
            if (!ending) {
                String reason = e instanceof IOException ? e.getMessage() : AppLanguage.text(R.string.engine_pcm_interrupted);
                failure = new IOException(AppLanguage.text(R.string.engine_pcm_source_failure,
                        RecordingConfig.audioName(RecordingConfig.AUDIO_PLAYBACK), reason), e);
                Log.w(TAG, failure.getMessage(), e);
            }
        } finally {
            if (failure == null && slot != null) {
                int bytes = timeline.finish();
                if (bytes > 0) publish(slot, bytes, timeline.emittedPtsUs());
            }
            done = true;
            LockSupport.unpark(consumer);
            stopAndRelease();
        }
    }

    private void publish(PcmQueue.Slot slot, int size, long pts) {
        slot.data.order(ByteOrder.nativeOrder());
        pcm.commitWrite(slot, size, pts);
        if (mixed) {
            long end = PcmMixer.frameAt(pts, rate) + size / bytesPerFrame;
            lastPcmFrame = Math.max(lastPcmFrame, end);
        }
        LockSupport.unpark(consumer);
    }

    private String logSource() { return microphone ? "microphone" : "playback"; }

    void end() {
        ending = true;
        LockSupport.unpark(reader);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        end();
        if (!started) {
            stopAndRelease();
        } else {
            try { reader.join(300L); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (reader.isAlive()) Log.w(TAG, "Audio input cleanup still pending: " + logSource());
        }
    }

    private void stopAndRelease() {
        try {
            if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) record.stop();
        } catch (RuntimeException e) { Log.w(TAG, "Audio input stop", e); }
        releaseRecord(record);
    }

    private static void releaseRecord(AudioRecord record) {
        try { record.release(); } catch (RuntimeException e) { Log.w(TAG, "Audio input release", e); }
    }
}
