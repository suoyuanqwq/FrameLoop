package com.maplecode.steadyrec;

/** Frame-zero estimates for one input, on the session's CLOCK_MONOTONIC timeline. */
final class PcmSourceClock {
    private static final long MAX_ERROR_US = 120_000L;
    private final int rate;
    private final long originUs, startUs;
    private long zeroUs, lastHardwareUs;
    private long lastHardwareFrame = -1L;
    private boolean estimated;

    PcmSourceClock(int rate, long originUs, long startUs) {
        this.rate = rate;
        this.originUs = originUs;
        this.startUs = startUs;
    }

    void estimate(long nowUs, long framesRead) {
        if (!estimated) {
            zeroUs = Math.max(startUs, nowUs - CaptureTimeline.framesToUs(framesRead, rate));
            estimated = true;
        }
    }

    boolean observe(long nowUs, long hardwareUs, long framePosition) {
        if (framePosition <= lastHardwareFrame || hardwareUs <= lastHardwareUs || hardwareUs > nowUs + 20_000L) return false;
        long candidate = hardwareUs - CaptureTimeline.framesToUs(framePosition, rate);
        if (candidate < startUs - MAX_ERROR_US || candidate > nowUs) return false;
        if (lastHardwareFrame < 0) {
            // Give the first valid timestamp priority over the first-read latency estimate.
            // The mixer clips overlaps and leaves silence in gaps when this anchor changes.
            zeroUs = candidate;
        } else {
            if (Math.abs(candidate - zeroUs) > MAX_ERROR_US) return false;
            long step = Math.max(125L, Math.min(1_500L, (hardwareUs - lastHardwareUs) / 1_000L));
            zeroUs += Math.max(-step, Math.min(step, candidate - zeroUs));
        }
        lastHardwareUs = hardwareUs;
        lastHardwareFrame = framePosition;
        estimated = true;
        return true;
    }

    long ptsUs(long framesRead) { return zeroUs - originUs + CaptureTimeline.framesToUs(framesRead, rate); }
}
