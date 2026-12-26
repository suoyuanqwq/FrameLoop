package com.maplecode.steadyrec;

/** Debounces transient content sizes before an orientation change rolls an MP4 segment. */
final class OrientationStability {
    private static final long STABLE_US = 300_000L;
    private int pending = OrientationPolicy.UNKNOWN;
    private long sinceUs;

    boolean changed(int width, int height, int contentWidth, int contentHeight, long nowUs) {
        if (!OrientationPolicy.differs(width, height, contentWidth, contentHeight)) {
            reset();
            return false;
        }
        int direction = OrientationPolicy.isLandscape(contentWidth, contentHeight)
                ? OrientationPolicy.LANDSCAPE : OrientationPolicy.PORTRAIT;
        if (direction != pending) {
            pending = direction;
            sinceUs = nowUs;
            return false;
        }
        return nowUs - sinceUs >= STABLE_US;
    }

    void reset() { pending = OrientationPolicy.UNKNOWN; }
}
