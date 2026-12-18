package com.termux.app.backend;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Pure automatic turn-scoped wakelock policy: hold only while at least
 * one session has an in-flight prompt and zero pending permissions or
 * questions. Pending items are tracked per session by request id, so two
 * outstanding requests in one session keep the lock released until both
 * are answered.
 */
public final class TurnWakeLockPolicy {

    private final LinkedHashSet<String> inFlight = new LinkedHashSet<>();
    private final Map<String, LinkedHashSet<String>> pendingBySession =
            new LinkedHashMap<>();
    private final Map<String, LinkedHashSet<String>> pendingElicitationsBySession =
            new LinkedHashMap<>();
    private int anonymousSeq;
    private int anonymousElicitationSeq;

    public synchronized void onPromptStarted(String sessionId) {
        String sid = normalize(sessionId);
        inFlight.remove(sid);
        inFlight.add(sid);
    }

    public synchronized void onPermissionRequested(String sessionId, String requestId) {
        addPending(pendingBySession, sessionId,
                requestId == null || requestId.isEmpty()
                        ? "__anon_" + (++anonymousSeq) : requestId);
    }

    public synchronized void onElicitationRequested(String sessionId, String requestId) {
        addPending(pendingElicitationsBySession, sessionId,
                requestId == null || requestId.isEmpty()
                        ? "__anon_q_" + (++anonymousElicitationSeq) : requestId);
    }

    public synchronized void onPermissionAnswered(String sessionId, String requestId) {
        removePending(pendingBySession, sessionId, requestId);
    }

    public synchronized void onElicitationAnswered(String sessionId, String requestId) {
        removePending(pendingElicitationsBySession, sessionId, requestId);
    }

    /** Replaces pending-permission counts from an authoritative snapshot. */
    public synchronized void syncPendingPermissions(Map<String, Integer> countsBySession) {
        replaceCounts(pendingBySession, countsBySession);
    }

    /** Replaces pending-elicitation counts from an authoritative snapshot. */
    public synchronized void syncPendingElicitations(Map<String, Integer> countsBySession) {
        replaceCounts(pendingElicitationsBySession, countsBySession);
    }

    public synchronized int pendingPermissionCount(String sessionId) {
        return pendingCount(pendingBySession, sessionId);
    }

    public synchronized int pendingElicitationCount(String sessionId) {
        return pendingCount(pendingElicitationsBySession, sessionId);
    }

    private static void replaceCounts(Map<String, LinkedHashSet<String>> target,
                                      Map<String, Integer> countsBySession) {
        target.clear();
        if (countsBySession == null) return;
        for (Map.Entry<String, Integer> e : countsBySession.entrySet()) {
            String sid = normalize(e.getKey());
            Integer count = e.getValue();
            if (sid.isEmpty() || count == null || count <= 0) continue;
            LinkedHashSet<String> ids = new LinkedHashSet<>();
            for (int i = 0; i < count; i++) ids.add("__sync_" + i);
            target.put(sid, ids);
        }
    }

    private static int pendingCount(Map<String, LinkedHashSet<String>> map,
                                    String sessionId) {
        LinkedHashSet<String> ids = map.get(normalize(sessionId));
        return ids == null ? 0 : ids.size();
    }

    public synchronized void onPromptFinished(String sessionId) {
        String sid = normalize(sessionId);
        inFlight.remove(sid);
        pendingBySession.remove(sid);
        pendingElicitationsBySession.remove(sid);
    }

    public synchronized void onServiceDestroy() {
        inFlight.clear();
        pendingBySession.clear();
        pendingElicitationsBySession.clear();
    }

    public synchronized boolean shouldHold() {
        for (String sid : inFlight) {
            if (isSessionClear(sid)) return true;
        }
        return false;
    }

    private boolean isSessionClear(String sid) {
        LinkedHashSet<String> permissions = pendingBySession.get(sid);
        if (permissions != null && !permissions.isEmpty()) return false;
        LinkedHashSet<String> questions = pendingElicitationsBySession.get(sid);
        if (questions != null && !questions.isEmpty()) return false;
        return true;
    }

    private static void addPending(Map<String, LinkedHashSet<String>> map,
                                   String sessionId, String requestId) {
        String sid = normalize(sessionId);
        LinkedHashSet<String> ids = map.get(sid);
        if (ids == null) {
            ids = new LinkedHashSet<>();
            map.put(sid, ids);
        }
        ids.add(requestId);
    }

    private static void removePending(Map<String, LinkedHashSet<String>> map,
                                      String sessionId, String requestId) {
        String sid = normalize(sessionId);
        if (requestId != null && !requestId.isEmpty()) {
            LinkedHashSet<String> ids = map.get(sid);
            if (ids != null && ids.remove(requestId)) {
                if (ids.isEmpty()) map.remove(sid);
                return;
            }
            // The caller may not know the session id (e.g. after a snapshot
            // reconcile): fall back to matching the request id across sessions.
            java.util.Iterator<Map.Entry<String, LinkedHashSet<String>>> it =
                    map.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, LinkedHashSet<String>> e = it.next();
                if (e.getValue().remove(requestId)) {
                    if (e.getValue().isEmpty()) it.remove();
                    return;
                }
            }
            return;
        }
        LinkedHashSet<String> ids = map.get(sid);
        if (ids == null) return;
        removeFirst(ids);
        if (ids.isEmpty()) map.remove(sid);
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
