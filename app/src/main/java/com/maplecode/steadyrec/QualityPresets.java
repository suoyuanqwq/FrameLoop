package com.maplecode.steadyrec;

/** Resolution and mobile-friendly video bitrate estimates, independent of Android UI/codec support. */
final class QualityPresets {
    // Indices match the existing saved resolution settings.
    static final int NATIVE = 0, P720 = 1, P1080 = 2, P1440 = 3, CUSTOM = 4;
    static final int ECONOMY = 0, RECOMMENDED = 1, HIGH = 2, TIER_COUNT = 3;
    /** Suggestions deliberately stay within common phone-recorder territory. Manual input can be higher. */
    static final int MAX_SUGGESTED_TENTHS = 120;
    private static final int[] RESOLUTION_PIXELS = {0, 720, 1080, 1440};
    // H.264, 16:9, 1080p30. Smaller/60fps/HEVC devices scale down from here.
    private static final int[] MOBILE_AVC_1080P30 = {3, 5, 8};
    // Previous release's desktop-like suggestions, used only for a one-time migration of saved values.
    private static final int[] LEGACY_AVC_1080P30 = {6, 10, 15};
    private static final int LEGACY_MAX_SUGGESTED_TENTHS = 1600;
    private static final double ECONOMY_RATE_EXPONENT = Math.log(1.5) / Math.log(2);
    private static final double QUALITY_RATE_EXPONENT = Math.log(1.6) / Math.log(2);

    enum Profile {
        ECONOMY_720P30(P720, 30, ECONOMY),
        BALANCED_1080P30(P1080, 30, RECOMMENDED),
        HIGH_1080P60(P1080, 60, HIGH);

        final int resolution, fps, bitrateTier;

        Profile(int resolution, int fps, int bitrateTier) {
            this.resolution = resolution;
            this.fps = fps;
            this.bitrateTier = bitrateTier;
        }
    }

    private QualityPresets() { }

    static int[] estimateSize(int screenWidth, int screenHeight, int resolution) {
        if (resolution == NATIVE || screenWidth <= 0 || screenHeight <= 0) {
            return new int[] {screenWidth, screenHeight};
        }
        int shortEdge = RESOLUTION_PIXELS[resolution];
        double aspect = (double) Math.max(screenWidth, screenHeight) / Math.min(screenWidth, screenHeight);
        int longEdge = (int) Math.min(Integer.MAX_VALUE, Math.round(shortEdge * aspect));
        return screenWidth <= screenHeight ? new int[] {shortEdge, longEdge} : new int[] {longEdge, shortEdge};
    }

    /** Returns three video bitrate estimates in tenths of a Mbps. Inputs have already been validated. */
    static int[] bitrateTenths(int width, int height, int fps, boolean hevc) {
        return calculate(width, height, fps, hevc, MOBILE_AVC_1080P30, MAX_SUGGESTED_TENTHS);
    }

    private static int[] legacyBitrateTenths(int width, int height, int fps, boolean hevc) {
        return calculate(width, height, fps, hevc, LEGACY_AVC_1080P30, LEGACY_MAX_SUGGESTED_TENTHS);
    }

    private static int[] calculate(int width, int height, int fps, boolean hevc,
                                   int[] avc1080p30, int maxTenths) {
        double pixels = Math.pow((double) width * height / (1920 * 1080), 0.85);
        double fpsRatio = fps / 30.0;
        double codecFactor = hevc ? 0.75 : 1.0;
        double qualityRate = Math.pow(fpsRatio, QUALITY_RATE_EXPONENT);
        int[] values = new int[TIER_COUNT];
        for (int tier = 0; tier < values.length; tier++) {
            double rate = tier == ECONOMY ? Math.pow(fpsRatio, ECONOMY_RATE_EXPONENT) : qualityRate;
            double mbps = avc1080p30[tier] * pixels * rate * codecFactor;
            long tenths = mbps < 2 ? Math.round(mbps * 10) : Math.round(mbps) * 10;
            values[tier] = (int) Math.max(5, Math.min(maxTenths, tenths));
        }
        return values;
    }

    /**
     * One-time compatibility for values saved by 1.10.x. Only an exact match to an old
     * suggested tier is changed, so a deliberate manual bitrate is left alone.
     */
    static int migrateLegacyBitrateTenths(int savedTenths, int width, int height, int fps, boolean hevc) {
        int[] legacy = legacyBitrateTenths(width, height, fps, hevc);
        int[] current = bitrateTenths(width, height, fps, hevc);
        for (int tier = 0; tier < TIER_COUNT; tier++) {
            if (savedTenths == legacy[tier]) return current[tier];
        }
        return savedTenths;
    }
}
