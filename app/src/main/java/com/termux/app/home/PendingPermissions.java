package com.termux.app.home;

import java.util.HashSet;
import java.util.Set;

/**
 * Tracks permission request ids for the home screen so a request is
 * presented at most once and answered exactly once, including when a
 * pending request is re-presented from a backend snapshot after the
 * screen returns. Pure Java; {@link HomeActivity} owns the rendering.
 */
public final class PendingPermissions {

    private final Set<String> pending = new HashSet<>();
    private final Set<String> answered = new HashSet<>();

    /** Admits a request id for presentation; false when the id is null
     *  or empty, already pending, or already answered. */
    public synchronized boolean admit(String requestId) {
        if (requestId == null || requestId.isEmpty()) return false;
        if (pending.contains(requestId) || answered.contains(requestId)) return false;
        pending.add(requestId);
        return true;
    }

    /** Claims a request id for answering; true exactly once per id.
     *  Claimed ids can never be admitted again (until {@link #clear()}). */
    public synchronized boolean claim(String requestId) {
        if (requestId == null || !pending.remove(requestId)) return false;
        answered.add(requestId);
        return true;
    }

    public synchronized boolean isPending(String requestId) {
        return requestId != null && pending.contains(requestId);
    }

    /** Forgets all ids (session switch/reset). Callers must apply their
     *  own session guard before re-presenting snapshots afterwards. */
    public synchronized void clear() {
        pending.clear();
        answered.clear();
    }
}
