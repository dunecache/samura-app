package com.termux.app.home;

/**
 * Pure collapsed-by-default decision and one-line summary for
 * successful file-write/edit tool actions (#29), extracted from
 * {@code HomeActivity} so the outcome rules are unit-testable without a
 * view (same pattern as {@link BottomStick} / {@link ConfigChips}).
 *
 * <p>A write/edit tool item collapsed by default is a property of its
 * outcome, recomputed on every bind: only a completed ({@code DONE})
 * write collapses. Pending/running writes stay expanded so live
 * activity remains visible while streaming, and failed writes stay
 * expanded so errors are never auto-hidden. Non-write actions
 * (read/execute/search/etc.) and non-tool items never collapse. The
 * screen layers the user's manual expand on top via
 * {@link #isExpanded(boolean, boolean)}: once tapped open, an item
 * sticks expanded for its instance (the same expanded-set semantics
 * thoughts and the shell fold use), and tapping again collapses it
 * back. Because the decision derives from the item itself, replayed
 * history (session load) starts collapsed with no extra state.
 */
public final class WriteCollapse {

    /** One-line summary for a collapsed write: the file basename as the
     *  primary (ink) text and the muted remainder after it. */
    public static final class Summary {
        public final String basename;
        /** Muted detail after the basename ("+12 lines · src/"), or "". */
        public final String detail;

        Summary(String basename, String detail) {
            this.basename = basename == null ? "" : basename;
            this.detail = detail == null ? "" : detail;
        }
    }

    /**
     * True for file-write/edit tool actions: the ACP {@code edit} kind
     * (which covers both writes and edits), or a backend tool name of
     * write/edit/apply_patch. Matching is case-insensitive; anything
     * else (read/execute/search/...) is not a write.
     */
    public static boolean isWrite(String toolName, String toolKind) {
        if (toolKind != null && "edit".equalsIgnoreCase(toolKind.trim())) {
            return true;
        }
        if (toolName == null) return false;
        String name = toolName.trim();
        return "write".equalsIgnoreCase(name)
            || "edit".equalsIgnoreCase(name)
            || "apply_patch".equalsIgnoreCase(name);
    }

    /**
     * Collapsed-by-default decision: only a successfully completed
     * write/edit tool item. Running and failed writes return false so
     * their content stays expanded exactly as before.
     */
    public static boolean collapsesByDefault(TimelineReducer.Item item) {
        if (item == null || item.kind != TimelineReducer.Kind.TOOL) return false;
        if (item.status != TimelineReducer.Status.DONE) return false;
        return isWrite(item.toolName, item.toolKind);
    }

    /**
     * Effective expanded state: a non-collapsible item is always
     * expanded; a collapsible one is expanded only once the user has
     * manually opened it (their set membership sticks across rebinds).
     */
    public static boolean isExpanded(boolean collapsible, boolean manuallyExpanded) {
        return !collapsible || manuallyExpanded;
    }

    /** {@link #isExpanded(boolean, boolean)} for a timeline item. */
    public static boolean isExpanded(TimelineReducer.Item item, boolean manuallyExpanded) {
        return isExpanded(collapsesByDefault(item), manuallyExpanded);
    }

    /**
     * One-line summary for a collapsed write: file basename primary,
     * then a muted "+N lines · dir/" detail when those are honestly
     * derivable. The path comes from the item's captured file path;
     * when the item carries none but its title is a single-token path,
     * the title supplies it. With neither, the title (then tool name,
     * then a generic label) is the primary text. The line count comes
     * only from the captured written text — never invented from tool
     * output — and is omitted when that text is unavailable.
     */
    public static Summary summary(TimelineReducer.Item item) {
        String title = item == null ? "" : nullToEmpty(item.title);
        String path = item == null ? "" : nullToEmpty(item.path);
        String effectivePath = !path.isEmpty() ? path
            : (isSingleTokenPath(title) ? title : "");

        String base = baseName(effectivePath);
        if (base.isEmpty()) {
            base = !title.isEmpty() ? title : nullToEmpty(item == null ? "" : item.toolName);
        }
        if (base.isEmpty()) base = "Write";

        String dir = dirName(effectivePath);
        if ("/".equals(dir)) dir = "";

        int lines = countLines(item == null ? "" : item.writeContent);
        String linesLabel = lines <= 0 ? ""
            : ("+" + lines + (lines == 1 ? " line" : " lines"));

        String detail = linesLabel;
        if (!dir.isEmpty()) {
            detail = detail.isEmpty() ? dir : detail + " \u00b7 " + dir;
        }
        return new Summary(base, detail);
    }

    /**
     * Line count of written content: empty (or null) content is 0, a
     * trailing newline terminates the last line instead of adding an
     * empty one, and blank lines in between count. CRLF counts by its
     * LF, so each CRLF line still counts once.
     */
    public static int countLines(String content) {
        if (content == null || content.isEmpty()) return 0;
        int lines = 0;
        for (int i = 0; i < content.length(); i++) {
            if (content.charAt(i) == '\n') lines++;
        }
        if (content.charAt(content.length() - 1) != '\n') lines++;
        return lines;
    }

    /** Final path segment (unix separators); "" for empty/root paths. */
    static String baseName(String path) {
        if (path == null) return "";
        int end = path.length();
        while (end > 0 && path.charAt(end - 1) == '/') end--;
        if (end == 0) return "";
        int slash = path.lastIndexOf('/', end - 1);
        return path.substring(slash + 1, end);
    }

    /** Directory portion including its trailing slash; "" when the path
     *  has no directory, "/" for a file at the root. */
    static String dirName(String path) {
        if (path == null) return "";
        int end = path.length();
        while (end > 0 && path.charAt(end - 1) == '/') end--;
        if (end == 0) return "";
        int slash = path.lastIndexOf('/', end - 1);
        if (slash < 0) return "";
        if (slash == 0) return "/";
        return path.substring(0, slash + 1);
    }

    private static boolean isSingleTokenPath(String title) {
        return title != null && title.contains("/") && !title.contains(" ");
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
