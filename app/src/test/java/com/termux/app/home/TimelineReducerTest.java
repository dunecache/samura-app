package com.termux.app.home;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
}
