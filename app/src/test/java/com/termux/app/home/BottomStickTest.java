package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link BottomStick}: the sticky-autoscroll decision state for #25.
 * The Activity wiring (posting the stored runnable, touch tracking,
 * pill rendering) delegates every follow/unstick decision here; this
 * suite covers the burst coalescing that lost stickiness under the
 * old sample-geometry-per-render approach, unstick cancelling the
 * pending scroll, and re-sticking via bottom scroll, jump-to-latest,
 * and reset. Robolectric runner follows the existing home-test
 * pattern.
 */
@RunWith(RobolectricTestRunner.class)
public class BottomStickTest {

    @Test
    public void startsStuckWithNoPendingScroll() {
        BottomStick stick = new BottomStick();
        assertTrue(stick.isStuck());
        assertFalse(stick.hasPendingScroll());
    }

    @Test
    public void contentChangeWhileStuckRequestsOneCoalescedScroll() {
        BottomStick stick = new BottomStick();
        // First render after send: post the stored runnable.
        assertTrue(stick.onContentChanged(false));
        assertTrue(stick.hasPendingScroll());
        // Token burst: further renders before the runnable runs must
        // not queue more scrolls (at most one pending), and must not
        // lose stickiness just because geometry has not settled yet.
        for (int i = 0; i < 10; i++) {
            assertFalse("burst render " + i + " must coalesce",
                    stick.onContentChanged(false));
            assertTrue(stick.isStuck());
            assertTrue(stick.hasPendingScroll());
        }
        // The queued runnable runs, scrolls to the then-current bottom,
        // and releases the latch.
        stick.onPendingScrollRun();
        assertFalse(stick.hasPendingScroll());
        assertTrue(stick.isStuck());
        // The next chunk requests a fresh scroll.
        assertTrue(stick.onContentChanged(false));
        assertTrue(stick.hasPendingScroll());
    }

    @Test
    public void programmaticScrollLifecycleNeverUnsticks() {
        BottomStick stick = new BottomStick();
        // Repeated content -> queued scroll -> run cycles (the
        // Activity's own fullScroll) keep the timeline stuck: only a
        // user scroll may unstick.
        for (int i = 0; i < 5; i++) {
            assertTrue(stick.onContentChanged(false));
            stick.onPendingScrollRun();
            assertTrue(stick.isStuck());
        }
    }

    @Test
    public void emptyTimelineNeverRequestsScroll() {
        BottomStick stick = new BottomStick();
        assertFalse(stick.onContentChanged(true));
        assertFalse(stick.hasPendingScroll());
        assertTrue(stick.isStuck());
    }

    @Test
    public void userScrollAwayUnsticksAndCancelsPendingScroll() {
        BottomStick stick = new BottomStick();
        assertTrue(stick.onContentChanged(false));
        assertTrue(stick.hasPendingScroll());
        // Scrolling away reports the cancellation so the Activity
        // dequeues the stored runnable instead of letting it fire
        // mid-gesture.
        assertTrue(stick.onUserScroll(false));
        assertFalse(stick.isStuck());
        assertFalse(stick.hasPendingScroll());
        // While unstuck, streamed content no longer requests scrolls.
        assertFalse(stick.onContentChanged(false));
        assertFalse(stick.hasPendingScroll());
    }

    @Test
    public void userScrollAwayWithoutPendingScrollCancelsNothing() {
        BottomStick stick = new BottomStick();
        assertFalse(stick.onUserScroll(false));
        assertFalse(stick.isStuck());
        assertFalse(stick.hasPendingScroll());
        // A second scroll-away (deeper into history) is a no-op.
        assertFalse(stick.onUserScroll(false));
        assertFalse(stick.isStuck());
    }

    @Test
    public void userScrollToBottomResticks() {
        BottomStick stick = new BottomStick();
        stick.onUserScroll(false);
        assertFalse(stick.isStuck());
        assertFalse(stick.onUserScroll(true));
        assertTrue(stick.isStuck());
        // Re-stuck: the next streamed chunk follows again, and no
        // scroll was conjured by the restick itself.
        assertFalse(stick.hasPendingScroll());
        assertTrue(stick.onContentChanged(false));
    }

    @Test
    public void jumpToLatestResticksAndCancelsPendingScroll() {
        BottomStick stick = new BottomStick();
        // Queue a scroll, then unstick (which alone cancels it), then
        // jump: restuck, nothing pending, following resumes.
        assertTrue(stick.onContentChanged(false));
        assertTrue(stick.onUserScroll(false));
        assertFalse(stick.onJumpToLatest());
        assertTrue(stick.isStuck());
        assertFalse(stick.hasPendingScroll());
        assertTrue(stick.onContentChanged(false));

        // Jump while a scroll is genuinely pending (defensive path):
        // reports the cancellation so the caller dequeues the stored
        // runnable before scrolling directly.
        BottomStick pending = new BottomStick();
        assertTrue(pending.onContentChanged(false));
        assertTrue(pending.onJumpToLatest());
        assertTrue(pending.isStuck());
        assertFalse(pending.hasPendingScroll());
        assertTrue(pending.onContentChanged(false));
    }

    @Test
    public void resetResticksAfterUserScrolledAway() {
        BottomStick stick = new BottomStick();
        assertTrue(stick.onContentChanged(false));
        assertTrue(stick.onUserScroll(false));
        assertFalse(stick.isStuck());
        // Send / switch / adoption entry point: stuck again, and the
        // next render follows.
        stick.resetToStuck();
        assertTrue(stick.isStuck());
        assertFalse(stick.hasPendingScroll());
        assertTrue(stick.onContentChanged(false));
    }

    @Test
    public void resetWhileScrollPendingKeepsCoalescedScroll() {
        BottomStick stick = new BottomStick();
        assertTrue(stick.onContentChanged(false));
        stick.resetToStuck();
        assertTrue(stick.isStuck());
        // The already-queued runnable still owns the pending latch:
        // the reset render coalesces into it rather than double-posting.
        assertTrue(stick.hasPendingScroll());
        assertFalse(stick.onContentChanged(false));
        stick.onPendingScrollRun();
        assertTrue(stick.onContentChanged(false));
    }

    @Test
    public void jumpPillShowsOnlyWhenUnstuckWithUnseenContent() {
        BottomStick stick = new BottomStick();
        // Stuck: following already, never show the pill.
        assertFalse(stick.shouldShowJumpPill(false, false));
        assertFalse(stick.shouldShowJumpPill(false, true));
        assertFalse(stick.shouldShowJumpPill(true, false));
        // Unstuck with unseen newer content below: show.
        stick.onUserScroll(false);
        assertTrue(stick.shouldShowJumpPill(false, false));
        // Already at the bottom (e.g. programmatic settle): hide.
        assertFalse(stick.shouldShowJumpPill(false, true));
        // Empty timeline: nothing to jump to.
        assertFalse(stick.shouldShowJumpPill(true, false));
        assertFalse(stick.shouldShowJumpPill(true, true));
        // Re-stick hides it again.
        stick.onJumpToLatest();
        assertFalse(stick.shouldShowJumpPill(false, false));
    }

    @Test
    public void burstAfterUnstickNeverResticksImplicitly() {
        BottomStick stick = new BottomStick();
        stick.onUserScroll(false);
        for (int i = 0; i < 10; i++) {
            assertFalse(stick.onContentChanged(false));
            // Even a queued runnable that somehow still ran (Activity
            // guard) must not re-stick the timeline.
            stick.onPendingScrollRun();
            assertFalse(stick.isStuck());
            assertEquals(false, stick.shouldShowJumpPill(true, false));
            assertTrue(stick.shouldShowJumpPill(false, false));
        }
    }
}
