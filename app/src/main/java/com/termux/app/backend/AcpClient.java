package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * ACP client over {@link AcpTransport}: initialize / session lifecycle /
 * prompt, plus the permission-request registry. Protocol params and the
 * permission result shape are pinned by spike fixtures (protocolVersion 1,
 * result {outcome:{outcome:"selected",optionId}} — validated live).
 * Fork/resume/close and the {@code _session/steering} extension shapes
 * are pinned by probes #54/#55 against the agent's v2.3.2 ACP service
 * (see {@code spike/FINDINGS-fork-resume-close.md} and
 * {@code spike/FINDINGS-steering.md}).
 */
public final class AcpClient {

    public static final int PROTOCOL_VERSION = 1;

    /** initialize/session-new/session-load timeout; prompt stays unbounded. */
    public static final long DEFAULT_REQUEST_TIMEOUT_MS = 30_000L;

    private static final class PendingPermission {
        final Object rawId;
        final JSONObject raw;

        PendingPermission(Object rawId, JSONObject raw) {
            this.rawId = rawId;
            this.raw = raw;
        }
    }

    private static final class PendingElicitation {
        final Object rawId;
        final JSONObject raw;

        PendingElicitation(Object rawId, JSONObject raw) {
            this.rawId = rawId;
            this.raw = raw;
        }
    }

    private final AcpTransport transport;
    private final BackendListener listener;
    private final long requestTimeoutMs;
    private final Map<String, PendingPermission> pendingPermissions = new ConcurrentHashMap<>();
    private final Map<String, PendingElicitation> pendingElicitations = new ConcurrentHashMap<>();

    public AcpClient(AcpTransport transport, BackendListener listener) {
        this(transport, listener, DEFAULT_REQUEST_TIMEOUT_MS);
    }

    public AcpClient(AcpTransport transport, final BackendListener listener,
                     long requestTimeoutMs) {
        this.transport = transport;
        this.listener = listener;
        this.requestTimeoutMs = requestTimeoutMs;
        transport.setNotificationHandler(new AcpTransport.NotificationHandler() {
            @Override
            public void onNotification(JSONObject params) {
                if (listener != null && params != null) listener.onUpdate(params);
            }
        });
        transport.setReverseRequestHandler(new AcpTransport.ReverseRequestHandler() {
            @Override
            public void onReverseRequest(JSONObject message) {
                handleReverse(message);
            }
        });
        transport.setCloseListener(new Runnable() {
            @Override
            public void run() {
                int discarded = pendingPermissions.size();
                int discardedQuestions = pendingElicitations.size();
                pendingPermissions.clear();
                pendingElicitations.clear();
                if (discarded > 0 && listener != null) {
                    listener.onStatus("acp connection closed; discarded "
                        + discarded + " pending permission request(s)");
                }
                if (discardedQuestions > 0 && listener != null) {
                    listener.onStatus("acp connection closed; discarded "
                        + discardedQuestions + " pending question(s)");
                }
            }
        });
    }

    public void initialize(Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        JSONObject params = new JSONObject();
        JSONObject capabilities = new JSONObject();
        JSONObject fs = new JSONObject();
        JSONObject terminal = new JSONObject();
        try {
            params.put("protocolVersion", PROTOCOL_VERSION);
            fs.put("readTextFile", false);
            fs.put("writeTextFile", false);
            capabilities.put("fs", fs);
            capabilities.put("terminal", false);
            JSONObject elicitation = new JSONObject();
            elicitation.put("form", new JSONObject());
            capabilities.put("elicitation", elicitation);
            params.put("clientCapabilities", capabilities);
            JSONObject info = new JSONObject();
            info.put("name", "Samura");
            info.put("version", "0.1.0");
            params.put("clientInfo", info);
        } catch (Exception ignored) {
        }
        transport.sendRequest("initialize", params, onOk, onErr, requestTimeoutMs);
    }

    /** Full {@code session/new} outcome: id plus the result's configOptions. */
    public static final class NewSessionResult {
        public final String sessionId;
        public final List<ConfigOptionInfo> configOptions;
        public final JSONObject rawResult;

        NewSessionResult(String sessionId, List<ConfigOptionInfo> configOptions,
                         JSONObject rawResult) {
            this.sessionId = sessionId == null ? "" : sessionId;
            this.configOptions = configOptions;
            this.rawResult = rawResult;
        }
    }

    public void newSession(final String cwd, final Consumer<String> onSessionId,
                           final Consumer<JSONObject> onErr) {
        newSessionFull(cwd, new Consumer<NewSessionResult>() {
            @Override public void accept(NewSessionResult result) {
                if (onSessionId != null) onSessionId.accept(result.sessionId);
            }
        }, onErr);
    }

    /**
     * {@code session/new} delivering the full result. A separate name (not an
     * overload) because {@code Consumer<String>} and
     * {@code Consumer<JSONObject>} erase to the same signature; the existing
     * {@link #newSession} keeps its exact contract for current callers.
     */
    public void newSessionFull(String cwd, final Consumer<NewSessionResult> onOk,
                               final Consumer<JSONObject> onErr) {
        newSessionFull(cwd, null, onOk, onErr);
    }

    /**
     * {@code session/new} with caller-supplied ACP MCP servers; see
     * {@link #loadSession(String, String, JSONArray, Consumer, Consumer)}
     * for why an empty list leaves config-file servers untouched.
     */
    public void newSessionFull(String cwd, JSONArray mcpServers,
                               final Consumer<NewSessionResult> onOk,
                               final Consumer<JSONObject> onErr) {
        newSessionFull(cwd, mcpServers, null, onOk, onErr);
    }

    /** {@code session/new} with additional directory grants (#26): the
     *  grants are stored on the created session agent-side. */
    public void newSessionFull(String cwd, JSONArray mcpServers,
                               List<String> additionalDirectories,
                               final Consumer<NewSessionResult> onOk,
                               final Consumer<JSONObject> onErr) {
        JSONObject params = sessionParams(null, cwd, mcpServers,
                additionalDirectories);
        transport.sendRequest("session/new", params, new Consumer<JSONObject>() {
            @Override
            public void accept(JSONObject result) {
                String id = result == null ? "" : result.optString("sessionId", "");
                if (id.isEmpty()) {
                    if (onErr != null) onErr.accept(AcpTransport.errorObject(-32000, "session/new returned no sessionId"));
                } else if (onOk != null) {
                    onOk.accept(new NewSessionResult(id,
                            ConfigOptionInfo.parseResult(result), result));
                }
            }
        }, onErr, requestTimeoutMs);
    }

    public void loadSession(String sessionId, String cwd,
                            Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        loadSession(sessionId, cwd, null, onOk, onErr);
    }

    /**
     * {@code session/load} with caller-supplied ACP MCP servers (the
     * {@code mcpServers} list: stdio and HTTP shapes per the ACP schema).
     * A null/empty list sends the same empty array as before, so
     * config-file MCP servers (loaded by the agent from project/global
     * config, independently of this transport-level list) are unaffected
     * (#53/#64).
     */
    public void loadSession(String sessionId, String cwd, JSONArray mcpServers,
                            Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        loadSession(sessionId, cwd, mcpServers, null, onOk, onErr);
    }

    /**
     * {@code session/load} with additional directory grants (#26): a
     * non-empty list is sent as the complete resulting root set for the
     * loaded session; null/empty omits the param entirely.
     */
    public void loadSession(String sessionId, String cwd, JSONArray mcpServers,
                            List<String> additionalDirectories,
                            Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        transport.sendRequest("session/load",
                sessionParams(sessionId, cwd, mcpServers, additionalDirectories),
                onOk, onErr, requestTimeoutMs);
    }

    /**
     * {@code session/fork {sessionId, cwd, mcpServers}} (probe #55: the
     * agent advertises {@code sessionCapabilities.fork}; the request
     * requires the source session's own cwd — any other directory is
     * rejected with an invalid-params directory-mismatch error). The
     * success result is the same shape as {@code session/new}
     * ({@code {sessionId, configOptions}} for the fork), so it reuses
     * {@link NewSessionResult}; timed like new/load (30s default).
     */
    public void forkSession(String sessionId, String cwd,
                            final Consumer<NewSessionResult> onOk,
                            final Consumer<JSONObject> onErr) {
        forkSession(sessionId, cwd, null, onOk, onErr);
    }

    public void forkSession(String sessionId, String cwd, JSONArray mcpServers,
                            final Consumer<NewSessionResult> onOk,
                            final Consumer<JSONObject> onErr) {
        forkSession(sessionId, cwd, mcpServers, null, onOk, onErr);
    }

    /** Fork with additional directory grants (#26): the fork inherits
     *  the source's roots only when the caller passes them (the agent
     *  replaces the inherited set with this request's). */
    public void forkSession(String sessionId, String cwd, JSONArray mcpServers,
                            List<String> additionalDirectories,
                            final Consumer<NewSessionResult> onOk,
                            final Consumer<JSONObject> onErr) {
        transport.sendRequest("session/fork",
                sessionParams(sessionId, cwd, mcpServers, additionalDirectories),
                new Consumer<JSONObject>() {
                    @Override
                    public void accept(JSONObject result) {
                        String id = result == null ? "" : result.optString("sessionId", "");
                        if (id.isEmpty()) {
                            if (onErr != null) onErr.accept(AcpTransport.errorObject(-32000, "session/fork returned no sessionId"));
                        } else if (onOk != null) {
                            onOk.accept(new NewSessionResult(id,
                                    ConfigOptionInfo.parseResult(result), result));
                        }
                    }
                }, onErr, requestTimeoutMs);
    }

    /**
     * {@code session/resume {sessionId, cwd, mcpServers}} (probe #55):
     * re-attaches an existing session WITHOUT replaying its history
     * (that is what {@code session/load} adds). The success result is
     * {@code {configOptions}} like load's; {@code cwd} must be the
     * session's own directory, same as fork/load. Timed like new/load.
     */
    public void resumeSession(String sessionId, String cwd,
                              Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        resumeSession(sessionId, cwd, null, onOk, onErr);
    }

    public void resumeSession(String sessionId, String cwd, JSONArray mcpServers,
                              Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        resumeSession(sessionId, cwd, mcpServers, null, onOk, onErr);
    }

    /**
     * {@code session/resume} with additional directory grants (#26):
     * resume re-activates the given root set agent-side, which makes it
     * the apply path for grant changes on an attached session (no
     * replay, unlike load).
     */
    public void resumeSession(String sessionId, String cwd, JSONArray mcpServers,
                              List<String> additionalDirectories,
                              Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        transport.sendRequest("session/resume",
                sessionParams(sessionId, cwd, mcpServers, additionalDirectories),
                onOk, onErr, requestTimeoutMs);
    }

    /**
     * {@code session/close {sessionId}} (probe #55): detaches the
     * session agent-side and frees its resources (cancelling any
     * in-flight work first). Unlike {@code session/delete} the session
     * itself survives — except that the agent discards a never-prompted
     * session on close instead of keeping an empty shell. Success
     * result is {@code {}}; timed like new/load (30s default).
     */
    public void closeSession(String sessionId,
                             Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        JSONObject params = new JSONObject();
        try {
            params.put("sessionId", sessionId == null ? "" : sessionId);
        } catch (Exception ignored) {
        }
        transport.sendRequest("session/close", params, onOk, onErr, requestTimeoutMs);
    }

    /**
     * {@code session/set_config_option {sessionId, configId, value}} (spike
     * #18: same call for model/effort/mode). Success result is
     * {@code {configOptions:[...]}} with currentValues already refreshed;
     * parse it with {@link ConfigOptionInfo#parseResult}. Timed like
     * new/load (30s default), unlike the unbounded prompt.
     */
    public void setConfigOption(String sessionId, String configId, String value,
                                Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        JSONObject params = new JSONObject();
        try {
            params.put("sessionId", sessionId == null ? "" : sessionId);
            params.put("configId", configId == null ? "" : configId);
            params.put("value", value == null ? "" : value);
        } catch (Exception ignored) {
        }
        transport.sendRequest("session/set_config_option", params, onOk, onErr,
                requestTimeoutMs);
    }

    /** Full {@code session/list} page outcome: entries plus the opaque
     *  {@code nextCursor} ({@code null} on the last page). */
    public static final class ListSessionsResult {
        public final List<AgentSessionInfo> sessions;
        public final String nextCursor;

        ListSessionsResult(List<AgentSessionInfo> sessions, String nextCursor) {
            this.sessions = sessions == null
                    ? Collections.<AgentSessionInfo>emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(sessions));
            this.nextCursor = nextCursor == null || nextCursor.isEmpty()
                    ? null : nextCursor;
        }
    }

    /**
     * {@code session/list {}} for the first page, or
     * {@code {cursor}} (the previous page's opaque {@code nextCursor})
     * for following pages (spike #18 §4; the cursor param name is
     * schema-inferred, so callers must tolerate a failed follow-up
     * page). Timed like new/load (30s default).
     */
    public void listSessions(String cursor, final Consumer<ListSessionsResult> onOk,
                             final Consumer<JSONObject> onErr) {
        JSONObject params = new JSONObject();
        try {
            if (cursor != null && !cursor.isEmpty()) params.put("cursor", cursor);
        } catch (Exception ignored) {
        }
        transport.sendRequest("session/list", params, new Consumer<JSONObject>() {
            @Override
            public void accept(JSONObject result) {
                if (onOk != null) {
                    onOk.accept(new ListSessionsResult(
                            AgentSessionInfo.parseResult(result),
                            AgentSessionInfo.parseNextCursor(result)));
                }
            }
        }, onErr, requestTimeoutMs);
    }

    /**
     * {@code session/delete {sessionId}} (spike #18 §5: result
     * {@code {}}; the id is gone from {@code session/list} afterwards
     * and {@code session/load} fails {@code -32602}). Timed like
     * new/load (30s default).
     */
    public void deleteSession(String sessionId,
                              Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        JSONObject params = new JSONObject();
        try {
            params.put("sessionId", sessionId == null ? "" : sessionId);
        } catch (Exception ignored) {
        }
        transport.sendRequest("session/delete", params, onOk, onErr,
                requestTimeoutMs);
    }

    public void prompt(String sessionId, String text,
                       Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        prompt(sessionId, text, Collections.<Attachment>emptyList(), onOk, onErr);
    }

    /**
     * Attachment-aware prompt (#22): the {@code prompt} array is one
     * {@code text} block (only when the text is non-empty, or always
     * when there are no attachments — preserving the exact legacy
     * text-only wire shape) followed by one {@code resource_link} block
     * per staged attachment, in order. File bytes never enter the
     * JSON-RPC pipe; the agent reads the {@code file://} paths itself.
     * Attachments without a local path (replay display copies) are
     * skipped — they are display metadata, never sendable state.
     */
    public void prompt(String sessionId, String text,
                       List<Attachment> attachments,
                       Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        JSONObject params = new JSONObject();
        JSONArray prompt = new JSONArray();
        try {
            List<Attachment> links = attachments == null
                    ? Collections.<Attachment>emptyList() : attachments;
            if ((text != null && !text.isEmpty()) || links.isEmpty()) {
                JSONObject block = new JSONObject();
                block.put("type", "text");
                block.put("text", text == null ? "" : text);
                prompt.put(block);
            }
            for (Attachment attachment : links) {
                if (attachment == null || !attachment.hasLocalPath()) {
                    continue;
                }
                JSONObject block = new JSONObject();
                block.put("type", "resource_link");
                block.put("uri", "file://" + attachment.path);
                block.put("name", attachment.displayName);
                block.put("mimeType", attachment.mimeType);
                block.put("size", attachment.sizeBytes);
                prompt.put(block);
            }
            params.put("sessionId", sessionId);
            params.put("prompt", prompt);
        } catch (Exception ignored) {
        }
        transport.sendRequest("session/prompt", params, onOk, onErr);
    }

    /** Parsed {@code _session/steering} outcome (probe #54). */
    public static final class SteerResult {
        /** Raw {@code outcome} string from the agent ("injected" /
         *  "promptRequired"); "" when the result carried none. */
        public final String outcome;
        /** Raw {@code reason} string ("noRunningTurn"); "" when absent. */
        public final String reason;

        SteerResult(String outcome, String reason) {
            this.outcome = outcome == null ? "" : outcome;
            this.reason = reason == null ? "" : reason;
        }

        /** True only for an agent-confirmed mid-turn injection. Anything
         *  else (promptRequired, unknown, malformed) must be treated as
         *  not delivered: the caller queues it for the next prompt. */
        public boolean isInjected() {
            return "injected".equals(outcome);
        }

        static SteerResult parse(JSONObject result) {
            if (result == null) return new SteerResult("", "");
            return new SteerResult(result.optString("outcome", ""),
                    result.optString("reason", ""));
        }
    }

    /**
     * {@code _session/steering {sessionId, prompt}} (probe #54): the
     * agent's interim extension (advertised as
     * {@code _meta.steering.supported} on initialize, until ACP grows
     * native mid-turn steering) that injects a message into the
     * currently running turn with steer delivery. It never starts a
     * turn: with nothing running the agent answers
     * {@code {outcome:"promptRequired", reason:"noRunningTurn"}} and
     * the message must go out as a normal next {@code session/prompt}
     * instead. A plain second {@code session/prompt} while one is in
     * flight is rejected by the agent, so this is the only in-flight
     * delivery shape. Timed like new/load (30s default): steering only
     * submits, it does not wait for the turn to finish.
     */
    public void steer(String sessionId, String text,
                      final Consumer<SteerResult> onOk,
                      final Consumer<JSONObject> onErr) {
        JSONObject params = new JSONObject();
        JSONArray prompt = new JSONArray();
        JSONObject block = new JSONObject();
        try {
            block.put("type", "text");
            block.put("text", text);
            prompt.put(block);
            params.put("sessionId", sessionId);
            params.put("prompt", prompt);
        } catch (Exception ignored) {
        }
        transport.sendRequest("_session/steering", params, new Consumer<JSONObject>() {
            @Override
            public void accept(JSONObject result) {
                if (onOk != null) onOk.accept(SteerResult.parse(result));
            }
        }, onErr, requestTimeoutMs);
    }

    public void cancelSession(String sessionId) {
        JSONObject params = new JSONObject();
        try {
            params.put("sessionId", sessionId);
        } catch (Exception ignored) {
        }
        transport.sendNotification("session/cancel", params);
    }

    /** Resolves a queued permission request exactly once; unknown ids are a no-op. */
    public void answerPermission(String requestId, String optionId) {
        if (optionId == null || optionId.isEmpty()) {
            if (listener != null) listener.onStatus("invalid permission option for request " + requestId);
            return;
        }
        PendingPermission pending = pendingPermissions.remove(requestId);
        if (pending == null) return;
        JSONObject outcome = new JSONObject();
        JSONObject result = new JSONObject();
        try {
            outcome.put("outcome", "selected");
            outcome.put("optionId", optionId);
            result.put("outcome", outcome);
        } catch (Exception ignored) {
        }
        if (!transport.sendResult(pending.rawId, result) && listener != null) {
            listener.onStatus("failed to send permission answer for request " + requestId);
        }
    }

    public int pendingPermissionCount() {
        return pendingPermissions.size();
    }

    /**
     * Drops pending permission requests for a terminal session so a
     * finished/cancelled turn cannot resurrect a dead card on the next
     * snapshot reconciliation. A null/empty session id drops all pending
     * requests. Returns the number removed.
     */
    public int discardPendingPermissions(String sessionId) {
        return discardPending(pendingPermissions, sessionId);
    }

    /** Snapshot for a (re)appearing driver:
     *  [{requestId, sessionId, options, toolCall?}]. The toolCall (when
     *  the request carried one) lets the driver re-render the same
     *  permission card without the original reverse-request message. */
    public java.util.List<JSONObject> pendingPermissionSnapshots() {
        java.util.List<JSONObject> out = new java.util.ArrayList<>();
        for (Map.Entry<String, PendingPermission> e : pendingPermissions.entrySet()) {
            JSONObject snap = new JSONObject();
            JSONObject params = e.getValue().raw.optJSONObject("params");
            try {
                snap.put("requestId", e.getKey());
                snap.put("sessionId", params == null ? "" : params.optString("sessionId", ""));
                snap.put("options", params == null ? new JSONArray() : params.optJSONArray("options"));
                JSONObject toolCall = params == null ? null : params.optJSONObject("toolCall");
                if (toolCall != null) snap.put("toolCall", toolCall);
            } catch (Exception ignored) {
            }
            out.add(snap);
        }
        return out;
    }

    /**
     * Answers a pending form elicitation exactly once; unknown ids are a
     * no-op. Accept sends {@code {action:"accept", content:{...}}}; cancel
     * sends {@code {action:"cancel"}}. Content is ignored when not accepting.
     */
    public void answerElicitation(String requestId, boolean accept, JSONObject content) {
        PendingElicitation pending = pendingElicitations.remove(requestId);
        if (pending == null) return;
        JSONObject result = new JSONObject();
        try {
            result.put("action", accept ? "accept" : "cancel");
            if (accept) {
                result.put("content", content == null ? new JSONObject() : content);
            }
        } catch (Exception ignored) {
        }
        if (!transport.sendResult(pending.rawId, result) && listener != null) {
            listener.onStatus("failed to send answer for question " + requestId);
        }
    }

    public int pendingElicitationCount() {
        return pendingElicitations.size();
    }

    /** Drops pending form elicitations for a terminal session; see
     *  {@link #discardPendingPermissions(String)}. */
    public int discardPendingElicitations(String sessionId) {
        return discardPending(pendingElicitations, sessionId);
    }

    private static <T> int discardPending(Map<String, T> pending, String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            int count = pending.size();
            pending.clear();
            return count;
        }
        List<String> toRemove = new ArrayList<>();
        for (Map.Entry<String, T> e : pending.entrySet()) {
            T value = e.getValue();
            JSONObject raw = null;
            if (value instanceof PendingPermission) {
                raw = ((PendingPermission) value).raw;
            } else if (value instanceof PendingElicitation) {
                raw = ((PendingElicitation) value).raw;
            }
            if (sessionMatches(raw, sessionId)) toRemove.add(e.getKey());
        }
        int removed = 0;
        for (String key : toRemove) {
            if (pending.remove(key) != null) removed++;
        }
        return removed;
    }

    private static boolean sessionMatches(JSONObject raw, String sessionId) {
        JSONObject params = raw == null ? null : raw.optJSONObject("params");
        return params != null && sessionId.equals(params.optString("sessionId", ""));
    }

    /** Snapshot for a (re)appearing driver:
     *  [{requestId, sessionId, toolCallId?, message?, requestedSchema?}]. */
    public java.util.List<JSONObject> pendingElicitationSnapshots() {
        java.util.List<JSONObject> out = new java.util.ArrayList<>();
        for (Map.Entry<String, PendingElicitation> e : pendingElicitations.entrySet()) {
            JSONObject snap = new JSONObject();
            JSONObject params = e.getValue().raw.optJSONObject("params");
            try {
                snap.put("requestId", e.getKey());
                snap.put("sessionId", params == null ? "" : params.optString("sessionId", ""));
                String toolCallId = params == null ? "" : params.optString("toolCallId", "");
                if (!toolCallId.isEmpty()) snap.put("toolCallId", toolCallId);
                String message = params == null ? "" : params.optString("message", "");
                if (!message.isEmpty()) snap.put("message", message);
                JSONObject schema = params == null ? null : params.optJSONObject("requestedSchema");
                if (schema != null) snap.put("requestedSchema", schema);
            } catch (Exception ignored) {
            }
            out.add(snap);
        }
        return out;
    }

    private void handleReverse(JSONObject message) {
        Object rawId = message.opt("id");
        String method = message.optString("method");
        if ("elicitation/create".equals(method)) {
            JSONObject params = message.optJSONObject("params");
            if (params == null) params = new JSONObject();
            String requestId = String.valueOf(rawId);
            pendingElicitations.put(requestId, new PendingElicitation(rawId, message));
            JSONObject schema = params.optJSONObject("requestedSchema");
            if (listener != null) {
                listener.onElicitationRequest(requestId,
                    params.optString("sessionId", ""),
                    schema == null ? new JSONObject() : schema, message);
            }
            return;
        }
        if (!"session/request_permission".equals(method)) {
            transport.sendError(rawId,
                AcpTransport.errorObject(-32601, "method not found: " + method));
            return;
        }
        JSONObject params = message.optJSONObject("params");
        if (params == null) params = new JSONObject();
        String requestId = String.valueOf(rawId);
        pendingPermissions.put(requestId, new PendingPermission(rawId, message));
        JSONArray options = params.optJSONArray("options");
        if (listener != null) {
            listener.onPermissionRequest(requestId, params.optString("sessionId", ""),
                options == null ? new JSONArray() : options, message);
        }
    }

    private static JSONObject sessionParams(String sessionId, String cwd) {
        return sessionParams(sessionId, cwd, null);
    }

    private static JSONObject sessionParams(String sessionId, String cwd,
                                            JSONArray mcpServers) {
        return sessionParams(sessionId, cwd, mcpServers, null);
    }

    /**
     * Full lifecycle params (#26): {@code additionalDirectories} is
     * sent whenever the caller supplies a list — including an explicit
     * empty one, which is how a full removal clears the agent-side
     * roots (the agent treats a present list as the complete resulting
     * root set on load/resume/fork and stores it for
     * {@code session/list} echo). {@code null} omits the key entirely,
     * preserving the exact pre-#26 wire shape for callers that do not
     * track grants.
     */
    private static JSONObject sessionParams(String sessionId, String cwd,
                                            JSONArray mcpServers,
                                            List<String> additionalDirectories) {
        JSONObject params = new JSONObject();
        try {
            if (sessionId != null) params.put("sessionId", sessionId);
            params.put("cwd", cwd);
            params.put("mcpServers", mcpServers == null ? new JSONArray() : mcpServers);
            if (additionalDirectories != null) {
                JSONArray dirs = new JSONArray();
                for (String dir : additionalDirectories) {
                    if (dir != null && !dir.isEmpty()) dirs.put(dir);
                }
                params.put("additionalDirectories", dirs);
            }
        } catch (Exception ignored) {
        }
        return params;
    }
}
