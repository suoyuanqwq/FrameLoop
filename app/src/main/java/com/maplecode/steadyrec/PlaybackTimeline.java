package com.maplecode.steadyrec;

import java.nio.ByteBuffer;

/** Single-reader playback assembler. Hardware frames NEVER include synthesized silence.
 * The caller owns/reuses input and output buffers; at most one real read is pending.
 * Published intervals are immutable, so late PCM is clipped rather than replayed.
 */
final class PlaybackTimeline {
    private final int rate, bytesPerFrame, chunkFrames;
    private final long originUs;
    private final PcmSourceClock clock;
    private final PlaybackCadence cadence;
    private long realFrames, outputFrames, pendingFrame, emittedPtsUs;
    private int filledFrames, pendingFrames, pendingOffset;
    private ByteBuffer pending;

    PlaybackTimeline(int rate, int channels, int chunkFrames, long originUs, long startUs) {
        if (rate <= 0 || channels < 1 || channels > 2 || chunkFrames <= 0)
            throw new IllegalArgumentException("Invalid playback dimensions");
        this.rate = rate;
        bytesPerFrame = channels * 2;
        this.chunkFrames = chunkFrames;
        this.originUs = originUs;
        clock = new PcmSourceClock(rate, originUs, startUs);
        // A silent start must not leave frame zero uninitialized (especially in mixed mode).
        clock.estimate(startUs, 0);
        cadence = new PlaybackCadence(rate, chunkFrames);
        cadence.emitted(originUs);
    }

    boolean observe(long nowUs, long hardwareUs, long hardwareFrame) {
        return clock.observe(nowUs, hardwareUs, hardwareFrame);
    }

    boolean hasPending() { return pendingFrames != 0; }
    long realFrames() { return realFrames; }
    long outputFrames() { return outputFrames; }
    long emittedPtsUs() { return emittedPtsUs; }

    void accept(ByteBuffer input, int bytes) {
        if (hasPending() || bytes <= 0 || bytes % bytesPerFrame != 0 || bytes > input.capacity())
            throw new IllegalArgumentException("Invalid or overlapping real read");
        pending = input;
        pendingOffset = 0;
        pendingFrames = bytes / bytesPerFrame;
        // Round to the nearest session frame; truncating microseconds loses a frame at 44.1 kHz.
        long pts = clock.ptsUs(realFrames);
        pendingFrame = Math.floorDiv(pts * rate + 500_000L, 1_000_000L);
        realFrames += pendingFrames;
    }

    /** Return a complete block's byte count, or zero while accumulating real PCM.
     * AudioRecord always writes at offset zero; explicit absolute gets preserve offsets
     * across partial reads, late-prefix clipping and output-block boundaries.
     */
    int fill(ByteBuffer output, long nowUs) {
        output.position(filledFrames * bytesPerFrame);
        output.limit(output.capacity());
        while (filledFrames < chunkFrames && hasPending()) {
            long cursor = outputFrames + filledFrames;
            int skip = (int) Math.min(pendingFrames, Math.max(0L, cursor - pendingFrame));
            pendingOffset += skip * bytesPerFrame;
            pendingFrame += skip;
            pendingFrames -= skip;
            if (!hasPending()) break;
            if (pendingFrame > cursor) {
                // Do not rush silence into the future on a bad/early hardware timestamp.
                long elapsedFrames = Math.max(0L, nowUs - originUs) * rate / 1_000_000L;
                int gap = (int) Math.min(chunkFrames - filledFrames,
                        Math.min(pendingFrame - cursor, Math.max(0L, elapsedFrames - cursor)));
                if (gap == 0) break;
                silence(output, gap);
                filledFrames += gap;
            } else {
                int count = Math.min(pendingFrames, chunkFrames - filledFrames);
                int bytes = count * bytesPerFrame;
                int position = pending.position(), limit = pending.limit();
                pending.clear();
                pending.limit(pendingOffset + bytes);
                pending.position(pendingOffset);
                output.put(pending);
                pending.clear();
                pending.limit(limit);
                pending.position(position);
                pendingOffset += bytes;
                pendingFrames -= count;
                pendingFrame += count;
                filledFrames += count;
            }
        }
        if (filledFrames < chunkFrames && cadence.due(nowUs)) {
            silence(output, chunkFrames - filledFrames);
            filledFrames = chunkFrames;
        }
        return filledFrames == chunkFrames ? complete() : 0;
    }

    /** Normal stop only: publish collected PCM, without extending to a new deadline. */
    int finish() { return filledFrames == 0 ? 0 : complete(); }

    private int complete() {
        int bytes = filledFrames * bytesPerFrame;
        emittedPtsUs = CaptureTimeline.framesToUs(outputFrames, rate);
        outputFrames += filledFrames;
        filledFrames = 0;
        cadence.advance();
        return bytes;
    }

    private void silence(ByteBuffer output, int frames) {
        int bytes = frames * bytesPerFrame;
        while (bytes >= Long.BYTES) { output.putLong(0L); bytes -= Long.BYTES; }
        while (bytes-- > 0) output.put((byte) 0);
    }
}
