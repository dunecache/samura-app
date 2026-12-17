package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class ToolCollapseTest {

    private static TimelineReducer.Item tool(String name, String title,
                                             String toolKind,
                                             TimelineReducer.Status status) {
        TimelineReducer.Item item = new TimelineReducer.Item(
            TimelineReducer.Kind.TOOL, "call_1");
        item.toolName = name == null ? "" : name;
        item.title = title == null ? "" : title;
        item.toolKind = toolKind == null ? "" : toolKind;
        item.status = status;
        return item;
    }

    @Test
    public void genericToolCollapsesWhilePendingRunningAndDone() {
        assertTrue(ToolCollapse.collapsesByDefault(
            tool("read", "read", "read", TimelineReducer.Status.PENDING)));
        assertTrue(ToolCollapse.collapsesByDefault(
            tool("read", "read", "read", TimelineReducer.Status.RUNNING)));
        assertTrue(ToolCollapse.collapsesByDefault(
            tool("execute", "execute", "other", TimelineReducer.Status.DONE)));
        assertTrue(ToolCollapse.collapsesByDefault(
            tool("search", "search", "search", TimelineReducer.Status.DONE)));
    }

    @Test
    public void failedAndStatuslessToolsStayExpanded() {
        assertFalse(ToolCollapse.collapsesByDefault(
            tool("read", "read", "read", TimelineReducer.Status.FAILED)));
        assertFalse(ToolCollapse.collapsesByDefault(
            tool("read", "read", "read", TimelineReducer.Status.NONE)));
    }

    @Test
    public void writesTasksAndShellFoldAreExcluded() {
        assertFalse(ToolCollapse.collapsesByDefault(
            tool("write", "write", "edit", TimelineReducer.Status.DONE)));
        TimelineReducer.Item task = tool("subagent", "subagent", "think",
            TimelineReducer.Status.DONE);
        task.task = true;
        assertFalse(ToolCollapse.isGenericTool(task));
        assertFalse(ToolCollapse.collapsesByDefault(task));
        // Shell fold shapes: execute kind or shell tool name.
        assertFalse(ToolCollapse.collapsesByDefault(
            tool("bash", "ls", "execute", TimelineReducer.Status.DONE)));
        assertFalse(ToolCollapse.collapsesByDefault(
            tool("shell", "ls", "", TimelineReducer.Status.DONE)));
    }

    @Test
    public void nonToolItemsNeverCollapse() {
        TimelineReducer.Item agent = new TimelineReducer.Item(
            TimelineReducer.Kind.AGENT, "m1");
        agent.status = TimelineReducer.Status.DONE;
        assertFalse(ToolCollapse.collapsesByDefault(agent));
        assertFalse(ToolCollapse.collapsesByDefault(null));
    }

    @Test
    public void manualExpandSticksAcrossOutcomes() {
        TimelineReducer.Item running = tool("read", "read", "read",
            TimelineReducer.Status.RUNNING);
        assertFalse(ToolCollapse.isExpanded(running, false));
        assertTrue(ToolCollapse.isExpanded(running, true));
        TimelineReducer.Item done = tool("read", "read", "read",
            TimelineReducer.Status.DONE);
        assertFalse(ToolCollapse.isExpanded(done, false));
        assertTrue(ToolCollapse.isExpanded(done, true));
        TimelineReducer.Item failed = tool("read", "read", "read",
            TimelineReducer.Status.FAILED);
        assertTrue("failed tool is always expanded",
            ToolCollapse.isExpanded(failed, false));
    }

    @Test
    public void summaryCarriesLabelStatusAndDuration() {
        TimelineReducer.Item running = tool("read", "src/Main.java", "read",
            TimelineReducer.Status.RUNNING);
        running.startedMs = 1000;
        ToolCollapse.Summary s = ToolCollapse.summary(running, 4000);
        assertEquals("src/Main.java", s.label);
        assertEquals("Running \u00b7 3s", s.detail);

        TimelineReducer.Item done = tool("read", "src/Main.java", "read",
            TimelineReducer.Status.DONE);
        done.startedMs = 1000;
        done.endedMs = 2500;
        s = ToolCollapse.summary(done, 9000);
        assertEquals("\u2713 src/Main.java", s.label);
        assertEquals("2s", s.detail);

        TimelineReducer.Item untimed = tool("search", "grep", "search",
            TimelineReducer.Status.DONE);
        s = ToolCollapse.summary(untimed, 0);
        assertEquals("\u2713 grep", s.label);
        assertEquals("", s.detail);
    }

    @Test
    public void summaryFallsBackToDetailThenToolName() {
        TimelineReducer.Item item = tool("search", "search", "search",
            TimelineReducer.Status.DONE);
        item.detail = "pattern: foo\npath: .";
        assertEquals("\u2713 pattern: foo",
            ToolCollapse.summary(item, 0).label);

        TimelineReducer.Item bare = tool("webfetch", "webfetch", "fetch",
            TimelineReducer.Status.DONE);
        assertEquals("\u2713 webfetch", ToolCollapse.summary(bare, 0).label);

        TimelineReducer.Item empty = tool("", "", "", TimelineReducer.Status.DONE);
        assertEquals("\u2713 Tool", ToolCollapse.summary(empty, 0).label);
    }
}
