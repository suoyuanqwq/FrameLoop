package com.maplecode.steadyrec;

/** Video Surface and AudioRecord normally share CLOCK_MONOTONIC; vendor drift/reset is bounded. */
final class CaptureTimeline {
    private static final long FIRST_SLOP_US = 150_000L;
    private static final long DISCONTINUITY_US = 1_000_000L;
    private final long originUs;
    private boolean anchored;
    private long videoOffsetUs;
    private long lastVideoUs = -1;

    CaptureTimeline(long originUs) { this.originUs = originUs; }

    long sinceStart(long nowUs) { return Math.max(0, nowUs - originUs); }

    long video(long sourceUs, long nowUs) {
        long wallUs = sinceStart(nowUs);
        long relative = sourceUs - originUs;
        if (!anchored) {
            if (relative < -FIRST_SLOP_US || relative > wallUs + FIRST_SLOP_US) videoOffsetUs = wallUs - relative;
            anchored = true;
        }
        long candidate = relative + videoOffsetUs;
        if (candidate < lastVideoUs - DISCONTINUITY_US || candidate > wallUs + DISCONTINUITY_US) {
            videoOffsetUs = wallUs - relative;
            candidate = wallUs;
        }
        lastVideoUs = Math.max(Math.max(0, candidate), lastVideoUs + 1L);
        return lastVideoUs;
    }

    static long framesToUs(long frames, int sampleRate) { return frames * 1_000_000L / sampleRate; }

    static long videoEnd(long lastPts, long stopUs, int fps) {
        return Math.max(stopUs, lastPts + Math.max(1L, 1_000_000L / fps));
    }
}
