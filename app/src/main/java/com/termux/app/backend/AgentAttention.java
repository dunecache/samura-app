package com.termux.app.backend;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure attention policy for agent notifications (#46/#49): turns prompt
 * completion / permission events and the "UI resumed" flag into a pop
 * decision. No Android dependencies; {@code AgentNotifier} renders the
 * decision.
 */
public final class AgentAttention {

    public enum Event { PERMISSION, QUESTION, FINISHED, FAILED, CANCELLED }

    public enum Kind { NEEDS_YOU, DONE, NONE }

    public static final class Decision {
        public final Kind kind;
        public final String heading;
        public final String body;

        Decision(Kind kind, String heading, String body) {
            this.kind = kind;
            this.heading = heading;
            this.body = body;
        }

        static Decision none() {
            return new Decision(Kind.NONE, "", "");
        }
    }

    private AgentAttention() {
    }

    /**
     * Stateless pop decision. {@code uiResumed == true} suppresses every
     * event (the user is watching); user-initiated cancels never pop.
     */
    public static Decision decide(Event event, String toolTitle,
                                  String sessionTitle, String errorMessage,
                                  boolean uiResumed) {
        if (event == null || event == Event.CANCELLED) return Decision.none();
        if (uiResumed) return Decision.none();
        switch (event) {
            case PERMISSION:
                return new Decision(Kind.NEEDS_YOU, "Needs you",
                        "Allow " + fallback(toolTitle, "tool") + "?");
            case QUESTION:
                return new Decision(Kind.NEEDS_YOU, "Needs you", "Answer question");
            case FINISHED:
                return new Decision(Kind.DONE, "Done",
                        fallback(sessionTitle, "Session") + " finished");
            case FAILED: {
                String error = fallback(errorMessage, "Finished with an error");
                return new Decision(Kind.DONE, "Finished with an error", error);
            }
            case CANCELLED:
            default:
                return Decision.none();
        }
    }

    /**
     * Classifies a prompt finish into the notification event. A
     * user-initiated cancel wins; otherwise an explicit backend failure
     * is FAILED, a backend-initiated cancel / non-normal stop reason is
     * FAILED (worth a pop), and a normal stop reason is FINISHED.
     */
    public static Event classifyPromptOutcome(boolean userCancelled,
                                              boolean failedOutcome,
                                              String stopReason) {
        if (userCancelled) return Event.CANCELLED;
        if (failedOutcome) return Event.FAILED;
        if (stopReason != null
                && stopReason.toLowerCase(Locale.ROOT).contains("cancel")) {
            return Event.FAILED;
        }
        return isNormalStopReason(stopReason) ? Event.FINISHED : Event.FAILED;
    }

    private static boolean isNormalStopReason(String reason) {
        if (reason == null) return false;
        String trimmed = reason.trim();
        if (trimmed.isEmpty()) return false;
        return trimmed.equalsIgnoreCase("end_turn")
                || trimmed.equalsIgnoreCase("max_tokens")
                || trimmed.equalsIgnoreCase("max_turn_requests");
    }

    /** Tool title from a permission request's raw JSON-RPC message:
     *  {@code params.toolCall.title} -> {@code name} -> {@code "tool"}. */
    public static String toolTitleFromRaw(JSONObject raw) {
        if (raw == null) return "tool";
        return toolTitleFromToolCall(raw.optJSONObject("params") == null
                ? null
                : raw.optJSONObject("params").optJSONObject("toolCall"));
    }

    /** Tool title from a {@code toolCall} object: title -> name -> "tool". */
    public static String toolTitleFromToolCall(JSONObject toolCall) {
        if (toolCall == null) return "tool";
        String title = toolCall.optString("title", "");
        if (title != null && !title.trim().isEmpty()) return title;
        String name = toolCall.optString("name", "");
        if (name != null && !name.trim().isEmpty()) return name;
        return "tool";
    }

    /** A pending permission that should get a Needs-you pop when away. */
    public static final class PendingNotice {
        public final String sessionId;
        public final String requestId;
        public final Decision decision;

        PendingNotice(String sessionId, String requestId, Decision decision) {
            this.sessionId = sessionId;
            this.requestId = requestId;
            this.decision = decision;
        }
    }

    /**
     * On-pause re-evaluation (design §6): given the authoritative pending
     * permission snapshots, emit at most one Needs-you notice per session
     * (the most recent request for that session) when {@code away}. While
     * watching, no notices are emitted. Entries without a session id are
     * skipped because there is no session to open.
     */
    public static List<PendingNotice> pendingNotices(
            List<AgentStatus.PendingPermission> snapshots, boolean away) {
        return pendingNotices(snapshots, null, away);
    }

    /**
     * Combined on-pause re-evaluation across pending permissions and form
     * elicitations; at most one Needs-you notice per session (the most
     * recent request for that session).
     */
    public static List<PendingNotice> pendingNotices(
            List<AgentStatus.PendingPermission> snapshots,
            List<AgentStatus.PendingElicitation> elicitations, boolean away) {
        List<PendingNotice> out = new ArrayList<>();
        if (!away) return out;
        Map<String, PendingNotice> latestBySession = new LinkedHashMap<>();
        if (snapshots != null) {
            for (AgentStatus.PendingPermission entry : snapshots) {
                if (entry == null) continue;
                String sid = entry.sessionId == null ? "" : entry.sessionId;
                if (sid.isEmpty()) continue;
                Decision decision = decide(Event.PERMISSION, entry.toolTitle,
                        null, null, false);
                if (decision.kind == Kind.NONE) continue;
                latestBySession.remove(sid);
                latestBySession.put(sid,
                        new PendingNotice(sid, entry.requestId, decision));
            }
        }
        if (elicitations != null) {
            for (AgentStatus.PendingElicitation entry : elicitations) {
                if (entry == null) continue;
                String sid = entry.sessionId == null ? "" : entry.sessionId;
                if (sid.isEmpty()) continue;
                Decision decision = decide(Event.QUESTION, entry.title,
                        null, null, false);
                if (decision.kind == Kind.NONE) continue;
                latestBySession.remove(sid);
                latestBySession.put(sid,
                        new PendingNotice(sid, entry.requestId, decision));
            }
        }
        out.addAll(latestBySession.values());
        return out;
    }

    private static String fallback(String value, String fallback) {
        if (value == null || value.trim().isEmpty()) return fallback;
        return value;
    }
}
