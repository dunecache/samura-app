package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link TaskCard}: classification and one-line summary for live
 * background subagent/shell task cards (#35). Round-2 signals are
 * the proven live-capture shapes (spike/fixtures-bionic/
 * prompt_subagent_wait.json + prompt_auth_subagent.json): a subagent
 * tool is {@code name/title="subagent"} with rawInput carrying
 * description/prompt/agent; a background shell carries
 * {@code rawInput.background==true}. The Activity wiring (expanded-set
 * membership, summary-row views, ticker) delegates here; manual
 * expand stickiness enters through {@link TaskCard#isExpanded}.
 * Robolectric runner follows the existing home-test pattern.
 */
@RunWith(RobolectricTestRunner.class)
public class TaskCardTest {

    private static TimelineReducer.Item tool(String name, String title,
                                             TimelineReducer.Status status,
                                             boolean task, boolean background) {
        TimelineReducer.Item item = new TimelineReducer.Item(
            TimelineReducer.Kind.TOOL, "call_1");
        item.toolName = name == null ? "" : name;
        item.title = title == null ? "" : title;
        item.status = status;
        item.task = task;
        item.background = background;
        return item;
    }

    private static TimelineReducer.Item subagent(TimelineReducer.Status status) {
        return tool("subagent", "subagent", status, true, false);
    }

    @Test
    public void classifyMatchesProvenSubagentShape() {
        // name/title "subagent" + rawInput description/prompt/agent
        // (the in_progress capture shape; kind "think" is ignored).
        assertTrue(TaskCard.classify("subagent", "subagent", false, true));
        assertTrue(TaskCard.classify("subagent", "", false, true));
        assertTrue(TaskCard.classify("", "subagent", false, true));
        assertTrue(TaskCard.classify("SUBAGENT", "subagent", false, true));
    }

    @Test
    public void classifyMatchesBackgroundFlag() {
        // rawInput.background==true (proven on the shell tool's
        // in_progress update) classifies regardless of name/title.
        assertTrue(TaskCard.classify("shell", "shell", true, false));
        assertTrue(TaskCard.classify("shell", "sleep 15", true, false));
        assertTrue(TaskCard.classify("", "", true, false));
    }

    @Test
    public void classifyFailsSafeOnEverythingElse() {
        // Initial subagent tool_call: name/title right but rawInput
        // empty — not yet classified (the latch happens when the
        // in_progress update carries description/prompt/agent).
        assertFalse(TaskCard.classify("subagent", "subagent", false, false));
        // Ordinary fixture tools.
        assertFalse(TaskCard.classify("shell", "echo hi", false, false));
        assertFalse(TaskCard.classify("read", "read", false, false));
        assertFalse(TaskCard.classify("write", "write", false, false));
        assertFalse(TaskCard.classify("skill", "skill", false, false));
        assertFalse(TaskCard.classify("", "", false, false));
        assertFalse(TaskCard.classify(null, null, false, false));
        // Round-1 invented signals are gone: the backend's word is
        // "subagent", never "task".
        assertFalse(TaskCard.classify("task", "task", false, true));
        assertFalse(TaskCard.classify("task", "Research", false, true));
        // A subagent-looking name with input from some other tool
        // shape still needs the exact proven identity.
        assertFalse(TaskCard.classify("subagent-helper", "x", false, true));
    }

    @Test
    public void runningAndDoneTasksCollapseFailedStaysLoud() {
        assertTrue(TaskCard.collapsesByDefault(
            subagent(TimelineReducer.Status.PENDING)));
        assertTrue(TaskCard.collapsesByDefault(
            subagent(TimelineReducer.Status.RUNNING)));
        assertTrue(TaskCard.collapsesByDefault(
            subagent(TimelineReducer.Status.DONE)));
        assertFalse("failed tasks never auto-collapse",
            TaskCard.collapsesByDefault(subagent(TimelineReducer.Status.FAILED)));
        assertFalse(TaskCard.collapsesByDefault(
            subagent(TimelineReducer.Status.NONE)));
    }

    @Test
    public void nonTaskItemsNeverCollapse() {
        assertFalse(TaskCard.collapsesByDefault(
            tool("shell", "echo hi", TimelineReducer.Status.DONE, false, false)));
        assertFalse(TaskCard.collapsesByDefault(
            tool("subagent", "subagent", TimelineReducer.Status.DONE, false, false)));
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
        TimelineReducer.Item running = subagent(TimelineReducer.Status.RUNNING);
        assertFalse("starts collapsed while running",
            TaskCard.isExpanded(running, false));
        assertTrue("manual expand sticks",
            TaskCard.isExpanded(running, true));

        TimelineReducer.Item done = subagent(TimelineReducer.Status.DONE);
        assertFalse("untouched success auto-collapses",
            TaskCard.isExpanded(done, false));
        assertTrue("a manual expand survives completion",
            TaskCard.isExpanded(done, true));

        TimelineReducer.Item failed = subagent(TimelineReducer.Status.FAILED);
        assertTrue("failed is always expanded",
            TaskCard.isExpanded(failed, false));
        assertTrue(TaskCard.isExpanded(failed, true));

        // Non-task items are always expanded (today's behaviour).
        assertTrue(TaskCard.isExpanded(
            tool("read", "read", TimelineReducer.Status.DONE, false, false), false));
    }

    @Test
    public void backgroundShellDistinguishedFromSubagent() {
        assertTrue(TaskCard.isBackgroundShell(
            tool("shell", "sleep 15", TimelineReducer.Status.RUNNING, true, true)));
        assertFalse(TaskCard.isBackgroundShell(
            subagent(TimelineReducer.Status.RUNNING)));
        assertTrue(TaskCard.isSubagent(subagent(TimelineReducer.Status.RUNNING)));
        assertFalse(TaskCard.isSubagent(
            tool("shell", "sleep 15", TimelineReducer.Status.RUNNING, true, true)));
        // The background latch without the task latch is not a card.
        assertFalse(TaskCard.isBackgroundShell(
            tool("shell", "sleep 15", TimelineReducer.Status.RUNNING, false, true)));
        assertFalse(TaskCard.isBackgroundShell(null));
    }

    @Test
    public void summaryRunningShowsRunningTextAndLiveElapsed() {
        TimelineReducer.Item item = subagent(TimelineReducer.Status.RUNNING);
        item.taskDescription = "Count letter e in first 50 primes";
        item.startedMs = 1000;
        TaskCard.Summary summary = TaskCard.summary(item, 5000);
        assertEquals("Count letter e in first 50 primes", summary.label);
        assertEquals("Running \u00b7 4s", summary.detail);
    }

    @Test
    public void summaryPendingAlsoReadsRunning() {
        // Reduced-motion rendering keeps a static dot, so the
        // "Running" word + elapsed must carry the state textually.
        TimelineReducer.Item item = subagent(TimelineReducer.Status.PENDING);
        item.taskDescription = "Survey repo";
        item.startedMs = 1000;
        assertEquals("Running \u00b7 4s", TaskCard.summary(item, 5000).detail);
    }

    @Test
    public void summaryDoneShowsCheckAndFrozenDuration() {
        TimelineReducer.Item item = subagent(TimelineReducer.Status.DONE);
        item.taskDescription = "Count letter e in first 50 primes";
        item.startedMs = 1000;
        item.endedMs = 5500;
        TaskCard.Summary summary = TaskCard.summary(item, 60000);
        assertEquals("\u2713 Count letter e in first 50 primes", summary.label);
        assertEquals("4s", summary.detail);
    }

    @Test
    public void summaryFailedShowsFailedAndDuration() {
        TimelineReducer.Item item = subagent(TimelineReducer.Status.FAILED);
        item.taskDescription = "Count letter e in first 50 primes";
        item.startedMs = 1000;
        item.endedMs = 3000;
        TaskCard.Summary summary = TaskCard.summary(item, 3000);
        assertEquals("Failed \u00b7 2s", summary.detail);
    }

    @Test
    public void summaryLabelPrefersDescriptionThenTitleThenDetail() {
        // Proven subagent shape: title is the generic "subagent";
        // the captured description is the label.
        TimelineReducer.Item sub = subagent(TimelineReducer.Status.RUNNING);
        sub.taskDescription = "Count letter e in first 50 primes";
        sub.detail = "prompt: Please count...";
        assertEquals("Count letter e in first 50 primes",
            TaskCard.summary(sub, 0).label);

        // Background shell: generic title falls to the first detail
        // line (buildDetail puts rawInput.command first).
        TimelineReducer.Item shell = tool(
            "shell", "shell", TimelineReducer.Status.RUNNING, true, true);
        shell.detail = "sleep 15 && echo done\ncwd: /work";
        assertEquals("sleep 15 && echo done", TaskCard.summary(shell, 0).label);

        // Descriptive title beats detail when no description captured.
        TimelineReducer.Item titled = subagent(TimelineReducer.Status.RUNNING);
        titled.title = "Survey the repo";
        titled.detail = "description: Survey the repo";
        assertEquals("Survey the repo", TaskCard.summary(titled, 0).label);

        // Nothing reported: tool name, then the generic label.
        TimelineReducer.Item named = subagent(TimelineReducer.Status.PENDING);
        assertEquals("subagent", TaskCard.summary(named, 0).label);
        TimelineReducer.Item anonymous = tool(
            "", "", TimelineReducer.Status.PENDING, true, false);
        assertEquals("Task", TaskCard.summary(anonymous, 0).label);
    }

    @Test
    public void summaryUntimedReplayShowsNoDuration() {
        // Load-replay items have no timer; the summary must not
        // invent an elapsed/duration for them.
        TimelineReducer.Item item = subagent(TimelineReducer.Status.RUNNING);
        item.taskDescription = "Old task";
        TaskCard.Summary summary = TaskCard.summary(item, 99999);
        assertEquals("Old task", summary.label);
        assertEquals("Running", summary.detail);
    }
}
