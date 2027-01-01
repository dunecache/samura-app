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
    /**
     * Agent-reported additional directory grants for the session (#26:
     * {@code session/list} echoes the stored
     * {@code additionalDirectories} when the session has any; absent
     * means none). Immutable; empty when the agent reported none.
     */
    public final java.util.List<String> additionalDirectories;

    public AgentSessionInfo(String sessionId, String cwd, String title,
                            String updatedAt) {
        this(sessionId, cwd, title, updatedAt, null);
    }

    public AgentSessionInfo(String sessionId, String cwd, String title,
                            String updatedAt,
                            java.util.List<String> additionalDirectories) {
        this.sessionId = sessionId == null ? "" : sessionId;
        this.cwd = cwd == null ? "" : cwd;
        this.title = title;
        this.updatedAt = updatedAt == null ? "" : updatedAt;
        this.additionalDirectories = additionalDirectories == null
                ? java.util.Collections.<String>emptyList()
                : java.util.Collections.unmodifiableList(
                        new ArrayList<>(additionalDirectories));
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
            String id = stringField(entry, "sessionId", "");
            if (id.isEmpty()) continue;
            out.add(new AgentSessionInfo(
                    id,
                    stringField(entry, "cwd", ""),
                    stringField(entry, "title", null),
                    stringField(entry, "updatedAt", ""),
                    stringList(entry.optJSONArray("additionalDirectories"))));
        }
        return out;
    }

    /** Opaque pagination cursor from a {@code session/list} result, or
     *  {@code null} on the last page (key absent/null/empty). */
    public static String parseNextCursor(JSONObject result) {
        String cursor = stringField(result, "nextCursor", null);
        return cursor == null || cursor.isEmpty() ? null : cursor;
    }

    /** String array entries; null/missing/malformed -> empty, empty
     *  strings dropped, never throws. */
    private static java.util.List<String> stringList(JSONArray array) {
        java.util.List<String> out = new ArrayList<>();
        if (array == null) return out;
        for (int i = 0; i < array.length(); i++) {
            String value = array.optString(i, "");
            if (value != null && !value.isEmpty()) out.add(value);
        }
        return out;
    }

    /**
     * String field where an explicit JSON {@code null} counts as
     * absent. {@code optString(key, fallback)} alone is not enough:
     * on this org.json implementation it returns the string
     * {@code "null"} (JSONObject.NULL.toString()) for an explicit-null
     * value instead of the fallback, which would leak a bogus
     * non-empty title/cursor instead of Java {@code null}.
     */
    private static String stringField(JSONObject obj, String key,
                                      String fallback) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return fallback;
        return obj.optString(key, fallback);
    }

    @Override public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AgentSessionInfo)) return false;
        AgentSessionInfo other = (AgentSessionInfo) o;
        return sessionId.equals(other.sessionId) && cwd.equals(other.cwd)
                && Objects.equals(title, other.title)
                && updatedAt.equals(other.updatedAt)
                && additionalDirectories.equals(other.additionalDirectories);
    }

    @Override public int hashCode() {
        return Objects.hash(sessionId, cwd, title, updatedAt,
                additionalDirectories);
    }

    @Override public String toString() {
        return "AgentSessionInfo{sessionId=" + sessionId + ",cwd=" + cwd
                + ",title=" + title + ",updatedAt=" + updatedAt
                + ",additionalDirectories=" + additionalDirectories + "}";
    }
}
