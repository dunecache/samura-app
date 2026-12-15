package com.termux.app.home;

/**
 * Pure sticky-autoscroll decision state for the home timeline (#25),
 * extracted from {@code HomeActivity} so the follow/unstick rules are
 * unit-testable without a view (same pattern as {@link ConfigChips}).
 *
 * <p>Stickiness is explicit state, not sampled geometry: a fresh
 * screen, a sent prompt, and a session reset/switch all start stuck;
 * while stuck, every content change requests a scroll to the bottom
 * (coalesced to at most one pending request, so a burst of streamed
 * chunks posts a single runnable instead of racing the layout pass);
 * a user scroll away from the bottom unsticks and cancels any pending
 * programmatic scroll; a user scroll back to the bottom, or a
 * jump-to-latest tap, re-sticks. Programmatic scrolls never unstick:
 * the Activity feeds this helper user-scroll positions only while a
 * user touch-drag is in progress, and the pending-scroll runnable
 * re-checks {@link #isStuck()} before scrolling.
 *
 * <p>The pending latch mirrors the single stored scroll runnable the
 * Activity posts to the ScrollView: it is set when a content change
 * first requests a post, and cleared when that runnable runs
 * ({@link #onPendingScrollRun()}), when a user scroll-away cancels it,
 * or when jump-to-latest cancels it. A reset deliberately does not
 * clear the latch: a runnable already queued still scrolls to the
 * bottom and clears it when it runs, so the coming render coalesces
 * into that same queued scroll instead of posting a duplicate.
 *
 * <p>All calls happen on the main thread (the Activity's render and
 * scroll listeners), so no synchronization is needed.
 */
public final class BottomStick {

    private boolean mStuck = true;
    private boolean mScrollPending;

    /** Whether streaming content should keep the timeline pinned down. */
    public boolean isStuck() {
        return mStuck;
    }

    /** Whether a coalesced scroll-to-bottom runnable is currently queued. */
    public boolean hasPendingScroll() {
        return mScrollPending;
    }

    /**
     * Session reset / switch / adoption entry point: starts stuck so
     * the new session's timeline opens at its latest output. Any
     * already-queued scroll stays queued (and still correct: it
     * scrolls to the bottom of the new content); the next content
     * change coalesces into it instead of posting a second runnable.
     */
    public void resetToStuck() {
        mStuck = true;
    }

    /**
     * The timeline content changed (one render). Returns {@code true}
     * when the caller must post the stored scroll-to-bottom runnable
     * now; {@code false} when unstuck, when the timeline is empty, or
     * when a scroll is already pending — a burst of renders therefore
     * requests exactly one post, and the queued runnable scrolls to
     * wherever the bottom is when it finally runs.
     */
    public boolean onContentChanged(boolean timelineEmpty) {
        if (!mStuck || timelineEmpty || mScrollPending) return false;
        mScrollPending = true;
        return true;
    }

    /** The stored scroll runnable started running: release the latch. */
    public void onPendingScrollRun() {
        mScrollPending = false;
    }

    /**
     * A user-driven scroll (touch-drag) settled at the given position:
     * at the bottom re-sticks, anywhere else unsticks. Returns
     * {@code true} when this call cancelled a pending programmatic
     * scroll, in which case the caller must remove the stored
     * runnable from the view queue so no queued scroll fights the
     * gesture.
     */
    public boolean onUserScroll(boolean atBottom) {
        if (atBottom) {
            mStuck = true;
            return false;
        }
        mStuck = false;
        return cancelPendingScroll();
    }

    /**
     * Jump-to-latest tap: re-sticks and cancels any pending
     * programmatic scroll (the caller scrolls to the bottom directly).
     * Returns {@code true} when a pending scroll was cancelled and
     * the caller must dequeue the stored runnable.
     */
    public boolean onJumpToLatest() {
        mStuck = true;
        return cancelPendingScroll();
    }

    /**
     * Whether the jump-to-latest pill should show: unstuck, with a
     * non-empty timeline, and not already at the bottom.
     */
    public boolean shouldShowJumpPill(boolean timelineEmpty, boolean atBottom) {
        return !mStuck && !timelineEmpty && !atBottom;
    }

    private boolean cancelPendingScroll() {
        boolean cancelled = mScrollPending;
        mScrollPending = false;
        return cancelled;
    }
}
