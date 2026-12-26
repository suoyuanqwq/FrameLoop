package com.maplecode.steadyrec;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Local JDK regression coverage for timed PCM placement and the actual mixer. */
public final class MixAudioTest {
    private static final int RATE = 48_000;
    private static final int CHUNK = RATE / 100;

    public static void main(String[] args) {
        sampleArithmetic();
        alignedStereoAndMono();
        overlapsAndLateChunks();
        monoPlaybackFallback();
        availabilityAndStop();
        sourceClock();
        playbackCadence();
        System.out.println("MixAudioTest passed");
    }

    private static void sampleArithmetic() {
        eq(8_000, PcmMixer.mix((short) 8_000, (short) 4_000), "playback and mic gains");
        eq(-8_000, PcmMixer.mix((short) -8_000, (short) -4_000), "negative samples");
        eq(0, PcmMixer.mix((short) 2_000, (short) -3_000), "out of phase");
        eq(Short.MAX_VALUE, PcmMixer.mix(Short.MAX_VALUE, Short.MAX_VALUE), "positive clipping");
        eq(Short.MIN_VALUE, PcmMixer.mix(Short.MIN_VALUE, Short.MIN_VALUE), "negative clipping");
    }

    private static void alignedStereoAndMono() {
        PcmQueue play = queue(2), mic = queue(1);
        PcmMixer mixer = new PcmMixer(RATE, 2, play, 2, mic);
        // Play starts two frames before origin; mic starts four frames before the second output block.
        write(play, -2, CHUNK, (short) 4_000, (short) -4_000);
        write(play, CHUNK - 2, CHUNK, (short) 8_000, (short) -8_000);
        write(mic, CHUNK - 4, CHUNK, (short) 2_000);
        ByteBuffer output = output(2);
        mixer.render(output, 0, CHUNK);
        eq(CHUNK * 4, output.position(), "stereo byte count");
        stereo(output, 0, 3_000, -3_000); // Playback only.
        stereo(output, CHUNK - 5, 3_000, -3_000);
        stereo(output, CHUNK - 4, 4_000, -2_000); // Same mic sample on both sides.
        stereo(output, CHUNK - 3, 4_000, -2_000);
        stereo(output, CHUNK - 2, 7_000, -5_000); // Playback slot boundary.
        stereo(output, CHUNK - 1, 7_000, -5_000);
        output.clear();
        mixer.render(output, CHUNK, CHUNK);
        stereo(output, 0, 7_000, -5_000); // Both sources retain unused slot tails.
        stereo(output, CHUNK - 5, 7_000, -5_000);
        stereo(output, CHUNK - 4, 6_000, -6_000);
        stereo(output, CHUNK - 3, 6_000, -6_000);
        stereo(output, CHUNK - 2, 0, 0);
        if (play.beginRead() != null || mic.beginRead() != null) throw new AssertionError("consumed slots not released");
    }

    private static void overlapsAndLateChunks() {
        PcmQueue play = queue(2), mic = queue(1);
        PcmMixer mixer = new PcmMixer(RATE, 2, play, 2, mic);
        write(mic, 0, 10, (short) 2_000);
        write(mic, 8, 4, (short) 4_000);
        write(mic, 14, 1, (short) 6_000);
        ByteBuffer output = output(2);
        mixer.render(output, 0, 16);
        stereo(output, 9, 1_000, 1_000); // The old segment wins its overlap.
        stereo(output, 10, 2_000, 2_000);
        stereo(output, 12, 0, 0); // Gap is not squeezed out of the timeline.
        stereo(output, 14, 3_000, 3_000);
        // A late frame must not replay audio that is already encoded.
        write(play, 10, 10, (short) 4_000, (short) 8_000);
        output.clear();
        mixer.render(output, 16, 5);
        stereo(output, 0, 3_000, 6_000);
        stereo(output, 3, 3_000, 6_000);
        stereo(output, 4, 0, 0);
    }

    private static void monoPlaybackFallback() {
        PcmQueue play = queue(1), mic = queue(1);
        write(play, 0, 1, (short) -8_000);
        write(mic, 0, 2, (short) 4_000);
        ByteBuffer output = output(1);
        new PcmMixer(RATE, 1, play, 1, mic).render(output, 0, 2);
        eq(4, output.position(), "mono byte count");
        eq(-4_000, output.getShort(0), "mono playback + mic");
        eq(2_000, output.getShort(2), "mic-only fallback");
    }

    private static void availabilityAndStop() {
        PcmMixer mixer = new PcmMixer(RATE, 2, null, 2, null);
        eq(0, mixer.framesReady(0, 69_000, false, CHUNK * 4), "bounded startup lookahead");
        eq(0, mixer.framesReady(0, 80_000, false, 0), "don't generate a track without a source");
        eq(CHUNK, mixer.framesReady(0, 70_000, false, CHUNK), "proceed without the other input");
        eq(0, mixer.framesReady(CHUNK, 80_000, false, CHUNK + 240), "hold a partial block until EOS");
        eq(240, mixer.framesReady(CHUNK, 18_000, true, CHUNK + 240), "drain final partial block");
        eq(192, mixer.framesReady(CHUNK, 14_000, true, CHUNK + 240), "truncate to stop timestamp");
        eq(0, mixer.framesReady(CHUNK + 192, 14_000, true, CHUNK + 240), "no samples after stop");
    }

    private static void sourceClock() {
        for (int rate : new int[]{44_100, RATE}) {
            long origin = 1_000_000L;
            PcmSourceClock playback = new PcmSourceClock(rate, origin, origin + 4_000);
            PcmSourceClock mic = new PcmSourceClock(rate, origin, origin + 12_000);
            int tenMs = rate / 100;
            playback.estimate(origin + 14_000, tenMs);
            mic.estimate(origin + 24_000, tenMs);
            eq(4_000, playback.ptsUs(0), "playback first-read anchor");
            eq(14_000, mic.ptsUs(0), "mic first-read anchor");
            if (!playback.observe(origin + 26_000, origin + 25_000, tenMs * 2)) throw new AssertionError("valid playback timestamp");
            if (!mic.observe(origin + 26_000, origin + 25_000, tenMs)) throw new AssertionError("valid mic timestamp");
            eq(15_000, playback.ptsUs(tenMs), "playback first hardware anchor");
            eq(playback.ptsUs(tenMs), mic.ptsUs(0), "different start times align on common epoch");
            if (mic.observe(origin + 27_000, origin + 26_000, tenMs)) throw new AssertionError("stale frame position accepted");
            if (mic.observe(origin + 30_000, origin + 90_000, tenMs * 2)) throw new AssertionError("future timestamp accepted");
            if (!mic.observe(origin + 530_000, origin + 527_000, tenMs * 51)) throw new AssertionError("valid clock correction");
            eq(15_502, mic.ptsUs(0), "500 ms observation slews instead of jumping");
            for (long frame : new long[]{-10_000, -1, 0, 1, 111, 1_000_000, (long) rate * 86_400}) {
                eq(frame, PcmMixer.frameAt(CaptureTimeline.framesToUs(frame, rate), rate), "frame/PTS rounding at " + rate);
            }
        }
    }

    private static void playbackCadence() {
        PlaybackCadence cadence = new PlaybackCadence(RATE, CHUNK);
        eq(10_000, CaptureTimeline.framesToUs(CHUNK, RATE), "cadence chunk length");
        if (!cadence.due(100)) throw new AssertionError("first gap must produce silence");
        cadence.emitted(100);
        if (cadence.due(10_099)) throw new AssertionError("silence emitted before 10 ms");
        if (!cadence.due(10_100)) throw new AssertionError("silence not emitted at 10 ms");
        cadence.emitted(10_800);
        if (cadence.due(20_799) || !cadence.due(20_800)) throw new AssertionError("real data resets the cadence");
        PlaybackCadence mono44 = new PlaybackCadence(44_100, 441);
        eq(10_000, CaptureTimeline.framesToUs(441, 44_100), "44.1 kHz cadence");
        if (!mono44.due(0)) throw new AssertionError("44.1 kHz first gap");
    }

    private static PcmQueue queue(int channels) { return new PcmQueue(4, CHUNK * channels * 2); }

    private static void write(PcmQueue queue, int firstFrame, int frames, short... samples) {
        PcmQueue.Slot slot = queue.beginWrite();
        if (slot == null) throw new AssertionError("unexpected queue overflow");
        slot.data.clear();
        slot.data.order(ByteOrder.nativeOrder());
        for (int i = 0; i < frames; i++) for (short sample : samples) slot.data.putShort(sample);
        queue.commitWrite(slot, frames * samples.length * 2, CaptureTimeline.framesToUs(firstFrame, RATE));
    }

    private static ByteBuffer output(int channels) { return ByteBuffer.allocate(CHUNK * channels * 2).order(ByteOrder.nativeOrder()); }

    private static void stereo(ByteBuffer output, int frame, int left, int right) {
        eq(left, output.getShort(frame * 4), "left at " + frame);
        eq(right, output.getShort(frame * 4 + 2), "right at " + frame);
    }

    private static void eq(long expected, long actual, String message) {
        if (expected != actual) throw new AssertionError(message + ": expected " + expected + ", got " + actual);
    }
}
