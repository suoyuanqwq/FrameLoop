package com.maplecode.steadyrec;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Iterator;

/** One worker owns both tracks. Only startup while waiting for the other track can copy samples. */
final class MuxedTracks implements AutoCloseable {
    private static final int MAX_PREROLL_BYTES = 16 * 1024 * 1024, MAX_PREROLL_PACKETS = 256;
    private final MediaMuxer muxer;
    private final ArrayDeque<Packet> preroll = new ArrayDeque<>();
    private final MediaCodec.BufferInfo writeInfo = new MediaCodec.BufferInfo();
    private MediaFormat videoFormat, audioFormat;
    private int videoTrack = -1, audioTrack = -1, prerollBytes;
    private boolean waitingForAudio, started, queuedVideo, queuedAudio;
    private long lastVideo = -1L, lastAudio = -1L;
    private long videoSamples, audioSamples, videoBytes;
    private long firstVideo = -1L, videoEnd = -1L;

    private static final class Packet {
        final boolean audio;
        final long pts;
        final int flags;
        final ByteBuffer bytes;
        Packet(boolean audio, long pts, int flags, ByteBuffer bytes) {
            this.audio = audio; this.pts = pts; this.flags = flags; this.bytes = bytes;
        }
    }

    MuxedTracks(MediaMuxer muxer, boolean audio) {
        this.muxer = muxer;
        waitingForAudio = audio;
    }

    void format(boolean audio, MediaFormat value) {
        if (audio) {
            if (waitingForAudio && audioFormat == null) audioFormat = value;
        } else if (videoFormat == null) {
            videoFormat = value;
        }
    }

    boolean hasVideo() { return queuedVideo || videoSamples > 0; }
    boolean hasAudio() { return queuedAudio || audioSamples > 0; }
    boolean expectsAudio() { return waitingForAudio; }
    boolean hasAudioTrack() { return audioTrack >= 0; }
    boolean hasRoomForVideo(int size) {
        return started || (size <= MAX_PREROLL_BYTES - prerollBytes && preroll.size() < MAX_PREROLL_PACKETS);
    }

    void sample(boolean audio, ByteBuffer data, MediaCodec.BufferInfo info, long pts) throws IOException {
        if (audio && !waitingForAudio) return;
        int flags = audio ? 0 : info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME;
        if (!audio && !hasVideo() && flags == 0) return; // non-sync samples can't start the MP4
        if (!started && videoFormat != null && (queuedVideo || !audio)
                && (!waitingForAudio || (audioFormat != null && (queuedAudio || audio)))) {
            startAndFlush();
        }
        if (started) {
            write(audio, data, info.offset, info.size, pts, flags);
            return;
        }
        if (info.size > MAX_PREROLL_BYTES - prerollBytes || preroll.size() >= MAX_PREROLL_PACKETS) {
            throw new IOException(AppLanguage.text(R.string.engine_track_preroll_limit));
        }
        ByteBuffer copy = ByteBuffer.allocateDirect(info.size);
        data.clear();
        data.limit(info.offset + info.size);
        data.position(info.offset);
        copy.put(data);
        copy.flip();
        preroll.addLast(new Packet(audio, pts, flags, copy));
        prerollBytes += info.size;
        if (audio) queuedAudio = true; else queuedVideo = true;
    }

    void omitAudioBeforeStart() {
        if (started) return;
        waitingForAudio = false;
        for (Iterator<Packet> it = preroll.iterator(); it.hasNext();) {
            Packet p = it.next();
            if (p.audio) {
                prerollBytes -= p.bytes.capacity();
                it.remove();
            }
        }
        queuedAudio = false;
        if (queuedVideo && videoFormat != null) startAndFlush();
    }

    private void startAndFlush() {
        videoTrack = muxer.addTrack(videoFormat);
        if (waitingForAudio) audioTrack = muxer.addTrack(audioFormat);
        muxer.start();
        started = true;
        Packet p;
        while ((p = preroll.pollFirst()) != null) {
            write(p.audio, p.bytes, 0, p.bytes.remaining(), p.pts, p.flags);
        }
        prerollBytes = 0;
        queuedVideo = queuedAudio = false;
    }

    private void write(boolean audio, ByteBuffer data, int offset, int size, long pts, int flags) {
        long ordered = Math.max(pts, (audio ? lastAudio : lastVideo) + 1L);
        writeInfo.set(offset, size, ordered, flags);
        muxer.writeSampleData(audio ? audioTrack : videoTrack, data, writeInfo);
        if (audio) {
            lastAudio = ordered;
            audioSamples++;
        } else {
            if (videoSamples == 0) firstVideo = ordered;
            lastVideo = ordered;
            videoSamples++;
            videoBytes += size;
        }
    }

    void finish(long stopUs, int videoFps, long audioFrameUs) throws IOException {
        if (!started || videoSamples == 0) throw new IOException(AppLanguage.text(R.string.engine_no_video_frames));
        ByteBuffer empty = ByteBuffer.allocateDirect(1);
        videoEnd = CaptureTimeline.videoEnd(lastVideo, stopUs, videoFps);
        endTrack(videoTrack, empty, videoEnd);
        if (audioSamples > 0) endTrack(audioTrack, empty, lastAudio + audioFrameUs);
        muxer.stop();
    }

    String videoStats() {
        long durationUs = Math.max(1L, videoEnd - firstVideo);
        return AppLanguage.text(R.string.engine_track_stats,
                videoSamples, videoSamples * 1_000_000.0 / durationUs, videoBytes * 8.0 / durationUs);
    }

    private void endTrack(int track, ByteBuffer empty, long us) {
        try {
            writeInfo.set(0, 0, us, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            muxer.writeSampleData(track, empty, writeInfo);
        } catch (RuntimeException error) {
            // Some vendor implementations reject the documented empty EOS sample. Still finalize.
            Log.w("SteadyMuxer", "Explicit track duration unavailable", error);
        }
    }

    @Override public void close() {
        preroll.clear();
        try { muxer.release(); } catch (RuntimeException e) { Log.w("SteadyMuxer", "Muxer release", e); }
    }
}
