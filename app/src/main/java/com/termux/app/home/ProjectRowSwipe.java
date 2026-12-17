package com.termux.app.home;

/**
 * Pure snap decision for the swipe-revealed project rows (#34): how far a
 * drag has to travel for the row to stay open vs spring back. No touch
 * events, no views — Android units only.
 */
public final class ProjectRowSwipe {

    /** Fraction of the reveal width a drag must pass to latch open. */
    public static final float OPEN_THRESHOLD = 0.5f;

    private ProjectRowSwipe() {
    }

    /** Clamps a raw drag delta to the revealable range. */
    public static int clampDx(float dx, int revealWidth) {
        if (revealWidth < 0) revealWidth = 0;
        if (dx < 0f) return 0;
        if (dx > revealWidth) return revealWidth;
        return Math.round(dx);
    }

    /** True when the drag (already clamped) should snap the row open. */
    public static boolean shouldOpen(float dx, int revealWidth) {
        return dx > revealWidth * OPEN_THRESHOLD;
    }

    /** True when the drag should snap the row back closed. */
    public static boolean shouldClose(float dx, int revealWidth) {
        return dx <= revealWidth * OPEN_THRESHOLD;
    }
}