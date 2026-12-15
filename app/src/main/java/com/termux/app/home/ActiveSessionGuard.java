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
 * the user has already switched to.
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

    private static boolean containsAgentSession(List<AgentSessionInfo> sessions,
                                                String sessionId) {
        if (sessions == null || sessionId == null) return false;
        for (AgentSessionInfo info : sessions) {
            if (info != null && sessionId.equals(info.sessionId)) return true;
        }
        return false;
    }
}
