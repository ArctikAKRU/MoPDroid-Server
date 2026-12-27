package org.loa.companion.core;

/**
 * Whether the on-phone extraction keeps other work waiting. Its service knows
 * that, also while it goes on with the server database. A screen that
 * remembers it by itself can miss the end and then refuses everything. Only
 * between the tap and the start of the service does the tap count.
 */
public final class ExtractionGate {
    static final long START_MILLIS = 15_000L;
    private long askedAt = -1L;

    /** The service was asked to start; now is a clock that never jumps. */
    public synchronized void asked(long now) {
        askedAt = Math.max(0L, now);
    }

    /** It reported something, or it could not be asked. */
    public synchronized void answered() {
        askedAt = -1L;
    }

    public synchronized boolean busy(boolean serviceRuns, long now) {
        return serviceRuns || (askedAt >= 0L && now >= askedAt &&
                now - askedAt < START_MILLIS);
    }
}
