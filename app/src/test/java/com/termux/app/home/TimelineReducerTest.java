package com.termux.app.home;

import com.termux.app.backend.Attachment;
import com.termux.app.backend.AttachmentKind;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class TimelineReducerTest {

    private static JSONObject params(String updateJson) throws Exception {
        return new JSONObject("{\"sessionId\":\"ses_1\",\"update\":" + updateJson + "}");
    }

    private static JSONObject chunk(String kind, String messageId, String text) throws Exception {
        String escaped = text.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n");
        return params("{\"sessionUpdate\":\"" + kind + "\",\"messageId\":\"" + messageId
            + "\",\"content\":{\"type\":\"text\",\"text\":\"" + escaped + "\"}}");
    }

    @Test
    public void agentChunksAppendByMessageId() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(chunk("agent_message_chunk", "msg_1", "Hello "));
        reducer.apply(chunk("agent_message_chunk", "msg_1", "world"));
        assertEquals(1, reducer.getItems().size());
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertEquals(TimelineReducer.Kind.AGENT, item.kind);
        assertEquals("Hello world", item.body);

        reducer.apply(chunk("agent_message_chunk", "msg_2", "again"));
        assertEquals(2, reducer.getItems().size());
        assertEquals("again", reducer.getItems().get(1).body);
    }

    @Test
    public void thoughtChunksAppendByMessageIdWithThoughtTitle() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(chunk("agent_thought_chunk", "msg_t:reasoning:0", "thinking "));
        reducer.apply(chunk("agent_thought_chunk", "msg_t:reasoning:0", "hard"));
        // Same messageId as an agent chunk must not merge across kinds.
        reducer.apply(chunk("agent_message_chunk", "msg_t:reasoning:0", "answer"));
        assertEquals(2, reducer.getItems().size());
        TimelineReducer.Item thought = reducer.getItems().get(0);
        assertEquals(TimelineReducer.Kind.THOUGHT, thought.kind);
        assertEquals("Thought", thought.title);
        assertEquals("thinking hard", thought.body);
    }

    @Test
    public void userChunkCreatesUserItem() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(chunk("user_message_chunk", "msg_u", "do the thing"));
        assertEquals(1, reducer.getItems().size());
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertEquals(TimelineReducer.Kind.USER, item.kind);
        assertEquals(TimelineReducer.Status.NONE, item.status);
        assertEquals("do the thing", item.body);
    }

    @Test
    public void localEchoAdoptedByLaterUserChunkWithoutDuplicate() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.appendLocalUser("do it");
        assertEquals(1, reducer.getItems().size());

        reducer.apply(chunk("user_message_chunk", "msg_1", "do it"));
        assertEquals("adopted echo must not duplicate", 1, reducer.getItems().size());
        assertEquals("do it", reducer.getItems().get(0).body);
        assertEquals("msg_1", reducer.getItems().get(0).id);

        // Adoption registers the messageId, so later chunks append.
        reducer.apply(chunk("user_message_chunk", "msg_1", " now"));
        assertEquals(1, reducer.getItems().size());
        assertEquals("do it now", reducer.getItems().get(0).body);
    }

    @Test
    public void toolCallCreatedThenUpdatePatchesById() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call\",\"toolCallId\":\"call_1\""
                + ",\"name\":\"shell\",\"title\":\"shell\",\"kind\":\"execute\""
                + ",\"status\":\"pending\",\"locations\":[{\"path\":\"/work\"}]"
                + ",\"rawInput\":{\"command\":\"echo hi-from-spike\",\"cwd\":\"/work\"}}"));
        assertEquals(1, reducer.getItems().size());
        TimelineReducer.Item created = reducer.getItems().get(0);
        assertEquals(TimelineReducer.Kind.TOOL, created.kind);
        assertEquals(TimelineReducer.Status.PENDING, created.status);
        assertTrue(created.detail.contains("echo hi-from-spike"));

        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"call_1\""
                + ",\"status\":\"completed\",\"title\":\"echo hi-from-spike\""
                + ",\"locations\":[{\"path\":\"/work\"}]"
                + ",\"content\":[{\"type\":\"content\",\"content\""
                + ":{\"type\":\"text\",\"text\":\"hi-from-spike\\n\"}}]}"));
        assertEquals("update must patch, not append", 1, reducer.getItems().size());
        TimelineReducer.Item patched = reducer.getItems().get(0);
        assertEquals(TimelineReducer.Status.DONE, patched.status);
        assertEquals("echo hi-from-spike", patched.title);
        assertEquals("hi-from-spike\n", patched.body);
        assertTrue("command detail survives location-only update",
            patched.detail.contains("echo hi-from-spike"));
    }

    @Test
    public void toolUpdateWithoutPriorCallCreatesRunningItem() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"call_9\""
                + ",\"status\":\"in_progress\",\"title\":\"working\"}"));
        assertEquals(1, reducer.getItems().size());
        assertEquals(TimelineReducer.Status.RUNNING, reducer.getItems().get(0).status);
        assertEquals("working", reducer.getItems().get(0).title);
    }

    @Test
    public void statusMappingCoversFixtureValues() {
        assertEquals(TimelineReducer.Status.PENDING, TimelineReducer.mapStatus("pending"));
        assertEquals(TimelineReducer.Status.RUNNING, TimelineReducer.mapStatus("in_progress"));
        assertEquals(TimelineReducer.Status.DONE, TimelineReducer.mapStatus("completed"));
        assertEquals(TimelineReducer.Status.FAILED, TimelineReducer.mapStatus("failed"));
        assertEquals(TimelineReducer.Status.PENDING, TimelineReducer.mapStatus("bogus"));
        assertEquals(TimelineReducer.Status.PENDING, TimelineReducer.mapStatus(null));
    }

    @Test
    public void usageUpdateExposesUsedAndSize() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        assertEquals(0, reducer.getUsageUsed());
        assertEquals(0, reducer.getUsageSize());
        assertFalse(reducer.hasUsage());

        reducer.apply(params("{\"sessionUpdate\":\"usage_update\",\"used\":9149,\"size\":200000}"));
        assertEquals(9149, reducer.getUsageUsed());
        assertEquals(200000, reducer.getUsageSize());
        assertTrue(reducer.hasUsage());
        assertTrue("usage creates no timeline item", reducer.getItems().isEmpty());
    }

    @Test
    public void usageUpdateParsesSpikeFixtureShapeWithCost() throws Exception {
        // spike/fixtures-config/04_prompt.json: used == prompt-result
        // usage.totalTokens, size is the model context window, cost is
        // schema-optional and must be ignored by the ring.
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(new JSONObject("{\"sessionId\":\"ses_d86d3a439ffeg3O4uw7252k0tH\""
            + ",\"update\":{\"sessionUpdate\":\"usage_update\",\"used\":5826"
            + ",\"size\":1048576,\"cost\":{\"amount\":0.0019133,\"currency\":\"USD\"}}}"));
        assertEquals(5826, reducer.getUsageUsed());
        assertEquals(1048576, reducer.getUsageSize());
        assertTrue(reducer.hasUsage());
    }

    @Test
    public void usageUpdateTotalTokensFallbackWhenUsedAbsent() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params(
            "{\"sessionUpdate\":\"usage_update\",\"totalTokens\":9149,\"size\":200000}"));
        assertEquals(9149, reducer.getUsageUsed());
        assertEquals(200000, reducer.getUsageSize());
        assertTrue(reducer.hasUsage());
    }

    @Test
    public void usageUpdateUsedPreferredOverTotalTokens() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params("{\"sessionUpdate\":\"usage_update\",\"used\":10"
            + ",\"totalTokens\":9999,\"size\":200000}"));
        assertEquals(10, reducer.getUsageUsed());
    }

    @Test
    public void usageUpdateMissingFieldsRetainPriorValues() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        // Neither field: still honestly unknown, nothing invented.
        reducer.apply(params("{\"sessionUpdate\":\"usage_update\"}"));
        assertEquals(0, reducer.getUsageUsed());
        assertEquals(0, reducer.getUsageSize());
        assertFalse(reducer.hasUsage());

        // Used-only: reported, but no computable percent without size.
        reducer.apply(params("{\"sessionUpdate\":\"usage_update\",\"used\":5826}"));
        assertEquals(5826, reducer.getUsageUsed());
        assertEquals(0, reducer.getUsageSize());
        assertFalse(reducer.hasUsage());

        // Size arriving later retains the previously reported used.
        reducer.apply(params("{\"sessionUpdate\":\"usage_update\",\"size\":1048576}"));
        assertEquals(5826, reducer.getUsageUsed());
        assertEquals(1048576, reducer.getUsageSize());
        assertTrue(reducer.hasUsage());

        // Used-only after that retains the known size.
        reducer.apply(params("{\"sessionUpdate\":\"usage_update\",\"used\":6000}"));
        assertEquals(6000, reducer.getUsageUsed());
        assertEquals(1048576, reducer.getUsageSize());
    }

    @Test
    public void usageUpdateNegativeValuesClampedToZero() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params(
            "{\"sessionUpdate\":\"usage_update\",\"used\":-5,\"size\":200000}"));
        assertEquals(0, reducer.getUsageUsed());
        assertEquals(200000, reducer.getUsageSize());

        reducer.apply(params(
            "{\"sessionUpdate\":\"usage_update\",\"used\":10,\"size\":-1}"));
        assertEquals(10, reducer.getUsageUsed());
        assertEquals(0, reducer.getUsageSize());
        assertFalse("non-positive size is unknown, never a percent",
            reducer.hasUsage());
    }

    @Test
    public void usageUpdateReplacesPriorAndDuplicateIsIdempotent() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        String update = "{\"sessionUpdate\":\"usage_update\",\"used\":90000,\"size\":200000}";
        reducer.apply(params(update));
        reducer.apply(params(update));
        assertEquals("duplicate must not accumulate", 90000, reducer.getUsageUsed());
        assertEquals(200000, reducer.getUsageSize());

        // A later snapshot replaces, never maxes/accumulates: this is
        // also the post-compact shape (used shrinks in same session).
        reducer.apply(params(
            "{\"sessionUpdate\":\"usage_update\",\"used\":10000,\"size\":200000}"));
        assertEquals(10000, reducer.getUsageUsed());
        assertEquals(200000, reducer.getUsageSize());
    }

    @Test
    public void usageUpdateForOtherSessionDroppedWhenBound() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.setSessionId("ses_1");

        // Stale stream from a previous session (still arriving after a
        // switch) must not move the active session's ring.
        reducer.apply(new JSONObject("{\"sessionId\":\"ses_2\",\"update\":"
            + "{\"sessionUpdate\":\"usage_update\",\"used\":99999,\"size\":200000}}"));
        assertEquals(0, reducer.getUsageUsed());
        assertEquals(0, reducer.getUsageSize());
        assertFalse(reducer.hasUsage());

        reducer.apply(params("{\"sessionUpdate\":\"usage_update\",\"used\":9149,\"size\":200000}"));
        assertEquals(9149, reducer.getUsageUsed());

        reducer.apply(new JSONObject("{\"sessionId\":\"ses_2\",\"update\":"
            + "{\"sessionUpdate\":\"usage_update\",\"used\":1,\"size\":300000}}"));
        assertEquals("foreign update must not overwrite live usage",
            9149, reducer.getUsageUsed());
        assertEquals(200000, reducer.getUsageSize());
    }

    @Test
    public void sessionRebindToDifferentSessionClearsUsage() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params("{\"sessionUpdate\":\"usage_update\",\"used\":9149,\"size\":200000}"));
        assertTrue(reducer.hasUsage());

        // Binding a different session (switch/load/new adoption) drops
        // the previous session's usage: ring unknown until the new
        // session reports its own.
        reducer.setSessionId("ses_2");
        assertEquals(0, reducer.getUsageUsed());
        assertEquals(0, reducer.getUsageSize());
        assertFalse(reducer.hasUsage());

        reducer.apply(new JSONObject("{\"sessionId\":\"ses_2\",\"update\":"
            + "{\"sessionUpdate\":\"usage_update\",\"used\":5826,\"size\":1048576}}"));
        assertEquals(5826, reducer.getUsageUsed());

        // Re-binding the same id is idempotent and must not wipe it.
        reducer.setSessionId("ses_2");
        assertEquals(5826, reducer.getUsageUsed());
        assertEquals(1048576, reducer.getUsageSize());
        assertTrue(reducer.hasUsage());
    }

    @Test
    public void resetReturnsUsageToUnknownUntilNextReport() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params("{\"sessionUpdate\":\"usage_update\",\"used\":9149,\"size\":200000}"));
        assertTrue(reducer.hasUsage());

        reducer.reset();
        assertEquals(0, reducer.getUsageUsed());
        assertEquals(0, reducer.getUsageSize());
        assertFalse(reducer.hasUsage());

        // The next report for the (new) session re-populates cleanly.
        reducer.apply(params("{\"sessionUpdate\":\"usage_update\",\"used\":5826,\"size\":1048576}"));
        assertEquals(5826, reducer.getUsageUsed());
        assertEquals(1048576, reducer.getUsageSize());
        assertTrue(reducer.hasUsage());
    }

    @Test
    public void availableCommandsStoredByName() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params(
            "{\"sessionUpdate\":\"available_commands_update\",\"availableCommands\":["
                + "{\"name\":\"compact\",\"description\":\"Compact the session\"}"
                + ",{\"name\":\"new\",\"description\":\"New session\"}]}"));
        assertEquals(java.util.Arrays.asList("compact", "new"), reducer.getAvailableCommands());

        reducer.apply(params(
            "{\"sessionUpdate\":\"available_commands_update\",\"availableCommands\":["
                + "{\"name\":\"undo\"}]}"));
        assertEquals(java.util.Arrays.asList("undo"), reducer.getAvailableCommands());
    }

    @Test
    public void availableCommandInfosCarryDescriptions() throws Exception {
        // #29: the picker needs descriptions (and the optional input
        // hint when an agent sends one), not just names.
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params(
            "{\"sessionUpdate\":\"available_commands_update\",\"availableCommands\":["
                + "{\"name\":\"compact\",\"description\":\"Compact the session\",\"input\":{\"hint\":\"<focus>\"}},"
                + "{\"name\":\"run-skill\",\"description\":\"Skill: run tests\"},"
                + "{\"name\":\"bare\"}]}"));
        java.util.List<TimelineReducer.CommandInfo> infos =
                reducer.getAvailableCommandInfos();
        assertEquals(3, infos.size());
        assertEquals("Compact the session", infos.get(0).description);
        assertEquals("<focus>", infos.get(0).inputHint);
        assertEquals("Skill: run tests", infos.get(1).description);
        assertEquals("", infos.get(2).description);
        // Names stay in lockstep for the legacy accessor.
        assertEquals(java.util.Arrays.asList("compact", "run-skill", "bare"),
                reducer.getAvailableCommands());
    }

    @Test
    public void unknownKindAndMalformedParamsIgnored() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params("{\"sessionUpdate\":\"plan_update\",\"plan\":[]}"));
        reducer.apply(new JSONObject("{}"));
        reducer.apply(null);
        assertTrue(reducer.getItems().isEmpty());
        assertFalse(reducer.hasUsage());
        assertTrue(reducer.getAvailableCommands().isEmpty());
    }

    @Test
    public void loadModeCollectsEarlierItemsSeparately() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.setLoadMode(true);
        assertTrue(reducer.isLoadMode());
        reducer.apply(chunk("user_message_chunk", "msg_u", "old prompt"));
        reducer.apply(chunk("agent_message_chunk", "msg_a", "old "));
        reducer.apply(chunk("agent_message_chunk", "msg_a", "answer"));
        assertTrue(reducer.getItems().isEmpty());
        assertEquals(2, reducer.getEarlierItems().size());
        assertEquals("old answer", reducer.getEarlierItems().get(1).body);

        reducer.setLoadMode(false);
        assertFalse(reducer.isLoadMode());
        reducer.apply(chunk("agent_message_chunk", "msg_live", "live"));
        assertEquals(1, reducer.getItems().size());
        assertEquals(2, reducer.getEarlierItems().size());

        // Local echo always lands in the live list, even mid-load-mode.
        reducer.setLoadMode(true);
        reducer.appendLocalUser("next");
        assertEquals(2, reducer.getItems().size());
        assertEquals(2, reducer.getEarlierItems().size());

        reducer.reset();
        assertTrue(reducer.getItems().isEmpty());
        assertTrue(reducer.getEarlierItems().isEmpty());
        assertFalse(reducer.isLoadMode());
    }

    @Test
    public void mismatchedSessionUpdatesDroppedWhenBound() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.setSessionId("ses_1");
        assertEquals("ses_1", reducer.getSessionId());

        // Foreign session stream (e.g. still arriving after a switch).
        reducer.apply(new JSONObject("{\"sessionId\":\"ses_2\",\"update\":"
            + "{\"sessionUpdate\":\"agent_message_chunk\",\"messageId\":\"m1\""
            + ",\"content\":{\"type\":\"text\",\"text\":\"stale\"}}}"));
        assertTrue(reducer.getItems().isEmpty());

        reducer.apply(params("{\"sessionUpdate\":\"agent_message_chunk\""
            + ",\"messageId\":\"m1\",\"content\":{\"type\":\"text\",\"text\":\"live\"}}"));
        assertEquals(1, reducer.getItems().size());
        assertEquals("live", reducer.getItems().get(0).body);

        // Payloads without a sessionId still apply (unbound-era shape).
        reducer.apply(new JSONObject("{\"update\":"
            + "{\"sessionUpdate\":\"agent_message_chunk\",\"messageId\":\"m2\""
            + ",\"content\":{\"type\":\"text\",\"text\":\"anon\"}}}"));
        assertEquals(2, reducer.getItems().size());

        // reset() unbinds.
        reducer.reset();
        assertEquals(null, reducer.getSessionId());
        reducer.apply(new JSONObject("{\"sessionId\":\"ses_2\",\"update\":"
            + "{\"sessionUpdate\":\"agent_message_chunk\",\"messageId\":\"m3\""
            + ",\"content\":{\"type\":\"text\",\"text\":\"after reset\"}}}"));
        assertEquals(1, reducer.getItems().size());
    }

    @Test
    public void toolKindStoredFromFixtureShape() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call\",\"toolCallId\":\"call_1\""
                + ",\"name\":\"shell\",\"title\":\"shell\",\"kind\":\"execute\""
                + ",\"status\":\"pending\"}"));
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertEquals("execute", item.toolKind);
        assertEquals("shell", item.toolName);

        // Updates patch the kind too; empty kinds never overwrite.
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"call_1\""
                + ",\"status\":\"completed\"}"));
        assertEquals("execute", reducer.getItems().get(0).toolKind);
    }

    @Test
    public void completedWriteCollapsesByDefaultRunningAndFailedDoNot() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call\",\"toolCallId\":\"call_w\""
                + ",\"name\":\"write\",\"title\":\"write\",\"kind\":\"edit\""
                + ",\"status\":\"in_progress\",\"locations\":[{\"path\":\"/work/src/Main.kt\"}]"
                + ",\"rawInput\":{\"filePath\":\"/work/src/Main.kt\""
                + ",\"content\":\"one\\ntwo\\nthree\\n\"}}"));
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertEquals("/work/src/Main.kt", item.path);
        assertEquals("one\ntwo\nthree\n", item.writeContent);
        assertFalse("running write stays expanded",
            WriteCollapse.collapsesByDefault(item));

        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"call_w\""
                + ",\"status\":\"completed\"}"));
        assertTrue("successful write collapses by default",
            WriteCollapse.collapsesByDefault(item));
        // Captures survive the completion update (no rawInput there).
        assertEquals("/work/src/Main.kt", item.path);
        assertEquals("Main.kt", WriteCollapse.summary(item).basename);
        assertEquals("+3 lines \u00b7 /work/src/", WriteCollapse.summary(item).detail);

        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call\",\"toolCallId\":\"call_f\""
                + ",\"name\":\"write\",\"title\":\"write\",\"kind\":\"edit\""
                + ",\"status\":\"failed\",\"locations\":[{\"path\":\"/work/bad.kt\"}]"
                + ",\"rawInput\":{\"filePath\":\"/work/bad.kt\",\"content\":\"x\"}}"));
        assertFalse("failed write stays expanded",
            WriteCollapse.collapsesByDefault(reducer.getItems().get(1)));
    }

    @Test
    public void replayedCompletedWriteStartsCollapsed() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.setLoadMode(true);
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call\",\"toolCallId\":\"call_r\""
                + ",\"name\":\"edit\",\"title\":\"edit\",\"kind\":\"edit\""
                + ",\"status\":\"completed\",\"locations\":[{\"path\":\"/work/old.kt\"}]"
                + ",\"rawInput\":{\"filePath\":\"/work/old.kt\""
                + ",\"oldString\":\"before\",\"newString\":\"after\\nlines\"}}"));
        assertTrue(reducer.getItems().isEmpty());
        TimelineReducer.Item replayed = reducer.getEarlierItems().get(0);
        assertEquals("/work/old.kt", replayed.path);
        assertEquals("after\nlines", replayed.writeContent);
        assertTrue("replayed completed writes start collapsed",
            WriteCollapse.collapsesByDefault(replayed));
        assertEquals("+2 lines \u00b7 /work/", WriteCollapse.summary(replayed).detail);
    }

    @Test
    public void diffContentCapturesPathAndNewTextWithoutTouchingBody() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"call_d\""
                + ",\"name\":\"edit\",\"title\":\"edit\",\"kind\":\"edit\""
                + ",\"status\":\"completed\""
                + ",\"content\":[{\"type\":\"diff\",\"path\":\"/work/a.txt\""
                + ",\"oldText\":\"old\",\"newText\":\"new1\\nnew2\"}]}"));
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertEquals("/work/a.txt", item.path);
        assertEquals("new1\nnew2", item.writeContent);
        assertEquals("diff text is not folded into body (expanded render unchanged)",
            "", item.body);
        // #34: both diff sides captured for the rendered diff view.
        assertEquals("old", item.diffOldText);
        assertEquals("new1\nnew2", item.diffNewText);
        assertTrue(item.hasDiff());
        assertTrue(WriteCollapse.collapsesByDefault(item));
        assertEquals("+2 lines \u00b7 /work/", WriteCollapse.summary(item).detail);
    }

    @Test
    public void diffFallsBackToRawInputOldNewString() throws Exception {
        // #34: edit tools whose updates carry rawInput old/newString
        // (before diff enrichment) still render a diff; the raw blobs
        // are suppressed from the mono detail in favor of it.
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call\",\"toolCallId\":\"call_e\""
                + ",\"name\":\"edit\",\"title\":\"edit\",\"kind\":\"edit\""
                + ",\"status\":\"in_progress\""
                + ",\"rawInput\":{\"filePath\":\"/work/b.txt\""
                + ",\"oldString\":\"before\\nlines\",\"newString\":\"after\"}}"));
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"call_e\""
                + ",\"status\":\"completed\"}"));
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertEquals("before\nlines", item.diffOldText);
        assertEquals("after", item.diffNewText);
        assertTrue(item.hasDiff());
        assertFalse("raw old/new blobs suppressed from detail",
                item.detail.contains("oldString"));
        assertFalse("raw old/new blobs suppressed from detail",
                item.detail.contains("newString"));
    }

    @Test
    public void pureDeletionDiffCapturesOldSideOnly() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"call_del\""
                + ",\"name\":\"edit\",\"title\":\"edit\",\"kind\":\"edit\""
                + ",\"status\":\"completed\""
                + ",\"content\":[{\"type\":\"diff\",\"path\":\"/work/c.txt\""
                + ",\"oldText\":\"gone\",\"newText\":\"\"}]}"));
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertEquals("gone", item.diffOldText);
        assertEquals("", item.diffNewText);
        assertTrue("deletion-only diff still renders", item.hasDiff());
    }

    // --- composer attachments (#22) ---

    private static Attachment stagedAttachment(String token, String name) {
        return new Attachment(token, name, AttachmentKind.TEXT, "text/plain",
                42, "/files/opencode/attachments/" + token + "/" + name);
    }

    @Test
    @Ignore("probe-#22")
    public void localEchoCarriesAttachmentsAndAdoptionKeepsThem()
            throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.appendLocalUser("look at this",
                java.util.Collections.singletonList(
                        stagedAttachment("tok1", "notes.md")));
        TimelineReducer.Item echo = reducer.getItems().get(0);
        assertEquals(1, echo.attachments.size());
        assertEquals("notes.md", echo.attachments.get(0).displayName);
        assertTrue(echo.attachments.get(0).hasLocalPath());

        reducer.apply(chunk("user_message_chunk", "msg_1", "look at this"));
        assertEquals("echo adopted, not duplicated",
                1, reducer.getItems().size());
        TimelineReducer.Item adopted = reducer.getItems().get(0);
        assertEquals("msg_1", adopted.id);
        assertEquals("staged set survives adoption",
                1, adopted.attachments.size());
        assertTrue(adopted.attachments.get(0).hasLocalPath());
    }

    @Test
    @Ignore("probe-#22")
    public void attachmentOnlyEchoAdoptedByEmptyTextChunk() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.appendLocalUser("",
                java.util.Collections.singletonList(
                        stagedAttachment("tok2", "only.txt")));
        reducer.apply(chunk("user_message_chunk", "msg_2", ""));
        assertEquals(1, reducer.getItems().size());
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertEquals("msg_2", item.id);
        assertEquals("", item.body);
        assertEquals(1, item.attachments.size());
    }

    @Test
    @Ignore("probe-#22")
    public void replayResourceLinkBecomesDisplayChips() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.setLoadMode(true);
        reducer.apply(params(
            "{\\\"sessionUpdate\\\":\\\"user_message_chunk\\\",\\\"messageId\\\":\\\"msg_3\\\""
                + ",\\\"content\\\":{\\\"type\\\":\\\"resource_link\\\""
                + ",\\\"uri\\\":\\\"file:///data/notes.md\\\",\\\"name\\\":\\\"notes.md\\\""
                + ",\\\"mimeType\\\":\\\"text/markdown\\\",\\\"size\\\":42}}"));
        reducer.setLoadMode(false);
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertEquals("", item.body);
        assertEquals(1, item.attachments.size());
        Attachment display = item.attachments.get(0);
        assertEquals("notes.md", display.displayName);
        assertEquals(AttachmentKind.TEXT, display.kind);
        assertEquals("text/markdown", display.mimeType);
        assertEquals(42, display.sizeBytes);
        assertEquals("display copies carry no local path",
                null, display.path);
        assertEquals("", display.token);
    }

    @Test
    @Ignore("probe-#22")
    public void replayLinksDoNotDuplicateOntoLiveEcho() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.appendLocalUser("", java.util.Collections.singletonList(
                stagedAttachment("tok4", "live.txt")));
        reducer.apply(params(
            "{\\\"sessionUpdate\\\":\\\"user_message_chunk\\\",\\\"messageId\\\":\\\"msg_4\\\""
                + ",\\\"content\\\":{\\\"type\\\":\\\"resource_link\\\""
                + ",\\\"uri\\\":\\\"file:///files/opencode/attachments/tok4/live.txt\\\""
                + ",\\\"name\\\":\\\"live.txt\\\",\\\"mimeType\\\":\\\"text/plain\\\""
                + ",\\\"size\\\":42}}"));
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertEquals("msg_4", item.id);
        assertEquals("echo's staged set stays authoritative",
                1, item.attachments.size());
        assertTrue(item.attachments.get(0).hasLocalPath());
    }

    @Test
    @Ignore("probe-#22")
    public void textAndLinkChunksShareOneReplayItem() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(chunk("user_message_chunk", "msg_5", "see attached"));
        reducer.apply(params(
            "{\\\"sessionUpdate\\\":\\\"user_message_chunk\\\",\\\"messageId\\\":\\\"msg_5\\\""
                + ",\\\"content\\\":{\\\"type\\\":\\\"resource_link\\\""
                + ",\\\"uri\\\":\\\"file:///data/a.txt\\\",\\\"name\\\":\\\"a.txt\\\""
                + ",\\\"mimeType\\\":\\\"text/plain\\\",\\\"size\\\":3}}"));
        assertEquals(1, reducer.getItems().size());
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertEquals("see attached", item.body);
        assertEquals(1, item.attachments.size());
    }

    /** Deterministic clock for streaming/duration assertions. */
    private static final class FakeClock implements TimelineReducer.Clock {
        long now;

        FakeClock(long start) { this.now = start; }

        @Override public long nowMs() { return now; }
    }

    @Test
    public void streamingCursorShownWhileInFlightAndRemovedOnFinish() throws Exception {
        TimelineReducer reducer = new TimelineReducer(new FakeClock(1000));
        reducer.onPromptStarted();
        reducer.apply(chunk("agent_message_chunk", "msg_1", "Hello "));
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertTrue(item.streaming);
        assertEquals("Hello  \u258d", reducer.displayBody(item));

        // Derived, never stored: repeated renders cannot duplicate it.
        assertEquals("Hello  \u258d", reducer.displayBody(item));
        assertEquals("Hello ", item.body);

        reducer.apply(chunk("agent_message_chunk", "msg_1", "world"));
        assertEquals("Hello world \u258d", reducer.displayBody(item));

        reducer.onPromptFinished(false);
        assertFalse(item.streaming);
        assertEquals("Hello world", reducer.displayBody(item));

        // A later chunk of another kind ends the previous stream.
        reducer.onPromptStarted();
        reducer.apply(chunk("agent_message_chunk", "msg_2", "next"));
        TimelineReducer.Item second = reducer.getItems().get(1);
        assertEquals("Hello world", reducer.displayBody(item));
        assertEquals("next \u258d", reducer.displayBody(second));
    }

    @Test
    public void thoughtDurationStartsFirstChunkEndsAtLastChunk() throws Exception {
        FakeClock clock = new FakeClock(1000);
        TimelineReducer reducer = new TimelineReducer(clock);
        reducer.onPromptStarted();
        reducer.apply(chunk("agent_thought_chunk", "msg_t", "think"));
        TimelineReducer.Item thought = reducer.getItems().get(0);
        assertEquals(1000, thought.startedMs);

        clock.now = 5000;
        reducer.apply(chunk("agent_thought_chunk", "msg_t", "ing"));
        assertEquals("thinking \u258d", reducer.displayBody(thought));
        assertEquals(4000, thought.durationMs(clock.now));

        // The following agent chunk freezes the thought at its last chunk.
        clock.now = 9000;
        reducer.apply(chunk("agent_message_chunk", "msg_a", "answer"));
        assertEquals(5000, thought.endedMs);
        assertEquals(4000, thought.durationMs(clock.now));
        assertEquals("4s", TimelineReducer.formatDuration(thought.durationMs(clock.now)));

        // Prompt finish also freezes an unresolved thought at last chunk.
        clock.now = 20000;
        reducer.apply(chunk("agent_thought_chunk", "msg_t2", "again"));
        TimelineReducer.Item late = reducer.getItems().get(2);
        clock.now = 23000;
        reducer.apply(chunk("agent_thought_chunk", "msg_t2", "!"));
        reducer.onPromptFinished(false);
        assertEquals(3000, late.durationMs(clock.now));
    }

    @Test
    public void runningToolElapsedTicksAndFreezesOnCompletion() throws Exception {
        FakeClock clock = new FakeClock(1000);
        TimelineReducer reducer = new TimelineReducer(clock);
        reducer.onPromptStarted();
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call\",\"toolCallId\":\"call_1\""
                + ",\"name\":\"shell\",\"title\":\"shell\",\"kind\":\"execute\""
                + ",\"status\":\"pending\"}"));
        TimelineReducer.Item tool = reducer.getItems().get(0);
        assertEquals(1000, tool.startedMs);

        clock.now = 4000;
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"call_1\""
                + ",\"status\":\"in_progress\"}"));
        assertEquals(3000, tool.durationMs(clock.now));

        clock.now = 5500;
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"call_1\""
                + ",\"status\":\"completed\"}"));
        assertEquals(4500, tool.durationMs(clock.now));
        clock.now = 60000;
        assertEquals("duration stays frozen after completion",
            4500, tool.durationMs(clock.now));
    }

    @Test
    public void stopRetainsPartialOutputAndEnablesContinue() throws Exception {
        TimelineReducer reducer = new TimelineReducer(new FakeClock(1000));
        assertFalse("no continue before any stop", reducer.canContinue());

        reducer.onPromptStarted();
        reducer.apply(chunk("agent_message_chunk", "msg_1", "partial ans"));
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertFalse("continue unavailable while in flight", reducer.canContinue());

        // Stop pressed: cursor clears immediately, partial retained.
        reducer.markCancelled();
        assertEquals("partial ans", reducer.displayBody(item));
        assertFalse("still winding down: no continue yet", reducer.canContinue());

        reducer.onPromptFinished(true);
        assertTrue(reducer.isStopped());
        assertTrue("continue offered after stopped finish", reducer.canContinue());
        assertEquals("partial ans", item.body);

        // Sending (Continue) re-arms the lifecycle and closes the gate.
        reducer.onPromptStarted();
        assertFalse(reducer.isStopped());
        assertFalse(reducer.canContinue());
        reducer.apply(chunk("agent_message_chunk", "msg_1", "wer"));
        assertEquals("partial answer \u258d", reducer.displayBody(item));
    }

    @Test
    public void normalFinishDoesNotEnableContinue() throws Exception {
        TimelineReducer reducer = new TimelineReducer(new FakeClock(1000));
        reducer.onPromptStarted();
        reducer.apply(chunk("agent_message_chunk", "msg_1", "done"));
        reducer.onPromptFinished(false);
        assertFalse(reducer.isStopped());
        assertFalse("continue is a stopped-only affordance", reducer.canContinue());
    }

    @Test
    public void cancelFreezesRunningToolDuration() throws Exception {
        FakeClock clock = new FakeClock(1000);
        TimelineReducer reducer = new TimelineReducer(clock);
        reducer.onPromptStarted();
        reducer.apply(params(
            "{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"call_1\""
                + ",\"status\":\"in_progress\",\"title\":\"working\"}"));
        TimelineReducer.Item tool = reducer.getItems().get(0);

        clock.now = 3000;
        reducer.markCancelled();
        assertEquals(2000, tool.durationMs(clock.now));
        clock.now = 30000;
        assertEquals("elapsed frozen at stop", 2000, tool.durationMs(clock.now));
    }

    @Test
    public void formatDurationCoversSecondsMinutesHours() {
        assertEquals("0s", TimelineReducer.formatDuration(0));
        assertEquals("4s", TimelineReducer.formatDuration(4000));
        assertEquals("59s", TimelineReducer.formatDuration(59999));
        assertEquals("1m 05s", TimelineReducer.formatDuration(65000));
        assertEquals("1h 01m 01s", TimelineReducer.formatDuration(3661000));
        assertEquals("0s", TimelineReducer.formatDuration(-5));
    }

    @Test
    public void resetClearsStreamingAndStopState() throws Exception {
        TimelineReducer reducer = new TimelineReducer(new FakeClock(1000));
        reducer.onPromptStarted();
        reducer.apply(chunk("agent_message_chunk", "msg_1", "x"));
        reducer.markCancelled();
        reducer.onPromptFinished(true);
        assertTrue(reducer.canContinue());

        reducer.reset();
        assertFalse(reducer.isPromptInFlight());
        assertFalse(reducer.isStopped());
        assertFalse(reducer.canContinue());
    }

    @Test
    public void replayItemsAreUntimedAndCursorFree() throws Exception {
        FakeClock clock = new FakeClock(1000);
        TimelineReducer reducer = new TimelineReducer(clock);
        reducer.setLoadMode(true);
        reducer.apply(chunk("agent_thought_chunk", "msg_t", "old thought"));
        clock.now = 9000;
        reducer.apply(chunk("agent_message_chunk", "msg_a", "old answer"));
        TimelineReducer.Item thought = reducer.getEarlierItems().get(0);
        assertFalse(thought.hasDuration());
        assertEquals("old thought", reducer.displayBody(thought));
        assertEquals("old answer",
            reducer.displayBody(reducer.getEarlierItems().get(1)));
    }

    @Test
    public void resetClearsItemsUsageAndCommands() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(chunk("agent_message_chunk", "msg_1", "hi"));
        reducer.apply(params("{\"sessionUpdate\":\"usage_update\",\"used\":10,\"size\":100}"));
        reducer.apply(params(
            "{\"sessionUpdate\":\"available_commands_update\",\"availableCommands\":["
                + "{\"name\":\"compact\"}]}"));
        reducer.reset();
        List<TimelineReducer.Item> items = reducer.getItems();
        assertTrue(items.isEmpty());
        assertEquals(0, reducer.getUsageUsed());
        assertEquals(0, reducer.getUsageSize());
        assertTrue(reducer.getAvailableCommands().isEmpty());
    }

    // --- Live task cards (#35 round 2: proven live-capture shapes) ---
    // Fixtures trimmed from spike/fixtures-bionic/
    // prompt_subagent_wait.json + prompt_auth_subagent.json.
    // Payloads are built with the JSONObject API (round 3): the
    // round-2 string literals contained an unescaped quote inside
    // the subagent prompt text, which made most of these tests
    // throw JSONException before reaching any assertion.

    /** Alternating key/value pairs into a JSONObject. */
    private static JSONObject obj(Object... keyValues) throws Exception {
        JSONObject object = new JSONObject();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            object.put((String) keyValues[i], keyValues[i + 1]);
        }
        return object;
    }

    private static JSONArray arr(Object... values) {
        JSONArray array = new JSONArray();
        for (Object value : values) array.put(value);
        return array;
    }

    /** Wraps an update object in ses_1 session/update params. */
    private static JSONObject wrap(JSONObject update) throws Exception {
        return obj("sessionId", "ses_1", "update", update);
    }

    private static JSONObject textContent(String text) throws Exception {
        return obj("type", "content", "content",
            obj("type", "text", "text", text));
    }

    /** Adds the forwarded-child _meta block to an update object. */
    private static void withChildMeta(JSONObject update, String title)
            throws Exception {
        update.put("_meta", obj("opencode/child-session",
            obj("id", "ses_child", "parentID", "ses_1", "depth", 1,
                "title", title)));
    }

    private static JSONObject subagentPending() throws Exception {
        return wrap(obj("sessionUpdate", "tool_call", "toolCallId", "call_sub",
            "name", "subagent", "title", "subagent", "kind", "think",
            "status", "pending", "locations", new JSONArray(),
            "rawInput", new JSONObject()));
    }

    private static JSONObject subagentInProgress() throws Exception {
        return wrap(obj("sessionUpdate", "tool_call_update",
            "toolCallId", "call_sub", "status", "in_progress",
            "kind", "think", "title", "subagent",
            "locations", new JSONArray(),
            "rawInput", obj(
                "description", "Count letter e in first 50 primes",
                "prompt", "Write out the first 50 prime numbers as words"
                    + " and count letter e",
                "agent", "general")));
    }

    /** Launch ack: completed + rawOutput.metadata.status=="running". */
    private static JSONObject subagentAck() throws Exception {
        return wrap(obj("sessionUpdate", "tool_call_update",
            "toolCallId", "call_sub", "status", "completed",
            "locations", new JSONArray(),
            "content", arr(textContent(
                "The subagent is working in the background "
                    + "(sessionID: ses_child). You will receive a <subagent> "
                    + "message when it goes idle.")),
            "rawOutput", obj("metadata", obj(
                "sessionID", "ses_child", "status", "running",
                "truncated", false))));
    }

    private static JSONObject childShellPending() throws Exception {
        JSONObject update = obj("sessionUpdate", "tool_call",
            "toolCallId", "ses_child:call_1", "name", "shell",
            "title", "Count letter e in first 50 primes: shell",
            "kind", "execute", "status", "pending",
            "locations", arr(obj("path", "/work")),
            "rawInput", obj("cwd", "/work"));
        withChildMeta(update, "Count letter e in first 50 primes");
        return wrap(update);
    }

    private static JSONObject childShellRunning() throws Exception {
        JSONObject update = obj("sessionUpdate", "tool_call_update",
            "toolCallId", "ses_child:call_1", "status", "in_progress",
            "kind", "execute",
            "title", "Count letter e in first 50 primes: python3 -c pass",
            "locations", arr(obj("path", "/work")),
            "rawInput", obj("command", "python3 -c pass", "cwd", "/work"));
        withChildMeta(update, "Count letter e in first 50 primes");
        return wrap(update);
    }

    private static JSONObject childChunk(String messageId, String text)
            throws Exception {
        JSONObject update = obj("sessionUpdate", "agent_message_chunk",
            "messageId", messageId,
            "content", obj("type", "text", "text", text));
        withChildMeta(update, "Count letter e in first 50 primes");
        return wrap(update);
    }

    @Test
    public void subagentLaunchAckStaysRunning() throws Exception {
        FakeClock clock = new FakeClock(1000);
        TimelineReducer reducer = new TimelineReducer(clock);
        reducer.onPromptStarted();
        reducer.apply(subagentPending());
        TimelineReducer.Item card = reducer.getItems().get(0);
        assertFalse("initial tool_call has empty rawInput: not classified yet",
            card.task);
        assertEquals(TimelineReducer.Status.PENDING, card.status);

        clock.now = 2000;
        reducer.apply(subagentInProgress());
        assertTrue("in_progress rawInput classifies the subagent card",
            card.task);
        assertTrue(TaskCard.isSubagent(card));
        assertEquals("Count letter e in first 50 primes", card.taskDescription);
        assertEquals(TimelineReducer.Status.RUNNING, card.status);
        assertEquals("label is the captured description",
            "Count letter e in first 50 primes",
            TaskCard.summary(card, clock.now).label);

        clock.now = 4000;
        reducer.apply(subagentAck());
        assertEquals(1, reducer.getItems().size());
        assertEquals("launch ack is not completion",
            TimelineReducer.Status.RUNNING, card.status);
        assertEquals("ack must not freeze the timer", 0, card.endedMs);
        assertEquals("ses_child", card.childSessionId);
        assertEquals(8000, card.durationMs(9000));
        assertTrue("still collapsed-by-default while running",
            TaskCard.collapsesByDefault(card));
    }

    @Test
    public void childToolAndChunkRouteIntoSubagentCard() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(subagentPending());
        reducer.apply(subagentInProgress());
        reducer.apply(subagentAck());
        TimelineReducer.Item card = reducer.getItems().get(0);

        reducer.apply(childShellPending());
        assertEquals("child tool must not become a parent item",
            1, reducer.getItems().size());
        assertTrue(card.childBody.contains("shell (pending)"));

        reducer.apply(childShellRunning());
        assertEquals(1, reducer.getItems().size());
        assertTrue(card.childBody.contains("python3 -c pass (in_progress)"));

        // Duplicate child update: the status line must not repeat.
        reducer.apply(childShellRunning());
        String body = card.childBody;
        assertEquals("duplicate child line deduped",
            body.indexOf("(in_progress)"), body.lastIndexOf("(in_progress)"));

        // Child agent chunk forwarded with the same _meta routes too.
        reducer.apply(childChunk("msg_child", "counting primes"));
        assertEquals(1, reducer.getItems().size());
        assertTrue("child chunk text routed into the card",
            card.childBody.contains("counting primes"));
        assertEquals("card itself stays running",
            TimelineReducer.Status.RUNNING, card.status);
    }

    @Test
    public void childRoutingFallsBackToMetaTitleMatch() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(subagentPending());
        reducer.apply(subagentInProgress());
        TimelineReducer.Item card = reducer.getItems().get(0);
        assertEquals("", card.childSessionId);

        // Child update arrives before any ack registered the child
        // id; _meta.title == the captured description is the link.
        reducer.apply(childShellPending());
        assertEquals(1, reducer.getItems().size());
        assertTrue(card.childBody.contains("shell (pending)"));

        // The fallback hit registered the id: a later child update
        // under an unrelated title still routes via the id map.
        JSONObject late = obj("sessionUpdate", "agent_message_chunk",
            "messageId", "msg_late",
            "content", obj("type", "text", "text", "late text"));
        withChildMeta(late, "Unrelated title");
        reducer.apply(wrap(late));
        assertEquals(1, reducer.getItems().size());
        assertTrue(card.childBody.contains("late text"));
    }

    @Test
    public void unresolvableChildUpdateIsDroppedNeverLeaked() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(childShellPending());
        assertTrue("no matching card: child tool creates no parent item",
            reducer.getItems().isEmpty());
        reducer.apply(childChunk("msg_child", "orphan"));
        assertTrue("orphan child chunk creates no parent item",
            reducer.getItems().isEmpty());
    }

    @Test
    public void backgroundShellAckStaysRunningThenTerminalCompletes()
            throws Exception {
        FakeClock clock = new FakeClock(1000);
        TimelineReducer reducer = new TimelineReducer(clock);
        reducer.apply(wrap(obj("sessionUpdate", "tool_call",
            "toolCallId", "call_bg", "name", "shell", "title", "shell",
            "kind", "execute", "status", "pending",
            "rawInput", obj("cwd", "/work"))));
        TimelineReducer.Item shell = reducer.getItems().get(0);
        assertFalse("no background flag yet", shell.task);

        clock.now = 2000;
        reducer.apply(wrap(obj("sessionUpdate", "tool_call_update",
            "toolCallId", "call_bg", "status", "in_progress",
            "kind", "execute", "title", "sleep 15 && echo done-bg-marker",
            "rawInput", obj("background", true,
                "command", "sleep 15 && echo done-bg-marker",
                "cwd", "/work"))));
        assertTrue(shell.task);
        assertTrue(shell.background);
        assertTrue(TaskCard.isBackgroundShell(shell));

        clock.now = 4000;
        reducer.apply(wrap(obj("sessionUpdate", "tool_call_update",
            "toolCallId", "call_bg", "status", "completed",
            "content", arr(textContent(
                "Command moved to the background (shell ID: sh_1).")),
            "rawOutput", obj("metadata", obj(
                "status", "running", "truncated", false,
                "shellID", "sh_1", "pid", 20135)))));
        assertEquals("backgrounding ack is not completion",
            TimelineReducer.Status.RUNNING, shell.status);
        assertEquals("ack must not freeze the timer", 0, shell.endedMs);
        assertTrue("background latch persists across rawInput-less ack",
            shell.background && TaskCard.isBackgroundShell(shell));

        clock.now = 20000;
        reducer.apply(wrap(obj("sessionUpdate", "tool_call_update",
            "toolCallId", "call_bg", "status", "completed",
            "content", arr(textContent("done-bg-marker")))));
        assertEquals(TimelineReducer.Status.DONE, shell.status);
        assertEquals(19000, shell.durationMs(clock.now));
        assertEquals(1, reducer.getItems().size());
    }

    @Test
    public void plainShellWithoutBackgroundStaysFoldBehaviour()
            throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(wrap(obj("sessionUpdate", "tool_call",
            "toolCallId", "call_1", "name", "shell", "title", "echo hi",
            "kind", "execute", "status", "in_progress",
            "rawInput", obj("command", "echo hi", "cwd", "/work"))));
        assertFalse(reducer.getItems().get(0).task);
    }

    @Test
    public void duplicateLaunchAcksStayRunningSingleCard() throws Exception {
        FakeClock clock = new FakeClock(1000);
        TimelineReducer reducer = new TimelineReducer(clock);
        reducer.apply(subagentPending());
        reducer.apply(subagentInProgress());
        clock.now = 3000;
        reducer.apply(subagentAck());
        // Fixture replay sends the in_progress + ack again.
        clock.now = 5000;
        reducer.apply(subagentInProgress());
        reducer.apply(subagentAck());
        TimelineReducer.Item card = reducer.getItems().get(0);
        assertEquals(1, reducer.getItems().size());
        assertEquals(TimelineReducer.Status.RUNNING, card.status);
        assertEquals(0, card.endedMs);
        assertEquals(7000, card.durationMs(8000));
    }

    @Test
    public void subagentCompletionMessageMarksCardDoneBestEffort()
            throws Exception {
        FakeClock clock = new FakeClock(1000);
        TimelineReducer reducer = new TimelineReducer(clock);
        reducer.apply(subagentPending());
        reducer.apply(subagentInProgress());
        reducer.apply(subagentAck());
        TimelineReducer.Item card = reducer.getItems().get(0);

        clock.now = 9000;
        reducer.apply(wrap(obj("sessionUpdate", "agent_message_chunk",
            "messageId", "msg_sub",
            "content", obj("type", "text", "text",
                "<subagent sessionID=ses_child>idle: the count is 153"
                    + "</subagent>"))));
        assertEquals("completion chunk routed into the card, no parent item",
            1, reducer.getItems().size());
        assertEquals(TimelineReducer.Status.DONE, card.status);
        assertEquals(9000, card.endedMs);
        assertTrue(card.childBody.contains("the count is 153"));

        // Later chunks of the same message keep routing to the card.
        reducer.apply(wrap(obj("sessionUpdate", "agent_message_chunk",
            "messageId", "msg_sub",
            "content", obj("type", "text", "text", " (verified)"))));
        assertEquals(1, reducer.getItems().size());
        assertTrue(card.childBody.contains("(verified)"));
    }

    @Test
    public void subagentCompletionChunkStripsWrapperAndRoutesTrailing()
            throws Exception {
        FakeClock clock = new FakeClock(1000);
        TimelineReducer reducer = new TimelineReducer(clock);
        reducer.apply(subagentPending());
        reducer.apply(subagentInProgress());
        reducer.apply(subagentAck());
        TimelineReducer.Item card = reducer.getItems().get(0);

        clock.now = 9000;
        // Exact captured delivery chunk
        // (spike/fixtures-bionic/prompt_subagent_done.json).
        reducer.apply(wrap(obj("sessionUpdate", "agent_message_chunk",
            "messageId", "msg_done",
            "content", obj("type", "text", "text",
                "<subagent id=\"ses_child\">\n"
                + "The subagent has gone idle.\n\n"
                + "Session output:\nPONG\n</subagent>\nDONE"))));
        assertEquals("card plus one parent continuation item",
                2, reducer.getItems().size());
        assertEquals(TimelineReducer.Status.DONE, card.status);
        assertEquals("clean session output, no tags or marker",
                "PONG", card.childBody);
        TimelineReducer.Item parent = reducer.getItems().get(1);
        assertEquals(TimelineReducer.Kind.AGENT, parent.kind);
        assertEquals("DONE", parent.body);

        // A plain later chunk of the SAME messageId keeps routing into
        // the card (no extra parent item, no duplication).
        reducer.apply(wrap(obj("sessionUpdate", "agent_message_chunk",
            "messageId", "msg_done",
            "content", obj("type", "text", "text", " (verified)"))));
        assertEquals(2, reducer.getItems().size());
        assertEquals("PONG (verified)", card.childBody);
        assertEquals("DONE", parent.body);
    }

    @Test
    public void subagentTagWithoutKnownSessionStaysParentChunk()
            throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(wrap(obj("sessionUpdate", "agent_message_chunk",
            "messageId", "msg_q",
            "content", obj("type", "text", "text",
                "quoting <subagent> syntax here"))));
        assertEquals(1, reducer.getItems().size());
        assertEquals(TimelineReducer.Kind.AGENT, reducer.getItems().get(0).kind);
    }

    @Test
    public void taskFailureStaysFailedAndExpanded() throws Exception {
        FakeClock clock = new FakeClock(1000);
        TimelineReducer reducer = new TimelineReducer(clock);
        reducer.apply(subagentPending());
        reducer.apply(subagentInProgress());
        TimelineReducer.Item card = reducer.getItems().get(0);
        assertTrue(card.task);

        clock.now = 3000;
        reducer.apply(wrap(obj("sessionUpdate", "tool_call_update",
            "toolCallId", "call_sub", "status", "failed",
            "content", arr(textContent("boom")))));
        assertEquals(TimelineReducer.Status.FAILED, card.status);
        assertFalse("failed tasks never auto-collapse",
            TaskCard.collapsesByDefault(card));
        assertTrue("failed tasks stay expanded and loud",
            TaskCard.isExpanded(card, false));
        assertEquals("boom", card.body);
    }

    @Test
    public void outOfOrderUpdatesAfterTrueCompletionDoNotResurrect()
            throws Exception {
        FakeClock clock = new FakeClock(1000);
        TimelineReducer reducer = new TimelineReducer(clock);
        reducer.apply(subagentPending());
        reducer.apply(subagentInProgress());
        reducer.apply(subagentAck());

        clock.now = 10000;
        reducer.apply(wrap(obj("sessionUpdate", "tool_call_update",
            "toolCallId", "call_sub", "status", "completed")));
        TimelineReducer.Item card = reducer.getItems().get(0);
        assertEquals(TimelineReducer.Status.DONE, card.status);
        assertEquals(10000, card.endedMs);

        // Late in_progress, and even a late running-ack shape, must
        // not resurrect a truly completed card.
        clock.now = 15000;
        reducer.apply(subagentInProgress());
        reducer.apply(subagentAck());
        assertEquals(TimelineReducer.Status.DONE, card.status);
        assertEquals(10000, card.endedMs);
        assertEquals(1, reducer.getItems().size());
    }

    @Test
    public void firstTerminalOutcomeWinsOverLaterFlip() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(wrap(obj("sessionUpdate", "tool_call",
            "toolCallId", "call_1", "name", "shell", "title", "echo hi",
            "kind", "execute", "status", "failed")));
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertEquals(TimelineReducer.Status.FAILED, item.status);

        reducer.apply(wrap(obj("sessionUpdate", "tool_call_update",
            "toolCallId", "call_1", "status", "completed")));
        assertEquals("a late completed must not flip a failed tool",
            TimelineReducer.Status.FAILED, item.status);
    }

    @Test
    public void terminalStickinessAppliesToPlainToolsToo() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(wrap(obj("sessionUpdate", "tool_call",
            "toolCallId", "call_1", "name", "shell", "title", "echo hi",
            "kind", "execute", "status", "completed")));
        reducer.apply(wrap(obj("sessionUpdate", "tool_call_update",
            "toolCallId", "call_1", "status", "in_progress")));
        assertEquals(TimelineReducer.Status.DONE, reducer.getItems().get(0).status);
    }

    @Test
    public void concurrentTasksAreIndependentCards() throws Exception {
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(subagentPending());
        reducer.apply(subagentInProgress());
        reducer.apply(wrap(obj("sessionUpdate", "tool_call",
            "toolCallId", "call_bg", "name", "shell", "title", "shell",
            "kind", "execute", "status", "pending",
            "rawInput", obj("cwd", "/work"))));
        reducer.apply(wrap(obj("sessionUpdate", "tool_call_update",
            "toolCallId", "call_bg", "status", "in_progress",
            "kind", "execute", "title", "sleep 5",
            "rawInput", obj("background", true, "command", "sleep 5",
                "cwd", "/work"))));
        reducer.apply(subagentAck());
        reducer.apply(childShellRunning());

        assertEquals(2, reducer.getItems().size());
        TimelineReducer.Item subagent = reducer.getItems().get(0);
        TimelineReducer.Item shell = reducer.getItems().get(1);
        assertTrue(subagent.task && TaskCard.isSubagent(subagent));
        assertTrue(shell.task && TaskCard.isBackgroundShell(shell));
        assertTrue("child output lands only in its own card",
            subagent.childBody.contains("python3 -c pass"));
        assertEquals("", shell.childBody);
        assertEquals(TimelineReducer.Status.RUNNING, subagent.status);
        assertEquals(TimelineReducer.Status.RUNNING, shell.status);
    }

    @Test
    public void ackOnlyFirstSeenUpdateDoesNotClassify() throws Exception {
        // Fail-safe: a first-seen ack (no name/title/rawInput) has no
        // classification signal; it stays a plain completed tool and
        // registers no child routing.
        TimelineReducer reducer = new TimelineReducer();
        reducer.apply(wrap(obj("sessionUpdate", "tool_call_update",
            "toolCallId", "call_x", "status", "completed",
            "content", arr(textContent("The subagent is working")),
            "rawOutput", obj("metadata", obj(
                "sessionID", "ses_child", "status", "running")))));
        TimelineReducer.Item item = reducer.getItems().get(0);
        assertFalse(item.task);
        assertEquals(TimelineReducer.Status.DONE, item.status);
        reducer.apply(childShellPending());
        assertEquals("unregistered child output dropped, not leaked",
            1, reducer.getItems().size());
    }

    // --- Prompt error items (#error-display) ---

    @Test
    public void promptErrorAppendsSingleFailedErrorItemAfterUserItem() {
        TimelineReducer reducer = new TimelineReducer(new FakeClock(1000));
        reducer.appendLocalUser("hello");
        reducer.appendPromptError(PromptError.Kind.RATE_LIMITED, "too busy", "raw-429", "hello");
        List<TimelineReducer.Item> items = reducer.getItems();
        assertEquals(2, items.size());
        TimelineReducer.Item err = items.get(1);
        assertEquals(TimelineReducer.Kind.ERROR, err.kind);
        assertEquals(TimelineReducer.Status.FAILED, err.status);
        assertEquals("too busy", err.body);
        assertEquals("raw-429", err.detail);
        assertEquals(PromptError.Kind.RATE_LIMITED, err.errorKind);
        assertEquals("hello", err.retryText);
        assertTrue(err.id.startsWith("prompt-error-"));
    }

    @Test
    public void promptErrorIdsStayUniqueAcrossAppendsAndReset() {
        TimelineReducer reducer = new TimelineReducer(new FakeClock(1000));
        reducer.appendPromptError(PromptError.Kind.GENERIC, "a", "a", "");
        String firstId = reducer.getItems().get(0).id;
        reducer.appendPromptError(PromptError.Kind.GENERIC, "b", "b", "");
        String secondId = reducer.getItems().get(1).id;
        assertNotEquals(firstId, secondId);
        reducer.reset();
        assertTrue(reducer.getItems().isEmpty());
        reducer.appendPromptError(PromptError.Kind.GENERIC, "c", "c", "");
        assertNotEquals(secondId, reducer.getItems().get(0).id);
    }

    @Test
    public void cancelledPromptFinishAddsNoErrorItem() {
        TimelineReducer reducer = new TimelineReducer(new FakeClock(1000));
        reducer.appendLocalUser("hi");
        reducer.onPromptFinished(true);
        assertEquals(1, reducer.getItems().size());
        assertEquals(TimelineReducer.Kind.USER, reducer.getItems().get(0).kind);
    }

    @Test
    public void promptErrorNullsAreSafe() {
        TimelineReducer reducer = new TimelineReducer(new FakeClock(1000));
        reducer.appendPromptError(null, null, null, null);
        TimelineReducer.Item err = reducer.getItems().get(0);
        assertEquals("", err.body);
        assertEquals("", err.detail);
        assertEquals("", err.retryText);
        assertEquals(TimelineReducer.Kind.ERROR, err.kind);
    }
}
