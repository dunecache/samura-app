package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@link SessionTitle} (#24): placeholder detection and the short
 * header/heading display mapping.
 */
@RunWith(RobolectricTestRunner.class)
public class SessionTitleTest {

    @Test
    public void isoPlaceholderWithZIsDetected() {
        assertTrue(SessionTitle.isPlaceholder(
                "New session - 2026-12-15T13:45:52.416Z"));
    }

    @Test
    public void isoPlaceholderWithOffsetIsDetected() {
        assertTrue(SessionTitle.isPlaceholder(
                "New session - 2026-12-15T13:45:52+02:00"));
        assertTrue(SessionTitle.isPlaceholder(
                "New session - 2026-12-15T13:45:52.416+02:00"));
        assertTrue(SessionTitle.isPlaceholder(
                "New session - 2026-12-15T13:45:52"));
    }

    @Test
    public void nonPlaceholderTitlesAreNotDetected() {
        // Bare label and semantic titles starting alike are not placeholders.
        assertFalse(SessionTitle.isPlaceholder("New session"));
        assertFalse(SessionTitle.isPlaceholder("New session planning"));
        assertFalse(SessionTitle.isPlaceholder("New session ideas for spring"));
        // Prefix + non-timestamp remainder: a semantic title, verbatim.
        assertFalse(SessionTitle.isPlaceholder("New session - planning sprint"));
        assertFalse(SessionTitle.isPlaceholder("New session - 2026 goals"));
        assertFalse(SessionTitle.isPlaceholder("Greeting"));
        assertFalse(SessionTitle.isPlaceholder("Model identifier check"));
        assertFalse(SessionTitle.isPlaceholder("SAMURA23-A"));
    }

    @Test
    public void nullAndEmptyAreNotPlaceholders() {
        assertFalse(SessionTitle.isPlaceholder(null));
        assertFalse(SessionTitle.isPlaceholder(""));
    }

    @Test
    public void displayTitleMapsPlaceholderToShortLabel() {
        assertEquals("New session", SessionTitle.displayTitle(
                "New session - 2026-12-15T13:45:52.416Z"));
        assertEquals("New session", SessionTitle.displayTitle(
                "New session - 2026-12-15T13:45:52+02:00"));
    }

    @Test
    public void displayTitleKeepsOtherTitlesVerbatim() {
        assertEquals("Model identifier check",
                SessionTitle.displayTitle("Model identifier check"));
        assertEquals("New session planning",
                SessionTitle.displayTitle("New session planning"));
        assertEquals("New session", SessionTitle.displayTitle("New session"));
        assertEquals("", SessionTitle.displayTitle(""));
        assertNull(SessionTitle.displayTitle(null));
    }
}
