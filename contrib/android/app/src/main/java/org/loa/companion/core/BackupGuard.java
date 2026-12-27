package org.loa.companion.core;

import java.io.IOException;

/** Fail-closed UI gate requiring a confirmed stopped backend before backup/restore. */
public final class BackupGuard {
    private BackupGuard() {
    }

    public static void requireStopped(HelperRunner.Result status,
                                      String parsedState) throws IOException {
        String failure = stoppedFailure(status, parsedState);
        if (!failure.isEmpty()) {
            throw new IOException(failure);
        }
    }

    public static String stoppedFailure(HelperRunner.Result status,
                                        String parsedState) {
        if (status == null || !status.ok()) {
            return "RUNTIME_STATE_UNKNOWN";
        }
        String state = parsedState == null ? "" : parsedState.trim();
        if ("stopped".equals(state)) {
            return "";
        }
        if ("running".equals(state) || "starting".equals(state) ||
                "stopping".equals(state) || "degraded".equals(state)) {
            return "RUNTIME_NOT_STOPPED";
        }
        return "RUNTIME_STATE_UNKNOWN";
    }
}
