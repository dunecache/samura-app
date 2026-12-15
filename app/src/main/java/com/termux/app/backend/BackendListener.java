package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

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

    /**
     * Agent-confirmed config options for {@code sessionId} (captured from a
     * {@code session/new}, {@code session/load}, or successful
     * {@code session/set_config_option} result). Fired only when a non-empty
     * refreshed list was stored; {@code options} is an immutable snapshot.
     */
    void onConfigChanged(String sessionId, List<ConfigOptionInfo> options);

    /**
     * A {@code session/set_config_option} request did not confirm: no state
     * was stored and the previous confirmed options remain authoritative.
     * Fired for every failure path (dead/stale handle, transport/agent
     * error, empty result) alongside the readable
     * {@code session/set_config_option failed [<sessionId>]: ...} status,
     * so drivers can correlate the failure with their pending switch —
     * {@code onStatus} alone carries no session id.
     */
    void onConfigFailed(String sessionId, String configId, String message);

    /**
     * A {@code session/list} refresh completed (including the merge
     * after a successful {@code session/delete}): {@code sessions} is a
     * snapshot copy of the agent-reported entries in agent order
     * (newest first). Fired only on success — a failed first page
     * leaves the previous snapshot in place and surfaces via
     * {@link #onStatus} instead.
     */
    void onAgentSessionsRefreshed(List<AgentSessionInfo> sessions);
}
