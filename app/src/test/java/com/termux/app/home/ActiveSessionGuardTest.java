package com.termux.app.home;

import com.termux.app.backend.AgentSessionInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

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
