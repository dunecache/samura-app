package com.termux.app.backend;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class ProvisioningStateTest {

    private static final class RecordingListener implements ProvisioningState.Listener {
        final List<ProvisioningState.Snapshot> snapshots = new ArrayList<>();

        @Override
        public void onProvisioningState(ProvisioningState.Snapshot s) {
            snapshots.add(s);
        }

        int count() {
            return snapshots.size();
        }

        ProvisioningState.Snapshot last() {
            return snapshots.get(snapshots.size() - 1);
        }

        void clear() {
            snapshots.clear();
        }
    }

    @Test
    public void initialSnapshotIsBootstrap() {
        AtomicLong clock = new AtomicLong(0);
        ProvisioningState state = new ProvisioningState(clock::get);

        ProvisioningState.Snapshot snapshot = state.snapshot();

        assertEquals(ProvisioningState.Phase.BOOTSTRAP, snapshot.phase);
        assertEquals(-1L, snapshot.bytesDownloaded);
        assertEquals(-1L, snapshot.totalBytes);
        assertFalse(snapshot.paused);
        assertFalse(snapshot.retryable);
    }

    @Test
    public void subscribeDeliversSnapshotImmediately() {
        AtomicLong clock = new AtomicLong(0);
        ProvisioningState state = new ProvisioningState(clock::get);
        RecordingListener recording = new RecordingListener();

        ProvisioningState.Snapshot returned = state.subscribe(recording);

        // Delivery is synchronous: present before subscribe() has returned
        // control to any other thread scheduling.
        assertEquals(1, recording.count());
        assertNotNull(returned);
        assertEquals(returned, recording.last());
        assertEquals(ProvisioningState.Phase.BOOTSTRAP, recording.last().phase);
        assertEquals(-1L, recording.last().bytesDownloaded);
    }

    @Test
    public void downloadProgressThrottlesByteOnlyUpdates() {
        AtomicLong clock = new AtomicLong(0);
        ProvisioningState state = new ProvisioningState(clock::get);
        RecordingListener recording = new RecordingListener();
        state.subscribe(recording);
        recording.clear();

        state.beginDownload();
        assertEquals(1, recording.count());
        assertEquals(ProvisioningState.Phase.OPENCODE_DOWNLOAD, recording.last().phase);
        recording.clear();

        // First byte-only update at t=0 emits.
        state.downloadProgress(10, 100);
        assertEquals(1, recording.count());
        assertEquals(10L, recording.last().bytesDownloaded);
        assertEquals(100L, recording.last().totalBytes);

        // Second update 10 ms later is throttled (no notification), but
        // the state itself still reflects the latest byte counts.
        clock.addAndGet(10);
        state.downloadProgress(20, 100);
        assertEquals(1, recording.count());
        assertEquals(20L, state.snapshot().bytesDownloaded);

        // After the 100 ms throttle window, the next update emits again.
        clock.addAndGet(100);
        state.downloadProgress(30, 100);
        assertEquals(2, recording.count());
        assertEquals(30L, recording.last().bytesDownloaded);

        // A phase-change call always notifies, even inside the window:
        // preparing() emits, and the downloadProgress() that follows it
        // (still at the same clock time) emits as a phase change.
        state.preparing("verifying");
        assertEquals(3, recording.count());
        assertEquals(ProvisioningState.Phase.PREPARING, recording.last().phase);

        state.downloadProgress(40, 100);
        assertEquals(4, recording.count());
        assertEquals(ProvisioningState.Phase.OPENCODE_DOWNLOAD, recording.last().phase);
        assertEquals(40L, recording.last().bytesDownloaded);
    }

    @Test
    public void pausedFlagSurvivesProgressResets() {
        AtomicLong clock = new AtomicLong(0);
        ProvisioningState state = new ProvisioningState(clock::get);
        RecordingListener recording = new RecordingListener();
        state.subscribe(recording);
        state.beginDownload();
        state.downloadProgress(10, 100);

        state.setPaused(true, "Waiting for connection");
        assertTrue(state.snapshot().paused);
        assertEquals("Waiting for connection", state.snapshot().detail);
        assertEquals(10L, state.snapshot().bytesDownloaded);

        // downloadProgress clears paused; the paused change always emits
        // even though no clock time has passed since the last progress emit.
        recording.clear();
        state.downloadProgress(20, 100);
        assertFalse(state.snapshot().paused);
        assertEquals(1, recording.count());
        assertFalse(recording.last().paused);
        assertEquals(20L, recording.last().bytesDownloaded);
    }

    @Test
    public void failedCarriesDetailAndRetryable() {
        AtomicLong clock = new AtomicLong(0);
        ProvisioningState state = new ProvisioningState(clock::get);

        state.failed("checksum mismatch", true);
        ProvisioningState.Snapshot snapshot = state.snapshot();
        assertEquals(ProvisioningState.Phase.FAILED, snapshot.phase);
        assertEquals("checksum mismatch", snapshot.detail);
        assertTrue(snapshot.retryable);
        assertEquals(-1L, snapshot.bytesDownloaded);
        assertEquals(-1L, snapshot.totalBytes);
        assertFalse(snapshot.paused);

        state.failed("fatal local corruption", false);
        snapshot = state.snapshot();
        assertEquals(ProvisioningState.Phase.FAILED, snapshot.phase);
        assertEquals("fatal local corruption", snapshot.detail);
        assertFalse(snapshot.retryable);
    }

    @Test
    public void bootstrapFailedSetsFailedPhaseAndBackendFailedClearsIt() {
        AtomicLong clock = new AtomicLong(0);
        ProvisioningState state = new ProvisioningState(clock::get);

        state.bootstrapFailed("extraction blew up\nstacktrace", true);
        ProvisioningState.Snapshot snapshot = state.snapshot();
        assertEquals(ProvisioningState.Phase.FAILED, snapshot.phase);
        assertEquals(ProvisioningState.Phase.BOOTSTRAP, snapshot.failedPhase);
        assertTrue(ProvisioningState.isBootstrapFailure(snapshot));

        // Backend failed() clears the bootstrap origin.
        state.failed("OpenCode keeps failing to start", true);
        snapshot = state.snapshot();
        assertEquals(ProvisioningState.Phase.FAILED, snapshot.phase);
        assertEquals(null, snapshot.failedPhase);
        assertFalse(ProvisioningState.isBootstrapFailure(snapshot));

        // Leaving FAILED clears the origin as well.
        state.bootstrapFailed("again", true);
        assertEquals(ProvisioningState.Phase.BOOTSTRAP, state.snapshot().failedPhase);
        state.beginDownload();
        assertEquals(null, state.snapshot().failedPhase);
        assertFalse(ProvisioningState.isBootstrapFailure(state.snapshot()));
    }

    @Test
    public void sixArgSnapshotDefaultsFailedPhaseToNull() {
        ProvisioningState.Snapshot snapshot =
                new ProvisioningState.Snapshot(ProvisioningState.Phase.FAILED,
                        -1, -1, false, "backend detail\nwith newline", true);
        assertEquals(null, snapshot.failedPhase);
        // Detail shape must no longer classify a failure as bootstrap.
        assertFalse(ProvisioningState.isBootstrapFailure(snapshot));
    }

    @Test
    public void shouldEnterSetupFalseOnlyWhenReady() {
        assertTrue(ProvisioningState.shouldEnterSetup(null));
        for (ProvisioningState.Phase phase : ProvisioningState.Phase.values()) {
            ProvisioningState.Snapshot snapshot =
                    new ProvisioningState.Snapshot(phase, -1, -1, false, null, false);
            if (phase == ProvisioningState.Phase.READY) {
                assertFalse(ProvisioningState.shouldEnterSetup(snapshot));
            } else {
                assertTrue("phase " + phase + " must enter setup",
                        ProvisioningState.shouldEnterSetup(snapshot));
            }
        }
    }

    @Test
    public void throwingListenerDoesNotBreakPublisher() {
        AtomicLong clock = new AtomicLong(0);
        ProvisioningState state = new ProvisioningState(clock::get);
        ProvisioningState.Listener throwing = snapshot -> {
            throw new RuntimeException("boom");
        };
        RecordingListener recording = new RecordingListener();

        // The immediate delivery on subscribe must also be isolated.
        ProvisioningState.Snapshot returned = state.subscribe(throwing);
        assertNotNull(returned);

        state.subscribe(recording);
        assertEquals(1, recording.count());

        // The publisher must not throw, and the second listener (after the
        // throwing one) must still be notified.
        state.beginDownload();
        assertEquals(2, recording.count());
        assertEquals(ProvisioningState.Phase.OPENCODE_DOWNLOAD, recording.last().phase);
        assertEquals(ProvisioningState.Phase.OPENCODE_DOWNLOAD, state.snapshot().phase);
    }
}
