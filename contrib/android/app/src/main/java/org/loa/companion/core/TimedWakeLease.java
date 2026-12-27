package org.loa.companion.core;

/** Timeout-renewed partial wake lease with failure-safe release. */
public final class TimedWakeLease {
    public interface Lock {
        boolean isHeld();
        void acquire(long timeoutMs);
        void release();
    }

    private final Lock lock;
    private final long timeoutMs;

    public TimedWakeLease(Lock lock, long timeoutMs) {
        if (timeoutMs <= 0L) {
            throw new IllegalArgumentException("WAKE_LOCK_TIMEOUT_INVALID");
        }
        this.lock = lock;
        this.timeoutMs = timeoutMs;
    }

    public void renew() {
        if (lock == null) {
            return;
        }
        try {
            if (lock.isHeld()) {
                lock.release();
            }
            lock.acquire(timeoutMs);
        } catch (RuntimeException ignored) {
        }
    }

    public void release() {
        if (lock == null) {
            return;
        }
        try {
            if (lock.isHeld()) {
                lock.release();
            }
        } catch (RuntimeException ignored) {
        }
    }
}
