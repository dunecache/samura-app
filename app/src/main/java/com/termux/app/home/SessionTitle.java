package com.termux.app.home;

/**
 * Pure session-title display mapping for the home screen (#24), extracted
 * following the {@link ConfigChips}/{@link ActiveSessionGuard} precedent.
 *
 * <p>Fresh sessions list with a server placeholder title of the shape
 * {@code New session - <ISO-8601 timestamp>}. After the first prompt the
 * agent generates a semantic title, but until a {@code session/list}
 * refresh lands, the header/heading would show the full ISO placeholder
 * (wrapping to two lines in the heading). Header/heading surfaces map
 * the placeholder to the short {@link #PLACEHOLDER_DISPLAY} label; the
 * sessions sheet deliberately keeps the full placeholder verbatim so
 * multiple untitled sessions stay distinguishable there.
 */
public final class SessionTitle {

    /** Exact prefix of the agent's untitled-session placeholder. */
    private static final String PLACEHOLDER_PREFIX = "New session - ";

    /** Short label shown for placeholder titles in header/heading. */
    public static final String PLACEHOLDER_DISPLAY = "New session";

    private SessionTitle() {
    }

    /**
     * True only for the server placeholder shape
     * {@code New session - <timestamp>}: the exact prefix followed by an
     * ISO-8601-looking timestamp remainder (date, {@code T}, time; any
     * fraction/zone/offset suffix allowed). Semantic titles that merely
     * start with "New session" (e.g. "New session planning"), the bare
     * "New session" label, {@code null}/empty, and unrelated titles are
     * never placeholders.
     */
    public static boolean isPlaceholder(String title) {
        if (title == null || title.isEmpty()) return false;
        if (!title.startsWith(PLACEHOLDER_PREFIX)) return false;
        String remainder = title.substring(PLACEHOLDER_PREFIX.length());
        return remainder.matches(
                "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}.*");
    }

    /**
     * Display title for header/heading surfaces: placeholder titles map
     * to {@link #PLACEHOLDER_DISPLAY}; every other title (semantic,
     * empty, {@code null}) is returned verbatim so existing fallbacks
     * (short-id for missing titles) are untouched.
     */
    public static String displayTitle(String title) {
        return isPlaceholder(title) ? PLACEHOLDER_DISPLAY : title;
    }
}
