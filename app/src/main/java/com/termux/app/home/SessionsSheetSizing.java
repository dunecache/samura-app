package com.termux.app.home;

/**
 * Pure height sizing for the sessions sheet (#38), extracted following
 * the {@link SessionTitle}/{@link TokenCounts} precedent so the
 * scroll-viewport bound is unit-testable without Android views.
 *
 * <p>The sheet's {@code ScrollView} must have a height bounded both by
 * its content (short lists open as compact sheets, with no blank slab)
 * and by a fraction of the screen (long lists open expanded at a max
 * height, with the surplus rows reachable by scrolling the viewport
 * instead of growing the sheet past the screen or collapsing it to a
 * peek height). A measured content height of zero (the measure pass
 * produced nothing usable) falls back to the max height so the sheet
 * never opens at zero height.
 */
public final class SessionsSheetSizing {

    /** Fraction of the screen height the sheet may occupy at most. */
    public static final float MAX_SCREEN_FRACTION = 0.85f;

    private SessionsSheetSizing() {
    }

    /** Max sheet height in px for a screen of {@code screenHeightPx} px;
     *  zero when the screen height is unknown (non-positive). */
    public static int maxHeightPx(int screenHeightPx) {
        if (screenHeightPx <= 0) return 0;
        return Math.round(screenHeightPx * MAX_SCREEN_FRACTION);
    }

    /**
     * Scroll-viewport height in px: the measured content height clamped
     * to at most {@link #maxHeightPx(int)}. A non-positive content height
     * yields the max height when the screen height is known, otherwise
     * zero (nothing sensible to show at); a non-positive screen height
     * passes a positive content height through unchanged.
     */
    public static int boundedHeightPx(int contentHeightPx, int screenHeightPx) {
        int max = maxHeightPx(screenHeightPx);
        if (max <= 0) return Math.max(0, contentHeightPx);
        if (contentHeightPx <= 0) return max;
        return Math.min(contentHeightPx, max);
    }
}
