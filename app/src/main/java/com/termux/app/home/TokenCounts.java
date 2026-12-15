package com.termux.app.home;

/**
 * Compact display formatting for context token counts (#27),
 * extracted from {@code HomeActivity} so the formatting boundaries
 * are unit-testable without a view (same pattern as
 * {@link RingView#percentFor}). Display-only: percent/ring math
 * keeps using the raw counts.
 *
 * <p>Counts under 1000 render exact; larger counts render in K/M/B
 * tiers with one decimal where it adds information, trimming a
 * trailing ".0": 7959 -&gt; "8K", 24300 -&gt; "24.3K",
 * 1048576 -&gt; "1M", 1500000 -&gt; "1.5M". Rounding is half-up in
 * integer tenths (no floating point, so tier boundaries are exact),
 * and a value that rounds up to 1000 of one tier promotes to the
 * next: 999950 -&gt; "1M", never "1000K". Non-positive counts render
 * "0" (callers keep their honest unknown-usage text for the
 * no-usage case; this formatter only ever sees reported counts).
 */
public final class TokenCounts {

    private static final long[] DIVISORS = {1_000L, 1_000_000L, 1_000_000_000L};
    private static final String[] SUFFIXES = {"K", "M", "B"};

    /** Tenths at which a tier overflows into the next (1000.0). */
    private static final long TIER_OVERFLOW_TENTHS = 10_000L;

    private TokenCounts() {
    }

    public static String format(long count) {
        if (count <= 0) return "0";
        if (count < 1_000L) return Long.toString(count);
        int tier = count < 1_000_000L ? 0 : count < 1_000_000_000L ? 1 : 2;
        long tenths = tenthsOf(count, DIVISORS[tier]);
        while (tenths >= TIER_OVERFLOW_TENTHS && tier < SUFFIXES.length - 1) {
            tier++;
            tenths = tenthsOf(count, DIVISORS[tier]);
        }
        long whole = tenths / 10;
        long fraction = tenths % 10;
        return fraction == 0
                ? whole + SUFFIXES[tier]
                : whole + "." + fraction + SUFFIXES[tier];
    }

    /** Count in tenths of its tier unit, rounded half-up, using only
     *  integer arithmetic decomposed so no intermediate overflows for
     *  any realistic token count (the remainder term stays below
     *  10 x the tier divisor). */
    private static long tenthsOf(long count, long divisor) {
        long whole = count / divisor;
        long remainder = count % divisor;
        long remainderTenths = (remainder * 10 + divisor / 2) / divisor;
        return whole * 10 + remainderTenths;
    }
}
