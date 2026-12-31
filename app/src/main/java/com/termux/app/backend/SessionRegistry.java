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
        /** Additional directory grants for this session (#26), in grant
         *  order; empty when none. Persisted with the session record and
         *  passed to the agent on new/load/resume/fork, so a grant made
         *  once survives restarts without re-adding. */
        public List<String> additionalDirectories = new ArrayList<>();

        public SessionInfo(String sessionId, String cwd, String title) {
            this(sessionId, cwd, title, null);
        }

        public SessionInfo(String sessionId, String cwd, String title,
                           List<String> additionalDirectories) {
            this.sessionId = sessionId;
            this.cwd = cwd;
            this.title = title;
            setAdditionalDirectories(additionalDirectories);
        }

        private void setAdditionalDirectories(List<String> dirs) {
            additionalDirectories = new ArrayList<>();
            if (dirs != null) {
                for (String dir : dirs) {
                    if (dir != null && !dir.isEmpty()
                            && !additionalDirectories.contains(dir)) {
                        additionalDirectories.add(dir);
                    }
                }
            }
        }
    }

    private static final String KEY_SESSIONS = "sessions.v1";
    private static final String KEY_ACTIVE = "sessions.active.v1";
    private static final String KEY_SUPPRESS_AUTO_CREATE = "sessions.suppressAutoCreate.v1";
    private static final String KEY_REMEMBERED_MODEL = "sessions.rememberedModel.v1";
    private static final String KEY_RECENT_MODELS = "sessions.recentModels.v1";
    private static final String KEY_PINNED_MODELS = "sessions.pinnedModels.v1";
    /** Storage cap for pinned models (#44). */
    private static final int PINNED_MODELS_CAP = 20;
    /** Storage cap for the recent-model history (#45); display cap is
     *  ModelPicker.RECENT_LIMIT — extra headroom lets the section still
     *  fill five after a session's options drop some models. */
    private static final int RECENT_MODELS_CAP = 8;
    private static final String KEY_ACTIVE_PROJECT = "sessions.activeProject.v1";

    private final StringStore store;
    private final Map<String, SessionInfo> byId = new LinkedHashMap<>();
    private String activeId;
    private boolean suppressAutoCreate;
    private String rememberedModelId;
    private String activeProjectPath;
    private final List<String> recentModelIds = new ArrayList<>();
    private final List<String> pinnedModelIds = new ArrayList<>();

    public SessionRegistry(StringStore store) {
        this.store = store;
    }

    public synchronized void load() {
        byId.clear();
        activeId = null;
        suppressAutoCreate = false;
        rememberedModelId = null;
        activeProjectPath = null;
        recentModelIds.clear();
        pinnedModelIds.clear();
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
                    java.util.List<String> dirs = new ArrayList<>();
                    JSONArray dirArr = o.optJSONArray("additionalDirectories");
                    if (dirArr != null) {
                        for (int d = 0; d < dirArr.length(); d++) {
                            String dir = dirArr.optString(d, "");
                            if (!dir.isEmpty()) dirs.add(dir);
                        }
                    }
                    byId.put(id, new SessionInfo(id, o.optString("cwd", ""),
                        o.has("title") && !o.isNull("title") ? o.optString("title") : null,
                        dirs));
                }
            }
            String active = store.get(KEY_ACTIVE);
            if (active != null && byId.containsKey(active)) activeId = active;
            suppressAutoCreate = "true".equals(store.get(KEY_SUPPRESS_AUTO_CREATE));
            String remembered = store.get(KEY_REMEMBERED_MODEL);
            rememberedModelId = remembered != null && !remembered.isEmpty()
                    ? remembered : null;
            String activeProject = store.get(KEY_ACTIVE_PROJECT);
            activeProjectPath = activeProject != null && !activeProject.isEmpty()
                    ? activeProject : null;
            String recentRaw = store.get(KEY_RECENT_MODELS);
            if (recentRaw != null) {
                JSONArray recentArr = new JSONArray(recentRaw);
                for (int i = 0; i < recentArr.length() && recentModelIds.size() < RECENT_MODELS_CAP; i++) {
                    String id = recentArr.optString(i, "");
                    if (!id.isEmpty()) recentModelIds.add(id);
                }
            }
            String pinnedRaw = store.get(KEY_PINNED_MODELS);
            if (pinnedRaw != null) {
                JSONArray pinnedArr = new JSONArray(pinnedRaw);
                for (int i = 0; i < pinnedArr.length() && pinnedModelIds.size() < PINNED_MODELS_CAP; i++) {
                    String id = pinnedArr.optString(i, "");
                    if (!id.isEmpty() && !pinnedModelIds.contains(id)) pinnedModelIds.add(id);
                }
            }
        } catch (Exception corrupt) {
            byId.clear();
            activeId = null;
            suppressAutoCreate = false;
            rememberedModelId = null;
            activeProjectPath = null;
            recentModelIds.clear();
            pinnedModelIds.clear();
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
                if (info.additionalDirectories != null
                        && !info.additionalDirectories.isEmpty()) {
                    JSONArray dirArr = new JSONArray();
                    for (String dir : info.additionalDirectories) dirArr.put(dir);
                    o.put("additionalDirectories", dirArr);
                }
                arr.put(o);
            }
            store.put(KEY_SESSIONS, arr.toString());
            store.put(KEY_ACTIVE, activeId);
            store.put(KEY_SUPPRESS_AUTO_CREATE, suppressAutoCreate ? "true" : "false");
            store.put(KEY_REMEMBERED_MODEL, rememberedModelId);
            JSONArray recentArr = new JSONArray();
            for (String id : recentModelIds) recentArr.put(id);
            store.put(KEY_RECENT_MODELS, recentArr.toString());
            JSONArray pinnedArr = new JSONArray();
            for (String id : pinnedModelIds) pinnedArr.put(id);
            store.put(KEY_PINNED_MODELS, pinnedArr.toString());
            store.put(KEY_ACTIVE_PROJECT, activeProjectPath);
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

    /**
     * Merges agent-reported {@code cwd}/{@code title} into the entry for
     * {@code sessionId}, creating it when unknown (agent-only sessions
     * join the local registry). A null/empty title or an empty cwd
     * never clobbers a previously known non-empty value —
     * {@code session/list} entries for never-prompted sessions may
     * carry no title.
     */
    public synchronized void upsert(String sessionId, String cwd, String title) {
        if (sessionId == null || sessionId.isEmpty()) return;
        SessionInfo existing = byId.get(sessionId);
        if (existing == null) {
            byId.put(sessionId, new SessionInfo(sessionId,
                    cwd == null ? "" : cwd, title));
            return;
        }
        if (cwd != null && !cwd.isEmpty()) existing.cwd = cwd;
        if (title != null && !title.isEmpty()) existing.title = title;
    }

    /**
     * Additional directory grants for one session (#26); a copy, empty
     * when the session is unknown or has none. Grants are already
     * validated by the backend before storage; this accessor never
     * widens access on its own.
     */
    public synchronized List<String> getAdditionalDirectories(String sessionId) {
        SessionInfo info = sessionId == null ? null : byId.get(sessionId);
        if (info == null || info.additionalDirectories == null) {
            return new ArrayList<>();
        }
        return new ArrayList<>(info.additionalDirectories);
    }

    /**
     * Replaces one known session's additional directory grants (#26)
     * wholesale (the agent treats the list as the complete resulting
     * set on load/resume). Unknown sessions are a no-op — it must never
     * resurrect a deleted or pruned entry. Callers persist via
     * {@link #save()}.
     */
    public synchronized void setAdditionalDirectories(String sessionId,
                                                      List<String> dirs) {
        if (sessionId == null) return;
        SessionInfo info = byId.get(sessionId);
        if (info == null) return;
        info.setAdditionalDirectories(dirs);
    }

    /** Updates only the title of a known session; unknown ids (and a
     *  null title) are a no-op — creation goes through {@link #upsert}
     *  or {@link #put}. */
    public synchronized void renameTitle(String sessionId, String title) {
        if (sessionId == null || title == null) return;
        SessionInfo existing = byId.get(sessionId);
        if (existing != null) existing.title = title;
    }

    /** Removes a session; deleting the active session clears the
     *  active id so no stale ghost survives a restart. Returns whether
     *  the session was present. */
    public synchronized boolean remove(String sessionId) {
        if (sessionId == null) return false;
        boolean existed = byId.remove(sessionId) != null;
        if (existed && sessionId.equals(activeId)) activeId = null;
        return existed;
    }

    public synchronized String getActiveId() {
        return activeId;
    }

    public synchronized void setActive(String sessionId) {
        this.activeId = sessionId;
    }

    /**
     * Whether the backend must refrain from auto-creating a session
     * (set when the user deletes the active session — a true
     * no-session state is allowed). Persisted via {@link #save()} like
     * the active id; cleared by explicit creation/load paths in the
     * backend, never by auto-create itself.
     */
    public synchronized boolean isSuppressAutoCreate() {
        return suppressAutoCreate;
    }

    public synchronized void setSuppressAutoCreate(boolean suppressAutoCreate) {
        this.suppressAutoCreate = suppressAutoCreate;
    }

    /**
     * Last manually selected model (#36), persisted via {@link #save()}
     * like the active id; only agent-confirmed switches update it.
     * {@code null} when nothing is remembered.
     */
    public synchronized String getRememberedModelId() {
        return rememberedModelId;
    }

    /** {@code null}/empty clears the remembered model. */
    public synchronized void setRememberedModelId(String modelId) {
        this.rememberedModelId = modelId == null || modelId.isEmpty()
                ? null : modelId;
    }

    /**
     * Active project directory (#31), persisted via {@link #save()} like
     * the active id. {@code null} when unset.
     */
    public synchronized String getActiveProjectPath() {
        return activeProjectPath;
    }

    /** {@code null}/empty clears the active project path. */
    public synchronized void setActiveProjectPath(String path) {
        this.activeProjectPath = path == null || path.isEmpty()
                ? null : path;
    }

    /**
     * Most-recent-first history of manually switched models (#45);
     * persisted via {@link #save()} like the remembered model. Immutable
     * copy; empty when nothing is remembered.
     */
    public synchronized List<String> getRecentModelIds() {
        return new ArrayList<>(recentModelIds);
    }

    /**
     * Records a confirmed manual model switch (#45): dedupes the id to
     * the front and trims the history to the storage cap. Only
     * agent-confirmed {@code setConfigOption} successes call this — loads,
     * creations, and failures must not reorder Recent.
     * {@code null}/empty is a no-op.
     */
    public synchronized void recordRecentModel(String modelId) {
        if (modelId == null || modelId.isEmpty()) return;
        recentModelIds.remove(modelId);
        recentModelIds.add(0, modelId);
        while (recentModelIds.size() > RECENT_MODELS_CAP) {
            recentModelIds.remove(recentModelIds.size() - 1);
        }
    }

    /**
     * Pinned models (#44) in pin order; persisted via {@link #save()} like
     * the remembered model. Immutable copy; empty when nothing is pinned.
     */
    public synchronized List<String> getPinnedModelIds() {
        return new ArrayList<>(pinnedModelIds);
    }

    /**
     * Pins ({@code pinned} true) or unpins a model (#44). Pinning appends
     * to the back of the pin order (re-pinning an existing pin keeps its
     * position) and trims at the cap; {@code null}/empty is a no-op.
     */
    public synchronized void setModelPinned(String modelId, boolean pinned) {
        if (modelId == null || modelId.isEmpty()) return;
        if (pinned) {
            if (pinnedModelIds.contains(modelId)) return;
            pinnedModelIds.add(modelId);
            while (pinnedModelIds.size() > PINNED_MODELS_CAP) {
                pinnedModelIds.remove(0);
            }
        } else {
            pinnedModelIds.remove(modelId);
        }
    }
}
