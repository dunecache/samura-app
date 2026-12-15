package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;

/**
 * {@link RingView#percentFor(long, long)}: the single integer-percent
 * source shared by the ring arc, the ring center text, and the
 * context sheet title/bar (#22). Pure arithmetic, exercised here
 * without a view instance; Robolectric runner follows the existing
 * home-test pattern.
 */
@RunWith(RobolectricTestRunner.class)
public class RingViewTest {

    @Test
    public void percentForIsUnknownWhenSizeNotPositive() {
        // Before any usage (or a non-positive reported size) there is
        // no honest percentage: -1 renders track-only + em-dash.
        assertEquals(-1, RingView.percentFor(0, 0));
        assertEquals(-1, RingView.percentFor(5826, 0));
        assertEquals(-1, RingView.percentFor(5826, -1));
        assertEquals(-1, RingView.percentFor(0, -200000));
    }

    @Test
    public void percentForComputesRoundedIntegerPercent() {
        // spike/fixtures-config: 5826 of 1048576 = 0.56% -> 1.
        assertEquals(1, RingView.percentFor(5826, 1048576));
        // 9149 of 200000 = 4.57% -> 5.
        assertEquals(5, RingView.percentFor(9149, 200000));
        assertEquals(50, RingView.percentFor(100000, 200000));
        assertEquals(84, RingView.percentFor(84, 100));
        assertEquals(0, RingView.percentFor(0, 200000));
        assertEquals(100, RingView.percentFor(200000, 200000));
        // Rounding is half-up (Math.round), as the ring historically did.
        assertEquals(1, RingView.percentFor(1, 200));
        assertEquals(67, RingView.percentFor(2, 3));
        assertEquals(33, RingView.percentFor(1, 3));
    }

    @Test
    public void percentForClampsBeyondBounds() {
        // used > size (over-full snapshot) clamps to a full ring.
        assertEquals(100, RingView.percentFor(300, 200));
        assertEquals(100, RingView.percentFor(Long.MAX_VALUE, 200000));
        // Negative used clamps to empty, never a negative percent.
        assertEquals(0, RingView.percentFor(-50, 200));
    }
}
