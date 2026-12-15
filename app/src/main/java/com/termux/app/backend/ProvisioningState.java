package com.termux.app.backend;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Backend-owned structured provisioning state for the setup sequence.
 *
 * <p>Single observable holder written by the bootstrap installer callback,
 * the binary provisioner wiring, and the backend (READY only after a
 * successful initialize). UI subscribes and immediately receives the
 * current snapshot, then deltas. Listeners are notified outside the lock
 * on a snapshot copy, and a throwing listener never breaks the publisher
 * or other listeners (mirrors the {@code BinaryProvisioner.StatusSink}
 * callback-isolation style).
 */
public final class ProvisioningState {

    public enum Phase { BOOTSTRAP, OPENCODE_DOWNLOAD, PREPARING, READY, FAILED }

    /** Immutable view of the state at a point in time. */
    public static final class Snapshot {
        public final Phase phase;
        /** -1 unless downloading. */
        public final long bytesDownloaded;
        /** -1 unless downloading (or unknown). */
        public final long totalBytes;
        public final boolean paused;
        /** Short human line for the mute row; may be null. */
        public final String detail;
        /** FAILED only: show a retry action. */
        public final boolean retryable;
        /**
         * FAILED only: the phase that produced the failure, or null when
         * the failure came from the backend (not bootstrap). Lets the UI
         * route "Try again" (re-run extraction vs. retry provisioning)
         * and lets bootstrap publishes be gated without sniffing the
         * human-readable {@link #detail} string.
         */
        public final Phase failedPhase;

        public Snapshot(Phase phase, long bytesDownloaded, long totalBytes,
                        boolean paused, String detail, boolean retryable) {
            this(phase, bytesDownloaded, totalBytes, paused, detail, retryable, null);
        }

        public Snapshot(Phase phase, long bytesDownloaded, long totalBytes,
                        boolean paused, String detail, boolean retryable,
                        Phase failedPhase) {
            this.phase = phase;
            this.bytesDownloaded = bytesDownloaded;
            this.totalBytes = totalBytes;
            this.paused = paused;
            this.detail = detail;
            this.retryable = retryable;
            this.failedPhase = failedPhase;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Snapshot)) {
                return false;
            }
            Snapshot other = (Snapshot) o;
            return phase == other.phase
                    && bytesDownloaded == other.bytesDownloaded
                    && totalBytes == other.totalBytes
                    && paused == other.paused
                    && Objects.equals(detail, other.detail)
                    && retryable == other.retryable
                    && failedPhase == other.failedPhase;
        }

        @Override
        public int hashCode() {
            return Objects.hash(phase, bytesDownloaded, totalBytes, paused, detail, retryable,
                    failedPhase);
        }

        @Override
        public String toString() {
            return "Snapshot{phase=" + phase
                    + ", bytesDownloaded=" + bytesDownloaded
                    + ", totalBytes=" + totalBytes
                    + ", paused=" + paused
                    + ", detail=" + detail
                    + ", retryable=" + retryable
                    + ", failedPhase=" + failedPhase + "}";
        }
    }

    public interface Listener {
        void onProvisioningState(Snapshot s);
    }

    /** Byte-only progress updates are throttled to at most one per this interval. */
    private static final long PROGRESS_THROTTLE_MS = 100;

    private final LongSupplier clockMillis;
    private final List<Listener> listeners = new ArrayList<>();

    // All fields below are guarded by {@code this}.
    private Phase phase = Phase.BOOTSTRAP;
    private long bytesDownloaded = -1;
    private long totalBytes = -1;
    private boolean paused;
    private String detail;
    private boolean retryable;
    /** Origin of the current FAILED state; null for backend failures. */
    private Phase failedPhase;

    private long lastProgressEmitMs;
    private boolean hasProgressEmit;
    private long lastEmittedBytes = -1;
    private long lastEmittedTotal = -1;

    public ProvisioningState() {
        this(System::currentTimeMillis);
    }

    ProvisioningState(LongSupplier clockMillis) {
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    }

    public synchronized Snapshot snapshot() {
        return snapshotLocked();
    }

    /**
     * Registers {@code l} and immediately delivers the current snapshot to
     * it synchronously. Returns that snapshot.
     */
    public Snapshot subscribe(Listener l) {
        Snapshot snapshot;
        synchronized (this) {
            snapshot = snapshotLocked();
            if (l != null && !listeners.contains(l)) {
                listeners.add(l);
            }
        }
        if (l != null) {
            notifyOne(l, snapshot);
        }
        return snapshot;
    }

    public void unsubscribe(Listener l) {
        if (l == null) {
            return;
        }
        synchronized (this) {
            listeners.remove(l);
        }
    }

    public void beginBootstrap() {
        Snapshot snapshot;
        List<Listener> copy;
        synchronized (this) {
            phase = Phase.BOOTSTRAP;
            bytesDownloaded = -1;
            totalBytes = -1;
            paused = false;
            detail = null;
            retryable = false;
            failedPhase = null;
            snapshot = snapshotLocked();
            copy = copyListenersLocked();
        }
        notifyAll(copy, snapshot);
    }

    /** Stores the extracted-entry count in {@code detail} as a decimal string. */
    public void bootstrapProgress(int entriesExtracted) {
        Snapshot snapshot;
        List<Listener> copy;
        synchronized (this) {
            phase = Phase.BOOTSTRAP;
            bytesDownloaded = -1;
            totalBytes = -1;
            paused = false;
            detail = String.valueOf(entriesExtracted);
            retryable = false;
            failedPhase = null;
            snapshot = snapshotLocked();
            copy = copyListenersLocked();
        }
        notifyAll(copy, snapshot);
    }

    public void beginDownload() {
        Snapshot snapshot;
        List<Listener> copy;
        synchronized (this) {
            phase = Phase.OPENCODE_DOWNLOAD;
            bytesDownloaded = -1;
            totalBytes = -1;
            paused = false;
            detail = null;
            retryable = false;
            failedPhase = null;
            hasProgressEmit = false;
            lastEmittedBytes = -1;
            lastEmittedTotal = -1;
            snapshot = snapshotLocked();
            copy = copyListenersLocked();
        }
        notifyAll(copy, snapshot);
    }

    /**
     * Sets phase {@code OPENCODE_DOWNLOAD} and clears {@code paused}. The
     * state always reflects the latest byte counts; a notification whose
     * only change is the byte counts is throttled to 100 ms by the injected
     * clock, while phase changes and paused changes always emit.
     */
    public void downloadProgress(long downloaded, long total) {
        Snapshot snapshot = null;
        List<Listener> copy = null;
        synchronized (this) {
            boolean phaseChanged = phase != Phase.OPENCODE_DOWNLOAD;
            boolean pausedChanged = paused;
            phase = Phase.OPENCODE_DOWNLOAD;
            if (pausedChanged) {
                // The stale "waiting" detail no longer applies once resumed.
                detail = null;
            }
            paused = false;
            bytesDownloaded = downloaded;
            totalBytes = total;
            retryable = false;
            failedPhase = null;

            long now = clockMillis.getAsLong();
            boolean byteChanged = downloaded != lastEmittedBytes || total != lastEmittedTotal;
            boolean emit;
            if (phaseChanged || pausedChanged) {
                emit = true;
            } else if (!byteChanged) {
                emit = false;
            } else if (!hasProgressEmit) {
                emit = true;
            } else {
                emit = now - lastProgressEmitMs >= PROGRESS_THROTTLE_MS;
            }
            if (emit) {
                snapshot = snapshotLocked();
                copy = copyListenersLocked();
                lastProgressEmitMs = now;
                hasProgressEmit = true;
                lastEmittedBytes = downloaded;
                lastEmittedTotal = total;
            }
        }
        if (snapshot != null) {
            notifyAll(copy, snapshot);
        }
    }

    public void setPaused(boolean paused, String detail) {
        Snapshot snapshot;
        List<Listener> copy;
        synchronized (this) {
            this.paused = paused;
            this.detail = detail;
            snapshot = snapshotLocked();
            copy = copyListenersLocked();
        }
        notifyAll(copy, snapshot);
    }

    public void preparing(String detail) {
        Snapshot snapshot;
        List<Listener> copy;
        synchronized (this) {
            phase = Phase.PREPARING;
            bytesDownloaded = -1;
            totalBytes = -1;
            paused = false;
            this.detail = detail;
            retryable = false;
            failedPhase = null;
            snapshot = snapshotLocked();
            copy = copyListenersLocked();
        }
        notifyAll(copy, snapshot);
    }

    public void ready() {
        Snapshot snapshot;
        List<Listener> copy;
        synchronized (this) {
            phase = Phase.READY;
            bytesDownloaded = -1;
            totalBytes = -1;
            paused = false;
            detail = null;
            retryable = false;
            failedPhase = null;
            snapshot = snapshotLocked();
            copy = copyListenersLocked();
        }
        notifyAll(copy, snapshot);
    }

    /** Backend failure: clears any bootstrap failed origin. */
    public void failed(String detail, boolean retryable) {
        Snapshot snapshot;
        List<Listener> copy;
        synchronized (this) {
            phase = Phase.FAILED;
            bytesDownloaded = -1;
            totalBytes = -1;
            paused = false;
            this.detail = detail;
            this.retryable = retryable;
            failedPhase = null;
            snapshot = snapshotLocked();
            copy = copyListenersLocked();
        }
        notifyAll(copy, snapshot);
    }

    /** Bootstrap (installer) failure: records BOOTSTRAP as the failed origin. */
    public void bootstrapFailed(String detail, boolean retryable) {
        Snapshot snapshot;
        List<Listener> copy;
        synchronized (this) {
            phase = Phase.FAILED;
            bytesDownloaded = -1;
            totalBytes = -1;
            paused = false;
            this.detail = detail;
            this.retryable = retryable;
            failedPhase = Phase.BOOTSTRAP;
            snapshot = snapshotLocked();
            copy = copyListenersLocked();
        }
        notifyAll(copy, snapshot);
    }

    /** True when {@code s} is a FAILED snapshot originating from bootstrap. */
    public static boolean isBootstrapFailure(Snapshot s) {
        return s != null && s.phase == Phase.FAILED && s.failedPhase == Phase.BOOTSTRAP;
    }

    /** Routing predicate: enter the setup sequence unless provably READY. */
    public static boolean shouldEnterSetup(Snapshot s) {
        return s == null || s.phase != Phase.READY;
    }

    private Snapshot snapshotLocked() {
        // failedPhase is meaningful only in FAILED; never leak a stale origin.
        return new Snapshot(phase, bytesDownloaded, totalBytes, paused, detail, retryable,
                phase == Phase.FAILED ? failedPhase : null);
    }

    private List<Listener> copyListenersLocked() {
        return new ArrayList<>(listeners);
    }

    private static void notifyOne(Listener listener, Snapshot snapshot) {
        try {
            listener.onProvisioningState(snapshot);
        } catch (RuntimeException ignored) {
            // Callback isolation: a throwing listener must never break
            // the publisher or the remaining listeners.
        }
    }

    private static void notifyAll(List<Listener> listenersCopy, Snapshot snapshot) {
        for (Listener listener : listenersCopy) {
            notifyOne(listener, snapshot);
        }
    }
}
