package com.maplecode.steadyrec;

/** Position in the usable screen area, independent of resolution and orientation. */
final class FloatingPlacement {
    enum Side { NONE, LEFT, RIGHT }

    private FloatingPlacement() {}

    static Side dockSide(int x, int areaStart, int areaEnd, int width, int threshold) {
        int room = areaEnd - areaStart - width;
        if (room <= 0) return Side.NONE;
        int distance = clamp(x, areaStart, areaEnd, width) - areaStart;
        int edge = Math.min(Math.max(0, threshold), room / 3);
        if (distance <= edge) return Side.LEFT;
        if (room - distance <= edge) return Side.RIGHT;
        return Side.NONE;
    }

    static int dockX(Side side, int areaStart, int areaEnd, int width) {
        return side == Side.RIGHT ? Math.max(areaStart, areaEnd - width) : areaStart;
    }

    static int at(float fraction, int areaStart, int areaEnd, int windowSize) {
        int range = Math.max(0, areaEnd - areaStart - windowSize);
        return areaStart + Math.round(unit(fraction) * range);
    }

    static int clamp(int pixel, int areaStart, int areaEnd, int windowSize) {
        return Math.max(areaStart, Math.min(pixel, Math.max(areaStart, areaEnd - windowSize)));
    }

    static float fraction(int pixel, int areaStart, int areaEnd, int windowSize) {
        int range = areaEnd - areaStart - windowSize;
        return range <= 0 ? 0f : unit((pixel - areaStart) / (float) range);
    }

    private static float unit(float value) {
        return Float.isNaN(value) ? 0f : Math.max(0f, Math.min(1f, value));
    }
}
