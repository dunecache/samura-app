package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * One entry of an agent {@code session/list} result
 * (spike #18 fixture {@code 06_session_list.json}: result
 * {@code {sessions:[{sessionId,cwd,title,updatedAt}], nextCursor?}}).
 * Titles exist only here — {@code session/new}/{@code load} carry none.
 *
 * <p>Pure value object plus a tolerant parser like
 * {@link ConfigOptionInfo}: a missing/null {@code title} becomes
 * {@code null} (never-prompted sessions may carry only a placeholder or
 * no title at all), other missing fields become empty strings, entries
 * without a {@code sessionId} are skipped, and malformed/null input
 * yields an empty list rather than throwing. {@code nextCursor} is
 * opaque: it is handed back verbatim as the next page's {@code cursor}
 * param and is {@code null} when the server omits it (last page).
 */
public final class AgentSessionInfo {

    public final String sessionId;
    public final String cwd;
    public final String title;
    public final String updatedAt;

    public AgentSessionInfo(String sessionId, String cwd, String title,
                            String updatedAt) {
        this.sessionId = sessionId == null ? "" : sessionId;
        this.cwd = cwd == null ? "" : cwd;
        this.title = title;
        this.updatedAt = updatedAt == null ? "" : updatedAt;
    }

    /** Parses {@code result.sessions}; null/missing/malformed -> empty. */
    public static List<AgentSessionInfo> parseResult(JSONObject result) {
        if (result == null) return new ArrayList<>();
        return parseArray(result.optJSONArray("sessions"));
    }

    /** Parses a {@code sessions} array; entries without an id are
     *  skipped, never throws. */
    public static List<AgentSessionInfo> parseArray(JSONArray array) {
        List<AgentSessionInfo> out = new ArrayList<>();
        if (array == null) return out;
        for (int i = 0; i < array.length(); i++) {
            JSONObject entry = array.optJSONObject(i);
            if (entry == null) continue;
            String id = entry.optString("sessionId", "");
            if (id.isEmpty()) continue;
            String title = entry.has("title") && !entry.isNull("title")
                    ? entry.optString("title", "") : null;
            out.add(new AgentSessionInfo(
                    id,
                    entry.optString("cwd", ""),
                    title,
                    entry.optString("updatedAt", "")));
        }
        return out;
    }

    /** Opaque pagination cursor from a {@code session/list} result, or
     *  {@code null} on the last page (key absent/null/empty). */
    public static String parseNextCursor(JSONObject result) {
        if (result == null) return null;
        String cursor = result.optString("nextCursor", "");
        return cursor.isEmpty() ? null : cursor;
    }

    @Override public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AgentSessionInfo)) return false;
        AgentSessionInfo other = (AgentSessionInfo) o;
        return sessionId.equals(other.sessionId) && cwd.equals(other.cwd)
                && Objects.equals(title, other.title)
                && updatedAt.equals(other.updatedAt);
    }

    @Override public int hashCode() {
        return Objects.hash(sessionId, cwd, title, updatedAt);
    }

    @Override public String toString() {
        return "AgentSessionInfo{sessionId=" + sessionId + ",cwd=" + cwd
                + ",title=" + title + ",updatedAt=" + updatedAt + "}";
    }
}
