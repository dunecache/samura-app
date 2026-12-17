package com.termux.app.backend;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Pure automatic turn-scoped wakelock policy: hold only while at least
 * one session has an in-flight prompt and zero pending permissions.
 * Permissions are tracked per session by request id, so two outstanding
 * permissions in one session keep the lock released until both are
 * answered.
 */
public final class TurnWakeLockPolicy {

    private final LinkedHashSet<String> inFlight = new LinkedHashSet<>();
    private final Map<String, LinkedHashSet<String>> pendingBySession =
            new LinkedHashMap<>();
    private int anonymousSeq;

    public synchronized void onPromptStarted(String sessionId) {
        String sid = normalize(sessionId);
        inFlight.remove(sid);
        inFlight.add(sid);
    }

    public synchronized void onPermissionRequested(String sessionId, String requestId) {
        String sid = normalize(sessionId);
        LinkedHashSet<String> ids = pendingBySession.get(sid);
        if (ids == null) {
            ids = new LinkedHashSet<>();
            pendingBySession.put(sid, ids);
        }
        ids.add(requestId == null || requestId.isEmpty()
                ? "__anon_" + (++anonymousSeq) : requestId);
    }

    public synchronized void onPermissionAnswered(String sessionId, String requestId) {
        String sid = normalize(sessionId);
        if (requestId != null && !requestId.isEmpty()) {
            LinkedHashSet<String> ids = pendingBySession.get(sid);
            if (ids != null && ids.remove(requestId)) {
                if (ids.isEmpty()) pendingBySession.remove(sid);
                return;
            }
            // The caller may not know the session id (e.g. after a snapshot
            // reconcile): fall back to matching the request id across sessions.
            java.util.Iterator<Map.Entry<String, LinkedHashSet<String>>> it =
                    pendingBySession.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, LinkedHashSet<String>> e = it.next();
                if (e.getValue().remove(requestId)) {
                    if (e.getValue().isEmpty()) it.remove();
                    return;
                }
            }
            return;
        }
        LinkedHashSet<String> ids = pendingBySession.get(sid);
        if (ids == null) return;
        removeFirst(ids);
        if (ids.isEmpty()) pendingBySession.remove(sid);
    }

    public synchronized void onPromptFinished(String sessionId) {
        String sid = normalize(sessionId);
        inFlight.remove(sid);
        pendingBySession.remove(sid);
    }

    public synchronized void onServiceDestroy() {
        inFlight.clear();
        pendingBySession.clear();
    }

    public synchronized boolean shouldHold() {
        for (String sid : inFlight) {
            LinkedHashSet<String> ids = pendingBySession.get(sid);
            if (ids == null || ids.isEmpty()) return true;
        }
        return false;
    }

    private static void removeFirst(LinkedHashSet<String> ids) {
        for (String id : ids) {
            ids.remove(id);
            return;
        }
    }

    private static String normalize(String sessionId) {
        return sessionId == null ? "" : sessionId;
    }
}
