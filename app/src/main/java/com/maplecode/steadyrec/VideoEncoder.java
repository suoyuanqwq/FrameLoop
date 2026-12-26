package com.maplecode.steadyrec;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaCodecInfo.VideoCapabilities.PerformancePoint;
import android.media.MediaFormat;
import android.util.Log;
import android.util.Range;
import android.view.Surface;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;

/** Vendor codec capability negotiation. Real-time hardware candidates take priority over software. */
final class VideoEncoder implements AutoCloseable {
    private static final String TAG = "SteadyVideo";
    private static final int MAX_HW_TRIALS = 12, MAX_SW_TRIALS = 4;
    final MediaCodec codec;
    final Surface surface;
    final RecordingConfig config;
    final String name;
    final boolean hardware, fpsLimitRequested;

    private VideoEncoder(MediaCodec codec, Surface surface, Candidate c, boolean fpsLimitRequested) {
        this.codec = codec;
        this.surface = surface;
        config = c.config;
        hardware = c.cap.hardware;
        name = c.cap.name;
        this.fpsLimitRequested = fpsLimitRequested;
    }

    interface Cancel { boolean requested(); }

    private static final class Capability {
        final String mime, name;
        final boolean hardware;
        final MediaCodecInfo.VideoCapabilities video;
        final MediaCodecInfo.EncoderCapabilities encoder;
        Capability(MediaCodecInfo info, String mime, MediaCodecInfo.CodecCapabilities type) {
            this.mime = mime;
            name = info.getName();
            hardware = info.isHardwareAccelerated();
            video = type.getVideoCapabilities();
            encoder = type.getEncoderCapabilities();
        }
    }

    private static final class Candidate {
        final Capability cap;
        final RecordingConfig config;
        Candidate(Capability cap, RecordingConfig config) { this.cap = cap; this.config = config; }
    }

    private static final Map<String, List<Capability>> CATALOG = new HashMap<>();

    private static synchronized List<Capability> capabilities(String mime) {
        List<Capability> cached = CATALOG.get(mime);
        if (cached == null) {
            cached = new ArrayList<>();
            addCapabilities(cached, new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos(), mime);
            CATALOG.put(mime, cached);
        }
        return cached;
    }

    /** Capability-only suggestion, not a guarantee that a vendor codec will configure/start.
     * Uses precisely the same candidate ordering as open; never allocates a codec or Surface.
     * Vendor catalog failures may propagate to the caller. */
    static RecordingConfig preview(RecordingConfig request) {
        List<Candidate> candidates = candidates(request, () -> false);
        return candidates.isEmpty() ? null : candidates.get(0).config;
    }

    private static List<Candidate> candidates(RecordingConfig request, Cancel cancel) {
        List<Capability> caps = new ArrayList<>(capabilities(request.mime));
        if (request.adaptive && RecordingConfig.HEVC.equals(request.mime)) caps.addAll(capabilities(RecordingConfig.AVC));
        Map<Capability, Integer> scores = new HashMap<>();
        for (Capability cap : caps) scores.put(cap, confidence(cap, request));
        // Sort a private list, never mutate cached capabilities (preview can run concurrently).
        caps.sort((a, b) -> a.mime.equals(b.mime) ? Integer.compare(scores.get(b), scores.get(a))
                : a.mime.equals(request.mime) ? -1 : 1);
        List<CapturePolicy.SizeRate> variants = CapturePolicy.variants(request.width, request.height, request.fps, request.adaptive);
        List<Candidate> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (boolean hardware : new boolean[]{true, false}) {
            int count = 0;
            int limit = hardware ? MAX_HW_TRIALS : MAX_SW_TRIALS;
            profiles: for (CapturePolicy.SizeRate size : variants) {
                for (int ratePass = 0; ratePass < (request.adaptive ? 2 : 1); ratePass++) {
                    for (Capability cap : caps) {
                        if (cancel.requested()) return result;
                        if (cap.hardware != hardware) continue;
                        Candidate c = select(cap, size, request, ratePass == 0 ? request.rateMode : 1 - request.rateMode);
                        if (c == null || !seen.add(key(c))) continue;
                        if (count++ >= limit) break profiles;
                        result.add(c);
                    }
                }
            }
        }
        return result;
    }

    private static String key(Candidate c) {
        RecordingConfig p = c.config;
        return c.cap.name + "/" + p.mime + "/" + p.width + "/" + p.height + "/" + p.fps + "/" + p.bitrate + "/" + p.rateMode;
    }

    static VideoEncoder open(RecordingConfig request, Cancel cancel) throws IOException {
        List<Candidate> candidates = candidates(request, cancel);
        Exception last = null;
        for (Candidate c : candidates) {
            for (int hints = 2; hints >= (request.adaptive ? 0 : 1); hints--) {
                if (cancel.requested()) throw new IOException(AppLanguage.text(R.string.engine_recording_cancelled));
                try {
                    return start(c, hints);
                } catch (IOException | RuntimeException failure) {
                    Log.w(TAG, "Codec initialization failed: " + key(c) + " (hints=" + hints + ")", failure);
                    last = failure;
                }
            }
        }
        if (cancel.requested()) throw new IOException(AppLanguage.text(R.string.engine_recording_cancelled));
        if (candidates.isEmpty()) throw new IOException(AppLanguage.text(R.string.engine_video_unsupported));
        throw new IOException(AppLanguage.text(R.string.engine_video_start_failed), last);
    }

    private static void addCapabilities(List<Capability> out, MediaCodecInfo[] all, String mime) {
        for (MediaCodecInfo info : all) {
            if (!info.isEncoder() || info.isAlias()) continue;
            try {
                MediaCodecInfo.CodecCapabilities type = info.getCapabilitiesForType(mime);
                if (type.getVideoCapabilities() == null || type.getEncoderCapabilities() == null) continue;
                for (int format : type.colorFormats) {
                    if (format == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) {
                        out.add(new Capability(info, mime, type));
                        break;
                    }
                }
            } catch (IllegalArgumentException unsupportedType) { /* most listed encoders do not handle this MIME */ }
        }
    }

    private static int confidence(Capability cap, RecordingConfig request) {
        if (!cap.hardware) return 0;
        try {
            int w = CapturePolicy.align(CapturePolicy.normalizePixels(request.width), cap.video.getWidthAlignment(), request.adaptive);
            int h = CapturePolicy.align(CapturePolicy.normalizePixels(request.height), cap.video.getHeightAlignment(), request.adaptive);
            if (w <= 0 || h <= 0 || !cap.video.areSizeAndRateSupported(w, h, request.fps)) return 0;
            List<PerformancePoint> points = cap.video.getSupportedPerformancePoints();
            if (points != null && !points.isEmpty()) {
                PerformancePoint target = new PerformancePoint(w, h, request.fps);
                for (PerformancePoint point : points) if (point.covers(target)) return 2;
            }
            Range<Double> measured = cap.video.getAchievableFrameRatesFor(w, h);
            return measured != null && measured.getUpper() >= request.fps ? 1 : 0;
        } catch (RuntimeException vendor) { return 0; }
    }

    private static Candidate select(Capability cap, CapturePolicy.SizeRate size, RecordingConfig request, int mode) {
        try {
            int w = CapturePolicy.align(CapturePolicy.normalizePixels(size.width), cap.video.getWidthAlignment(), request.adaptive);
            int h = CapturePolicy.align(CapturePolicy.normalizePixels(size.height), cap.video.getHeightAlignment(), request.adaptive);
            if (w == 0 || h == 0) return null;
            if (!cap.hardware && !CapturePolicy.softwareBudget(w, h, size.fps)) return null;
            // Query the exact orientation that configure() will receive. A positive
            // (h,w) query does NOT prove (w,h) works; no rotated-report OR shortcut.
            // Adaptive mode can try smaller directly-supported canvases instead.
            if (!cap.video.areSizeAndRateSupported(w, h, size.fps)) return null;
            if (!cap.encoder.isBitrateModeSupported(androidRate(mode))) return null;
            Range<Integer> bps = cap.video.getBitrateRange();
            int low = Math.max(500_000, bps.getLower());
            int high = Math.min(160_000_000, bps.getUpper());
            if (low > high) return null;
            int selectedBps = Math.max(low, Math.min(high, request.bitrate));
            if (!request.adaptive && selectedBps != request.bitrate) return null;
            return new Candidate(cap, new RecordingConfig(w, h, size.fps, selectedBps, cap.mime, mode,
                    request.keyInterval, request.audioSource, request.adaptive, request.audioPackage));
        } catch (RuntimeException vendorRange) {
            Log.d(TAG, "Skipped invalid codec range for " + cap.name, vendorRange);
            return null;
        }
    }

    private static int androidRate(int mode) {
        return mode == RecordingConfig.RATE_CBR ? MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                : MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR;
    }

    private static VideoEncoder start(Candidate c, int hints) throws IOException {
        RecordingConfig p = c.config;
        MediaFormat format = MediaFormat.createVideoFormat(p.mime, p.width, p.height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, p.bitrate);
        format.setInteger(MediaFormat.KEY_BITRATE_MODE, androidRate(p.rateMode));
        format.setInteger(MediaFormat.KEY_FRAME_RATE, p.fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, p.keyInterval);
        if (hints > 0) format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, p.fps);
        if (hints > 1) {
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0); // also the platform default
            format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        }
        MediaCodec codec = MediaCodec.createByCodecName(c.cap.name);
        Surface surface = null;
        boolean started = false;
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = codec.createInputSurface();
            codec.start();
            started = true;
            return new VideoEncoder(codec, surface, c, hints > 0);
        } finally {
            if (!started) {
                releaseCodec(codec, false);
                if (surface != null) surface.release();
            }
        }
    }

    static void releaseCodec(MediaCodec codec, boolean started) {
        if (started) try { codec.stop(); } catch (RuntimeException e) { Log.w(TAG, "Codec stop", e); }
        try { codec.release(); } catch (RuntimeException e) { Log.w(TAG, "Codec release", e); }
    }

    @Override public void close() {
        releaseCodec(codec, true);
        try { surface.release(); } catch (RuntimeException e) { Log.w(TAG, "Surface release", e); }
    }
}
