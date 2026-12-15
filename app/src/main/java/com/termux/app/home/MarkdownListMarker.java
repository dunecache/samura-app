package com.termux.app.home;

/**
 * Pure list-marker prefix and hanging-indent math for markdown list
 * items (#39), extracted following the {@link MarkdownParser} /
 * {@link TokenCounts} precedent so the geometry decision is
 * unit-testable without Android views. The Activity measures the
 * prefix with its paint and applies the margins via
 * {@code LeadingMarginSpan.Standard(first, rest)}.
 *
 * <p>Android {@code LeadingMarginSpan} semantics: the margin shifts
 * the line's start right by that many px from the text view's left
 * edge -- {@code first} for the first line only, {@code rest} for
 * every subsequent (wrapped or hard-newline) line. The old
 * (#28 fix round 1) geometry used {@code Standard(-markerWidth,
 * markerWidth)}: the first line started {@code markerWidth} px LEFT
 * of the edge, so the marker prefix itself -- exactly
 * {@code markerWidth} px wide -- occupied {@code [-markerWidth, 0]}
 * and was clipped away entirely (the markdown TextView has zero left
 * padding), leaving bullet/number/task glyphs invisible and the item
 * text starting at the edge while wraps sat indented under nothing.
 *
 * <p>Correct hanging indent: first-line margin {@code 0} puts the
 * marker at the left edge (visible) and the item text immediately
 * after it at {@code markerWidth}; rest margin {@code markerWidth}
 * aligns every wrapped line under that item text. The first margin
 * must never be negative.
 */
public final class MarkdownListMarker {

    private MarkdownListMarker() {
    }

    /** Marker text prepended to a list item: task glyphs for task
     *  items (checked wins the filled box), {@code "<number>.  "} for
     *  ordered items, a bullet otherwise. Two trailing spaces separate
     *  the marker from the item text. */
    public static String prefix(boolean task, boolean checked,
                                boolean ordered, int number) {
        if (task) {
            return checked ? "\u2611  " : "\u2610  ";
        }
        if (ordered) {
            return number + ".  ";
        }
        return "\u2022  ";
    }

    /** First-line leading margin in px: always {@code 0} -- the marker
     *  sits at the item start (the text view's left edge), visible.
     *  Never negative: a negative first margin draws the marker left
     *  of the clip edge (#39). */
    public static int firstLineMarginPx(int markerWidthPx) {
        return 0;
    }

    /** Subsequent-line leading margin in px: the measured marker width,
     *  clamped at {@code 0}, so wrapped lines align under the item
     *  text (which starts at {@code markerWidth} on the first line,
     *  right after the marker). */
    public static int restLineMarginPx(int markerWidthPx) {
        return Math.max(0, markerWidthPx);
    }
}
