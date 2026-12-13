package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tracks OpenCode sessions (id + cwd + title) and the active session.
 * Conversation state itself lives in OpenCode's own store; this registry
 * only needs ids and cwds to rebuild the list after a restart.
 */
public final class SessionRegistry {

    public interface StringStore {
        String get(String key);
        void put(String key, String value);
    }

    public static final class SessionInfo {
        public final String sessionId;
        public String cwd;
        public String title;

        public SessionInfo(String sessionId, String cwd, String title) {
            this.sessionId = sessionId;
            this.cwd = cwd;
            this.title = title;
        }
    }

    private static final String KEY_SESSIONS = "sessions.v1";
    private static final String KEY_ACTIVE = "sessions.active.v1";

    private final StringStore store;
    private final Map<String, SessionInfo> byId = new LinkedHashMap<>();
    private String activeId;

    public SessionRegistry(StringStore store) {
        this.store = store;
    }

    public synchronized void load() {
        byId.clear();
        activeId = null;
        if (store == null) return;
        try {
            String raw = store.get(KEY_SESSIONS);
            if (raw != null) {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String id = o.optString("sessionId", "");
                    if (id.isEmpty()) continue;
                    byId.put(id, new SessionInfo(id, o.optString("cwd", ""),
                        o.has("title") && !o.isNull("title") ? o.optString("title") : null));
                }
            }
            String active = store.get(KEY_ACTIVE);
            if (active != null && byId.containsKey(active)) activeId = active;
        } catch (Exception corrupt) {
            byId.clear();
            activeId = null;
        }
    }

    public synchronized void save() {
        if (store == null) return;
        try {
            JSONArray arr = new JSONArray();
            for (SessionInfo info : byId.values()) {
                JSONObject o = new JSONObject();
                o.put("sessionId", info.sessionId);
                o.put("cwd", info.cwd == null ? "" : info.cwd);
                if (info.title != null) o.put("title", info.title);
                arr.put(o);
            }
            store.put(KEY_SESSIONS, arr.toString());
            store.put(KEY_ACTIVE, activeId);
        } catch (Exception ignored) {
        }
    }

    public synchronized List<SessionInfo> list() {
        return new ArrayList<>(byId.values());
    }

    public synchronized SessionInfo get(String sessionId) {
        return byId.get(sessionId);
    }

    public synchronized void put(SessionInfo info) {
        if (info != null && info.sessionId != null && !info.sessionId.isEmpty()) {
            byId.put(info.sessionId, info);
        }
    }

    public synchronized String getActiveId() {
        return activeId;
    }

    public synchronized void setActive(String sessionId) {
        this.activeId = sessionId;
    }
}
