package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * ACP client over {@link AcpTransport}: initialize / session lifecycle /
 * prompt, plus the permission-request registry. Protocol params and the
 * permission result shape are pinned by spike fixtures (protocolVersion 1,
 * result {outcome:{outcome:"selected",optionId}} — validated live).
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

    private final AcpTransport transport;
    private final BackendListener listener;
    private final long requestTimeoutMs;
    private final Map<String, PendingPermission> pendingPermissions = new ConcurrentHashMap<>();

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
                pendingPermissions.clear();
                if (discarded > 0 && listener != null) {
                    listener.onStatus("acp connection closed; discarded "
                        + discarded + " pending permission request(s)");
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
            params.put("clientCapabilities", capabilities);
            JSONObject info = new JSONObject();
            info.put("name", "Samura");
            info.put("version", "0.1.0");
            params.put("clientInfo", info);
        } catch (Exception ignored) {
        }
        transport.sendRequest("initialize", params, onOk, onErr, requestTimeoutMs);
    }

    public void newSession(String cwd, final Consumer<String> onSessionId,
                           final Consumer<JSONObject> onErr) {
        JSONObject params = sessionParams(null, cwd);
        transport.sendRequest("session/new", params, new Consumer<JSONObject>() {
            @Override
            public void accept(JSONObject result) {
                String id = result.optString("sessionId", "");
                if (id.isEmpty()) {
                    if (onErr != null) onErr.accept(AcpTransport.errorObject(-32000, "session/new returned no sessionId"));
                } else if (onSessionId != null) {
                    onSessionId.accept(id);
                }
            }
        }, onErr, requestTimeoutMs);
    }

    public void loadSession(String sessionId, String cwd,
                            Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        transport.sendRequest("session/load", sessionParams(sessionId, cwd), onOk, onErr,
                requestTimeoutMs);
    }

    public void prompt(String sessionId, String text,
                       Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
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
        transport.sendRequest("session/prompt", params, onOk, onErr);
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

    private void handleReverse(JSONObject message) {
        Object rawId = message.opt("id");
        if (!"session/request_permission".equals(message.optString("method"))) {
            transport.sendError(rawId,
                AcpTransport.errorObject(-32601, "method not found: " + message.optString("method")));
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
        JSONObject params = new JSONObject();
        try {
            if (sessionId != null) params.put("sessionId", sessionId);
            params.put("cwd", cwd);
            params.put("mcpServers", new JSONArray());
        } catch (Exception ignored) {
        }
        return params;
    }
}
