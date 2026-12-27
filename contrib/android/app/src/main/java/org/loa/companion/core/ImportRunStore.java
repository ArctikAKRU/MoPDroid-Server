package org.loa.companion.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

public final class ImportRunStore {
    public static final String LOCK_NAME = "import.lock";

    public static final String OUTCOME_CANCELLED = "CANCELLED";
    public static final String OUTCOME_SOURCE_CHANGED = "SOURCE_CHANGED";
    public static final String OUTCOME_GRANT_REVOKED = "GRANT_REVOKED";
    public static final String OUTCOME_NO_SPACE = "NO_SPACE";
    public static final String OUTCOME_FAILED = "FAILED";

    private static final Object HELD_LOCK = new Object();
    private static final Set<Path> HELD = new HashSet<>();
    private static final String QUARANTINE_NAME =
            "import-progress.quarantine";
    private static final long MAX_QUARANTINE_BYTES = 4096L;

    interface FaultInjector {
        void beforeWrite(String operation, ImportProgress next)
                throws IOException;

        default void afterWrite(String operation, ImportProgress next)
                throws IOException {
        }
    }

    interface ReadFault {
        default void beforeRead(Path path) throws IOException {
        }

        default void beforeQuarantine(Path path) throws IOException {
        }
    }

    private static volatile FaultInjector testFault;
    private static volatile ReadFault testReadFault;

    static void setTestFault(FaultInjector fault) {
        testFault = fault;
    }

    static void setTestReadFault(ReadFault fault) {
        testReadFault = fault;
    }

    private ImportRunStore() {
    }

    public static final class Handle implements AutoCloseable {
        public final String runId;
        public final long runSeq;
        public final String route;
        private final CompanionLayout layout;
        private final Path lockPath;
        private final FileChannel channel;
        private final FileLock lock;
        private ImportProgress progress;
        private boolean closed;
        private boolean uncertain;

        private Handle(CompanionLayout layout, Path lockPath,
                       FileChannel channel, FileLock lock,
                       ImportProgress progress) {
            this.layout = layout;
            this.lockPath = lockPath;
            this.channel = channel;
            this.lock = lock;
            this.runId = progress.runId;
            this.runSeq = progress.runSeq;
            this.route = progress.route;
            this.progress = progress;
        }

        public ImportProgress progress() {
            return progress;
        }

        public Path progressFile() {
            return layout.importProgressFile();
        }

        @Override
        public void close() {
            synchronized (HELD_LOCK) {
                if (closed) {
                    return;
                }
                closed = true;
                try {
                    try {
                        if (lock != null && lock.isValid()) {
                            lock.release();
                        }
                    } catch (IOException ignored) {
                    }
                    try {
                        channel.close();
                    } catch (IOException ignored) {
                    }
                } finally {
                    HELD.remove(lockPath);
                }
            }
        }
    }

    public static Handle begin(CompanionLayout layout, String route,
                               String locale, boolean resume, long now)
            throws IOException {
        if (layout == null || !ImportProgress.validRoute(route)) {
            throw new IOException("IMPORT_PROGRESS_INVALID");
        }
        layout.ensureLayout();
        Path canonicalState = canonicalStateDir(layout);
        Path lockPath = canonicalState.resolve(LOCK_NAME);
        if (!canonicalState.equals(lockPath.getParent()) ||
                Files.isSymbolicLink(lockPath) ||
                (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS) &&
                 !Files.isRegularFile(lockPath,
                         LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("IMPORT_STATE_UNSAFE");
        }
        synchronized (HELD_LOCK) {
            if (HELD.contains(lockPath)) {
                throw new IOException("IMPORT_ALREADY_RUNNING");
            }
            FileChannel channel = null;
            FileLock acquired = null;
            boolean added = false;
            try {
                channel = FileChannel.open(lockPath,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE);
                try {
                    acquired = channel.tryLock();
                } catch (OverlappingFileLockException exc) {
                    throw new IOException("IMPORT_ALREADY_RUNNING", exc);
                } catch (IOException exc) {
                    throw new IOException("IMPORT_ALREADY_RUNNING", exc);
                }
                if (acquired == null) {
                    throw new IOException("IMPORT_ALREADY_RUNNING");
                }
                HELD.add(lockPath);
                added = true;
                ImportProgress previous = readInternal(layout, true);
                long nextSeq = previous == null ? 1L :
                        previous.runSeq >= Long.MAX_VALUE - 1L ? 1L :
                                previous.runSeq + 1L;
                String runId = UUID.randomUUID().toString()
                        .replace("-", "").substring(0, 16);
                ImportProgress next;
                if (resume && previous != null &&
                        previous.route.equals(route) &&
                        ImportProgress.STATE_RUNNING.equals(
                                previous.state)) {
                    next = previous.rebind(runId, nextSeq, now);
                } else {
                    next = ImportProgress.initial(runId, nextSeq, route,
                            locale, now);
                }
                writeDurable(layout, next, "begin");
                return new Handle(layout, lockPath, channel, acquired,
                        next);
            } catch (IOException | RuntimeException | Error exc) {
                if (acquired != null) {
                    try {
                        acquired.release();
                    } catch (IOException ignored) {
                    }
                }
                if (channel != null) {
                    try {
                        channel.close();
                    } catch (IOException ignored) {
                    }
                }
                if (added) {
                    HELD.remove(lockPath);
                }
                throw exc;
            }
        }
    }

    private static Path canonicalStateDir(CompanionLayout layout)
            throws IOException {
        Path stateDir = layout.stateDir().toAbsolutePath().normalize();
        if (Files.isSymbolicLink(stateDir) ||
                !Files.isDirectory(stateDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("IMPORT_STATE_UNSAFE");
        }
        try {
            return stateDir.toRealPath();
        } catch (IOException exc) {
            throw new IOException("IMPORT_STATE_UNSAFE", exc);
        }
    }

    private static boolean holdsImportLock(CompanionLayout layout) {
        try {
            Path lockPath = canonicalStateDir(layout).resolve(LOCK_NAME);
            synchronized (HELD_LOCK) {
                return HELD.contains(lockPath);
            }
        } catch (IOException exc) {
            return false;
        }
    }

    public static ImportProgress read(CompanionLayout layout)
            throws IOException {
        return readInternal(layout, false);
    }

    private static ImportProgress readInternal(CompanionLayout layout,
                                               boolean allowQuarantine)
            throws IOException {
        if (layout == null) {
            throw new IOException("IMPORT_PROGRESS_NULL");
        }
        if (allowQuarantine) {
            layout.ensureLayout();
        }
        Path path = layout.importProgressFile();
        if (Files.isSymbolicLink(path)) {
            throw new IOException("IMPORT_PROGRESS_UNSAFE");
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        ReadFault readFault = testReadFault;
        if (readFault != null) {
            try {
                readFault.beforeRead(path);
            } catch (IOException exc) {
                throw new IOException("IMPORT_PROGRESS_READ_FAILED", exc);
            }
        }
        byte[] raw;
        try {
            raw = ImportProgress.readBounded(path);
        } catch (IOException exc) {
            if ("IMPORT_PROGRESS_MISSING".equals(exc.getMessage())) {
                return null;
            }
            throw exc;
        }
        try {
            return ImportProgress.parse(raw);
        } catch (ImportProgress.UnsupportedVersionException exc) {
            throw new IOException("IMPORT_PROGRESS_UNSUPPORTED", exc);
        } catch (ImportProgress.FormatException exc) {
            if (!allowQuarantine || !holdsImportLock(layout)) {
                throw new IOException("IMPORT_PROGRESS_RECOVERY_REQUIRED",
                        exc);
            }
            ReadFault quarantineFault = testReadFault;
            if (quarantineFault != null) {
                quarantineFault.beforeQuarantine(path);
            }
            Path quarantine = layout.stateDir().resolve(QUARANTINE_NAME);
            boolean existed = false;
            try {
                existed = !Files.isSymbolicLink(quarantine) &&
                        Files.exists(quarantine,
                                LinkOption.NOFOLLOW_LINKS);
            } catch (RuntimeException ignored) {
            }
            boolean preserved = quarantineBytes(layout, raw);
            if (existed && !preserved) {
                throw new IOException(
                        "IMPORT_PROGRESS_RECOVERY_REQUIRED_" +
                                "QUARANTINE_NOT_UPDATED", exc);
            }
            if (!existed && !preserved) {
                throw new IOException(
                        "IMPORT_PROGRESS_RECOVERY_REQUIRED_" +
                                "QUARANTINE_FAILED", exc);
            }
            throw new IOException("IMPORT_PROGRESS_RECOVERY_REQUIRED",
                    exc);
        }
    }

    private static boolean quarantineBytes(CompanionLayout layout,
                                           byte[] raw) {
        try {
            if (raw == null || raw.length > MAX_QUARANTINE_BYTES) {
                return false;
            }
            Path target = layout.stateDir().resolve(QUARANTINE_NAME);
            if (Files.isSymbolicLink(target) ||
                    Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            FileModes.writeAtomic(target, raw);
            return true;
        } catch (IOException ignored) {
            // Preservation is best-effort; the corrupt record remains.
            return false;
        }
    }

    private static void writeDurable(CompanionLayout layout,
                                     ImportProgress progress,
                                     String operation) throws IOException {
        FaultInjector fault = testFault;
        if (fault != null) {
            fault.beforeWrite(operation, progress);
        }
        ImportProgress.write(layout.importProgressFile(), progress);
        if (fault != null) {
            fault.afterWrite(operation, progress);
        }
    }

    private static void writeHandle(Handle handle, ImportProgress progress,
                                    String operation) throws IOException {
        FaultInjector fault = testFault;
        try {
            if (fault != null) {
                fault.beforeWrite(operation, progress);
            }
            ImportProgress.write(handle.progressFile(), progress);
            if (fault != null) {
                fault.afterWrite(operation, progress);
            }
            handle.progress = progress;
            handle.uncertain = false;
        } catch (IOException | RuntimeException | Error exc) {
            handle.uncertain = true;
            throw exc;
        }
    }

    public static ImportProgress advance(Handle handle, String stage,
                                         int done, int total,
                                         String message, long now)
            throws IOException {
        synchronized (HELD_LOCK) {
            ImportProgress current = owned(handle);
            if (!ImportProgress.STATE_RUNNING.equals(current.state)) {
                throw new IOException("IMPORT_RUN_NOT_RUNNING");
            }
            ImportProgress next = current.advance(stage, done, total,
                    message, now);
            writeHandle(handle, next, "advance");
            return next;
        }
    }

    public static ImportProgress restartStage(Handle handle, String stage,
                                              String message, long now)
            throws IOException {
        synchronized (HELD_LOCK) {
            ImportProgress current = owned(handle);
            if (!ImportProgress.STATE_RUNNING.equals(current.state)) {
                throw new IOException("IMPORT_RUN_NOT_RUNNING");
            }
            ImportProgress next = current.restartStage(stage, message, now);
            writeHandle(handle, next, "restart");
            return next;
        }
    }

    public static ImportProgress message(Handle handle, String message,
                                         long now) throws IOException {
        synchronized (HELD_LOCK) {
            ImportProgress current = owned(handle);
            if (!ImportProgress.STATE_RUNNING.equals(current.state)) {
                throw new IOException("IMPORT_RUN_NOT_RUNNING");
            }
            ImportProgress next = current.withMessage(message, now);
            writeHandle(handle, next, "message");
            return next;
        }
    }

    public static boolean stageComplete(Handle handle, String stage)
            throws IOException {
        synchronized (HELD_LOCK) {
            return owned(handle).stageComplete(stage);
        }
    }

    public static ImportProgress finish(Handle handle, long now)
            throws IOException {
        synchronized (HELD_LOCK) {
            ImportProgress current = owned(handle);
            ImportProgress next = current.complete(now);
            writeHandle(handle, next, "finish");
            return next;
        }
    }

    public static ImportProgress fail(Handle handle, Throwable error,
                                      String message, long now)
            throws IOException {
        synchronized (HELD_LOCK) {
            ImportProgress current = owned(handle);
            if (terminal(current)) {
                return current;
            }
            String code = classify(error);
            ImportProgress next = current.fail(code, message, now);
            writeHandle(handle, next, "fail");
            return next;
        }
    }

    public static ImportProgress failCode(Handle handle, String code,
                                          String message, long now)
            throws IOException {
        synchronized (HELD_LOCK) {
            ImportProgress current = owned(handle);
            if (terminal(current)) {
                return current;
            }
            ImportProgress next = current.fail(code, message, now);
            writeHandle(handle, next, "failCode");
            return next;
        }
    }

    private static boolean terminal(ImportProgress progress) {
        return ImportProgress.STATE_COMPLETED.equals(progress.state) ||
                ImportProgress.STATE_FAILED.equals(progress.state) ||
                ImportProgress.STATE_CANCELLED.equals(progress.state);
    }

    public static String classify(Throwable error) {
        boolean revoked = false;
        boolean noSpace = false;
        boolean cancelled = false;
        Throwable current = error;
        while (current != null) {
            if (current instanceof SecurityException) {
                revoked = true;
            }
            if (current instanceof IOException &&
                    SafImport.isSourceChanged((IOException) current)) {
                return OUTCOME_SOURCE_CHANGED;
            }
            String raw = current.getMessage();
            if (raw != null) {
                String upper = raw.toUpperCase(Locale.ROOT);
                if (upper.contains("IMPORT_SOURCE_CHANGED") ||
                        upper.contains("EXTRACTION_SOURCE_CHANGED")) {
                    return OUTCOME_SOURCE_CHANGED;
                }
                if (upper.contains("IMPORT_CANCELLED") ||
                        upper.contains("SOURCE_CANCELLED") ||
                        upper.contains("RUNTIME_ASSET_CANCELLED")) {
                    cancelled = true;
                }
                if (upper.contains("IMPORT_QUERY_FAILED") ||
                        upper.contains("IMPORT_OPEN_FAILED") ||
                        upper.contains("GRANT_REVOKED") ||
                        upper.contains("PERMISSION_DENIED") ||
                        upper.contains("SECURITYEXCEPTION")) {
                    revoked = true;
                }
                if (upper.contains("LOW_SPACE") ||
                        upper.contains("NO_SPACE") ||
                        upper.contains("ENOSPC") ||
                        upper.contains("NO SPACE LEFT")) {
                    noSpace = true;
                }
            }
            current = current.getCause();
        }
        if (cancelled) {
            return OUTCOME_CANCELLED;
        }
        if (revoked) {
            return OUTCOME_GRANT_REVOKED;
        }
        if (noSpace) {
            return OUTCOME_NO_SPACE;
        }
        return OUTCOME_FAILED;
    }

    private static ImportProgress owned(Handle handle) throws IOException {
        if (handle == null) {
            throw new IOException("IMPORT_RUN_STALE");
        }
        ImportProgress current;
        try {
            current = readInternal(handle.layout, true);
        } catch (IOException exc) {
            if (handle.uncertain) {
                throw new IOException("IMPORT_RUN_UNCERTAIN", exc);
            }
            throw exc;
        }
        if (current == null || !current.runId.equals(handle.runId) ||
                current.runSeq != handle.runSeq) {
            throw new IOException("IMPORT_RUN_STALE");
        }
        if (handle.closed) {
            throw new IOException("IMPORT_RUN_CLOSED");
        }
        if (handle.uncertain) {
            handle.progress = current;
            handle.uncertain = false;
        }
        return current;
    }
}
