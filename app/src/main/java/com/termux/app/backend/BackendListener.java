package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;

/** Callbacks from the backend (ACP client) to whoever drives the app. */
public interface BackendListener {
    void onStatus(String status);

    /** Raw `session/update` params, passed through uninterpreted. */
    void onUpdate(JSONObject params);

    /** Agent reverse request; {@code options} are the agent-supplied choices. */
    void onPermissionRequest(String requestId, String sessionId, JSONArray options, JSONObject raw);

    /**
     * A {@code session/prompt} call finished: {@code stopReasonOrError} is
     * the result stop reason (e.g. {@code end_turn}) on success, or the
     * error message on failure.
     */
    void onPromptFinished(String sessionId, String stopReasonOrError);
}
