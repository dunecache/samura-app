package com.termux.app.home;

import com.termux.app.backend.AgentSessionInfo;

import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link ActiveSessionGuard}: the delete-reset and poll-adoption
 * decisions for #20 review. The sheet/timeline wiring itself is
 * Activity code; every decision it delegates to is covered here.
 */
@RunWith(RobolectricTestRunner.class)
public class ActiveSessionGuardTest {

    private static List<AgentSessionInfo> snapshot(String... ids) {
        List<AgentSessionInfo> out = new java.util.ArrayList<>();
        for (String id : ids) {
            out.add(new AgentSessionInfo(id, "/work", null, ""));
        }
        return out;
    }

    @Test
    public void truncatedSnapshotDuringSwitchDoesNotReset() {
        // Regression: user switched to ses_target (UI active), its
        // load is still in flight so the backend still names the
        // previous session, and the refreshed snapshot is truncated
        // (target beyond the fetched pages / page-2 error fallback).
        // The old rule (active absent && backendActive != active)
        // reset here and wedged the poll on previousId == target.
        List<AgentSessionInfo> truncated = snapshot("ses_prev", "ses_newer");
        assertFalse(ActiveSessionGuard.shouldResetAfterDelete(
                "ses_target", null, truncated, "ses_prev"));
        // Even with a stale pending-delete marker for some other
        // session, a switch target must never qualify.
        assertFalse(ActiveSessionGuard.shouldResetAfterDelete(
                "ses_target", "ses_other", truncated, "ses_prev"));
        // And when the backend-active previous session is itself
        // beyond the truncated pages.
        assertFalse(ActiveSessionGuard.shouldResetAfterDelete(
                "ses_target", null, truncated, "ses_prev_beyond"));
    }

    @Test
    public void genuineActiveDeleteResets() {
        // Tap-delete on the shown session; backend evicted it (active
        // cleared at the eviction snapshot, then replaced by a fresh
        // session this snapshot does not list yet).
        assertTrue(ActiveSessionGuard.shouldResetAfterDelete(
                "ses_a", "ses_a", snapshot("ses_b"), null));
        assertTrue(ActiveSessionGuard.shouldResetAfterDelete(
                "ses_a", "ses_a", snapshot("ses_b"), "ses_fresh"));
    }

    @Test
    public void pendingDeleteNotYetConfirmedDoesNotReset() {
        // Delete tapped but the backend still names the session
        // active (delete in flight, snapshot truncated it out):
        // resetting now would wedge if the delete then fails.
        assertFalse(ActiveSessionGuard.shouldResetAfterDelete(
                "ses_a", "ses_a", snapshot("ses_b"), "ses_a"));
        // Shown session still listed: nothing was evicted.
        assertFalse(ActiveSessionGuard.shouldResetAfterDelete(
                "ses_a", "ses_a", snapshot("ses_a", "ses_b"), null));
        // No tap recorded / different session tapped.
        assertFalse(ActiveSessionGuard.shouldResetAfterDelete(
                "ses_a", null, snapshot("ses_b"), null));
        assertFalse(ActiveSessionGuard.shouldResetAfterDelete(
                null, "ses_a", snapshot("ses_b"), null));
        assertFalse(ActiveSessionGuard.shouldResetAfterDelete(
                "ses_a", "ses_a", null, null));
        assertFalse(ActiveSessionGuard.shouldResetAfterDelete(
                "ses_a", "ses_a", Collections.<AgentSessionInfo>emptyList(),
                "ses_a"));
    }

    @Test
    public void statusTextPrecedenceUnchanged() {
        // Stopped / Working outrank everything (mockup parity).
        assertEquals("Stopped", ActiveSessionGuard.statusText(
                true, false, true, "No session", true, false));
        assertEquals("Working", ActiveSessionGuard.statusText(
                false, true, true, "No session", true, false));
        // A live backend status shows verbatim for a live session.
        assertEquals("acp ready", ActiveSessionGuard.statusText(
                false, false, false, "acp ready", false, true));
        // Starting while polling or without a session; Idle otherwise.
        assertEquals("Starting session", ActiveSessionGuard.statusText(
                false, false, false, "", true, false));
        assertEquals("Starting session", ActiveSessionGuard.statusText(
                false, false, false, "", false, false));
        assertEquals("Idle", ActiveSessionGuard.statusText(
                false, false, false, "", false, true));
        assertEquals("Idle", ActiveSessionGuard.statusText(
                false, false, false, null, false, true));
    }

    @Test
    @Ignore("CI bisect probe B")
    public void sessionStatusOutranksWorkingButNotStopped() {
        // #20: a scheduled retry / running compaction explains the stall,
        // so it replaces "Working" while in flight...
        assertEquals("Retrying (attempt 2)", ActiveSessionGuard.statusText(
                false, true, false, "", "Retrying (attempt 2)", false, true));
        assertEquals("Compacting context\u2026", ActiveSessionGuard.statusText(
                false, true, false, "acp ready", "Compacting context\u2026",
                false, true));
        // ...but Stop still wins instantly, and a failed compaction stays
        // visible after the prompt (until finish/cancel/switch clears it).
        assertEquals("Stopped", ActiveSessionGuard.statusText(
                true, true, false, "", "Retrying (attempt 2)", false, true));
        assertEquals("Compaction failed: boom", ActiveSessionGuard.statusText(
                false, false, false, "", "Compaction failed: boom", false, true));
        // Empty/null transient status falls through to the old precedence.
        assertEquals("Working", ActiveSessionGuard.statusText(
                false, true, false, "", null, false, true));
    }

    @Test
    public void staleNoSessionStatusClearsOnTransition() {
        // #26 regression: delete-active leaves lastStatus "No session".
        // Before clearing, it sticks to any later subline render...
        assertEquals("No session", ActiveSessionGuard.statusText(
                false, false, false, "No session", false, true));
        // ...but every session transition (switch, poll adoption,
        // explicit new) clears lastStatus in resetTimelineState, after
        // which the live session's subline is its own status again.
        assertEquals("Idle", ActiveSessionGuard.statusText(
                false, false, false, "", false, true));
        // Explicit-new adoption path: cleared status + poll running.
        assertEquals("Starting session", ActiveSessionGuard.statusText(
                false, false, false, "", true, true));
    }

    @Test
    public void intentionallySessionlessStillShowsNoSession() {
        // #26: clearing lastStatus (delete-reset calls
        // resetTimelineState before setting the flag) must not hide the
        // intentional state — the flag takes precedence while no
        // session is active, even with an empty lastStatus.
        assertEquals("No session", ActiveSessionGuard.statusText(
                false, false, true, "", false, false));
        assertEquals("No session", ActiveSessionGuard.statusText(
                false, false, true, "No session", false, false));
        // Once a session is active the flag no longer applies (callers
        // also clear it on switch/adoption).
        assertEquals("Idle", ActiveSessionGuard.statusText(
                false, false, true, "", false, true));
    }

    @Test
    public void pollAdoptionRequiresNoShownSession() {
        // Legitimate new-session adoption: nothing shown, backend
        // moved off the poll's previous id.
        assertTrue(ActiveSessionGuard.shouldAdoptPolled(
                null, "ses_fresh", "ses_prev"));
        assertTrue(ActiveSessionGuard.shouldAdoptPolled(
                null, "ses_fresh", null));
        // Regression (switch while poll in flight): once a session
        // is shown, the poll must never adopt over it.
        assertFalse(ActiveSessionGuard.shouldAdoptPolled(
                "ses_chosen", "ses_fresh", "ses_prev"));
        // Unchanged backend id / no backend id: keep poll waiting.
        assertFalse(ActiveSessionGuard.shouldAdoptPolled(
                null, "ses_prev", "ses_prev"));
        assertFalse(ActiveSessionGuard.shouldAdoptPolled(
                null, null, "ses_prev"));
    }
}
