package com.termux.app.backend;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class AgentAttentionTest {

    @Test public void permissionWhileAwayNeedsYou() {
        AgentAttention.Decision d = AgentAttention.decide(
                AgentAttention.Event.PERMISSION, "bash", "Session", null, false);
        assertEquals(AgentAttention.Kind.NEEDS_YOU, d.kind);
        assertEquals("Needs you", d.heading);
        assertEquals("Allow bash?", d.body);
    }

    @Test public void permissionWhileWatchingIsSilent() {
        AgentAttention.Decision d = AgentAttention.decide(
                AgentAttention.Event.PERMISSION, "bash", "Session", null, true);
        assertEquals(AgentAttention.Kind.NONE, d.kind);
    }

    @Test public void finishedWhileAwayDoneWithSessionTitle() {
        AgentAttention.Decision d = AgentAttention.decide(
                AgentAttention.Event.FINISHED, null, "Fix tests", null, false);
        assertEquals(AgentAttention.Kind.DONE, d.kind);
        assertEquals("Done", d.heading);
        assertEquals("Fix tests finished", d.body);
    }

    @Test public void finishedWhileWatchingIsSilent() {
        AgentAttention.Decision d = AgentAttention.decide(
                AgentAttention.Event.FINISHED, null, "Fix tests", null, true);
        assertEquals(AgentAttention.Kind.NONE, d.kind);
    }

    @Test public void failedWhileAwayShowsErrorBody() {
        AgentAttention.Decision d = AgentAttention.decide(
                AgentAttention.Event.FAILED, null, "Fix tests", "quota exceeded", false);
        assertEquals(AgentAttention.Kind.DONE, d.kind);
        assertEquals("Finished with an error", d.heading);
        assertEquals("quota exceeded", d.body);
    }

    @Test public void failedWhileWatchingIsSilent() {
        AgentAttention.Decision d = AgentAttention.decide(
                AgentAttention.Event.FAILED, null, "Fix tests", "quota exceeded", true);
        assertEquals(AgentAttention.Kind.NONE, d.kind);
    }

    @Test public void cancelledNeverPops() {
        assertEquals(AgentAttention.Kind.NONE, AgentAttention.decide(
                AgentAttention.Event.CANCELLED, "bash", "S", "err", false).kind);
        assertEquals(AgentAttention.Kind.NONE, AgentAttention.decide(
                AgentAttention.Event.CANCELLED, "bash", "S", "err", true).kind);
    }

    @Test public void fallbacksForToolSessionAndError() {
        AgentAttention.Decision perm = AgentAttention.decide(
                AgentAttention.Event.PERMISSION, "  ", null, null, false);
        assertEquals("Allow tool?", perm.body);

        AgentAttention.Decision done = AgentAttention.decide(
                AgentAttention.Event.FINISHED, null, null, null, false);
        assertEquals("Session finished", done.body);

        AgentAttention.Decision failed = AgentAttention.decide(
                AgentAttention.Event.FAILED, null, null, "  ", false);
        assertEquals("Finished with an error", failed.heading);
        assertEquals("Finished with an error", failed.body);
    }

    @Test public void classifyPromptOutcome() {
        assertEquals(AgentAttention.Event.CANCELLED,
                AgentAttention.classifyPromptOutcome(true,
                        BackendListener.PromptOutcome.SUCCESS));
        assertEquals(AgentAttention.Event.CANCELLED,
                AgentAttention.classifyPromptOutcome(true,
                        BackendListener.PromptOutcome.FAILED));
        assertEquals(AgentAttention.Event.CANCELLED,
                AgentAttention.classifyPromptOutcome(true,
                        BackendListener.PromptOutcome.CANCELLED));
        assertEquals(AgentAttention.Event.FINISHED,
                AgentAttention.classifyPromptOutcome(false,
                        BackendListener.PromptOutcome.SUCCESS));
        assertEquals(AgentAttention.Event.FAILED,
                AgentAttention.classifyPromptOutcome(false,
                        BackendListener.PromptOutcome.CANCELLED));
        assertEquals(AgentAttention.Event.FAILED,
                AgentAttention.classifyPromptOutcome(false,
                        BackendListener.PromptOutcome.FAILED));
        assertEquals(AgentAttention.Event.FAILED,
                AgentAttention.classifyPromptOutcome(false, null));
    }

    @Test public void toolTitleExtractionPrefersTitleThenName() throws Exception {
        JSONObject raw = new JSONObject();
        JSONObject params = new JSONObject();
        JSONObject toolCall = new JSONObject();
        toolCall.put("title", "Run bash");
        toolCall.put("name", "bash");
        params.put("toolCall", toolCall);
        raw.put("params", params);
        assertEquals("Run bash", AgentAttention.toolTitleFromRaw(raw));

        toolCall.remove("title");
        assertEquals("bash", AgentAttention.toolTitleFromRaw(raw));
        toolCall.put("title", JSONObject.NULL);
        assertEquals("bash", AgentAttention.toolTitleFromRaw(raw));
        toolCall.put("name", JSONObject.NULL);
        assertEquals("tool", AgentAttention.toolTitleFromRaw(raw));
        toolCall.remove("name");
        assertEquals("tool", AgentAttention.toolTitleFromRaw(raw));
        assertEquals("tool", AgentAttention.toolTitleFromRaw(new JSONObject()));
        assertEquals("tool", AgentAttention.toolTitleFromRaw(null));
    }

    @Test public void onPauseReEvaluationPostsPerSessionLatestRequest() {
        List<AgentStatus.PendingPermission> snapshots = new ArrayList<>();
        snapshots.add(new AgentStatus.PendingPermission("r1", "s1", "bash"));
        snapshots.add(new AgentStatus.PendingPermission("r2", "s1", "edit"));
        snapshots.add(new AgentStatus.PendingPermission("r3", "s2", "write"));

        List<AgentAttention.PendingNotice> away =
                AgentAttention.pendingNotices(snapshots, true);
        assertEquals(2, away.size());
        assertEquals("s1", away.get(0).sessionId);
        assertEquals("r2", away.get(0).requestId);
        assertEquals("Allow edit?", away.get(0).decision.body);
        assertEquals("s2", away.get(1).sessionId);
        assertEquals("r3", away.get(1).requestId);
        assertEquals("Allow write?", away.get(1).decision.body);
        for (AgentAttention.PendingNotice notice : away) {
            assertEquals(AgentAttention.Kind.NEEDS_YOU, notice.decision.kind);
        }
    }

    @Test public void onPauseReEvaluationIsSilentWhileWatchingAndSkipsEmptySessions() {
        List<AgentStatus.PendingPermission> snapshots = new ArrayList<>();
        snapshots.add(new AgentStatus.PendingPermission("r1", "s1", "bash"));
        assertTrue(AgentAttention.pendingNotices(snapshots, false).isEmpty());
        assertTrue(AgentAttention.pendingNotices(null, true).isEmpty());

        snapshots.add(new AgentStatus.PendingPermission("r2", "", "bash"));
        List<AgentAttention.PendingNotice> away =
                AgentAttention.pendingNotices(snapshots, true);
        assertEquals(1, away.size());
        assertEquals("s1", away.get(0).sessionId);
    }

    @Test public void questionWhileAwayNeedsYou() {
        AgentAttention.Decision d = AgentAttention.decide(
                AgentAttention.Event.QUESTION, "Color", "Session", null, false);
        assertEquals(AgentAttention.Kind.NEEDS_YOU, d.kind);
        assertEquals("Needs you", d.heading);
        assertEquals("Answer question", d.body);

        AgentAttention.Decision watching = AgentAttention.decide(
                AgentAttention.Event.QUESTION, "Color", "Session", null, true);
        assertEquals(AgentAttention.Kind.NONE, watching.kind);
    }

    @Test public void combinedPendingNoticesKeepLatestPerSession() {
        List<AgentStatus.PendingPermission> permissions = new ArrayList<>();
        permissions.add(new AgentStatus.PendingPermission("r1", "s1", "bash"));
        permissions.add(new AgentStatus.PendingPermission("r2", "s2", "write"));
        List<AgentStatus.PendingElicitation> questions = new ArrayList<>();
        questions.add(new AgentStatus.PendingElicitation("q1", "s1", "Color"));
        questions.add(new AgentStatus.PendingElicitation("q2", "s3", "Size"));

        List<AgentAttention.PendingNotice> away =
                AgentAttention.pendingNotices(permissions, questions, true);
        assertEquals(3, away.size());
        assertEquals("s2", away.get(0).sessionId);
        assertEquals("r2", away.get(0).requestId);
        assertEquals("Allow write?", away.get(0).decision.body);
        assertEquals("s1", away.get(1).sessionId);
        assertEquals("q1", away.get(1).requestId);
        assertEquals("Answer question", away.get(1).decision.body);
        assertEquals("s3", away.get(2).sessionId);
        assertEquals("q2", away.get(2).requestId);
        assertEquals("Answer question", away.get(2).decision.body);

        assertTrue(AgentAttention.pendingNotices(permissions, questions, false).isEmpty());
        assertEquals(2, AgentAttention.pendingNotices(null, questions, true).size());
    }
}
