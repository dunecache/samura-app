package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;

/**
 * {@link SessionsSheetSizing} (#38): the sessions-sheet scroll viewport
 * is bounded by content when short (compact sheet, New session button
 * visible without scrolling) and by 85% of the screen when long (sheet
 * opens expanded at max height; surplus rows scroll inside the
 * viewport). Touch/dismiss behavior itself has no harness here --
 * on-device verification is deferred (see the #38 report).
 */
@RunWith(RobolectricTestRunner.class)
public class SessionsSheetSizingTest {

    @Test
    public void maxHeightIs85PercentOfScreenRounded() {
        assertEquals(850, SessionsSheetSizing.maxHeightPx(1000));
        assertEquals(851, SessionsSheetSizing.maxHeightPx(1001));
        assertEquals(0, SessionsSheetSizing.maxHeightPx(0));
        assertEquals(0, SessionsSheetSizing.maxHeightPx(-1080));
    }

    @Test
    public void shortContentPassesThroughUnclamped() {
        assertEquals(400, SessionsSheetSizing.boundedHeightPx(400, 1000));
        assertEquals(1, SessionsSheetSizing.boundedHeightPx(1, 1000));
    }

    @Test
    public void longContentIsCappedAtMaxHeight() {
        assertEquals(850, SessionsSheetSizing.boundedHeightPx(2000, 1000));
        assertEquals(850, SessionsSheetSizing.boundedHeightPx(850, 1000));
    }

    @Test
    public void unmeasuredContentFallsBackToMaxHeight() {
        // A zero/negative measure result must never open a zero-height
        // sheet while the screen height is known.
        assertEquals(850, SessionsSheetSizing.boundedHeightPx(0, 1000));
        assertEquals(850, SessionsSheetSizing.boundedHeightPx(-5, 1000));
    }

    @Test
    public void unknownScreenHeightPassesPositiveContentThrough() {
        assertEquals(400, SessionsSheetSizing.boundedHeightPx(400, 0));
        assertEquals(400, SessionsSheetSizing.boundedHeightPx(400, -1));
        assertEquals(0, SessionsSheetSizing.boundedHeightPx(0, 0));
        assertEquals(0, SessionsSheetSizing.boundedHeightPx(-5, -1));
    }
}
