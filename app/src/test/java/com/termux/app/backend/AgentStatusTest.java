package com.termux.app.backend;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class AgentStatusTest {

    @Test public void startingToReady() {
        AgentStatus status = new AgentStatus();
        assertEquals(AgentStatus.State.STARTING, status.snapshot().state);
        assertEquals("Starting", status.snapshot().text);
        status.provisioning(ProvisioningState.Phase.READY);
        assertEquals(AgentStatus.State.READY, status.snapshot().state);
        assertEquals("Ready", status.snapshot().text);
    }

    @Test public void provisioningFailureShowsSetupFailed() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.FAILED);
        assertEquals(AgentStatus.State.SETUP_FAILED, status.snapshot().state);
        assertEquals("Setup failed", status.snapshot().text);
    }

    @Test public void promptStartIsRunning() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("ses_1");
        AgentStatus.Snapshot snap = status.snapshot();
        assertEquals(AgentStatus.State.RUNNING, snap.state);
        assertEquals("Agent running", snap.text);
        assertEquals("ses_1", snap.sessionId);
        assertTrue(status.runningSessionIds().contains("ses_1"));
    }

    @Test public void permissionRequestIsWaitingWithToolTitle() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("ses_1");
        status.permissionRequested("ses_1", "req_1", "bash");
        AgentStatus.Snapshot snap = status.snapshot();
        assertEquals(AgentStatus.State.WAITING, snap.state);
        assertEquals("Waiting for you \u2014 Allow bash?", snap.text);
        assertEquals("ses_1", snap.sessionId);
        assertEquals("ses_1", status.sessionForPermission("req_1"));
        assertEquals(null, status.sessionForPermission("nope"));
    }

    @Test public void multiplePermissionsUseCount() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("ses_1");
        status.permissionRequested("ses_1", "req_1", "bash");
        status.permissionRequested("ses_1", "req_2", "edit");
        AgentStatus.Snapshot snap = status.snapshot();
        assertEquals(AgentStatus.State.WAITING, snap.state);
        assertEquals("Waiting for you \u2014 2 permissions", snap.text);
    }

    @Test public void answerLastPermissionTurnResumes() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("ses_1");
        status.permissionRequested("ses_1", "req_1", "bash");
        status.permissionAnswered("ses_1", "req_1");
        assertEquals(AgentStatus.State.RUNNING, status.snapshot().state);
        assertEquals("Agent running", status.snapshot().text);
    }

    @Test public void answerLastPermissionTurnEndsDone() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("ses_1");
        status.permissionRequested("ses_1", "req_1", "bash");
        status.permissionAnswered("ses_1", "req_1");
        status.promptFinished("ses_1", false, "Fix tests", null);
        AgentStatus.Snapshot snap = status.snapshot();
        assertEquals(AgentStatus.State.DONE, snap.state);
        assertEquals("Done \u2014 Fix tests", snap.text);
        assertEquals("ses_1", snap.sessionId);
    }

    @Test public void finishShowsDoneAndFailureShowsError() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("ses_1");
        status.promptFinished("ses_1", false, "Fix tests", null);
        assertEquals(AgentStatus.State.DONE, status.snapshot().state);

        AgentStatus failed = new AgentStatus();
        failed.provisioning(ProvisioningState.Phase.READY);
        failed.promptStarted("ses_1");
        failed.promptFinished("ses_1", true, "Fix tests", "rate limited");
        assertEquals(AgentStatus.State.ERROR, failed.snapshot().state);
        assertEquals("rate limited", failed.snapshot().text);

        AgentStatus failedFallback = new AgentStatus();
        failedFallback.provisioning(ProvisioningState.Phase.READY);
        failedFallback.promptStarted("ses_1");
        failedFallback.promptFinished("ses_1", true, null, " ");
        assertEquals(AgentStatus.State.ERROR, failedFallback.snapshot().state);
        assertEquals("Finished with an error", failedFallback.snapshot().text);
    }

    @Test public void precedenceWaitingBeatsRunningBeatsSetupFailedBeatsDoneBeatsReady() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.FAILED);
        status.promptStarted("a");
        status.promptStarted("b");
        status.permissionRequested("a", "req_1", "bash");
        assertEquals(AgentStatus.State.WAITING, status.snapshot().state);

        status.permissionAnswered("a", "req_1");
        assertEquals(AgentStatus.State.RUNNING, status.snapshot().state);

        status.promptFinished("a", true, "A", "boom");
        status.promptFinished("b", true, "B", "boom");
        assertEquals(AgentStatus.State.SETUP_FAILED, status.snapshot().state);

        status.provisioning(ProvisioningState.Phase.READY);
        assertEquals(AgentStatus.State.ERROR, status.snapshot().state);

        status.acknowledged();
        assertEquals(AgentStatus.State.READY, status.snapshot().state);
    }

    @Test public void multipleSessionsOneWaitingOneRunningShowsWaiting() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("a");
        status.promptStarted("b");
        status.permissionRequested("a", "req_1", "bash");
        assertEquals(AgentStatus.State.WAITING, status.snapshot().state);
        status.permissionAnswered("a", "req_1");
        assertEquals(AgentStatus.State.RUNNING, status.snapshot().state);
    }

    @Test public void donePersistsWhileWatchingUntilAcknowledged() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("a");
        status.promptFinished("a", false, "Session A", null);
        assertEquals(AgentStatus.State.DONE, status.snapshot().state);
        assertEquals(AgentStatus.State.DONE, status.snapshot().state);
        status.acknowledged();
        assertEquals(AgentStatus.State.READY, status.snapshot().state);
    }

    @Test public void textFallbacksForToolAndSession() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("a");
        status.permissionRequested("a", "req_1", "  ");
        assertEquals("Waiting for you \u2014 Allow tool?", status.snapshot().text);

        AgentStatus done = new AgentStatus();
        done.provisioning(ProvisioningState.Phase.READY);
        done.promptStarted("a");
        done.promptFinished("a", false, null, null);
        assertEquals("Done \u2014 Session", done.snapshot().text);
    }

    @Test public void parseSnapshotsReadsRequestSessionAndToolCall() throws Exception {
        List<JSONObject> raw = new ArrayList<>();
        JSONObject first = new JSONObject();
        first.put("requestId", "req_1");
        first.put("sessionId", "ses_1");
        JSONObject toolCall = new JSONObject();
        toolCall.put("title", "Run bash");
        first.put("toolCall", toolCall);
        raw.add(first);

        JSONObject second = new JSONObject();
        second.put("requestId", "");
        raw.add(second);

        JSONObject third = new JSONObject();
        third.put("requestId", "req_2");
        third.put("sessionId", "ses_2");
        JSONObject nameOnly = new JSONObject();
        nameOnly.put("name", "edit");
        third.put("toolCall", nameOnly);
        raw.add(third);

        List<AgentStatus.PendingPermission> parsed =
                AgentStatus.parseSnapshots(raw);
        assertEquals(2, parsed.size());
        assertEquals("req_1", parsed.get(0).requestId);
        assertEquals("ses_1", parsed.get(0).sessionId);
        assertEquals("Run bash", parsed.get(0).toolTitle);
        assertEquals("req_2", parsed.get(1).requestId);
        assertEquals("edit", parsed.get(1).toolTitle);

        AgentStatus status = new AgentStatus();
        status.reconcilePermissions(parsed);
        assertTrue(status.snapshot().state == AgentStatus.State.WAITING);
        assertEquals("Waiting for you \u2014 2 permissions", status.snapshot().text);
        assertTrue(AgentStatus.parseSnapshots(Arrays.asList((JSONObject) null)).isEmpty());
    }

    @Test public void elicitationRequestIsWaitingQuestion() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("ses_1");
        status.elicitationRequested("ses_1", "q_1", "Questions");
        AgentStatus.Snapshot snap = status.snapshot();
        assertEquals(AgentStatus.State.WAITING, snap.state);
        assertEquals("Waiting for you \u2014 Answer question", snap.text);
        assertEquals("ses_1", snap.sessionId);
        assertEquals("ses_1", status.sessionForElicitation("q_1"));
        assertEquals(null, status.sessionForElicitation("nope"));
        status.elicitationAnswered("ses_1", "q_1");
        assertEquals(AgentStatus.State.RUNNING, status.snapshot().state);
    }

    @Test public void multipleQuestionsUseCount() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("ses_1");
        status.elicitationRequested("ses_1", "q_1", "Color");
        status.elicitationRequested("ses_1", "q_2", "Size");
        AgentStatus.Snapshot snap = status.snapshot();
        assertEquals(AgentStatus.State.WAITING, snap.state);
        assertEquals("Waiting for you \u2014 2 questions", snap.text);
        assertEquals("ses_1", snap.sessionId);
    }

    @Test public void mixedPermissionsAndQuestionsUseCombinedCount() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("ses_1");
        status.permissionRequested("ses_1", "req_1", "bash");
        status.elicitationRequested("ses_1", "q_1", "Color");
        assertEquals("Waiting for you \u2014 2 requests", status.snapshot().text);
        status.permissionAnswered("ses_1", "req_1");
        assertEquals("Waiting for you \u2014 Answer question", status.snapshot().text);
        status.elicitationAnswered("ses_1", "q_1");
        assertEquals(AgentStatus.State.RUNNING, status.snapshot().state);
    }

    @Test public void promptFinishAndCancelClearPendingQuestions() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("ses_1");
        status.elicitationRequested("ses_1", "q_1", "Color");
        status.promptFinished("ses_1", false, "Fix tests", null);
        assertEquals(AgentStatus.State.DONE, status.snapshot().state);

        AgentStatus cancelled = new AgentStatus();
        cancelled.provisioning(ProvisioningState.Phase.READY);
        cancelled.promptStarted("ses_2");
        cancelled.elicitationRequested("ses_2", "q_2", "Color");
        cancelled.promptCancelled("ses_2");
        assertEquals(AgentStatus.State.READY, cancelled.snapshot().state);
        assertEquals(null, cancelled.sessionForElicitation("q_2"));
    }

    @Test public void isInFlightTracksStartedAndFinished() {
        AgentStatus status = new AgentStatus();
        assertFalse(status.isInFlight("ses_1"));
        status.promptStarted("ses_1");
        assertTrue(status.isInFlight("ses_1"));
        status.promptFinished("ses_1", false, "Session", null);
        assertFalse(status.isInFlight("ses_1"));

        status.promptStarted("ses_2");
        status.promptCancelled("ses_2");
        assertFalse(status.isInFlight("ses_2"));
        assertFalse(status.isInFlight(null));
    }

    @Test public void reconcilePermissionsPreservesExistingOrderAndDropsAbsent() {
        AgentStatus status = new AgentStatus();
        status.permissionRequested("s1", "r1", "bash");
        status.permissionRequested("s2", "r2", "edit");

        List<AgentStatus.PendingPermission> incoming = new ArrayList<>();
        incoming.add(new AgentStatus.PendingPermission("r3", "s3", "write"));
        incoming.add(new AgentStatus.PendingPermission("r2", "s2", "edit"));
        status.reconcilePermissions(incoming);

        AgentStatus.Snapshot snap = status.snapshot();
        assertEquals("Waiting for you \u2014 2 permissions", snap.text);
        // Existing r2 keeps its earlier slot; new r3 is appended after it.
        assertEquals("s3", snap.sessionId);
        assertEquals("s2", status.sessionForPermission("r2"));
        assertEquals(null, status.sessionForPermission("r1"));
    }

    @Test public void reconcileElicitationsPreservesExistingOrderAndDropsAbsent() {
        AgentStatus status = new AgentStatus();
        status.elicitationRequested("s1", "q1", "Color");
        status.elicitationRequested("s2", "q2", "Size");

        List<AgentStatus.PendingElicitation> incoming = new ArrayList<>();
        incoming.add(new AgentStatus.PendingElicitation("q3", "s3", "Shape"));
        incoming.add(new AgentStatus.PendingElicitation("q2", "s2", "Size"));
        status.reconcileElicitations(incoming);

        AgentStatus.Snapshot snap = status.snapshot();
        assertEquals("Waiting for you \u2014 2 questions", snap.text);
        assertEquals("s3", snap.sessionId);
        assertEquals("s2", status.sessionForElicitation("q2"));
        assertEquals(null, status.sessionForElicitation("q1"));
    }

    @Test public void acknowledgedOnlyClearsTerminal() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("s1");
        status.permissionRequested("s1", "r1", "bash");
        status.acknowledged();
        assertEquals(AgentStatus.State.WAITING, status.snapshot().state);

        status.permissionAnswered("s1", "r1");
        status.acknowledged();
        assertEquals(AgentStatus.State.RUNNING, status.snapshot().state);

        status.promptFinished("s1", true, "S", "boom");
        assertEquals(AgentStatus.State.ERROR, status.snapshot().state);
        status.acknowledged();
        assertEquals(AgentStatus.State.READY, status.snapshot().state);
    }

    @Test public void provisioningFailureAndRecovery() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.FAILED);
        assertEquals(AgentStatus.State.SETUP_FAILED, status.snapshot().state);
        status.provisioning(ProvisioningState.Phase.READY);
        assertEquals(AgentStatus.State.READY, status.snapshot().state);
        status.provisioning(ProvisioningState.Phase.BOOTSTRAP);
        assertEquals(AgentStatus.State.STARTING, status.snapshot().state);
    }

    @Test public void parseElicitationSnapshotsAndReconcile() throws Exception {
        List<JSONObject> raw = new ArrayList<>();
        JSONObject first = new JSONObject();
        first.put("requestId", "q_1");
        first.put("sessionId", "ses_1");
        first.put("message", "Color");
        raw.add(first);

        JSONObject skipped = new JSONObject();
        skipped.put("requestId", "");
        raw.add(skipped);

        JSONObject third = new JSONObject();
        third.put("requestId", "q_2");
        third.put("sessionId", "ses_2");
        raw.add(third);

        List<AgentStatus.PendingElicitation> parsed =
                AgentStatus.parseElicitationSnapshots(raw);
        assertEquals(2, parsed.size());
        assertEquals("q_1", parsed.get(0).requestId);
        assertEquals("ses_1", parsed.get(0).sessionId);
        assertEquals("Color", parsed.get(0).title);
        assertEquals("q_2", parsed.get(1).requestId);
        assertEquals("Question", parsed.get(1).title);

        AgentStatus status = new AgentStatus();
        status.reconcileElicitations(parsed);
        assertEquals(AgentStatus.State.WAITING, status.snapshot().state);
        assertEquals("Waiting for you \u2014 2 questions", status.snapshot().text);
        assertEquals("ses_2", status.snapshot().sessionId);

        status.reconcileElicitations(new ArrayList<AgentStatus.PendingElicitation>());
        assertEquals(AgentStatus.State.STARTING, status.snapshot().state);
        assertTrue(AgentStatus.parseElicitationSnapshots(
                Arrays.asList((JSONObject) null)).isEmpty());
    }

    @Test public void terminalTitleUpdatesForDoneSession() {
        AgentStatus status = new AgentStatus();
        status.provisioning(ProvisioningState.Phase.READY);
        status.promptStarted("ses_1");
        status.promptFinished("ses_1", false, "New session", null);
        assertEquals("Done \u2014 New session", status.snapshot().text);

        assertTrue(status.updateTerminalTitle("ses_1", "Fix tests"));
        assertEquals("Done \u2014 Fix tests", status.snapshot().text);
        assertFalse(status.updateTerminalTitle("ses_1", "Fix tests"));
        assertFalse(status.updateTerminalTitle("ses_other", "Nope"));
        assertFalse(status.updateTerminalTitle("ses_1", "   "));

        AgentStatus failed = new AgentStatus();
        failed.provisioning(ProvisioningState.Phase.READY);
        failed.promptStarted("ses_2");
        failed.promptFinished("ses_2", true, "Old", "boom");
        assertFalse(failed.updateTerminalTitle("ses_2", "Fix tests"));
        assertEquals("boom", failed.snapshot().text);
    }
}
