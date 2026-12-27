package org.loa.companion.core;

/**
 * Pure transition guard for start/stop requests. The service owns the
 * authoritative state; callers only observe it. Every admission returns a
 * monotonically increasing operation token so late completions cannot change a
 * newer operation.
 */
public final class BackendActionGate {
    public static final String IDLE = "idle";
    public static final String STARTING = "starting";
    public static final String RUNNING = "running";
    public static final String STOPPING = "stopping";
    public static final String START_FAILED = "start_failed";
    public static final String STOP_UNCONFIRMED = "stop_unconfirmed";

    private String state = IDLE;
    private long token = 0L;
    private String lastError = "";

    public synchronized long requestStart() {
        if (STOPPING.equals(state) || STOP_UNCONFIRMED.equals(state) ||
                STARTING.equals(state) || RUNNING.equals(state)) {
            return 0L;
        }
        state = STARTING;
        lastError = "";
        return ++token;
    }

    public synchronized long requestStop() {
        if (STOPPING.equals(state)) {
            return 0L;
        }
        state = STOPPING;
        lastError = "";
        return ++token;
    }

    public synchronized boolean beginRecovery(long id) {
        if (id == 0L || id != token ||
                !(STARTING.equals(state) || RUNNING.equals(state))) {
            return false;
        }
        state = STARTING;
        lastError = "";
        return true;
    }

    public synchronized boolean markRunning(long id) {
        if (id == 0L || id != token || !STARTING.equals(state)) {
            return false;
        }
        state = RUNNING;
        lastError = "";
        return true;
    }

    public synchronized boolean startFailed(long id) {
        if (id == 0L || id != token || !STARTING.equals(state)) {
            return false;
        }
        state = START_FAILED;
        lastError = "START_FAILED";
        return true;
    }

    public synchronized boolean runtimeFailed(long id) {
        if (id == 0L || id != token ||
                !(STARTING.equals(state) || RUNNING.equals(state))) {
            return false;
        }
        state = START_FAILED;
        lastError = "RUNTIME_FAILED";
        return true;
    }

    public synchronized boolean stopFailed(long id) {
        if (id == 0L || id != token || !STOPPING.equals(state)) {
            return false;
        }
        state = STOP_UNCONFIRMED;
        lastError = "STOP_FAILED";
        return true;
    }

    public synchronized boolean timeout(long id) {
        if (!stopFailed(id)) {
            return false;
        }
        lastError = "STOP_TIMEOUT";
        return true;
    }

    public synchronized boolean stopped(long id) {
        if (id == 0L || id != token) {
            return false;
        }
        if (!(STOPPING.equals(state) || STOP_UNCONFIRMED.equals(state) ||
                START_FAILED.equals(state))) {
            return false;
        }
        state = IDLE;
        lastError = "";
        return true;
    }

    public synchronized boolean isCurrent(long id) {
        return id != 0L && id == token;
    }

    public synchronized boolean isStopping() {
        return STOPPING.equals(state);
    }

    public synchronized boolean isStopUnconfirmed() {
        return STOP_UNCONFIRMED.equals(state);
    }

    public synchronized boolean isStartFailed() {
        return START_FAILED.equals(state);
    }

    public synchronized boolean isFailed() {
        return START_FAILED.equals(state) || STOP_UNCONFIRMED.equals(state);
    }

    public synchronized boolean isActive() {
        return !IDLE.equals(state);
    }

    public synchronized String state() {
        return state;
    }

    public synchronized String error() {
        return lastError;
    }
}
