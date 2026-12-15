package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link TaskCard}: task classification heuristic, collapsed-by-default
 * outcome matrix and one-line summary for live background
 * subagent/shell task cards (#35). The Activity wiring (expanded-set
 * membership, summary-row views, ticker) delegates here; manual
 * expand stickiness enters through {@link TaskCard#isExpanded}.
 * Robolectric runner follows the existing home-test pattern.
 */
@RunWith(RobolectricTestRunner.class)
public class TaskCardTest {

    private static TimelineReducer.Item tool(String name, String toolKind,
                                             TimelineReducer.Status status,
                                             boolean task) {
        TimelineReducer.Item item = new TimelineReducer.Item(
            TimelineReducer.Kind.TOOL, "call_1");
        item.toolName = name == null ? "" : name;
        item.toolKind = toolKind == null ? "" : toolKind;
        item.status = status;
        item.task = task;
        return item;
    }

    private static TimelineReducer.Item task(TimelineReducer.Status status) {
        return tool("task", "other", status, true);
    }

    @Test
    public void classifyMatchesSubagentTaskSignals() {
        // ACP kind "task", or backend names task/subagent: exact,
        // trimmed, case-insensitive.
        assertTrue(TaskCard.classify("anything", "task", false));
        assertTrue(TaskCard.classify("task", "other", false));
        assertTrue(TaskCard.classify("task", "", false));
        assertTrue(TaskCard.classify("subagent", "", false));
        assertTrue(TaskCard.classify(" Task ", "other", false));
        assertTrue(TaskCard.classify("SUBAGENT", "other", false));
    }

    @Test
    public void classifyMatchesBackgroundShellOnly() {
        // The proven shell shape (kind execute / name shell) plus an
        // explicit background flag.
        assertTrue(TaskCard.classify("shell", "execute", true));
        assertTrue(TaskCard.classify("shell", "", true));
        assertTrue(TaskCard.classify("other-tool", "execute", true));
        // No flag: an ordinary shell execution is not a task card.
        assertFalse(TaskCard.classify("shell", "execute", false));
    }

    @Test
    public void classifyFailsSafeOnEverythingElse() {
        // Known non-task fixture shapes and unknowns alike.
        assertFalse(TaskCard.classify("read", "read", false));
        assertFalse(TaskCard.classify("write", "edit", false));
        assertFalse(TaskCard.classify("grep", "search", false));
        assertFalse(TaskCard.classify("skill", "other", false));
        assertFalse(TaskCard.classify("", "", false));
        assertFalse(TaskCard.classify(null, null, false));
        // A background flag on a non-shell tool must not classify.
        assertFalse(TaskCard.classify("read", "read", true));
        assertFalse(TaskCard.classify("write", "edit", true));
        assertFalse(TaskCard.classify("skill", "other", true));
        // Exact match only: lookalike names stay plain actions.
        assertFalse(TaskCard.classify("taskmaster", "other", false));
        assertFalse(TaskCard.classify("subagents", "execute", false));
    }

    @Test
    public void runningAndDoneTasksCollapseFailedStaysLoud() {
        assertTrue(TaskCard.collapsesByDefault(
            task(TimelineReducer.Status.PENDING)));
        assertTrue(TaskCard.collapsesByDefault(
            task(TimelineReducer.Status.RUNNING)));
        assertTrue(TaskCard.collapsesByDefault(
            task(TimelineReducer.Status.DONE)));
        assertFalse("failed tasks never auto-collapse",
            TaskCard.collapsesByDefault(task(TimelineReducer.Status.FAILED)));
        assertFalse(TaskCard.collapsesByDefault(
            task(TimelineReducer.Status.NONE)));
    }

    @Test
    public void nonTaskItemsNeverCollapse() {
        assertFalse(TaskCard.collapsesByDefault(
            tool("shell", "execute", TimelineReducer.Status.DONE, false)));
        assertFalse(TaskCard.collapsesByDefault(
            tool("task", "other", TimelineReducer.Status.DONE, false)));
        // The latch alone is not enough: only TOOL items are cards.
        TimelineReducer.Item agent = new TimelineReducer.Item(
            TimelineReducer.Kind.AGENT, "m1");
        agent.task = true;
        agent.status = TimelineReducer.Status.DONE;
        assertFalse(TaskCard.collapsesByDefault(agent));
        assertFalse(TaskCard.collapsesByDefault(null));
    }

    @Test
    public void manualExpandSticksAcrossOutcomes() {
        TimelineReducer.Item running = task(TimelineReducer.Status.RUNNING);
        assertFalse("starts collapsed while running",
            TaskCard.isExpanded(running, false));
        assertTrue("manual expand sticks",
            TaskCard.isExpanded(running, true));

        TimelineReducer.Item done = task(TimelineReducer.Status.DONE);
        assertFalse("untouched success auto-collapses",
            TaskCard.isExpanded(done, false));
        assertTrue("a manual expand survives completion",
            TaskCard.isExpanded(done, true));

        TimelineReducer.Item failed = task(TimelineReducer.Status.FAILED);
        assertTrue("failed is always expanded",
            TaskCard.isExpanded(failed, false));
        assertTrue(TaskCard.isExpanded(failed, true));

        // Non-task items are always expanded (today's behaviour).
        assertTrue(TaskCard.isExpanded(
            tool("read", "read", TimelineReducer.Status.DONE, false), false));
    }

    @Test
    public void backgroundShellDistinguishedFromSubagent() {
        assertTrue(TaskCard.isBackgroundShell(
            tool("shell", "execute", TimelineReducer.Status.RUNNING, true)));
        assertFalse(TaskCard.isBackgroundShell(
            task(TimelineReducer.Status.RUNNING)));
        assertFalse(TaskCard.isBackgroundShell(
            tool("shell", "execute", TimelineReducer.Status.RUNNING, false)));
        assertFalse(TaskCard.isBackgroundShell(null));
    }

    @Test
    public void summaryRunningShowsRunningTextAndLiveElapsed() {
        TimelineReducer.Item item = task(TimelineReducer.Status.RUNNING);
        item.title = "Research the spike";
        item.startedMs = 1000;
        TaskCard.Summary summary = TaskCard.summary(item, 5000);
        assertEquals("Research the spike", summary.label);
        assertEquals("Running \u00b7 4s", summary.detail);
    }

    @Test
    public void summaryPendingAlsoReadsRunning() {
        // Reduced-motion rendering keeps a static dot, so the
        // "Running" word + elapsed must carry the state textually.
        TimelineReducer.Item item = task(TimelineReducer.Status.PENDING);
        item.title = "Survey repo";
        item.startedMs = 1000;
        assertEquals("Running \u00b7 4s", TaskCard.summary(item, 5000).detail);
    }

    @Test
    public void summaryDoneShowsCheckAndFrozenDuration() {
        TimelineReducer.Item item = task(TimelineReducer.Status.DONE);
        item.title = "Research the spike";
        item.startedMs = 1000;
        item.endedMs = 5500;
        TaskCard.Summary summary = TaskCard.summary(item, 60000);
        assertEquals("\u2713 Research the spike", summary.label);
        assertEquals("4s", summary.detail);
    }

    @Test
    public void summaryFailedShowsFailedAndDuration() {
        TimelineReducer.Item item = task(TimelineReducer.Status.FAILED);
        item.title = "Research the spike";
        item.startedMs = 1000;
        item.endedMs = 3000;
        TaskCard.Summary summary = TaskCard.summary(item, 3000);
        assertEquals("Failed \u00b7 2s", summary.detail);
    }

    @Test
    public void summaryLabelFallsBackThroughDetailTitleName() {
        // Generic title (== tool name): first detail line wins —
        // the fixture shell shape carries the command there.
        TimelineReducer.Item shell = tool(
            "shell", "execute", TimelineReducer.Status.RUNNING, true);
        shell.title = "shell";
        shell.detail = "sleep 30\ncwd: /work";
        assertEquals("sleep 30", TaskCard.summary(shell, 0).label);

        // A descriptive title beats the detail dump.
        TimelineReducer.Item subagent = task(TimelineReducer.Status.RUNNING);
        subagent.title = "Survey the repo";
        subagent.detail = "description: Survey the repo";
        assertEquals("Survey the repo", TaskCard.summary(subagent, 0).label);

        // Nothing reported: tool name, then the generic label.
        TimelineReducer.Item named = task(TimelineReducer.Status.PENDING);
        assertEquals("task", TaskCard.summary(named, 0).label);
        TimelineReducer.Item anonymous = tool(
            "", "", TimelineReducer.Status.PENDING, true);
        assertEquals("Task", TaskCard.summary(anonymous, 0).label);
    }

    @Test
    public void summaryUntimedReplayShowsNoDuration() {
        // Load-replay items have no timer; the summary must not
        // invent an elapsed/duration for them.
        TimelineReducer.Item item = task(TimelineReducer.Status.RUNNING);
        item.title = "Old task";
        TaskCard.Summary summary = TaskCard.summary(item, 99999);
        assertEquals("Old task", summary.label);
        assertEquals("Running", summary.detail);
    }
}
