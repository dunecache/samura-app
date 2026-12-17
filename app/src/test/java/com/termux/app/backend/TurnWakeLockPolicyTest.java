package com.termux.app.backend;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TurnWakeLockPolicyTest {

    @Test public void promptStartHoldsAndFinishReleases() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        assertFalse(policy.shouldHold());
        policy.onPromptStarted("s1");
        assertTrue(policy.shouldHold());
        policy.onPromptFinished("s1");
        assertFalse(policy.shouldHold());
    }

    @Test public void permissionWaitReleasesAndAnswerReacquires() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        policy.onPromptStarted("s1");
        policy.onPermissionRequested("s1", "r1");
        assertFalse(policy.shouldHold());
        policy.onPermissionAnswered("s1", "r1");
        assertTrue(policy.shouldHold());
    }

    @Test public void permissionWaitDoesNotReleaseAnotherRunningTurn() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        policy.onPromptStarted("s1");
        policy.onPromptStarted("s2");
        policy.onPermissionRequested("s1", "r1");
        assertTrue(policy.shouldHold());
        policy.onPromptFinished("s2");
        assertFalse(policy.shouldHold());
    }

    @Test public void twoOutstandingPermissionsRequireBothAnswers() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        policy.onPromptStarted("s1");
        policy.onPermissionRequested("s1", "r1");
        policy.onPermissionRequested("s1", "r2");
        assertFalse(policy.shouldHold());
        policy.onPermissionAnswered("s1", "r1");
        assertFalse(policy.shouldHold());
        policy.onPermissionAnswered("s1", "r2");
        assertTrue(policy.shouldHold());
    }

    @Test public void finishReleasesPendingPermissionsForSession() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        policy.onPromptStarted("s1");
        policy.onPermissionRequested("s1", "r1");
        policy.onPromptFinished("s1");
        assertFalse(policy.shouldHold());
    }

    @Test public void twoSessionsOneWaitingOneRunningHolds() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        policy.onPromptStarted("s1");
        policy.onPromptStarted("s2");
        policy.onPermissionRequested("s1", "r1");
        policy.onPermissionAnswered("s1", "r1");
        policy.onPermissionRequested("s1", "r2");
        assertTrue(policy.shouldHold());
        policy.onPromptFinished("s2");
        assertFalse(policy.shouldHold());
    }

    @Test public void serviceDestroyReleases() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        policy.onPromptStarted("s1");
        assertTrue(policy.shouldHold());
        policy.onServiceDestroy();
        assertFalse(policy.shouldHold());
    }

    @Test public void answerWithoutRequestIdConsumesFirstPending() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        policy.onPromptStarted("s1");
        policy.onPermissionRequested("s1", "r1");
        policy.onPermissionRequested("s1", "r2");
        policy.onPermissionAnswered("s1", null);
        assertFalse(policy.shouldHold());
        policy.onPermissionAnswered("s1", null);
        assertTrue(policy.shouldHold());
    }

    @Test public void answerMatchesRequestAcrossUnknownSession() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        policy.onPromptStarted("s1");
        policy.onPermissionRequested("s1", "r1");
        assertFalse(policy.shouldHold());
        policy.onPermissionAnswered(null, "r1");
        assertTrue(policy.shouldHold());
    }

    @Test public void anonymousPermissionsAreTracked() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        policy.onPromptStarted("s1");
        policy.onPermissionRequested("s1", "");
        assertFalse(policy.shouldHold());
        policy.onPermissionRequested("s1", null);
        policy.onPermissionAnswered("s1", "not-there");
        assertFalse(policy.shouldHold());
        policy.onPermissionAnswered("s1", "");
        policy.onPermissionAnswered("s1", "");
        assertTrue(policy.shouldHold());
    }

    @Test public void elicitationWaitReleasesAndAnswerReacquires() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        policy.onPromptStarted("s1");
        policy.onElicitationRequested("s1", "q1");
        assertFalse(policy.shouldHold());
        policy.onElicitationAnswered("s1", "q1");
        assertTrue(policy.shouldHold());
    }

    @Test public void mixedPermissionsAndQuestionsRequireAllAnswers() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        policy.onPromptStarted("s1");
        policy.onPermissionRequested("s1", "r1");
        policy.onElicitationRequested("s1", "q1");
        policy.onElicitationRequested("s1", "q2");
        assertFalse(policy.shouldHold());
        policy.onPermissionAnswered("s1", "r1");
        assertFalse(policy.shouldHold());
        policy.onElicitationAnswered("s1", "q1");
        assertFalse(policy.shouldHold());
        policy.onElicitationAnswered("s1", "q2");
        assertTrue(policy.shouldHold());
    }

    @Test public void questionFinishAndServiceDestroyRelease() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        policy.onPromptStarted("s1");
        policy.onElicitationRequested("s1", "q1");
        assertFalse(policy.shouldHold());
        policy.onPromptFinished("s1");
        assertFalse(policy.shouldHold());

        policy.onPromptStarted("s2");
        policy.onElicitationRequested("s2", "q2");
        policy.onServiceDestroy();
        assertFalse(policy.shouldHold());
    }

    @Test public void questionAnswerMatchesRequestAcrossUnknownSession() {
        TurnWakeLockPolicy policy = new TurnWakeLockPolicy();
        policy.onPromptStarted("s1");
        policy.onElicitationRequested("s1", "q1");
        assertFalse(policy.shouldHold());
        policy.onElicitationAnswered(null, "q1");
        assertTrue(policy.shouldHold());
    }
}
