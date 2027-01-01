package com.termux.app.backend;

import org.json.JSONObject;

import java.util.List;

/**
 * Parsed {@code session/update} params for the notice kinds the backend
 * itself acts on (tickets #19/#20/#21 in samura-app): session titles and
 * retry/compaction status markers riding {@code session_info_update}, and
 * externally-driven configuration changes riding
 * {@code config_option_update}. Everything else parses to an empty notice.
 *
 * <p>Wire shapes are pinned against the bundled agent (OpenCode 2.3.2 ACP
 * service, {@code translate.ts}/{@code compaction.ts}):
 * <ul>
 *   <li><b>Retry</b>: {@code session_info_update} with
 *       {@code _meta["opencode/retry"]} set to
 *       {@code {attempt, nextRetryAt, error}} when a retry is scheduled,
 *       and to JSON {@code null} when the step starts (the retry fired).
 *       {@code error} is a session-error object ({@code {type,message}});
 *       a plain string is also tolerated.</li>
 *   <li><b>Compaction</b>: Samura does not advertise the ACP
 *       {@code session.compaction} client capability, so the agent uses
 *       its marker form: {@code session_info_update} with
 *       {@code _meta["opencode/compaction"]} =
 *       {@code {status, messageId, reason, error?}} where status is
 *       {@code started}/{@code completed}/{@code failed} and error is the
 *       same session-error object (an interrupted/aborted compaction
 *       reports {@code failed} with error type {@code aborted} or
 *       {@code compaction.interrupted}).</li>
 *   <li><b>Title</b>: the ACP schema allows a {@code title} field on
 *       {@code session_info_update} (all fields optional; {@code null}
 *       means clear). The pinned agent does not emit titles that way
 *       today — titles arrive via {@code session/list}, which stays the
 *       backstop — but a schema-conformant title is honored here so newer
 *       agents update the UI live with no client change. A null/missing
 *       title is title-less, never a clear: existing titles are kept.</li>
 *   <li><b>Config</b>: {@code config_option_update} carries the FULL
 *       {@code configOptions} set (the agent sends it when a selection
 *       changes outside this client — another client, a slash command,
 *       or a mode switch).</li>
 * </ul>
 *
 * <p>Pure and tolerant like {@link ConfigOptionInfo}: null/malformed
 * params, unknown kinds, and malformed markers parse to an empty notice
 * and never throw — notification handling runs on the transport reader
 * thread, where a throw could kill the connection.
 */
public final class SessionNotice {

    /** Retry marker state. */
    public enum RetryState { NONE, SET, CLEARED }

    /** Compaction marker state. */
    public enum CompactionState { NONE, SET, CLEARED }

    /** {@code _meta} key carrying the retry marker (agent constant). */
    public static final String RETRY_META = "opencode/retry";
    /** {@code _meta} key carrying the compaction marker (agent constant). */
    public static final String COMPACTION_META = "opencode/compaction";

    public final String sessionId;
    /** Session title from the update, or {@code null} when title-less. */
    public final String title;
    /** Full parsed option set for {@code config_option_update}, or
     *  {@code null} when the update is not one (an empty list stays an
     *  empty list: the caller stores nothing for it). */
    public final List<ConfigOptionInfo> configOptions;
    public final RetryState retryState;
    /** Retry attempt number (0 when the marker carried none). */
    public final int retryAttempt;
    /** ISO timestamp of the scheduled retry, "" when absent. */
    public final String retryNextAt;
    /** Human-readable retry reason, "" when absent. */
    public final String retryError;
    public final CompactionState compactionState;
    /** Raw compaction status word ("started"/"completed"/"failed"/...). */
    public final String compactionStatus;
    /** Human-readable compaction failure message, "" when absent. */
    public final String compactionError;
    /** Compaction error type word, "" when absent. */
    public final String compactionErrorType;

    private static final SessionNotice EMPTY = new SessionNotice(
            "", null, null, RetryState.NONE, 0, "", "",
            CompactionState.NONE, "", "", "");

    private SessionNotice(String sessionId, String title,
                          List<ConfigOptionInfo> configOptions,
                          RetryState retryState, int retryAttempt,
                          String retryNextAt, String retryError,
                          CompactionState compactionState,
                          String compactionStatus, String compactionError,
                          String compactionErrorType) {
        this.sessionId = sessionId == null ? "" : sessionId;
        this.title = title;
        this.configOptions = configOptions;
        this.retryState = retryState == null ? RetryState.NONE : retryState;
        this.retryAttempt = Math.max(0, retryAttempt);
        this.retryNextAt = retryNextAt == null ? "" : retryNextAt;
        this.retryError = retryError == null ? "" : retryError;
        this.compactionState = compactionState == null
                ? CompactionState.NONE : compactionState;
        this.compactionStatus = compactionStatus == null ? "" : compactionStatus;
        this.compactionError = compactionError == null ? "" : compactionError;
        this.compactionErrorType = compactionErrorType == null
                ? "" : compactionErrorType;
    }

    /** Parses raw {@code session/update} params; never throws. */
    public static SessionNotice parse(JSONObject params) {
        try {
            if (params == null) return EMPTY;
            JSONObject update = params.optJSONObject("update");
            if (update == null) return EMPTY;
            String sessionId = params.optString("sessionId", "");
            String kind = update.optString("sessionUpdate", "");
            if ("session_info_update".equals(kind)) {
                return parseInfoUpdate(sessionId, update);
            }
            if ("config_option_update".equals(kind)) {
                return new SessionNotice(sessionId, null,
                        ConfigOptionInfo.parseArray(
                                update.optJSONArray("configOptions")),
                        RetryState.NONE, 0, "", "",
                        CompactionState.NONE, "", "", "");
            }
            return EMPTY;
        } catch (Exception ignored) {
            return EMPTY;
        }
    }

    private static SessionNotice parseInfoUpdate(String sessionId,
                                                 JSONObject update) {
        // Title: schema says null clears, but the ticket contract (#19)
        // is that title-less/malformed updates never clear an existing
        // title, so null/missing/empty all read as "no title here".
        String title = null;
        if (update.has("title") && !update.isNull("title")) {
            String raw = update.optString("title", "");
            if (!raw.trim().isEmpty()) title = raw;
        }
        RetryState retryState = RetryState.NONE;
        int attempt = 0;
        String nextAt = "";
        String retryError = "";
        CompactionState compactionState = CompactionState.NONE;
        String compactionStatus = "";
        String compactionError = "";
        String compactionErrorType = "";
        JSONObject meta = update.optJSONObject("_meta");
        if (meta != null) {
            if (meta.has(RETRY_META)) {
                if (meta.isNull(RETRY_META)) {
                    retryState = RetryState.CLEARED;
                } else {
                    JSONObject retry = meta.optJSONObject(RETRY_META);
                    if (retry != null) {
                        retryState = RetryState.SET;
                        attempt = retry.optInt("attempt", 0);
                        nextAt = retry.optString("nextRetryAt", "");
                        retryError = errorMessage(retry.opt("error"));
                    }
                }
            }
            if (meta.has(COMPACTION_META)) {
                JSONObject marker = meta.optJSONObject(COMPACTION_META);
                if (marker != null) {
                    compactionStatus = marker.optString("status", "");
                    compactionError = errorMessage(marker.opt("error"));
                    compactionErrorType = errorType(marker.opt("error"));
                    compactionState = compactionStateFor(
                            compactionStatus, compactionError,
                            compactionErrorType);
                }
            }
        }
        return new SessionNotice(sessionId, title, null,
                retryState, attempt, nextAt, retryError,
                compactionState, compactionStatus, compactionError,
                compactionErrorType);
    }

    /** Compaction display state for a marker: running/failed show text,
     *  completion/cancellation clears it, anything else is ignored. An
     *  abort-shaped failure is a user interruption, not an error to keep
     *  showing — it clears like a completion. */
    private static CompactionState compactionStateFor(String status,
                                                      String error,
                                                      String errorType) {
        String s = status == null ? "" : status.trim();
        if ("started".equalsIgnoreCase(s) || "in_progress".equalsIgnoreCase(s)) {
            return CompactionState.SET;
        }
        if ("completed".equalsIgnoreCase(s) || "cancelled".equalsIgnoreCase(s)) {
            return CompactionState.CLEARED;
        }
        if ("failed".equalsIgnoreCase(s)) {
            if ("aborted".equalsIgnoreCase(errorType)
                    || "compaction.interrupted".equalsIgnoreCase(errorType)
                    || "Compaction cancelled".equals(error.trim())) {
                return CompactionState.CLEARED;
            }
            return CompactionState.SET;
        }
        return CompactionState.NONE;
    }

    /** Display text for a SET retry marker: attempt and reason when the
     *  agent reported them, never an invented countdown. */
    public String retryStatusText() {
        if (retryState != RetryState.SET) return null;
        StringBuilder sb = new StringBuilder("Retrying");
        if (retryAttempt > 0) {
            sb.append(" (attempt ").append(retryAttempt).append(")");
        }
        if (!retryError.isEmpty()) {
            sb.append(" \u2014 ").append(ellipsize(retryError.trim(), 160));
        }
        return sb.toString();
    }

    /** Display text for a SET compaction marker, or null when the marker
     *  clears/none. Compaction failure stays visible (with the agent's
     *  message when present) until the backend clears it at prompt end. */
    public String compactionStatusText() {
        if (compactionState != CompactionState.SET) return null;
        String s = compactionStatus == null ? "" : compactionStatus.trim();
        if ("started".equalsIgnoreCase(s) || "in_progress".equalsIgnoreCase(s)) {
            return "Compacting context\u2026";
        }
        StringBuilder sb = new StringBuilder("Compaction failed");
        if (!compactionError.isEmpty()) {
            sb.append(": ").append(ellipsize(compactionError.trim(), 160));
        }
        return sb.toString();
    }

    private static String errorMessage(Object error) {
        if (error instanceof JSONObject) {
            JSONObject o = (JSONObject) error;
            String message = o.optString("message", "");
            if (!message.isEmpty()) return message;
            return o.optString("type", "");
        }
        if (error instanceof String) return (String) error;
        return "";
    }

    private static String errorType(Object error) {
        if (error instanceof JSONObject) {
            return ((JSONObject) error).optString("type", "");
        }
        return "";
    }

    private static String ellipsize(String text, int max) {
        if (text.length() <= max) return text;
        return text.substring(0, Math.max(0, max - 1)) + "\u2026";
    }
}
