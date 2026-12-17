package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link BodyTap}: the tap-vs-drag/long-press decision and the
 * shared expanded-latch toggle for body-tap collapse (#30). The
 * Activity wiring (non-consuming touch recording on body/detail/
 * task-markdown views, framework click dispatch) delegates every
 * toggle decision here; Android click semantics (ancestor scroll
 * interception cancelling a drag, long-press/link consumption
 * suppressing a click) are the outer layer and are covered by the
 * on-device check, not fabricated here. Robolectric runner
 * follows the existing home-test pattern.
 */
@RunWith(RobolectricTestRunner.class)
public class BodyTapTest {

    private static final int SLOP = 16;
    private static final long LONG_PRESS_MS = 500;

    private static TimelineReducer.Item tool(String name, String toolKind,
                                             TimelineReducer.Status status) {
        TimelineReducer.Item item = new TimelineReducer.Item(
            TimelineReducer.Kind.TOOL, "call_1");
        item.toolName = name == null ? "" : name;
        item.toolKind = toolKind == null ? "" : toolKind;
        item.status = status;
        return item;
    }

    private static TimelineReducer.Item task(TimelineReducer.Status status,
                                             boolean background) {
        TimelineReducer.Item item = tool(
            background ? "shell" : "subagent", "", status);
        item.task = true;
        item.background = background;
        return item;
    }

    @Test
    public void simpleTapInsideSlopBeforeLongPressIsTap() {
        assertTrue(BodyTap.isTap(100, 100, 100, 100, 0, SLOP, LONG_PRESS_MS));
        assertTrue(BodyTap.isTap(100, 100, 104, 97, 120, SLOP, LONG_PRESS_MS));
        assertTrue(BodyTap.isTap(0, 0, 3, 4, 499, SLOP, LONG_PRESS_MS));
    }

    @Test
    public void exactSlopBoundaryIsTapBeyondSlopIsDrag() {
        // 16px on one axis is exactly slop: still a tap.
        assertTrue(BodyTap.isTap(0, 0, SLOP, 0, 100, SLOP, LONG_PRESS_MS));
        assertTrue(BodyTap.isTap(0, 0, 0, SLOP, 100, SLOP, LONG_PRESS_MS));
        // Horizontal and vertical scroll drags exceed slop.
        assertFalse(BodyTap.isTap(0, 0, SLOP + 1, 0, 100, SLOP, LONG_PRESS_MS));
        assertFalse(BodyTap.isTap(0, 0, 0, SLOP + 1, 100, SLOP, LONG_PRESS_MS));
        // Diagonal: each axis inside slop, euclidean distance outside.
        assertFalse(BodyTap.isTap(0, 0, 12, 12, 100, SLOP, LONG_PRESS_MS));
        // A long drag that happens to end near the start is still
        // governed by displacement only within the timeout window;
        // the framework cancel path covers the scroll itself.
        assertFalse(BodyTap.isTap(0, 0, 200, 0, 450, SLOP, LONG_PRESS_MS));
    }

    @Test
    public void longPressDurationIsNotTap() {
        // Holding for text selection must not toggle on release:
        // the long-press timeout itself is already too long.
        assertFalse(BodyTap.isTap(10, 10, 10, 10, LONG_PRESS_MS, SLOP, LONG_PRESS_MS));
        assertFalse(BodyTap.isTap(10, 10, 11, 10, LONG_PRESS_MS + 1, SLOP, LONG_PRESS_MS));
        assertFalse(BodyTap.isTap(10, 10, 10, 10, 5000, SLOP, LONG_PRESS_MS));
    }

    @Test
    public void invalidGestureInputsAreNotTap() {
        assertFalse(BodyTap.isTap(0, 0, 0, 0, -1, SLOP, LONG_PRESS_MS));
        assertFalse(BodyTap.isTap(0, 0, 0, 0, 100, -1, LONG_PRESS_MS));
        assertFalse(BodyTap.isTap(0, 0, 0, 0, 100, SLOP, 0));
        assertFalse(BodyTap.isTap(Float.NaN, 0, 0, 0, 100, SLOP, LONG_PRESS_MS));
        assertFalse(BodyTap.isTap(0, 0, 0, Float.NaN, 100, SLOP, LONG_PRESS_MS));
        // Zero slop demands an exactly stationary finger.
        assertTrue(BodyTap.isTap(5, 5, 5, 5, 100, 0, LONG_PRESS_MS));
        assertFalse(BodyTap.isTap(5, 5, 6, 5, 100, 0, LONG_PRESS_MS));
    }

    @Test
    public void expandedWriteBodyTapCollapses() {
        TimelineReducer.Item done = tool("write", "edit", TimelineReducer.Status.DONE);
        assertTrue("expanded successful write collapses from body",
            BodyTap.collapsesOnBodyTap(done, true));
        assertFalse("collapsed body is gone and cannot be tapped",
            BodyTap.collapsesOnBodyTap(done, false));
    }

    @Test
    public void expandedTaskBodyTapCollapsesWhileRunningAndDone() {
        assertTrue(BodyTap.collapsesOnBodyTap(
            task(TimelineReducer.Status.PENDING, false), true));
        assertTrue(BodyTap.collapsesOnBodyTap(
            task(TimelineReducer.Status.RUNNING, false), true));
        assertTrue(BodyTap.collapsesOnBodyTap(
            task(TimelineReducer.Status.DONE, false), true));
        assertTrue("background-shell output body too",
            BodyTap.collapsesOnBodyTap(
                task(TimelineReducer.Status.RUNNING, true), true));
        assertFalse(BodyTap.collapsesOnBodyTap(
            task(TimelineReducer.Status.RUNNING, false), false));
    }

    @Test
    public void failedWriteBodyTapMatchesSummaryRule() {
        // Summary rule (#29): a failed write has no summary-row
        // toggle and its handler would refuse; the body must not
        // hide the error either.
        TimelineReducer.Item failed = tool("write", "edit", TimelineReducer.Status.FAILED);
        assertFalse(WriteCollapse.collapsesByDefault(failed));
        assertFalse(BodyTap.collapsesOnBodyTap(failed, true));
        assertFalse(BodyTap.collapsesOnBodyTap(failed, false));
    }

    @Test
    public void failedTaskBodyTapMatchesSummaryRule() {
        TimelineReducer.Item failed = task(TimelineReducer.Status.FAILED, false);
        assertFalse(TaskCard.collapsesByDefault(failed));
        assertFalse(BodyTap.collapsesOnBodyTap(failed, true));
    }

    @Test
    public void nonToggleableItemsNeverCollapseFromBody() {
        // Running/pending writes stay expanded with no summary
        // toggle (#29), so the body cannot collapse them either.
        assertFalse(BodyTap.collapsesOnBodyTap(
            tool("write", "edit", TimelineReducer.Status.RUNNING), true));
        assertFalse(BodyTap.collapsesOnBodyTap(
            tool("write", "edit", TimelineReducer.Status.PENDING), true));
        // Shell-fold actions have their own fold and no generic
        // tool-card collapse.
        assertFalse(BodyTap.collapsesOnBodyTap(
            tool("shell", "execute", TimelineReducer.Status.DONE), true));
        // A generic tool card collapses while running and after
        // success; a failed tool stays expanded and loud.
        assertTrue(BodyTap.collapsesOnBodyTap(
            tool("read", "read", TimelineReducer.Status.RUNNING), true));
        assertTrue(BodyTap.collapsesOnBodyTap(
            tool("read", "read", TimelineReducer.Status.DONE), true));
        assertFalse(BodyTap.collapsesOnBodyTap(
            tool("read", "read", TimelineReducer.Status.FAILED), true));
        // Agent markdown code fences (#28) are static blocks.
        TimelineReducer.Item agent = new TimelineReducer.Item(
            TimelineReducer.Kind.AGENT, "m1");
        agent.status = TimelineReducer.Status.DONE;
        assertFalse(BodyTap.collapsesOnBodyTap(agent, true));
        assertFalse(BodyTap.collapsesOnBodyTap(null, true));
    }

    @Test
    public void bodyTapUsesSameLatchAsSummaryTapRoundTrip() {
        // Successful write: summary tap expands (latch add), body
        // tap collapses (latch remove), summary tap expands again
        // — one latch, symmetric round trip, stickiness across
        // rebinds is just set membership (#29 semantics).
        Set<String> writes = new HashSet<>();
        String key = "call_1";
        TimelineReducer.Item done = tool("write", "edit", TimelineReducer.Status.DONE);
        assertFalse(WriteCollapse.isExpanded(done, writes.contains(key)));

        assertTrue("summary tap expands", BodyTap.toggle(writes, key));
        assertTrue(WriteCollapse.isExpanded(done, writes.contains(key)));
        assertTrue("body tap now collapses",
            BodyTap.collapsesOnBodyTap(done,
                WriteCollapse.isExpanded(done, writes.contains(key))));

        assertFalse("body tap collapses", BodyTap.toggle(writes, key));
        assertFalse(WriteCollapse.isExpanded(done, writes.contains(key)));
        assertFalse("collapsed again: no body tap",
            BodyTap.collapsesOnBodyTap(done,
                WriteCollapse.isExpanded(done, writes.contains(key))));

        assertTrue("summary tap re-expands symmetrically",
            BodyTap.toggle(writes, key));
        assertTrue(WriteCollapse.isExpanded(done, writes.contains(key)));
        assertEquals(1, writes.size());
    }

    @Test
    public void taskBodyTapRoundTripOnTaskLatch() {
        // Running task manually opened, collapsed from the body,
        // re-opened from the summary — all on mExpandedTasks.
        Set<String> tasks = new HashSet<>();
        String key = "call_1";
        TimelineReducer.Item running = task(TimelineReducer.Status.RUNNING, true);
        assertFalse(TaskCard.isExpanded(running, tasks.contains(key)));

        assertTrue(BodyTap.toggle(tasks, key));
        assertTrue(TaskCard.isExpanded(running, tasks.contains(key)));
        assertTrue(BodyTap.collapsesOnBodyTap(running,
            TaskCard.isExpanded(running, tasks.contains(key))));

        assertFalse(BodyTap.toggle(tasks, key));
        assertFalse(TaskCard.isExpanded(running, tasks.contains(key)));
        assertEquals(0, tasks.size());
    }

    @Test
    public void genericToolBodyTapRoundTripOnToolLatch() {
        Set<String> tools = new HashSet<>();
        String key = "call_1";
        TimelineReducer.Item done = tool("read", "read", TimelineReducer.Status.DONE);
        assertFalse(ToolCollapse.isExpanded(done, tools.contains(key)));

        assertTrue("summary tap expands", BodyTap.toggle(tools, key));
        assertTrue(ToolCollapse.isExpanded(done, tools.contains(key)));
        assertTrue(BodyTap.collapsesOnBodyTap(done,
            ToolCollapse.isExpanded(done, tools.contains(key))));

        assertFalse("body tap collapses", BodyTap.toggle(tools, key));
        assertFalse(ToolCollapse.isExpanded(done, tools.contains(key)));
        assertEquals(0, tools.size());
    }

    @Test
    public void toggleHandlesNullSafely() {
        assertFalse(BodyTap.toggle(null, "call_1"));
        Set<String> latch = new HashSet<>();
        assertFalse(BodyTap.toggle(latch, null));
        assertEquals(0, latch.size());
        assertTrue(BodyTap.toggle(latch, "call_1"));
        assertFalse(BodyTap.toggle(latch, "call_1"));
    }
}
