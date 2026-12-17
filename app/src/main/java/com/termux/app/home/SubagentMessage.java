package com.termux.app.home;

/**
 * Splits a parent-session {@code <subagent>} completion chunk (#41).
 *
 * <p>Proven delivery shape (spike fixture
 * {@code spike/fixtures-bionic/prompt_subagent_done.json}): one parent
 * {@code agent_message_chunk} whose text is
 * {@code <subagent id="ses_…">\nThe subagent has gone idle.\n\nSession output:\n…\n</subagent>\n<parent continuation text>}.
 * The card body must show only the session output; the continuation text
 * belongs to the parent transcript.
 *
 * <p>Incomplete chunks (no closing {@code </subagent>}) return {@code null}
 * so callers keep their raw-append fallback — partial tags never duplicate
 * as more chunks arrive. Never throws.
 */
public final class SubagentMessage {

    private static final String OPEN_TAG = "<subagent";
    private static final String CLOSE_TAG = "</subagent>";
    private static final String OUTPUT_MARKER = "Session output:";

    /** Cleaned card body plus the parent continuation after the wrapper. */
    public static final class Split {
        public final String body;
        public final String trailing;

        public Split(String body, String trailing) {
            this.body = body == null ? "" : body;
            this.trailing = trailing == null ? "" : trailing;
        }
    }

    private SubagentMessage() {
    }

    /** True when the text carries a {@code <subagent} opening tag at all. */
    public static boolean hasWrapper(String text) {
        return text != null && text.contains(OPEN_TAG);
    }

    /**
     * Splits the first complete wrapper naming {@code childSid}. The tag
     * match is a substring test on the tag itself, so both the captured
     * {@code <subagent id="ses_…">} shape and the older
     * {@code <subagent sessionID=…>} fixture shape match.
     *
     * @return the split, or null when no complete wrapper names
     *         {@code childSid} (including incomplete chunks with no
     *         closing tag)
     */
    public static Split parseFirst(String text, String childSid) {
        if (text == null || text.isEmpty()) return null;
        if (childSid == null || childSid.isEmpty()) return null;
        int openIdx = text.indexOf(OPEN_TAG);
        while (openIdx >= 0) {
            int tagEnd = text.indexOf('>', openIdx);
            if (tagEnd < 0) return null; // unterminated tag: incomplete
            String tag = text.substring(openIdx, tagEnd + 1);
            int closeIdx = text.indexOf(CLOSE_TAG, tagEnd + 1);
            if (closeIdx < 0) return null; // no closing tag: incomplete
            if (tag.contains(childSid)) {
                String inside = text.substring(tagEnd + 1, closeIdx);
                String trailing = text.substring(
                        closeIdx + CLOSE_TAG.length()).trim();
                return new Split(outputOf(inside), trailing);
            }
            openIdx = text.indexOf(OPEN_TAG, closeIdx + CLOSE_TAG.length());
        }
        return null;
    }

    /** Inside text after the {@code Session output:} marker when present,
     *  else the trimmed inside text. */
    private static String outputOf(String inside) {
        if (inside == null || inside.isEmpty()) return "";
        int marker = inside.indexOf(OUTPUT_MARKER);
        if (marker >= 0) {
            return inside.substring(marker + OUTPUT_MARKER.length()).trim();
        }
        return inside.trim();
    }
}