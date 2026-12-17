package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class CloseConfirmTest {

    @Test public void firstBackShowsHint() {
        CloseConfirm c = new CloseConfirm();
        assertFalse(c.onBack(1000L));
    }

    @Test public void secondBackInsideWindowOpensDialogAndClearsLatch() {
        CloseConfirm c = new CloseConfirm();
        assertFalse(c.onBack(1000L));
        assertTrue(c.onBack(1500L));
        assertFalse(c.onBack(1600L));
        assertTrue(c.onBack(2000L));
    }

    @Test public void exactlyAtWindowBoundaryStillOpensDialog() {
        CloseConfirm c = new CloseConfirm();
        assertFalse(c.onBack(1000L));
        assertTrue(c.onBack(1000L + CloseConfirm.WINDOW_MS));
    }

    @Test public void expiredWindowShowsHintAgain() {
        CloseConfirm c = new CloseConfirm();
        assertFalse(c.onBack(1000L));
        assertFalse(c.onBack(1000L + CloseConfirm.WINDOW_MS + 1L));
        assertTrue(c.onBack(1000L + CloseConfirm.WINDOW_MS + 2L));
    }

    @Test public void resetReturnsToHint() {
        CloseConfirm c = new CloseConfirm();
        assertFalse(c.onBack(1000L));
        c.reset();
        assertFalse(c.onBack(1100L));
    }

    @Test public void freshFirstBackWithoutResetAfterDialogShowsHint() {
        CloseConfirm c = new CloseConfirm();
        assertFalse(c.onBack(0L));
        assertTrue(c.onBack(100L));
        c.reset();
        assertFalse(c.onBack(200L));
        assertTrue(c.onBack(300L));
    }
}
