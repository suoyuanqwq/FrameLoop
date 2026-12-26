package com.maplecode.steadyrec;

/** Keeps a non-blocking playback capture on a continuous 10 ms timeline while no app audio is playing. */
final class PlaybackCadence {
    private final long periodUs;
    private long lastEmitUs = -1L;

    PlaybackCadence(int sampleRate, int chunkFrames) {
        periodUs = CaptureTimeline.framesToUs(chunkFrames, sampleRate);
    }

    void emitted(long nowUs) { lastEmitUs = nowUs; }

    boolean due(long nowUs) {
        return lastEmitUs < 0L || nowUs - lastEmitUs >= periodUs;
    }
}
