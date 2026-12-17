package com.termux.app.home;

/**
 * Pure collapsed-by-default decision and one-line summary for generic
 * tool actions (execute/read/search/webfetch/...) retained as
 * individual cards in the timeline. Task cards ({@link TaskCard}),
 * successful writes ({@link WriteCollapse}) and the shell-activity
 * fold keep their own collapse policies; every other tool card
 * collapses to a one-line summary by default while pending/running
 * and after success, and stays expanded when it fails.
 */
public final class ToolCollapse {

    /** One-line summary for a collapsed tool card: the tool label as
     *  the primary (ink) text and the muted status/duration after it. */
    public static final class Summary {
        public final String label;
        /** Muted detail after the label ("Running · 4s", "4s"), or "". */
        public final String detail;

        Summary(String label, String detail) {
            this.label = label == null ? "" : label;
            this.detail = detail == null ? "" : detail;
        }
    }

    /** True for the reducer's shell-fold shape: execute-kind tools and
     *  shell-named tools (non-task) fold into one "Shell activity"
     *  row and never use the generic tool-card collapse. Mirrors the
     *  screen's fold grouping rule. */
    public static boolean isShellFold(TimelineReducer.Item item) {
        if (item == null || item.kind != TimelineReducer.Kind.TOOL
                || item.task) {
            return false;
        }
        return "execute".equals(item.toolKind)
            || "shell".equals(item.toolName);
    }

    /** True for an individual non-task, non-write, non-shell-fold tool
     *  card (read/search/webfetch/execute-kind-other/...). Writes and
     *  tasks are handled by their own collapse policies. */
    public static boolean isGenericTool(TimelineReducer.Item item) {
        if (item == null || item.kind != TimelineReducer.Kind.TOOL
                || item.task) {
            return false;
        }
        if (WriteCollapse.isWrite(item.toolName, item.toolKind)) return false;
        return !isShellFold(item);
    }

    /**
     * Collapsed-by-default decision: generic tool cards collapse while
     * pending, running and after success; failed tools never collapse
     * (errors stay expanded and loud).
     */
    public static boolean collapsesByDefault(TimelineReducer.Item item) {
        if (!isGenericTool(item)) return false;
        TimelineReducer.Status status = item.status;
        return status == TimelineReducer.Status.PENDING
            || status == TimelineReducer.Status.RUNNING
            || status == TimelineReducer.Status.DONE;
    }

    /** Effective expanded state: a non-collapsible tool is always
     *  expanded; a collapsible one is expanded only once manually
     *  opened (the latch sticks across rebinds). */
    public static boolean isExpanded(TimelineReducer.Item item,
                                     boolean manuallyExpanded) {
        return !collapsesByDefault(item) || manuallyExpanded;
    }

    /**
     * One-line summary for a collapsed generic tool. Label: the item
     * title when it says something other than the bare tool name, else
     * the first detail line (command/path payload), else the title,
     * tool name, or "Tool". A completed label carries a check prefix.
     * Detail mirrors {@link TaskCard#summary}: "Running" while
     * pending/running, "Failed" on failure, empty on success, with a
     * timed duration appended when the item has one.
     */
    public static Summary summary(TimelineReducer.Item item, long nowMs) {
        String label = toolLabel(item);
        TimelineReducer.Status status = item == null ? null : item.status;
        if (status == TimelineReducer.Status.DONE) {
            label = "\u2713 " + label;
        }
        String detail = "";
        if (status == TimelineReducer.Status.PENDING
                || status == TimelineReducer.Status.RUNNING) {
            detail = "Running";
        } else if (status == TimelineReducer.Status.FAILED) {
            detail = "Failed";
        }
        if (item != null && item.hasDuration()) {
            String duration =
                TimelineReducer.formatDuration(item.durationMs(nowMs));
            detail = detail.isEmpty() ? duration : detail + " \u00b7 " + duration;
        }
        return new Summary(label, detail);
    }

    private static String toolLabel(TimelineReducer.Item item) {
        if (item == null) return "Tool";
        String title = nullToEmpty(item.title).trim();
        String name = nullToEmpty(item.toolName).trim();
        if (!title.isEmpty() && !title.equalsIgnoreCase(name)) return title;
        String firstDetailLine = firstLine(item.detail);
        if (!firstDetailLine.isEmpty()) return firstDetailLine;
        if (!title.isEmpty()) return title;
        if (!name.isEmpty()) return name;
        return "Tool";
    }

    private static String firstLine(String text) {
        if (text == null || text.isEmpty()) return "";
        int newline = text.indexOf('\n');
        String line = newline >= 0 ? text.substring(0, newline) : text;
        return line.trim();
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
