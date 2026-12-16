package com.termux.app.home;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Classification and cleanup for prompt provider errors (#error-display),
 * extracted from {@code HomeActivity} so the rules are unit-testable
 * without a view (same pattern as {@link TokenCounts}).
 *
 * <p>{@link #classify} is a case-insensitive signal-substring match
 * with precedence unauthenticated -&gt; limit -&gt; rate-limited, so a
 * message carrying several signals lands on the most actionable kind
 * (an auth failure that also mentions billing must read as "not
 * signed in", never as a quota problem). Null/empty input is
 * {@link Kind#GENERIC}.
 *
 * <p>{@link #clean} unwraps the backend envelope
 * ({@code prompt error:} / {@code Internal error:} /
 * {@code Provider request failed with HTTP <code>:}), extracts the
 * first nested JSON {@code message} when the remainder is JSON-ish,
 * collapses whitespace, and caps the result at 240 chars plus an
 * ellipsis. {@code clean} runs on the bare error message from the
 * backend: {@code HomeActivity} strips the {@code prompt error: }
 * status prefix before calling {@code classify}/{@code clean}; the
 * stripping here is belt-and-braces for direct callers.
 *
 * <p>{@link #isPromptErrorStatus} is the header filter predicate:
 * true iff the status starts with {@code prompt error:}.
 * {@link #isNormalStopReason} is an exact-token check
 * (trimmed, case-insensitive) so a reason that merely contains a
 * normal token (e.g. an error message mentioning {@code end_turn})
 * never reads as a normal stop.
 */
public final class PromptError {

    /** Classification of a prompt provider error. */
    public enum Kind {
        UNAUTHENTICATED,
        LIMIT,
        RATE_LIMITED,
        GENERIC
    }

    private static final String FALLBACK = "The provider returned an error.";
    private static final int MAX_LENGTH = 240;

    private static final String[] UNAUTH_SIGNALS = {
        "401",
        "unauthorized",
        "unauthenticated",
        "invalid api key",
        "missing or invalid authorization",
        "authentication"
    };

    private static final String[] LIMIT_SIGNALS = {
        "insufficient_quota",
        "limit reached",
        "quota exceeded",
        "exceeded your current quota",
        "usage limit",
        "billing"
    };

    private static final String[] RATE_SIGNALS = {
        "429",
        "rate limit",
        "too many requests",
        "resource_exhausted"
    };

    private static final Pattern HTTP_PREFIX =
        Pattern.compile("^Provider request failed with HTTP \\d+:\\s*");
    private static final Pattern MESSAGE_IN_JSON =
        Pattern.compile("\"message\"\\s*:\\s*\"([^\"]*)\"");

    private PromptError() {
    }

    /**
     * Classifies a raw provider error message. Case-insensitive
     * signal-substring match with precedence
     * UNAUTHENTICATED -&gt; LIMIT -&gt; RATE_LIMITED; null/empty input
     * is {@link Kind#GENERIC}.
     */
    public static Kind classify(String rawMessage) {
        if (rawMessage == null || rawMessage.trim().isEmpty()) {
            return Kind.GENERIC;
        }
        String lower = rawMessage.toLowerCase(Locale.ROOT);
        if (containsAny(lower, UNAUTH_SIGNALS)) return Kind.UNAUTHENTICATED;
        if (containsAny(lower, LIMIT_SIGNALS)) return Kind.LIMIT;
        if (containsAny(lower, RATE_SIGNALS)) return Kind.RATE_LIMITED;
        return Kind.GENERIC;
    }

    /** Short heading for display; null reads as the generic heading. */
    public static String label(Kind kind) {
        if (kind == null) return "Something went wrong";
        switch (kind) {
            case UNAUTHENTICATED:
                return "Not signed in";
            case LIMIT:
                return "Limit reached";
            case RATE_LIMITED:
                return "Rate limited";
            case GENERIC:
            default:
                return "Something went wrong";
        }
    }

    /**
     * One-line recovery guidance for display. GENERIC has none (the
     * holder uses {@link #clean} instead), so it returns "".
     */
    public static String guidance(Kind kind) {
        if (kind == null) return "";
        switch (kind) {
            case UNAUTHENTICATED:
                return "The provider rejected your sign-in. Run `opencode auth login` in the terminal, then retry.";
            case LIMIT:
                return "This account hit its limit for this model. Switching models usually helps.";
            case RATE_LIMITED:
                return "The provider is busy \u2014 your message didn't go through. Wait a moment, then retry.";
            case GENERIC:
            default:
                return "";
        }
    }

    /**
     * Strips the backend wrappers from a raw provider error message,
     * extracts the first nested JSON {@code message} when the
     * remainder is JSON-ish, collapses whitespace, and caps the
     * result at 240 chars plus an ellipsis. Null or empty-after-
     * stripping input yields the fallback text.
     */
    public static String clean(String rawMessage) {
        if (rawMessage == null) return FALLBACK;
        String s = rawMessage.trim();
        s = stripPrefix(s, "prompt error:");
        s = stripPrefix(s, "Internal error:");
        Matcher http = HTTP_PREFIX.matcher(s);
        if (http.find()) {
            s = s.substring(http.end());
        }
        s = s.trim();
        String extracted = extractMessage(s);
        if (extracted != null) {
            s = extracted;
        }
        s = s.replaceAll("\\s+", " ").trim();
        if (s.isEmpty()) return FALLBACK;
        if (s.length() > MAX_LENGTH) {
            s = s.substring(0, MAX_LENGTH) + "\u2026";
        }
        return s;
    }

    /**
     * True only for the exact (trimmed, case-insensitive) normal stop
     * reasons {@code end_turn} / {@code max_tokens} /
     * {@code max_turn_requests}; false for null/empty and for any
     * reason that merely contains one as a substring.
     */
    public static boolean isNormalStopReason(String reason) {
        if (reason == null) return false;
        String trimmed = reason.trim();
        if (trimmed.isEmpty()) return false;
        return trimmed.equalsIgnoreCase("end_turn")
            || trimmed.equalsIgnoreCase("max_tokens")
            || trimmed.equalsIgnoreCase("max_turn_requests");
    }

    /**
     * True iff the status starts with {@code prompt error:} (the
     * header filter predicate).
     */
    public static boolean isPromptErrorStatus(String status) {
        return status != null && status.startsWith("prompt error:");
    }

    private static boolean containsAny(String haystack, String[] needles) {
        for (String needle : needles) {
            if (haystack.contains(needle)) return true;
        }
        return false;
    }

    /** Strips one leading prefix (then trims) if present. */
    private static String stripPrefix(String s, String prefix) {
        return s.startsWith(prefix) ? s.substring(prefix.length()).trim() : s;
    }

    /**
     * When the remainder contains {@code [} or {@code {},
     * tries to pull the first nested JSON {@code message} string
     * (depth-first, bounded) via {@link JSONObject} /
     * {@link JSONArray}; on parse failure falls back to a regex
     * over the raw text. Returns null when nothing was found.
     */
    private static String extractMessage(String s) {
        if (s.indexOf('[') < 0 && s.indexOf('{') < 0) return null;
        String fromJson = null;
        try {
            Object parsed = s.startsWith("[")
                ? new JSONArray(s)
                : new JSONObject(s);
            fromJson = firstMessage(parsed, 0);
        } catch (Exception ignored) {
            fromJson = null;
        }
        if (fromJson != null) return fromJson;
        Matcher m = MESSAGE_IN_JSON.matcher(s);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Depth-first (bounded) search for the first {@code message}
     * string in a parsed JSON value. A JSONObject's own
     * {@code message} wins before recursing into its values.
     */
    private static String firstMessage(Object value, int depth) {
        if (depth > 8) return null;
        if (value instanceof JSONObject) {
            JSONObject obj = (JSONObject) value;
            Object message = obj.opt("message");
            if (message instanceof String) {
                return (String) message;
            }
            java.util.Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String found = firstMessage(obj.opt(keys.next()), depth + 1);
                if (found != null) return found;
            }
            return null;
        }
        if (value instanceof JSONArray) {
            JSONArray arr = (JSONArray) value;
            for (int i = 0; i < arr.length(); i++) {
                String found = firstMessage(arr.opt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }
}
