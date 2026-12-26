package com.maplecode.steadyrec;

/** Absolute frame deadlines; polling lateness must never become the next epoch. */
final class PlaybackCadence {
    private final int rate, chunkFrames;
    private long originUs = -1L, frames;

    PlaybackCadence(int sampleRate, int chunkFrames) {
        if (sampleRate <= 0 || chunkFrames <= 0) throw new IllegalArgumentException("Invalid cadence");
        rate = sampleRate;
        this.chunkFrames = chunkFrames;
    }

    /** Explicit reset (also retained for callers that intentionally restart a cadence). */
    void emitted(long nowUs) { originUs = nowUs; frames = 0; }

    /** A completed block advances the absolute deadline, not the polling timestamp. */
    void advance() { frames += chunkFrames; }

    boolean due(long nowUs) {
        return originUs < 0L || nowUs - originUs >= CaptureTimeline.framesToUs(frames + chunkFrames, rate);
    }
}
