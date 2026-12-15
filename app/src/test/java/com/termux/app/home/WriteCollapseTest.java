package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link WriteCollapse}: the collapsed-by-default decision and one-line
 * summary for successful writes (#29). Outcome-by-kind matrix: only a
 * completed write/edit collapses; running/failed writes and every
 * non-write action stay expanded. The Activity wiring (expanded-set
 * membership, summary-row views) delegates here; manual-expand
 * stickiness enters through {@link WriteCollapse#isExpanded}.
 * Robolectric runner follows the existing home-test pattern.
 */
@RunWith(RobolectricTestRunner.class)
public class WriteCollapseTest {

    private static TimelineReducer.Item item(TimelineReducer.Kind kind, String name,
                                             String toolKind, TimelineReducer.Status status) {
        TimelineReducer.Item item = new TimelineReducer.Item(kind, "call_1");
        item.toolName = name == null ? "" : name;
        item.toolKind = toolKind == null ? "" : toolKind;
        item.status = status;
        return item;
    }

    private static TimelineReducer.Item tool(String name, String toolKind,
                                             TimelineReducer.Status status) {
        return item(TimelineReducer.Kind.TOOL, name, toolKind, status);
    }

    @Test
    public void successfulWriteCollapsesByDefault() {
        // ACP edit kind covers writes and edits alike.
        assertTrue(WriteCollapse.collapsesByDefault(
            tool("write", "edit", TimelineReducer.Status.DONE)));
        assertTrue(WriteCollapse.collapsesByDefault(
            tool("edit", "edit", TimelineReducer.Status.DONE)));
        // Backend tool names without a kind still count.
        assertTrue(WriteCollapse.collapsesByDefault(
            tool("write", "", TimelineReducer.Status.DONE)));
        assertTrue(WriteCollapse.collapsesByDefault(
            tool("Edit", "", TimelineReducer.Status.DONE)));
        assertTrue(WriteCollapse.collapsesByDefault(
            tool("apply_patch", "", TimelineReducer.Status.DONE)));
        // Kind alone suffices even with an unfamiliar name.
        assertTrue(WriteCollapse.collapsesByDefault(
            tool("opencode-edit", "edit", TimelineReducer.Status.DONE)));
    }

    @Test
    public void runningAndPendingWriteStayExpanded() {
        assertFalse(WriteCollapse.collapsesByDefault(
            tool("write", "edit", TimelineReducer.Status.RUNNING)));
        assertFalse(WriteCollapse.collapsesByDefault(
            tool("write", "edit", TimelineReducer.Status.PENDING)));
        assertFalse(WriteCollapse.collapsesByDefault(
            tool("write", "edit", TimelineReducer.Status.NONE)));
    }

    @Test
    public void failedWriteStaysExpanded() {
        assertFalse("errors are never auto-hidden",
            WriteCollapse.collapsesByDefault(
                tool("write", "edit", TimelineReducer.Status.FAILED)));
        assertFalse(WriteCollapse.collapsesByDefault(
            tool("edit", "edit", TimelineReducer.Status.FAILED)));
    }

    @Test
    public void nonWriteActionsNeverCollapse() {
        assertFalse(WriteCollapse.collapsesByDefault(
            tool("read", "read", TimelineReducer.Status.DONE)));
        assertFalse(WriteCollapse.collapsesByDefault(
            tool("shell", "execute", TimelineReducer.Status.DONE)));
        assertFalse(WriteCollapse.collapsesByDefault(
            tool("grep", "search", TimelineReducer.Status.DONE)));
        assertFalse(WriteCollapse.collapsesByDefault(
            tool("glob", "search", TimelineReducer.Status.DONE)));
        assertFalse(WriteCollapse.collapsesByDefault(
            tool("", "", TimelineReducer.Status.DONE)));
    }

    @Test
    public void nonToolItemsNeverCollapse() {
        assertFalse(WriteCollapse.collapsesByDefault(
            item(TimelineReducer.Kind.AGENT, "write", "edit", TimelineReducer.Status.DONE)));
        assertFalse(WriteCollapse.collapsesByDefault(
            item(TimelineReducer.Kind.THOUGHT, "write", "edit", TimelineReducer.Status.DONE)));
        assertFalse(WriteCollapse.collapsesByDefault(
            item(TimelineReducer.Kind.USER, "write", "edit", TimelineReducer.Status.DONE)));
        assertFalse(WriteCollapse.collapsesByDefault(null));
    }

    @Test
    public void manualExpandSticksAndCanCollapseAgain() {
        // Collapsible (successful write): collapsed until manually
        // opened, expanded while the manual latch is held.
        assertFalse(WriteCollapse.isExpanded(true, false));
        assertTrue(WriteCollapse.isExpanded(true, true));
        // Non-collapsible (running/failed/non-write): always expanded,
        // whatever the latch says.
        assertTrue(WriteCollapse.isExpanded(false, false));
        assertTrue(WriteCollapse.isExpanded(false, true));

        TimelineReducer.Item done = tool("write", "edit", TimelineReducer.Status.DONE);
        assertFalse("starts collapsed", WriteCollapse.isExpanded(done, false));
        assertTrue("manual expand sticks", WriteCollapse.isExpanded(done, true));
        TimelineReducer.Item failed = tool("write", "edit", TimelineReducer.Status.FAILED);
        assertTrue(WriteCollapse.isExpanded(failed, false));
    }

    @Test
    public void countLinesCoversEmptyAndTrailingNewlineEdges() {
        assertEquals(0, WriteCollapse.countLines(null));
        assertEquals(0, WriteCollapse.countLines(""));
        assertEquals(1, WriteCollapse.countLines("a"));
        assertEquals(1, WriteCollapse.countLines("a\n"));
        assertEquals(1, WriteCollapse.countLines("\n"));
        assertEquals(2, WriteCollapse.countLines("a\nb"));
        assertEquals(2, WriteCollapse.countLines("a\n\n"));
        assertEquals(2, WriteCollapse.countLines("\n\n"));
        assertEquals(3, WriteCollapse.countLines("a\n\nb\n"));
        assertEquals(2, WriteCollapse.countLines("a\r\nb\r\n"));
        assertEquals(1, WriteCollapse.countLines("a\r\n"));
    }

    @Test
    public void summaryShowsBasenameLinesAndDir() {
        TimelineReducer.Item item = tool("write", "edit", TimelineReducer.Status.DONE);
        item.path = "/work/src/Main.kt";
        item.writeContent = "one\ntwo\nthree\n";
        WriteCollapse.Summary summary = WriteCollapse.summary(item);
        assertEquals("Main.kt", summary.basename);
        assertEquals("+3 lines \u00b7 /work/src/", summary.detail);
    }

    @Test
    public void summarySingularLineAndMissingContent() {
        TimelineReducer.Item item = tool("write", "edit", TimelineReducer.Status.DONE);
        item.path = "/work/notes.txt";
        item.writeContent = "only";
        assertEquals("+1 line \u00b7 /work/", WriteCollapse.summary(item).detail);

        // No captured written text: no invented count, dir only.
        item.writeContent = "";
        assertEquals("/work/", WriteCollapse.summary(item).detail);

        // No directory either: basename alone, no dangling separator.
        item.path = "notes.txt";
        WriteCollapse.Summary bare = WriteCollapse.summary(item);
        assertEquals("notes.txt", bare.basename);
        assertEquals("", bare.detail);
    }

    @Test
    public void summaryFallsBackToTitleThenToolName() {
        // No captured path, but the title is itself a path.
        TimelineReducer.Item titled = tool("write", "edit", TimelineReducer.Status.DONE);
        titled.title = "src/app/Notes.kt";
        titled.writeContent = "a\nb";
        WriteCollapse.Summary fromTitle = WriteCollapse.summary(titled);
        assertEquals("Notes.kt", fromTitle.basename);
        assertEquals("+2 lines \u00b7 src/app/", fromTitle.detail);

        // A sentence title is shown as-is rather than path-parsed.
        TimelineReducer.Item sentence = tool("write", "edit", TimelineReducer.Status.DONE);
        sentence.title = "Wrote the notes file";
        WriteCollapse.Summary fromSentence = WriteCollapse.summary(sentence);
        assertEquals("Wrote the notes file", fromSentence.basename);
        assertEquals("", fromSentence.detail);

        // Nothing at all: tool name, then the generic label.
        TimelineReducer.Item named = tool("edit", "edit", TimelineReducer.Status.DONE);
        assertEquals("edit", WriteCollapse.summary(named).basename);
        TimelineReducer.Item anonymous = tool("", "", TimelineReducer.Status.DONE);
        assertEquals("Write", WriteCollapse.summary(anonymous).basename);
    }

    @Test
    public void summaryPathEdges() {
        TimelineReducer.Item item = tool("write", "edit", TimelineReducer.Status.DONE);
        // Root-level file: no dir detail worth showing.
        item.path = "/file.txt";
        WriteCollapse.Summary root = WriteCollapse.summary(item);
        assertEquals("file.txt", root.basename);
        assertEquals("", root.detail);

        // Trailing slash: last real segment is the basename.
        item.path = "/a/b/";
        WriteCollapse.Summary trailed = WriteCollapse.summary(item);
        assertEquals("b", trailed.basename);
        assertEquals("/a/", trailed.detail);

        assertEquals("", WriteCollapse.baseName(""));
        assertEquals("", WriteCollapse.baseName("/"));
        assertEquals("", WriteCollapse.baseName(null));
        assertEquals("", WriteCollapse.dirName("file.txt"));
        assertEquals("/", WriteCollapse.dirName("/file.txt"));
        assertEquals("/a/", WriteCollapse.dirName("/a/b.txt"));
        assertEquals("a/", WriteCollapse.dirName("a/b.txt"));
    }
}
