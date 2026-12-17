package com.termux.app.home;

/**
 * Two-step back-close latch: the first back arms the hint for
 * {@link #WINDOW_MS}; a second back inside the window asks for the
 * Cancel/Close dialog.
 */
public final class CloseConfirm {

    /** Maximum gap between the hint back and the confirming back. */
    public static final long WINDOW_MS = 2000L;

    private long mLatchAt = Long.MIN_VALUE;

    /** Returns false for the hint back, true when the dialog should open. */
    public boolean onBack(long nowMs) {
        boolean armed = mLatchAt != Long.MIN_VALUE
                && nowMs - mLatchAt <= WINDOW_MS;
        if (armed) {
            mLatchAt = Long.MIN_VALUE;
            return true;
        }
        mLatchAt = nowMs;
        return false;
    }

    /** Clears the latch, e.g. after Cancel or dismissing the dialog. */
    public void reset() {
        mLatchAt = Long.MIN_VALUE;
    }
}
