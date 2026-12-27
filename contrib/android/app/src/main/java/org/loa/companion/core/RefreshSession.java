package org.loa.companion.core;

/** Monotonic token used to discard refresh results from an older server session. */
public final class RefreshSession {
    private long generation;

    public synchronized long begin() {
        return ++generation;
    }

    public synchronized long invalidate() {
        return ++generation;
    }

    public synchronized boolean isCurrent(long token) {
        return token == generation;
    }
}
