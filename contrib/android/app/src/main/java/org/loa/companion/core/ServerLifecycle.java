package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Durable stop-intent and bounded restart policy for the foreground server. */
public final class ServerLifecycle {
    public static final int MAX_RECOVERY_ATTEMPTS = 3;
    private static final long RECOVERY_BASE_MS = 5000L;
    private static final long RECOVERY_MAX_MS = 60000L;
    private static final String MANUAL_STOP = "manual-stop";

    private ServerLifecycle() {
    }

    private static Path manualStopPath(CompanionLayout layout) throws IOException {
        if (layout == null) {
            throw new IOException("LAYOUT_NULL");
        }
        layout.ensureLayout();
        return layout.stateDir().resolve(MANUAL_STOP);
    }

    public static void markManualStop(CompanionLayout layout) throws IOException {
        Path path = manualStopPath(layout);
        FileModes.requireNotSymlink(path);
        FileModes.writeAtomic(path,
                "format=loa-manual-stop/v1\nstop=manual\n");
    }

    public static void clearManualStop(CompanionLayout layout) throws IOException {
        Path path = manualStopPath(layout);
        FileModes.requireNotSymlink(path);
        Files.deleteIfExists(path);
    }

    public static boolean manualStopRequested(CompanionLayout layout)
            throws IOException {
        Path path = manualStopPath(layout);
        FileModes.requireNotSymlink(path);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(path) > 256) {
            throw new IOException("STATE_UNSAFE");
        }
        String text = new String(Files.readAllBytes(path),
                StandardCharsets.UTF_8);
        return text.contains("format=loa-manual-stop/v1") &&
                text.contains("stop=manual");
    }

    public static boolean isConfirmedLost(String failureClass,
            boolean recoverySafe, String identity, boolean identityVerified) {
        if (!"identity_lost".equals(failureClass) || !recoverySafe ||
                identityVerified) {
            return false;
        }
        return "dead".equals(identity) || "mismatch".equals(identity) ||
                "zombie".equals(identity);
    }

    public static boolean isRecoverablePersistedState(String persistedState) {
        return "running".equals(persistedState) ||
                "degraded".equals(persistedState);
    }

    public static boolean isPendingPersistedState(String persistedState) {
        return "starting".equals(persistedState) ||
                "stopping".equals(persistedState);
    }

    /** What to do with the server after the app was ended and is back. */
    public enum AfterEnd {
        /** It still runs, verified: only watch it again. */
        ATTACH,
        /** It ended with the app: it may be started again. */
        RESTART,
        /** It was cut off while starting or stopping: the owner decides. */
        OWNER,
        /** It stopped by its own rules, such as a low battery. */
        ENDED,
        /** Not to be told yet, or not trustworthy. Nothing is touched. */
        UNCLEAR
    }

    public static AfterEnd afterAppEnd(String state, String failureClass,
            String identity, boolean identityVerified, boolean recoverySafe,
            String persistedState) {
        if ("running".equals(state)) {
            return identityVerified && "none".equals(failureClass) ?
                    AfterEnd.ATTACH : AfterEnd.UNCLEAR;
        }
        if ("stopped".equals(state)) {
            return AfterEnd.ENDED;
        }
        if (!"degraded".equals(state)) {
            return AfterEnd.UNCLEAR;
        }
        if (isConfirmedLost(failureClass, recoverySafe, identity,
                identityVerified)) {
            return isRecoverablePersistedState(persistedState) ?
                    AfterEnd.RESTART :
                    isPendingPersistedState(persistedState) ?
                            AfterEnd.OWNER : AfterEnd.UNCLEAR;
        }
        return identityVerified && recoverySafe &&
                "service".equals(failureClass) ? AfterEnd.RESTART :
                AfterEnd.UNCLEAR;
    }

    public static boolean isDeterministicFailure(String code) {
        if (code == null || code.isEmpty()) {
            return false;
        }
        if (code.startsWith("RECOVERY_")) {
            return !("RECOVERY_BUSY".equals(code) ||
                    "RECOVERY_LOCK_UNAVAILABLE".equals(code) ||
                    code.endsWith("_TIMEOUT"));
        }
        if (code.startsWith("SOCKET_") || code.startsWith("RUN_DIR_") ||
                code.startsWith("UNSAFE_") || code.startsWith("CONFIG_") ||
                code.startsWith("GAME_DATA_") || code.startsWith("DB_") ||
                code.startsWith("AUTH_") || code.startsWith("WORLD_") ||
                code.startsWith("PORT_") || code.startsWith("ATTACH_") ||
                code.startsWith("EXTRACTION_")) {
            return true;
        }
        return "RUNTIME_NOT_STOPPED".equals(code);
    }

    /**
     * Automatic recovery only acts on a degraded server. Once the backend is
     * stopped the retry is always refused, so it could only hide the failure
     * that stopped it.
     */
    public static boolean automaticRetryPossible(String backendState) {
        return !"stopped".equals(backendState);
    }

    public static long recoveryDelayMillis(int failureCount) {
        int bounded = Math.max(1, Math.min(failureCount, 16));
        long delay = RECOVERY_BASE_MS << (bounded - 1);
        if (delay < RECOVERY_BASE_MS) {
            delay = RECOVERY_MAX_MS;
        }
        return Math.min(delay, RECOVERY_MAX_MS);
    }
}
