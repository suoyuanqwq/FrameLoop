package com.maplecode.steadyrec;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class PlaybackTimelineTest {
    private static final long ORIGIN = 8_000_000_000L;
    private static int checks;

    public static void main(String[] args) {
        for (int rate : new int[] {44_100, 48_000}) {
            for (int channels : new int[] {1, 2}) {
                longIdleAndBatchRecovery(rate, channels);
                partialAndOverlap(rate, channels);
                hardwareAndStart(rate, channels);
            }
        }
        System.out.println("PlaybackTimelineTest passed (" + checks + " checks; 4 formats, 5-minute virtual clocks)");
    }

    private static ByteBuffer buffer(int frames, int channels) {
        return ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.nativeOrder());
    }

    private static void samples(ByteBuffer b, int frames, int channels, int base) {
        b.clear();
        for (int f = 0; f < frames; f++) for (int c = 0; c < channels; c++)
            b.putShort((short) (base + f + c * 1000));
        // Match AudioRecord's contract: caller position is NOT advanced by the read.
        b.position(0);
    }

    private static void longIdleAndBatchRecovery(int rate, int channels) {
        int chunk = rate / 100, bytes = chunk * channels * 2;
        PlaybackTimeline t = new PlaybackTimeline(rate, channels, chunk, ORIGIN, ORIGIN);
        ByteBuffer out = buffer(chunk, channels), input = buffer(chunk, channels);
        long published = 0;
        for (long us = 0; us <= 300_000_000L; us += 3_000L) {
            int n;
            while ((n = t.fill(out, ORIGIN + us)) != 0) {
                eq(bytes, n, "full idle block");
                eq(published * 10_000L, t.emittedPtsUs(), "absolute PTS without 12ms drift");
                eq(0, out.getShort(0), "silence");
                published++;
                out.clear();
            }
            eq(us / 10_000L, published, "absolute block deadline");
        }
        eq(30_000, published, "five minutes");
        eq(0, t.realFrames(), "silence must not count as hardware reads");
        // Restore an entire accumulated real backlog in a batch at the same wall time.
        // Every stale block must be dropped, not replayed after five minutes of silence.
        for (int block = 0; block < 30_000; block++) {
            samples(input, chunk, channels, 10);
            t.accept(input, bytes);
            eq(0, t.fill(out, ORIGIN + 300_000_000L), "stale backlog not replayed");
            if (t.hasPending()) throw new AssertionError("stale input not consumed");
        }
        eq(300L * rate, t.realFrames(), "only actual batch frames counted");
        samples(input, chunk, channels, 100);
        t.accept(input, bytes);
        eq(bytes, t.fill(out, ORIGIN + 300_010_000L), "fresh PCM resumes");
        eq(300_000_000L, t.emittedPtsUs(), "recovery keeps session PTS");
        for (int f = 0; f < chunk; f++) for (int c = 0; c < channels; c++)
            eq(100 + f + c * 1000, out.getShort((f * channels + c) * 2), "fresh payload");
    }

    private static void partialAndOverlap(int rate, int channels) {
        int chunk = rate / 100, half = chunk / 2, bpf = channels * 2;
        PlaybackTimeline t = new PlaybackTimeline(rate, channels, chunk, ORIGIN, ORIGIN);
        ByteBuffer in = buffer(chunk, channels), out = buffer(chunk, channels);
        samples(in, half, channels, 100);
        t.accept(in, half * bpf);
        eq(0, t.fill(out, ORIGIN + 2_000), "partial read retained");
        eq(chunk * bpf, t.fill(out, ORIGIN + 12_000), "deadline completes partial with silence");
        for (int f = 0; f < chunk; f++) for (int c = 0; c < channels; c++)
            eq(f < half ? 100 + f + c * 1000 : 0,
                    out.getShort((f * channels + c) * 2), "partial content then silence");
        out.clear();
        // This read straddles the already published silent suffix.
        samples(in, chunk, channels, 200);
        t.accept(in, chunk * bpf);
        eq(0, t.fill(out, ORIGIN + 13_000), "overlap trimmed; suffix retained");
        samples(in, chunk - half, channels, 300);
        t.accept(in, (chunk - half) * bpf);
        eq(chunk * bpf, t.fill(out, ORIGIN + 19_000), "two partial reads concatenate");
        for (int f = 0; f < chunk; f++) for (int c = 0; c < channels; c++)
            eq((f < half ? 200 + chunk - half + f : 300 + f - half) + c * 1000,
                    out.getShort((f * channels + c) * 2), "explicit read/trim byte offsets");
        // Normal end emits only the valid tail; no artificial full block.
        out.clear();
        samples(in, 7, channels, 400);
        t.accept(in, 7 * bpf);
        eq(0, t.fill(out, ORIGIN + 21_000), "tail retained");
        eq(7 * bpf, t.finish(), "normal stop partial");
        eq(0, t.finish(), "finish idempotent");
    }

    private static void hardwareAndStart(int rate, int channels) {
        int chunk = rate / 100, bpf = channels * 2;
        PlaybackTimeline t = new PlaybackTimeline(rate, channels, chunk, ORIGIN, ORIGIN + 20_000);
        ByteBuffer in = buffer(chunk, channels), out = buffer(chunk, channels);
        eq(0, t.fill(out, ORIGIN + 9_999), "no premature deadline");
        eq(chunk * bpf, t.fill(out, ORIGIN + 10_000), "silent mixed start initialized");
        eq(0, t.emittedPtsUs(), "session origin, not uninitialized hardware zero");
        out.clear();
        if (!t.observe(ORIGIN + 30_000, ORIGIN + 30_000, chunk)) throw new AssertionError("timestamp rejected");
        samples(in, chunk, channels, 500);
        t.accept(in, chunk * bpf);
        eq(chunk * bpf, t.fill(out, ORIGIN + 30_000), "hardware mapped gap");
        eq(0, out.getShort(0), "gap silence");
        if (!t.hasPending()) throw new AssertionError("future PCM lost");
        out.clear();
        eq(chunk * bpf, t.fill(out, ORIGIN + 30_000), "mapped real PCM");
        eq(20_000, t.emittedPtsUs(), "mapped session frame");
        eq(500, out.getShort(0), "mapped payload");
        eq(chunk, t.realFrames(), "gap excluded from hardware frames");
        if (t.observe(ORIGIN + 40_000, ORIGIN + 40_000, chunk)) throw new AssertionError("repeated hardware frame accepted");
        if (t.observe(ORIGIN + 40_000, ORIGIN + 1_000_000, chunk * 2)) throw new AssertionError("future timestamp accepted");
    }

    private static void eq(long expected, long actual, String label) {
        checks++;
        if (expected != actual) throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }
}
