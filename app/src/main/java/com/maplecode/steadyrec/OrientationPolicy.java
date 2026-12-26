package com.maplecode.steadyrec;

/** Orientation decisions for single-app capture; dimensions stay on the configured preset grid. */
final class OrientationPolicy {
    static final int UNKNOWN = 0, LANDSCAPE = 1, PORTRAIT = 2;

    private OrientationPolicy() {}

    static boolean isLandscape(int width, int height) {
        return width > 0 && height > 0 && width > height;
    }

    static boolean differs(int canvasWidth, int canvasHeight, int contentWidth, int contentHeight) {
        if (canvasWidth <= 0 || canvasHeight <= 0 || contentWidth <= 0 || contentHeight <= 0) return false;
        if (canvasWidth == canvasHeight || contentWidth == contentHeight) return false;
        return isLandscape(canvasWidth, canvasHeight) != isLandscape(contentWidth, contentHeight);
    }

    /**
     * Maps ActivityInfo.screenOrientation values. 0/6/8/11 are landscape,
     * 1/7/9/12 portrait; everything else may rotate or follows the user.
     */
    static int declaredHint(int[] orientations) {
        if (orientations == null) return UNKNOWN;
        boolean landscape = false, portrait = false;
        for (int value : orientations) {
            switch (value) {
                case 0: case 6: case 8: case 11: landscape = true; break;
                case 1: case 7: case 9: case 12: portrait = true; break;
                default: break;
            }
        }
        if (landscape == portrait) return UNKNOWN;
        return landscape ? LANDSCAPE : PORTRAIT;
    }

    static boolean shouldSwapForHint(int width, int height, int hint) {
        if (width <= 0 || height <= 0 || width == height) return false;
        return hint == LANDSCAPE ? !isLandscape(width, height)
                : hint == PORTRAIT && isLandscape(width, height);
    }
}
