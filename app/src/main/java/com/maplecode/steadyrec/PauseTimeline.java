package com.maplecode.steadyrec;

import java.util.ArrayList;

/** Maps continuous capture time to kept media time. All methods are called from the recording worker. */
final class PauseTimeline {
    static final long DROP = -1L;
    private final ArrayList<Cut> cuts = new ArrayList<>();
    private long opening = DROP;

    private static final class Cut {
        final long from, through, removed;
        Cut(long from, long through, long removed) {
            this.from = from;
            this.through = through;
            this.removed = removed;
        }
    }

    void pause(long rawUs) {
        if (!paused()) opening = rawUs;
    }

    boolean paused() { return opening != DROP; }

    void resume(long rawUs) {
        if (!paused()) return;
        long end = Math.max(rawUs, opening);
        long previous = cuts.isEmpty() ? 0 : cuts.get(cuts.size() - 1).removed;
        if (end > opening) cuts.add(new Cut(opening, end, previous + end - opening));
        opening = DROP;
    }

    /** endUs is exclusive and allows discarding an AAC frame that crosses a cut boundary. */
    long sample(long startUs, long endUs) {
        if (paused() && endUs > opening) return DROP;
        int i = firstCutEndingAfter(startUs);
        if (i < cuts.size() && endUs > cuts.get(i).from) return DROP;
        return startUs - (i == 0 ? 0 : cuts.get(i - 1).removed);
    }

    long duration(long rawUs) {
        if (paused()) rawUs = Math.min(rawUs, opening);
        int i = firstCutEndingAfter(rawUs);
        if (i < cuts.size()) rawUs = Math.min(rawUs, cuts.get(i).from);
        return Math.max(0, rawUs - (i == 0 ? 0 : cuts.get(i - 1).removed));
    }

    private int firstCutEndingAfter(long rawUs) {
        int lo = 0, hi = cuts.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cuts.get(mid).through <= rawUs) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }
}
