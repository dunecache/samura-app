package com.termux.app.home;

/**
 * Pure live-task-card decision and one-line summary for background
 * subagent / long-running shell tool actions (#35), extracted from
 * {@code HomeActivity} so the outcome rules are unit-testable without
 * a view (same pattern as {@link WriteCollapse} / {@link BottomStick}).
 *
 * <p><b>Proven shapes</b> (live wire capture,
 * {@code spike/fixtures-bionic/prompt_subagent_wait.json} and
 * {@code prompt_auth_subagent.json}, server capability
 * {@code opencode/child-session-updates:true}):
 *
 * <ul>
 *   <li><b>Subagent tool</b> (parent session): {@code tool_call}
 *       {@code name/title="subagent"}, {@code kind="think"} (kind is
 *       meaningless here), {@code status:"pending"}, empty rawInput;
 *       in_progress updates carry
 *       {@code rawInput={description, prompt, agent}} with title still
 *       {@code "subagent"}. The launch acknowledgement is a
 *       {@code completed} update whose
 *       {@code rawOutput.metadata={sessionID:<childSid>, status:"running"}}
 *       plus content "working in the background… You will receive a
 *       {@code <subagent>} message when it goes idle…". That completed
 *       is an ack, <em>not</em> completion: the card stays running.</li>
 *   <li><b>Child updates</b> are forwarded on the <b>parent</b>
 *       sessionId with an update-level
 *       {@code _meta={"opencode/child-session":{id,parentID,depth,title}}};
 *       child toolCallIds are {@code "<childSid>:call_…"}. Parent tools
 *       carry no such _meta — that is the discriminator. The reducer
 *       routes child tool/chunk updates into the matching subagent
 *       card (linked by the ack's {@code metadata.sessionID}, falling
 *       back to a title match) and never creates parent items for
 *       them; unresolvable child updates are dropped, never leaked.
 *       True other-session updates (foreign params sessionId, no such
 *       link) keep the existing isolation drop.</li>
 *   <li><b>Background shell:</b> in_progress
 *       {@code rawInput={background:true, command, cwd}}; the
 *       "completed" update carries
 *       {@code rawOutput.metadata={status:"running", shellID, pid}}
 *       and content "Command moved to the background…" — again an
 *       ack, not completion. Terminal done is a later completed
 *       update without running metadata.</li>
 * </ul>
 *
 * <p><b>Classification</b> ({@link #classify}, latched on the item by
 * the reducer so split updates cannot un-classify): a subagent card
 * iff name or title is {@code "subagent"} <em>and</em> the update's
 * rawInput carries a non-empty {@code description}/{@code prompt}/
 * {@code agent}; a background-shell card iff
 * {@code rawInput.background == true} was observed (latched sticky —
 * later updates routinely omit rawInput). The round-1 invented
 * signals (kind/name {@code "task"}) are gone: the captures prove
 * {@code name/title="subagent"} is the tool's identity. A first-seen
 * ack-shaped update (no name/title/rawInput) cannot classify and
 * stays a plain action row — fail-safe.
 *
 * <p><b>Running semantics:</b> {@code status:"completed"} with
 * {@code rawOutput.metadata.status=="running"} is still running
 * (elapsed continues, no terminal freeze). Terminal done arrives on
 * a later completed update without running metadata. The
 * {@code <subagent>} completion message was <b>not</b> captured
 * (child still running at 180s idle): the reducer treats a parent
 * agent chunk containing {@code <subagent} and a registered child
 * session id as best-effort completion for that card, documented as
 * unproven.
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
     * the proven shapes. {@code background} is the item's sticky
     * latch (true once any update carried
     * {@code rawInput.background==true}); {@code subagentInput} is
     * true when this update's rawInput carries a non-empty
     * {@code description}/{@code prompt}/{@code agent}. Pure and
     * total: nulls and unknowns are simply not tasks.
     */
    public static boolean classify(String toolName, String toolTitle,
                                   boolean background, boolean subagentInput) {
        if (background) return true;
        if (!subagentInput) return false;
        return "subagent".equalsIgnoreCase(nullToEmpty(toolName).trim())
            || "subagent".equalsIgnoreCase(nullToEmpty(toolTitle).trim());
    }

    /** True when the reducer latched this tool item as a task card. */
    public static boolean isTask(TimelineReducer.Item item) {
        return item != null && item.kind == TimelineReducer.Kind.TOOL
            && item.task;
    }

    /** True for background-shell tasks (their expanded output renders
     *  mono); false for subagent tasks (expanded output renders
     *  markdown). Authoritative from the latched background flag. */
    public static boolean isBackgroundShell(TimelineReducer.Item item) {
        return isTask(item) && item.background;
    }

    /** True for subagent tasks (as opposed to background shells). */
    public static boolean isSubagent(TimelineReducer.Item item) {
        return isTask(item) && !item.background;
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
     * One-line summary for a collapsed task card. Label: the captured
     * subagent {@code rawInput.description} when present (the proven
     * human label, also the child _meta title), else the item title
     * when it says something, else the first detail line (the proven
     * {@code rawInput.command} slot for shells), else title/tool
     * name, else {@code "Task"}. A completed label carries a check
     * prefix. Detail: {@code "Running"} while pending/running
     * (always present, so reduced-motion — where the step dot is
     * static — still reads as running), {@code "Failed"} on failure,
     * empty on success; a timed duration is appended when the item
     * has one (live elapsed while running, frozen duration when
     * done). Replay items are untimed, so they honestly show no
     * duration.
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
        String description = nullToEmpty(item.taskDescription).trim();
        if (!description.isEmpty()) return description;
        String title = nullToEmpty(item.title);
        String name = nullToEmpty(item.toolName);
        // A title equal to the tool name is the generic placeholder
        // ("shell"/"subagent"); the detail's first line carries the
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
