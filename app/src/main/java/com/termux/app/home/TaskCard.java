package com.termux.app.home;

/**
 * Pure live-task-card decision and one-line summary for background
 * subagent / long-running shell tool actions (#35), extracted from
 * {@code HomeActivity} so the outcome rules are unit-testable without
 * a view (same pattern as {@link WriteCollapse} / {@link BottomStick}).
 *
 * <p><b>Classification heuristic (fail-safe).</b> A tool item is a
 * task card only when {@link #classify(String, String, boolean)}
 * matched at reducer time and latched {@code item.task}; the reducer
 * re-checks the item's stored name/kind on every update, so a later
 * completion update that omits name/kind (the fixture shape in
 * {@code spike/fixtures-bionic/crossversion_musl_load.json}) never
 * un-classifies a card. Signals, in order:
 *
 * <ol>
 *   <li>ACP {@code kind == "task"} (case-insensitive), or a backend
 *       tool {@code name} of {@code "task"} / {@code "subagent"}:
 *       a subagent invocation.</li>
 *   <li>{@code rawInput.background == true} on a shell execution
 *       ({@code kind == "execute"} or {@code name == "shell"}, the
 *       shapes proven in the spike fixtures): a background shell
 *       execution.</li>
 * </ol>
 *
 * <p><b>Honesty note:</b> no spike fixture in this repo contains a
 * subagent/task tool call, a background flag, or a child session —
 * the only tool shapes captured are {@code shell}/{@code execute}
 * and {@code skill}/{@code other}. The task-name/kind branches are
 * therefore inert until the backend actually emits those words, and
 * if it never does, every tool keeps today's action-row rendering.
 * The background branch only fires on the proven shell shape plus
 * the explicit flag; a {@code background} flag on any other tool
 * (read/search/edit/...) does <em>not</em> classify. Matching is
 * exact (trimmed, case-insensitive), never substring, so titles or
 * commands containing the words "task"/"background" cannot
 * false-positive. A first-seen {@code tool_call_update} carrying
 * only status/content (no name/kind/rawInput) cannot classify and
 * stays a plain action row — fail-safe by construction.
 *
 * <p><b>Child-session routing decision.</b> Subagent child-session
 * {@code session/update} notifications carry a non-active
 * {@code sessionId}; both guards (HomeActivity's listener and
 * {@link TimelineReducer#apply}) currently drop them, and they keep
 * dropping them. No in-repo shape provably links a child session to
 * a parent card: fixture tool calls carry no child-session
 * reference, and no {@code parentSessionId}/{@code childSessionId}
 * field exists anywhere in the backend, reducer, or fixtures. With
 * concurrent tasks there is no safe attribution for child text or
 * status, so routing anything would risk leaking one subagent's
 * output into another card (or the parent transcript). What
 * <em>is</em> routed: the parent session's own {@code tool_call} /
 * {@code tool_call_update} stream for the task tool — status,
 * title, content and rawInput — which updates the card in place
 * exactly like the fixture-proven shell lifecycle. Child-session
 * streaming stays dropped until a live capture proves a linkage
 * field; at that point it can be routed here without touching the
 * isolation guards' message path.
 *
 * <p><b>Expansion lifecycle.</b> A task card collapses by default
 * while pending/running and after success (one-line live summary);
 * a failed task never collapses — it stays expanded and loud.
 * Manual expand/collapse via the screen's expanded set sticks
 * across rebinds (the same semantics thoughts, the shell fold and
 * writes use), so a card the user opened mid-run stays open at
 * completion; untouched cards auto-collapse on success.
 */
public final class TaskCard {

    /** One-line summary for a collapsed task card: the task label as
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

    /**
     * Classification from one update's signals; see the class doc for
     * the exact heuristic and its fail-safe rationale. Pure and
     * total: nulls and unknowns are simply not tasks.
     */
    public static boolean classify(String toolName, String toolKind,
                                   boolean background) {
        String kind = toolKind == null ? "" : toolKind.trim();
        String name = toolName == null ? "" : toolName.trim();
        if ("task".equalsIgnoreCase(kind)) return true;
        if ("task".equalsIgnoreCase(name)
                || "subagent".equalsIgnoreCase(name)) return true;
        // Background only counts on the proven shell shape
        // (kind "execute" / name "shell" in the spike fixtures).
        return background && isShellShape(name, kind);
    }

    private static boolean isShellShape(String toolName, String toolKind) {
        String kind = toolKind == null ? "" : toolKind.trim();
        String name = toolName == null ? "" : toolName.trim();
        return "execute".equalsIgnoreCase(kind)
            || "shell".equalsIgnoreCase(name);
    }

    /** True when the reducer latched this tool item as a task card. */
    public static boolean isTask(TimelineReducer.Item item) {
        return item != null && item.kind == TimelineReducer.Kind.TOOL
            && item.task;
    }

    /** True for background-shell tasks (as opposed to subagent tasks):
     *  their expanded output renders mono, subagent output markdown. */
    public static boolean isBackgroundShell(TimelineReducer.Item item) {
        return isTask(item) && isShellShape(item.toolName, item.toolKind);
    }

    /**
     * Collapsed-by-default decision: pending/running tasks show the
     * one-line live summary, successful tasks auto-collapse, failed
     * tasks never collapse (errors stay expanded and loud).
     */
    public static boolean collapsesByDefault(TimelineReducer.Item item) {
        if (!isTask(item)) return false;
        TimelineReducer.Status status = item.status;
        return status == TimelineReducer.Status.PENDING
            || status == TimelineReducer.Status.RUNNING
            || status == TimelineReducer.Status.DONE;
    }

    /**
     * Effective expanded state: a non-task or non-collapsible item
     * (failed task) is always expanded; a collapsible task is
     * expanded only once manually opened (the latch sticks across
     * rebinds, including across completion).
     */
    public static boolean isExpanded(TimelineReducer.Item item,
                                     boolean manuallyExpanded) {
        return !collapsesByDefault(item) || manuallyExpanded;
    }

    /**
     * One-line summary for a collapsed task card. Label: the item
     * title when it says something (a subagent description, or a
     * shell command once the backend promotes it into the title —
     * the fixture shape), else the first detail line (the proven
     * {@code rawInput.command} slot), else title/tool name, else
     * {@code "Task"}. A completed label carries a check prefix.
     * Detail: {@code "Running"} while pending/running (always
     * present, so reduced-motion — where the step dot is static —
     * still reads as running), {@code "Failed"} on failure, empty
     * on success; a timed duration is appended when the item has
     * one (live elapsed while running, frozen duration when done).
     * Replay items are untimed, so they honestly show no duration.
     */
    public static Summary summary(TimelineReducer.Item item, long nowMs) {
        String label = taskLabel(item);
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

    private static String taskLabel(TimelineReducer.Item item) {
        if (item == null) return "Task";
        String title = nullToEmpty(item.title);
        String name = nullToEmpty(item.toolName);
        // A title equal to the tool name is the generic placeholder
        // ("shell"/"task"); the detail's first line carries the
        // honest payload (shell command) in that case.
        if (!title.isEmpty() && !title.equalsIgnoreCase(name)) return title;
        String firstDetailLine = firstLine(item.detail);
        if (!firstDetailLine.isEmpty()) return firstDetailLine;
        if (!title.isEmpty()) return title;
        if (!name.isEmpty()) return name;
        return "Task";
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
