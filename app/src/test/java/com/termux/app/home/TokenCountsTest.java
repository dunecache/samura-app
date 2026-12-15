package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;

/**
 * {@link TokenCounts#format(long)}: compact context token counts for
 * #27. Counts under 1000 stay exact, K/M/B tiers carry one decimal
 * with a trailing ".0" trimmed, and rounding overflow promotes to
 * the next tier ("1M", never "1000K"). Robolectric runner follows
 * the existing home-test pattern.
 */
@RunWith(RobolectricTestRunner.class)
public class TokenCountsTest {

    @Test
    public void nonPositiveCountsRenderZero() {
        assertEquals("0", TokenCounts.format(0));
        assertEquals("0", TokenCounts.format(-1));
        assertEquals("0", TokenCounts.format(-1048576));
        assertEquals("0", TokenCounts.format(Long.MIN_VALUE));
    }

    @Test
    public void countsUnder1000StayExact() {
        assertEquals("1", TokenCounts.format(1));
        assertEquals("42", TokenCounts.format(42));
        assertEquals("999", TokenCounts.format(999));
    }

    @Test
    public void thousandsTierUsesOneDecimalWithDotZeroTrimmed() {
        assertEquals("1K", TokenCounts.format(1000));
        // 1024-scale: 1.024K rounds to 1.0K, trimmed.
        assertEquals("1K", TokenCounts.format(1024));
        // 7959 = 7.959K rounds to 8.0K, trimmed (the #27 example).
        assertEquals("8K", TokenCounts.format(7959));
        assertEquals("24.3K", TokenCounts.format(24300));
        assertEquals("999.9K", TokenCounts.format(999949));
    }

    @Test
    public void roundingOverflowPromotesToNextTier() {
        // 999950 = 999.95K rounds to 1000.0K: promote, never "1000K".
        assertEquals("1M", TokenCounts.format(999950));
        assertEquals("1M", TokenCounts.format(999999));
        assertEquals("1B", TokenCounts.format(999950000));
    }

    @Test
    public void millionsTier() {
        assertEquals("1M", TokenCounts.format(1000000));
        // 1048576 is the 1024-scale context size from #22 fixtures.
        assertEquals("1M", TokenCounts.format(1048576));
        assertEquals("1.5M", TokenCounts.format(1500000));
        assertEquals("24.3M", TokenCounts.format(24300000));
    }

    @Test
    public void billionsTier() {
        assertEquals("1B", TokenCounts.format(1000000000L));
        assertEquals("2.5B", TokenCounts.format(2500000000L));
        assertEquals("12B", TokenCounts.format(12000000000L));
    }

    @Test
    public void halfUpRoundingBoundaries() {
        // .05 of a tier rounds up; just below it rounds down.
        assertEquals("1.1K", TokenCounts.format(1050));
        assertEquals("1K", TokenCounts.format(1049));
        assertEquals("1.5M", TokenCounts.format(1500000));
        assertEquals("2M", TokenCounts.format(1950000));
        assertEquals("1.9M", TokenCounts.format(1949999));
    }
}
