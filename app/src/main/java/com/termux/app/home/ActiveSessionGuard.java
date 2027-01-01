package com.termux.app.home;

import com.termux.app.backend.AgentSessionInfo;

import java.util.List;

/**
 * Pure adoption/reset decisions for the home screen's active session
 * (#20 review), extracted from {@code HomeActivity} so the switch /
 * delete / poll interleavings are unit-testable without a view (same
 * pattern as {@link ConfigChips}).
 *
 * <p>Two hazards these rules close: (1) a truncated or
 * pagination-failed session snapshot that merely *omits* the session
 * being switched to must never reset the timeline — only a
 * tap-initiated delete of the currently shown session, confirmed by
 * the backend no longer naming it active, may do that; (2) the
 * new-session poll must never adopt a backend session over a session
 * the user has already switched to. {@link #statusText} (#26) holds
 * the subline precedence so a transition can clear stale status.
 */
public final class ActiveSessionGuard {

    private ActiveSessionGuard() {
    }

    /**
     * Whether the timeline must reset because the shown session was
     * deleted. All of: the shown session is the one the user tapped
     * Delete on ({@code pendingDeleteId} — set at tap time, cleared on
     * switch/failure/consume, so a switch-in-flight target can never
     * qualify); it is absent from this snapshot; and the backend no
     * longer names it active — either it cleared the active id
     * ({@code backendActiveId == null}, the delete-eviction instant)
     * or it moved to a fresh session that this snapshot does not list
     * yet. A snapshot that still lists the backend-active session, or
     * where the backend still names the shown session active (load
     * in flight / delete not yet confirmed), never resets.
     */
    public static boolean shouldResetAfterDelete(String uiActiveId,
                                                 String pendingDeleteId,
                                                 List<AgentSessionInfo> snapshot,
                                                 String backendActiveId) {
        if (uiActiveId == null || pendingDeleteId == null || snapshot == null
                || !uiActiveId.equals(pendingDeleteId)) {
            return false;
        }
        if (containsAgentSession(snapshot, uiActiveId)) return false;
        if (uiActiveId.equals(backendActiveId)) return false;
        return backendActiveId == null
                || !containsAgentSession(snapshot, backendActiveId);
    }

    /**
     * Whether the new-session poll may adopt {@code backendActiveId}.
     * Adoption is only for a screen with no session shown
     * ({@code uiActiveId == null}, the state every legitimate poll
     * start establishes): once the user has switched to (or otherwise
     * adopted) a session, a still-queued poll must never wipe its
     * timeline by adopting an unrelated backend-active id. The id
     * must also differ from the poll's previous id (the session it
     * was started to replace).
     */
    public static boolean shouldAdoptPolled(String uiActiveId,
                                            String backendActiveId,
                                            String pollPreviousId) {
        if (uiActiveId != null || backendActiveId == null) return false;
        return pollPreviousId == null || !backendActiveId.equals(pollPreviousId);
    }

    /**
     * Status subline text for the header/heading (#26), extracted from
     * {@code HomeActivity.currentStatusText} with its precedence
     * unchanged: stopped &gt; working &gt; intentionally session-less
     * ("No session") &gt; last backend status &gt; starting &gt; idle.
     *
     * <p>The regression this locks: after a delete-active leaves
     * {@code lastStatus = "No session"} and the user switches to or
     * adopts another session, the transition clears {@code lastStatus}
     * (in {@code resetTimelineState}) before the subline re-renders —
     * so with a live session the text is the new session's ("Idle"
     * when nothing else applies), never the stale "No session". The
     * intentionally session-less state still wins over an empty
     * {@code lastStatus} while no session is active.
     */
    public static String statusText(boolean stopped, boolean inFlight,
                                    boolean intentionallyNoSession,
                                    String lastStatus, boolean polling,
                                    boolean hasActiveSession) {
        return statusText(stopped, inFlight, intentionallyNoSession,
                lastStatus, "", polling, hasActiveSession);
    }

    /**
     * Status subline text including the transient per-session status
     * (#20: scheduled retry / running or failed compaction). Precedence:
     * stopped &gt; transient session status &gt; working &gt; intentionally
     * session-less &gt; last backend status &gt; starting &gt; idle. The
     * transient text outranks "Working" (it explains why the turn looks
     * stalled) but never "Stopped"; callers clear it on prompt finish,
     * cancel, and session switch, so it cannot stick.
     */
    public static String statusText(boolean stopped, boolean inFlight,
                                    boolean intentionallyNoSession,
                                    String lastStatus, String sessionStatus,
                                    boolean polling,
                                    boolean hasActiveSession) {
        // Mockup parity: Stop flips the status subline to "Stopped"
        // immediately, even while the cancel is still winding down.
        if (stopped) return "Stopped";
        if (sessionStatus != null && !sessionStatus.isEmpty()) {
            return sessionStatus;
        }
        if (inFlight) return "Working";
        if (intentionallyNoSession && !hasActiveSession) return "No session";
        if (lastStatus != null && !lastStatus.isEmpty()) return lastStatus;
        if (polling || !hasActiveSession) return "Starting session";
        return "Idle";
    }

    private static boolean containsAgentSession(List<AgentSessionInfo> sessions,
                                                String sessionId) {
        if (sessions == null || sessionId == null) return false;
        for (AgentSessionInfo info : sessions) {
            if (info != null && sessionId.equals(info.sessionId)) return true;
        }
        return false;
    }
}
