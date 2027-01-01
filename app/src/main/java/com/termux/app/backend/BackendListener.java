package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/** Callbacks from the backend (ACP client) to whoever drives the app. */
public interface BackendListener {
    /** Explicit prompt outcome supplied by the backend (not inferred
     *  from the stop-reason string). */
    enum PromptOutcome { SUCCESS, CANCELLED, FAILED }

    void onStatus(String status);

    /** Raw `session/update` params, passed through uninterpreted. */
    void onUpdate(JSONObject params);

    /** Agent reverse request; {@code options} are the agent-supplied choices. */
    void onPermissionRequest(String requestId, String sessionId, JSONArray options, JSONObject raw);

    /**
     * Agent reverse form elicitation (the question tool). {@code schema} is
     * the raw {@code requestedSchema}; {@code raw} is the full JSON-RPC
     * message. Answer through the backend's elicitation reply API.
     */
    default void onElicitationRequest(String requestId, String sessionId,
                                      JSONObject schema, JSONObject raw) {
    }

    /**
     * A {@code session/prompt} call finished: {@code stopReasonOrError} is
     * the result stop reason (e.g. {@code end_turn}) on success, or the
     * error message on failure.
     */
    void onPromptFinished(String sessionId, String stopReasonOrError);

    /**
     * Typed prompt-completion callback: {@code outcome} is the backend's
     * explicit success/failure result. The default delegates to the legacy
     * two-argument callback so existing drivers keep working.
     */
    default void onPromptFinished(String sessionId, String stopReasonOrError,
                                  PromptOutcome outcome) {
        onPromptFinished(sessionId, stopReasonOrError);
    }

    /**
     * The live ACP handle died (or was invalidated and will be respawned)
     * without a prompt result; in-flight turns must be treated as failed.
     */
    default void onBackendHandleLost() {
    }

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
     * Transient per-session status from agent notices (#20: a scheduled
     * model retry, a running/failed compaction). {@code status} is the
     * display text while the condition holds, or {@code null} when it
     * clears (retry fired, compaction finished, prompt finished/cancelled,
     * session deleted/closed). Fired only on change. Drivers apply it to
     * the named session only — a background session's status must never
     * land on the active session's status line.
     */
    default void onSessionStatus(String sessionId, String status) {
    }

    /**
     * The depth-1 queued follow-up for {@code sessionId} (see the
     * backend's steering dispatch, #54/#67) transitioned: a message
     * was queued behind the in-flight prompt ({@code queued=true}),
     * or the queue emptied ({@code queued=false}) because the message
     * was delivered as the next prompt, discarded via Stop, or the
     * session was deleted/closed. Fired only on transitions, never
     * for a queue-state no-op. Drivers show their queued chip from
     * this signal for the active session.
     */
    default void onQueuedPromptChanged(String sessionId, boolean queued) {
    }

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
