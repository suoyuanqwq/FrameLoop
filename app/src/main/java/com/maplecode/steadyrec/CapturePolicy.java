package com.maplecode.steadyrec;

import java.util.ArrayList;
import java.util.List;

/** Deterministic, platform-independent search order and storage budget. */
final class CapturePolicy {
    static final long MIB = 1024L * 1024L;
    static final long START_FREE_BYTES = 96L * MIB;
    private static final int[] SHORT_CAP = {2160, 1440, 1080, 900, 720, 540, 480, 360, 240};
    private static final int[] LONG_CAP = {4096, 3200, 2560, 2160, 1920, 1600, 1080, 800, 480};
    private static final int[] LOWER_RATES = {60, 48, 30, 24, 20, 15, 10};

    static final class SizeRate {
        final int width, height, fps;
        SizeRate(int width, int height, int fps) { this.width = width; this.height = height; this.fps = fps; }
    }

    private CapturePolicy() {}

    static List<SizeRate> variants(int width, int height, int fps, boolean adaptive) {
        List<SizeRate> out = new ArrayList<>();
        addSize(out, width, height, fps, adaptive, true);
        if (!adaptive) return out;
        List<SizeRate> sizes = new ArrayList<>();
        sizes.add(new SizeRate(width, height, fps));
        for (int i = 0; i < SHORT_CAP.length; i++) {
            double scale = Math.min(1d, Math.min((double) SHORT_CAP[i] / Math.min(width, height),
                    (double) LONG_CAP[i] / Math.max(width, height)));
            int w = Math.max(RecordingConfig.MIN_DIMENSION, (int) Math.floor(width * scale));
            int h = Math.max(RecordingConfig.MIN_DIMENSION, (int) Math.floor(height * scale));
            SizeRate last = sizes.get(sizes.size() - 1);
            if (w == last.width && h == last.height) continue;
            sizes.add(new SizeRate(w, h, fps));
            addSize(out, w, h, fps, true, true);
        }
        // Try a smaller canvas at >=30 fps before turning a motion preset into a low-rate slideshow.
        for (SizeRate s : sizes) addSize(out, s.width, s.height, fps, true, false);
        return out;
    }

    private static void addSize(List<SizeRate> out, int w, int h, int fps, boolean adaptive, boolean fast) {
        if (fast) out.add(new SizeRate(w, h, fps));
        if (adaptive) for (int f : LOWER_RATES) if (f < fps && (f >= 30) == fast) out.add(new SizeRate(w, h, f));
    }

    /** Basic 4:2:0 pixel-grid normalization, not a quality fallback. Preset/system
     * aspect calculations can produce odd dimensions (e.g. 1080x2375). Round down
     * by at most one pixel even in nonadaptive mode. Preview exposes that concrete
     * size to the UI. All other strict parameters remain exact; stricter vendor
     * alignment still requires adaptive=true. */
    static int normalizePixels(int requested) {
        if (requested < RecordingConfig.MIN_DIMENSION || requested > RecordingConfig.MAX_DIMENSION) return 0;
        return requested & ~1;
    }

    /** Vendor alignment: strict mode rejects further rounding beyond the basic
     * pixel grid. Adaptive mode may choose the nearest vendor-supported multiple. */
    static int align(int requested, int alignment, boolean adaptive) {
        if (alignment <= 0 || requested < RecordingConfig.MIN_DIMENSION) return 0;
        if (requested % alignment == 0) return requested;
        if (!adaptive) return 0;
        int down = requested - requested % alignment;
        int up = down + alignment;
        // Nearest supported multiple avoids changing the aspect on small custom canvases.
        if (down >= RecordingConfig.MIN_DIMENSION && (up > RecordingConfig.MAX_DIMENSION || requested - down <= up - requested)) return down;
        return up <= RecordingConfig.MAX_DIMENSION ? up : 0;
    }

    static boolean softwareBudget(int width, int height, int fps) {
        return Math.min(width, height) <= 720 && Math.max(width, height) <= 1920 && fps <= 30;
    }

    static long stopFreeBytes(int videoBitrate) {
        long nextSeconds = (long) videoBitrate * 4L / 8L;
        return Math.max(48L * MIB, Math.min(160L * MIB, 32L * MIB + nextSeconds));
    }
}
