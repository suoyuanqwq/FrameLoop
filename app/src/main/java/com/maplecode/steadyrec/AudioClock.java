package com.maplecode.steadyrec;

/** Maps captured frame positions to CLOCK_MONOTONIC and slews towards valid platform audio timestamps. */
final class AudioClock {
    private static final long MAX_REANCHOR_ERROR_US = 120_000L;
    private final int sampleRate;
    private long frameZeroUs;
    private long lastHardwareFrame = -1, lastHardwareUs;
    private long lastPtsUs = -1;
    private boolean anchored;

    AudioClock(int sampleRate) { this.sampleRate = sampleRate; }

    boolean observe(long startUs, long nowUs, long hardwareUs, long hardwareFrame) {
        if (hardwareFrame <= lastHardwareFrame || hardwareUs <= lastHardwareUs || hardwareUs > nowUs + 20_000L) return false;
        long candidate = hardwareUs - CaptureTimeline.framesToUs(hardwareFrame, sampleRate);
        if (candidate < startUs - MAX_REANCHOR_ERROR_US || candidate > nowUs) return false;
        if (anchored && Math.abs(candidate - frameZeroUs) > MAX_REANCHOR_ERROR_US) return false;
        if (anchored) {
            // Correct normal clock drift gradually. This also avoids abrupt jumps when a vendor timestamp jitters.
            long maxStep = lastHardwareFrame < 0 ? 250L : Math.max(125L, Math.min(1_500L, (hardwareUs - lastHardwareUs) / 1_000L));
            frameZeroUs += Math.max(-maxStep, Math.min(maxStep, candidate - frameZeroUs));
        } else {
            frameZeroUs = candidate;
            anchored = true;
        }
        lastHardwareFrame = hardwareFrame;
        lastHardwareUs = hardwareUs;
        return true;
    }

    long pts(long originUs, long startUs, long nowUs, long framesRead, int chunkFrames) {
        if (!anchored) {
            frameZeroUs = Math.max(startUs, nowUs - CaptureTimeline.framesToUs(chunkFrames, sampleRate));
            anchored = true;
        }
        long pts = frameZeroUs - originUs + CaptureTimeline.framesToUs(framesRead, sampleRate);
        lastPtsUs = Math.max(lastPtsUs + 1L, pts);
        return lastPtsUs;
    }
}
