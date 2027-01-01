package com.termux.app.home;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure filtering and insertion rules for the composer's slash-command
 * row (#29), extracted from {@code HomeActivity} so the behavior is
 * unit-testable without a view (same pattern as {@link ConfigChips}).
 *
 * <p>The row is a leading-slash picker: it suggests commands only while
 * the user is typing the command token itself. Once a space terminates
 * the token (an exact command followed by arguments, or any other text
 * after the token) the row hides — the typed text is a complete or
 * arg-carrying command line that sends normally. Tapping a suggestion
 * replaces just the current token at the cursor, preserving text typed
 * before and after it (arguments already typed survive).
 */
public final class SlashCommands {

    /** Outcome of {@link #insertAtCursor}: new text plus the cursor
     *  position to place right after the inserted command name. */
    public static final class InsertResult {
        public final String text;
        public final int cursor;

        public InsertResult(String text, int cursor) {
            this.text = text == null ? "" : text;
            this.cursor = cursor;
        }
    }

    private SlashCommands() {
    }

    /**
     * Commands to suggest for {@code input} (the composer's current
     * text), in agent order. Empty unless the input is a leading-slash
     * token still being typed: no leading {@code /}, or a space anywhere
     * after the slash (token terminated), yields no suggestions. A bare
     * {@code "/"} suggests everything; otherwise case-insensitive prefix
     * matches on the command name.
     */
    public static List<TimelineReducer.CommandInfo> filter(
            List<TimelineReducer.CommandInfo> commands, String input) {
        List<TimelineReducer.CommandInfo> out = new ArrayList<>();
        if (commands == null || commands.isEmpty()
                || input == null || !input.startsWith("/")) {
            return out;
        }
        int space = indexOfWhitespace(input, 1);
        if (space >= 0) return out;
        String token = input.substring(1).toLowerCase(Locale.ROOT);
        for (TimelineReducer.CommandInfo command : commands) {
            if (command == null || command.name == null
                    || command.name.isEmpty()) {
                continue;
            }
            if (token.isEmpty()
                    || command.name.toLowerCase(Locale.ROOT).startsWith(token)) {
                out.add(command);
            }
        }
        return out;
    }

    /**
     * Inserts {@code /name} for a tapped suggestion: replaces the slash
     * token surrounding {@code cursor} (from its {@code /} to the next
     * whitespace) when the cursor sits in one, else inserts at the
     * cursor. Text outside the token is preserved verbatim. The result
     * cursor sits immediately after the inserted name.
     */
    public static InsertResult insertAtCursor(String text, int cursor,
                                              String name) {
        String value = text == null ? "" : text;
        String command = name == null ? "" : name.trim();
        int at = Math.max(0, Math.min(cursor, value.length()));
        if (command.isEmpty()) return new InsertResult(value, at);
        String inserted = "/" + command;
        int start = at;
        while (start > 0 && !Character.isWhitespace(value.charAt(start - 1))) {
            start--;
        }
        if (start < at && value.charAt(start) == '/') {
            int end = at;
            while (end < value.length()
                    && !Character.isWhitespace(value.charAt(end))) {
                end++;
            }
            String next = value.substring(0, start) + inserted
                    + value.substring(end);
            return new InsertResult(next, start + inserted.length());
        }
        String next = value.substring(0, at) + inserted + value.substring(at);
        return new InsertResult(next, at + inserted.length());
    }

    private static int indexOfWhitespace(String text, int from) {
        for (int i = Math.max(0, from); i < text.length(); i++) {
            if (Character.isWhitespace(text.charAt(i))) return i;
        }
        return -1;
    }
}
