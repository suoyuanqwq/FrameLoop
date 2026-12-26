package com.maplecode.steadyrec;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import java.lang.reflect.Field;
import java.util.Map;

/** Runs the real preview/open selection against deterministic host capability doubles. */
public final class EncoderPolicyTest {
    private static final String TARGET = "org.example.target";
    private static RecordingConfig request(int w, int h, int fps, boolean adaptive) {
        return new RecordingConfig(w, h, fps, 12_000_000, RecordingConfig.AVC,
                RecordingConfig.RATE_VBR, 2, RecordingConfig.AUDIO_TARGET, adaptive, TARGET);
    }
    private static MediaCodecInfo cap(String name, boolean hw, int alignment, int w, int h) {
        MediaCodecInfo.VideoCapabilities v = new MediaCodecInfo.VideoCapabilities();
        v.alignment = alignment; v.maxWidth = w; v.maxHeight = h;
        return new MediaCodecInfo(name, hw, v);
    }
    private static void catalog(MediaCodecInfo... infos) throws Exception {
        MediaCodecList.infos = infos;
        Field f = VideoEncoder.class.getDeclaredField("CATALOG");
        f.setAccessible(true); ((Map<?, ?>) f.get(null)).clear();
        MediaCodec.creations = 0; MediaCodec.failName = null;
    }
    private static void check(boolean b, String what) { if (!b) throw new AssertionError(what); }
    private static void unchanged(RecordingConfig p, RecordingConfig r) {
        check(p.fps == r.fps && p.bitrate == r.bitrate && p.mime.equals(r.mime)
                && p.rateMode == r.rateMode && p.keyInterval == r.keyInterval
                && p.audioSource == r.audioSource && TARGET.equals(p.audioPackage)
                && p.adaptive == r.adaptive, "non-dimensional setting changed");
    }
    private static void same(RecordingConfig p, RecordingConfig q) {
        check(p.width == q.width && p.height == q.height, "preview/open dimensions differ");
        unchanged(p, q);
    }
    public static void main(String[] args) throws Exception {
        check(CapturePolicy.normalizePixels(2375) == 2374, "odd grid normalization");
        check(CapturePolicy.normalizePixels(64) == 64 && CapturePolicy.normalizePixels(7680) == 7680
                && CapturePolicy.normalizePixels(63) == 0 && CapturePolicy.normalizePixels(7681) == 0, "normalization bounds");
        check(CapturePolicy.align(1081, 8, false) == 0 && CapturePolicy.align(1081, 8, true) == 1080,
                "vendor strict alignment lost");
        // Hardware wins even when software is enumerated first; no codec allocation by preview.
        catalog(cap("sw", false, 2, 4096, 4096), cap("hw", true, 2, 4096, 4096));
        RecordingConfig r = request(1080, 2375, 30, false);
        RecordingConfig p = VideoEncoder.preview(r);
        check(p != null && p.width == 1080 && p.height == 2374, "1080x2375 unsupported");
        unchanged(p, r);
        check(MediaCodec.creations == 0, "preview allocated codec");
        int reads = MediaCodecList.reads;
        VideoEncoder.preview(r);
        check(MediaCodecList.reads == reads, "catalog not cached");
        try (VideoEncoder enc = VideoEncoder.open(r, () -> false)) {
            same(p, enc.config); check(enc.name.equals("hw"), "not hardware first");
        }
        // Strict mode will not quietly round to a larger vendor block, lower fps/bitrate or change mode.
        MediaCodecInfo block = cap("block", true, 16, 4096, 4096);
        catalog(block);
        check(VideoEncoder.preview(r) == null, "strict vendor alignment rounded");
        RecordingConfig even = request(1088, 2368, 60, false);
        block.type.getVideoCapabilities().maxFps = 30;
        check(VideoEncoder.preview(even) == null, "strict fps downgraded");
        block.type.getVideoCapabilities().maxFps = 60;
        block.type.getVideoCapabilities().maxBps = 8_000_000;
        check(VideoEncoder.preview(even) == null, "strict bitrate clamped");
        block.type.getVideoCapabilities().maxBps = 160_000_000;
        block.type.encoder.vbr = false;
        check(VideoEncoder.preview(even) == null, "strict mode changed");
        block.type.encoder.vbr = true;
        same(even, VideoEncoder.preview(even));
        // Landscape-only reporting is NOT evidence a portrait configure would work.
        catalog(cap("landscape", true, 2, 4096, 1920));
        check(VideoEncoder.preview(r) == null, "swapped capabilities falsely accept portrait");
        RecordingConfig landscape = request(2375, 1080, 30, false);
        p = VideoEncoder.preview(landscape);
        try (VideoEncoder enc = VideoEncoder.open(landscape, () -> false)) { same(p, enc.config); }
        RecordingConfig adaptive = request(1080, 2375, 30, true);
        p = VideoEncoder.preview(adaptive);
        check(p != null && p.width < p.height && p.height <= 1920, "adaptive direct orientation fallback");
        try (VideoEncoder enc = VideoEncoder.open(adaptive, () -> false)) { same(p, enc.config); }
        // A capability suggestion can fail at runtime; open must really try and fall through.
        catalog(cap("bad", true, 2, 4096, 4096), cap("good", true, 2, 4096, 4096));
        MediaCodec.failName = "bad";
        p = VideoEncoder.preview(r);
        try (VideoEncoder enc = VideoEncoder.open(r, () -> false)) {
            check(enc.name.equals("good"), "runtime failure did not fall through"); same(p, enc.config);
        }
        catalog(cap("sw", false, 2, 4096, 4096));
        check(VideoEncoder.preview(r) == null, "software budget bypass");
        try { VideoEncoder.open(r, () -> true); throw new AssertionError("cancel ignored"); }
        catch (java.io.IOException expected) { }
        System.out.println("PASS: pixel normalization, strict parameters/audio target, shared preview/open order, cache, orientation, hardware priority and runtime validation");
    }
}
