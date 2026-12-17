package com.termux.app.backend;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure sticky-status policy for the foreground notification and #46/#49:
 * tracks per-session in-flight turns and unanswered permissions, plus
 * provisioning readiness and the DONE/ERROR terminal state, and derives
 * one global status by precedence:
 * WAITING &gt; RUNNING &gt; SETUP_FAILED &gt; DONE/ERROR &gt; READY &gt; STARTING.
 */
public final class AgentStatus {

    public enum State { STARTING, READY, RUNNING, WAITING, DONE, ERROR, SETUP_FAILED }

    /** Immutable status view for the notification. */
    public static final class Snapshot {
        public final State state;
        public final String text;
        /** Session that produced the current state, or null when none. */
        public final String sessionId;

        public Snapshot(State state, String text, String sessionId) {
            this.state = state;
            this.text = text;
            this.sessionId = sessionId;
        }
    }

    /** Parsed pending-permission snapshot entry. */
    public static final class PendingPermission {
        public final String requestId;
        public final String sessionId;
        public final String toolTitle;

        public PendingPermission(String requestId, String sessionId, String toolTitle) {
            this.requestId = requestId;
            this.sessionId = sessionId == null ? "" : sessionId;
            this.toolTitle = toolTitle == null || toolTitle.trim().isEmpty()
                    ? "tool" : toolTitle;
        }
    }

    /** Parsed pending-elicitation (question form) snapshot entry. */
    public static final class PendingElicitation {
        public final String requestId;
        public final String sessionId;
        public final String title;

        public PendingElicitation(String requestId, String sessionId, String title) {
            this.requestId = requestId;
            this.sessionId = sessionId == null ? "" : sessionId;
            this.title = title == null || title.trim().isEmpty()
                    ? "Question" : title;
        }
    }

    private static final class Pending {
        final String sessionId;
        final String toolTitle;

        Pending(String sessionId, String toolTitle) {
            this.sessionId = sessionId;
            this.toolTitle = toolTitle;
        }
    }

    private static final class PendingQuestion {
        final String sessionId;
        final String title;

        PendingQuestion(String sessionId, String title) {
            this.sessionId = sessionId;
            this.title = title;
        }
    }

    private ProvisioningState.Phase provisioningPhase = ProvisioningState.Phase.BOOTSTRAP;
    /** sessionId insertion order: most recent last. */
    private final LinkedHashMap<String, Boolean> running = new LinkedHashMap<>();
    /** requestId -> pending, most recent last. */
    private final LinkedHashMap<String, Pending> pending = new LinkedHashMap<>();
    /** requestId -> pending question, most recent last. */
    private final LinkedHashMap<String, PendingQuestion> pendingQuestions =
            new LinkedHashMap<>();
    private boolean terminalPresent;
    private boolean terminalError;
    private String terminalSessionId;
    private String terminalSessionTitle;
    private String terminalErrorText;
    private int anonymousPermissionSeq;
    private int anonymousQuestionSeq;

    public synchronized void provisioning(ProvisioningState.Phase phase) {
        if (phase == null) return;
        provisioningPhase = phase;
    }

    public synchronized void promptStarted(String sessionId) {
        String sid = normalizeSession(sessionId);
        running.remove(sid);
        running.put(sid, Boolean.TRUE);
        terminalPresent = false;
        terminalSessionId = null;
        terminalSessionTitle = null;
        terminalErrorText = null;
        terminalError = false;
    }

    public synchronized void permissionRequested(String sessionId, String requestId,
                                                 String toolTitle) {
        String rid = requestId == null || requestId.isEmpty()
                ? "__anon_" + (++anonymousPermissionSeq) : requestId;
        pending.remove(rid);
        pending.put(rid, new Pending(normalizeSession(sessionId),
                toolTitle == null || toolTitle.trim().isEmpty() ? "tool" : toolTitle));
    }

    public synchronized void permissionAnswered(String sessionId, String requestId) {
        if (requestId != null && !requestId.isEmpty()) {
            pending.remove(requestId);
        }
    }

    /** Replaces pending permissions with the authoritative ACP snapshot.
     *  Existing request ids keep their arrival order; new ids append in
     *  snapshot order and absent ids are dropped. */
    public synchronized void reconcilePermissions(List<PendingPermission> snapshots) {
        LinkedHashMap<String, Pending> next = new LinkedHashMap<>();
        LinkedHashMap<String, PendingPermission> incoming = new LinkedHashMap<>();
        if (snapshots != null) {
            for (PendingPermission entry : snapshots) {
                if (entry == null) continue;
                String rid = entry.requestId == null || entry.requestId.isEmpty()
                        ? "__anon_" + (++anonymousPermissionSeq) : entry.requestId;
                incoming.put(rid, entry);
            }
        }
        for (Map.Entry<String, Pending> e : pending.entrySet()) {
            PendingPermission entry = incoming.remove(e.getKey());
            if (entry != null) next.put(e.getKey(), toPending(entry));
        }
        for (Map.Entry<String, PendingPermission> e : incoming.entrySet()) {
            next.put(e.getKey(), toPending(e.getValue()));
        }
        pending.clear();
        pending.putAll(next);
    }

    private static Pending toPending(PendingPermission entry) {
        return new Pending(normalizeSession(entry.sessionId),
                entry.toolTitle == null || entry.toolTitle.trim().isEmpty()
                        ? "tool" : entry.toolTitle);
    }

    public synchronized void clearPendingPermissions() {
        pending.clear();
    }

    public synchronized void elicitationRequested(String sessionId, String requestId,
                                                  String title) {
        String rid = requestId == null || requestId.isEmpty()
                ? "__anon_q_" + (++anonymousQuestionSeq) : requestId;
        pendingQuestions.remove(rid);
        pendingQuestions.put(rid, new PendingQuestion(normalizeSession(sessionId),
                title == null || title.trim().isEmpty() ? "Question" : title));
    }

    public synchronized void elicitationAnswered(String sessionId, String requestId) {
        if (requestId != null && !requestId.isEmpty()) {
            pendingQuestions.remove(requestId);
        }
    }

    /** Replaces pending elicitations with the authoritative ACP snapshot,
     *  preserving existing order and appending/dropping like permissions. */
    public synchronized void reconcileElicitations(List<PendingElicitation> snapshots) {
        LinkedHashMap<String, PendingQuestion> next = new LinkedHashMap<>();
        LinkedHashMap<String, PendingElicitation> incoming = new LinkedHashMap<>();
        if (snapshots != null) {
            for (PendingElicitation entry : snapshots) {
                if (entry == null) continue;
                String rid = entry.requestId == null || entry.requestId.isEmpty()
                        ? "__anon_q_" + (++anonymousQuestionSeq) : entry.requestId;
                incoming.put(rid, entry);
            }
        }
        for (Map.Entry<String, PendingQuestion> e : pendingQuestions.entrySet()) {
            PendingElicitation entry = incoming.remove(e.getKey());
            if (entry != null) next.put(e.getKey(), toPendingQuestion(entry));
        }
        for (Map.Entry<String, PendingElicitation> e : incoming.entrySet()) {
            next.put(e.getKey(), toPendingQuestion(e.getValue()));
        }
        pendingQuestions.clear();
        pendingQuestions.putAll(next);
    }

    private static PendingQuestion toPendingQuestion(PendingElicitation entry) {
        return new PendingQuestion(normalizeSession(entry.sessionId),
                entry.title == null || entry.title.trim().isEmpty()
                        ? "Question" : entry.title);
    }

    public synchronized void clearPendingElicitations() {
        pendingQuestions.clear();
    }

    public synchronized void promptFinished(String sessionId, boolean failed,
                                            String sessionTitle, String errorMessage) {
        String sid = normalizeSession(sessionId);
        running.remove(sid);
        removePendingForSession(sid);
        removePendingQuestionsForSession(sid);
        terminalPresent = true;
        terminalError = failed;
        terminalSessionId = sid;
        terminalSessionTitle = sessionTitle;
        terminalErrorText = failed
                ? (errorMessage == null || errorMessage.trim().isEmpty()
                        ? "Finished with an error" : errorMessage)
                : null;
    }

    public synchronized void promptCancelled(String sessionId) {
        String sid = normalizeSession(sessionId);
        running.remove(sid);
        removePendingForSession(sid);
        removePendingQuestionsForSession(sid);
        terminalPresent = false;
        terminalError = false;
        terminalSessionId = null;
        terminalSessionTitle = null;
        terminalErrorText = null;
    }

    /** Updates the title shown for the terminal (DONE) state; returns
     *  true when the current terminal state belongs to {@code sessionId}
     *  and its title changed. */
    public synchronized boolean updateTerminalTitle(String sessionId, String title) {
        if (!terminalPresent || terminalError || sessionId == null
                || title == null || title.trim().isEmpty()) {
            return false;
        }
        String sid = normalizeSession(sessionId);
        if (!sid.equals(terminalSessionId)) return false;
        if (title.equals(terminalSessionTitle)) return false;
        terminalSessionTitle = title;
        return true;
    }

    /** User opened the app from outside or tapped a notification. */
    public synchronized void acknowledged() {
        if (!terminalPresent) return;
        terminalPresent = false;
        terminalError = false;
        terminalSessionId = null;
        terminalSessionTitle = null;
        terminalErrorText = null;
    }

    public synchronized List<String> runningSessionIds() {
        return new ArrayList<>(running.keySet());
    }

    public synchronized boolean isInFlight(String sessionId) {
        return running.containsKey(normalizeSession(sessionId));
    }

    public synchronized String sessionForPermission(String requestId) {
        if (requestId == null) return null;
        Pending entry = pending.get(requestId);
        return entry == null ? null : entry.sessionId;
    }

    public synchronized String sessionForElicitation(String requestId) {
        if (requestId == null) return null;
        PendingQuestion entry = pendingQuestions.get(requestId);
        return entry == null ? null : entry.sessionId;
    }

    public synchronized Snapshot snapshot() {
        if (!pending.isEmpty() || !pendingQuestions.isEmpty()) {
            int permissionCount = pending.size();
            int questionCount = pendingQuestions.size();
            if (permissionCount == 0) {
                PendingQuestion last = null;
                for (PendingQuestion entry : pendingQuestions.values()) last = entry;
                String target = last == null || last.sessionId.isEmpty()
                        ? null : last.sessionId;
                if (questionCount == 1) {
                    return new Snapshot(State.WAITING,
                            "Waiting for you \u2014 Answer question", target);
                }
                return new Snapshot(State.WAITING,
                        "Waiting for you \u2014 " + questionCount + " questions", target);
            }
            if (questionCount == 0) {
                Pending last = null;
                for (Pending entry : pending.values()) last = entry;
                String target = last == null || last.sessionId.isEmpty()
                        ? null : last.sessionId;
                if (permissionCount == 1 && last != null) {
                    return new Snapshot(State.WAITING,
                            "Waiting for you \u2014 Allow " + last.toolTitle + "?", target);
                }
                return new Snapshot(State.WAITING,
                        "Waiting for you \u2014 " + permissionCount + " permissions", target);
            }
            PendingQuestion lastQuestion = null;
            for (PendingQuestion entry : pendingQuestions.values()) lastQuestion = entry;
            String target = lastQuestion == null || lastQuestion.sessionId.isEmpty()
                    ? null : lastQuestion.sessionId;
            if (target == null) {
                Pending lastPermission = null;
                for (Pending entry : pending.values()) lastPermission = entry;
                target = lastPermission == null || lastPermission.sessionId.isEmpty()
                        ? null : lastPermission.sessionId;
            }
            return new Snapshot(State.WAITING,
                    "Waiting for you \u2014 " + (permissionCount + questionCount)
                            + " requests", target);
        }
        if (!running.isEmpty()) {
            String target = null;
            for (String sid : running.keySet()) {
                if (!sid.isEmpty()) target = sid;
            }
            return new Snapshot(State.RUNNING, "Agent running", target);
        }
        if (provisioningPhase == ProvisioningState.Phase.FAILED) {
            return new Snapshot(State.SETUP_FAILED, "Setup failed", null);
        }
        if (terminalPresent) {
            if (terminalError) {
                String text = terminalErrorText == null || terminalErrorText.isEmpty()
                        ? "Finished with an error" : terminalErrorText;
                return new Snapshot(State.ERROR, text,
                        emptyToNull(terminalSessionId));
            }
            String title = terminalSessionTitle == null
                    || terminalSessionTitle.trim().isEmpty()
                    ? "Session" : terminalSessionTitle;
            return new Snapshot(State.DONE, "Done \u2014 " + title,
                    emptyToNull(terminalSessionId));
        }
        if (provisioningPhase == ProvisioningState.Phase.READY) {
            return new Snapshot(State.READY, "Ready", null);
        }
        return new Snapshot(State.STARTING, "Starting", null);
    }

    /** Snapshot-based pending entries from {@code AcpClient.pendingPermissionSnapshots()}. */
    public static List<PendingPermission> parseSnapshots(List<JSONObject> snapshots) {
        List<PendingPermission> out = new ArrayList<>();
        if (snapshots == null) return out;
        for (JSONObject snap : snapshots) {
            if (snap == null) continue;
            String requestId = snap.optString("requestId", "");
            if (requestId.isEmpty()) continue;
            String sessionId = snap.optString("sessionId", "");
            String toolTitle = AgentAttention.toolTitleFromToolCall(
                    snap.optJSONObject("toolCall"));
            out.add(new PendingPermission(requestId, sessionId, toolTitle));
        }
        return out;
    }

    /** Snapshot-based pending entries from {@code AcpClient.pendingElicitationSnapshots()}. */
    public static List<PendingElicitation> parseElicitationSnapshots(
            List<JSONObject> snapshots) {
        List<PendingElicitation> out = new ArrayList<>();
        if (snapshots == null) return out;
        for (JSONObject snap : snapshots) {
            if (snap == null) continue;
            String requestId = snap.optString("requestId", "");
            if (requestId.isEmpty()) continue;
            String sessionId = snap.optString("sessionId", "");
            String title = snap.optString("message", "");
            out.add(new PendingElicitation(requestId, sessionId, title));
        }
        return out;
    }

    private void removePendingForSession(String sessionId) {
        if (sessionId == null) return;
        List<String> toRemove = new ArrayList<>();
        for (Map.Entry<String, Pending> e : pending.entrySet()) {
            if (sessionId.equals(e.getValue().sessionId)) toRemove.add(e.getKey());
        }
        for (String key : toRemove) pending.remove(key);
    }

    private void removePendingQuestionsForSession(String sessionId) {
        if (sessionId == null) return;
        List<String> toRemove = new ArrayList<>();
        for (Map.Entry<String, PendingQuestion> e : pendingQuestions.entrySet()) {
            if (sessionId.equals(e.getValue().sessionId)) toRemove.add(e.getKey());
        }
        for (String key : toRemove) pendingQuestions.remove(key);
    }

    private static String normalizeSession(String sessionId) {
        return sessionId == null ? "" : sessionId;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
