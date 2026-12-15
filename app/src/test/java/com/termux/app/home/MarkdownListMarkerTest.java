package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link MarkdownListMarker} (#39): marker prefixes for bullet /
 * ordered / task items and the hanging-indent margins applied via
 * {@code LeadingMarginSpan.Standard(first, rest)}. Regression focus:
 * the first-line margin must never be negative (the #28 geometry
 * {@code Standard(-markerWidth, markerWidth)} drew the marker at
 * {@code [-markerWidth, 0]} -- entirely left of the clip edge -- so
 * no bullet, number, or task glyph was visible). Visual confirmation
 * on device is deferred; this pins the extractable geometry.
 */
@RunWith(RobolectricTestRunner.class)
public class MarkdownListMarkerTest {

    @Test
    public void unorderedPrefixIsBulletWithTwoSpaces() {
        assertEquals("\u2022  ",
                MarkdownListMarker.prefix(false, false, false, 0));
    }

    @Test
    public void orderedPrefixCarriesTheItemNumber() {
        assertEquals("1.  ",
                MarkdownListMarker.prefix(false, false, true, 1));
        assertEquals("10.  ",
                MarkdownListMarker.prefix(false, false, true, 10));
        assertEquals("123.  ",
                MarkdownListMarker.prefix(false, false, true, 123));
    }

    @Test
    public void taskPrefixIsUncheckedOrCheckedBox() {
        assertEquals("\u2610  ",
                MarkdownListMarker.prefix(true, false, false, 0));
        assertEquals("\u2611  ",
                MarkdownListMarker.prefix(true, true, false, 0));
    }

    @Test
    public void taskPrefixWinsOverOrderedAndCheckedIgnoredOtherwise() {
        // Task check happens before ordered in the segment model; a
        // stray checked flag on a non-task item changes nothing.
        assertEquals("\u2611  ",
                MarkdownListMarker.prefix(true, true, true, 7));
        assertEquals("\u2022  ",
                MarkdownListMarker.prefix(false, true, false, 0));
    }

    @Test
    public void firstLineMarginIsZeroNeverNegative() {
        // Zero left padding on the markdown TextView: any negative
        // first margin clips the marker at the edge (#39 regression).
        int[] widths = {0, 1, 17, 42, 250};
        for (int width : widths) {
            assertEquals(0, MarkdownListMarker.firstLineMarginPx(width));
        }
        assertEquals(0, MarkdownListMarker.firstLineMarginPx(-17));
    }

    @Test
    public void restLineMarginAlignsWrappedLinesUnderItemText() {
        assertEquals(0, MarkdownListMarker.restLineMarginPx(0));
        assertEquals(17, MarkdownListMarker.restLineMarginPx(17));
        assertEquals(42, MarkdownListMarker.restLineMarginPx(42));
        // A bogus negative measurement clamps to no indent, never a
        // negative (left-clipping) margin.
        assertEquals(0, MarkdownListMarker.restLineMarginPx(-17));
    }

    @Test
    public void hangingIndentGeometryFirstLineMarkerThenTextColumn() {
        // With a real marker width: first line starts at the edge
        // (marker visible, item text after it at markerWidth), wrapped
        // lines start at markerWidth (under the item text).
        int markerWidth = 24;
        assertEquals(0, MarkdownListMarker.firstLineMarginPx(markerWidth));
        assertEquals(markerWidth,
                MarkdownListMarker.restLineMarginPx(markerWidth));
        assertTrue(MarkdownListMarker.firstLineMarginPx(markerWidth)
                < MarkdownListMarker.restLineMarginPx(markerWidth));
    }
}
