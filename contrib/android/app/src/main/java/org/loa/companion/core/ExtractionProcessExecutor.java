package org.loa.companion.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Runs a packaged extraction tool with bounded logs, heartbeats and cancellation. */
public final class ExtractionProcessExecutor implements ExtractionEngine.Executor {
    public static final int MAX_LOG_BYTES = 4 * 1024 * 1024;
    /** For lines that name a bad game file after the log is full. */
    static final int MAX_KEPT_BYTES = 8 * 1024;
    private static final long POLL_MS = 100L;
    private static final long HEARTBEAT_MS = 5000L;
    private static final long TERMINATE_WAIT_MS = 5000L;
    private static final byte[] TRUNCATED =
            "\n[log truncated]\n".getBytes(StandardCharsets.UTF_8);
    private final long terminateWaitMs;
    private final Path launcher;
    private final Path childLock;

    public ExtractionProcessExecutor() {
        this(TERMINATE_WAIT_MS, null, null);
    }

    public ExtractionProcessExecutor(Path launcher, Path childLock) {
        this(TERMINATE_WAIT_MS, launcher, childLock);
        if (launcher == null || childLock == null ||
                !launcher.isAbsolute() || !childLock.isAbsolute()) {
            throw new IllegalArgumentException(
                    "EXTRACTION_PROCESS_LOCK_ARGUMENT");
        }
        if (!Files.isRegularFile(launcher, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(
                    "EXTRACTION_PROCESS_LAUNCHER");
        }
        if (!Files.isRegularFile(childLock, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(childLock)) {
            throw new IllegalArgumentException("EXTRACTION_CHILD_LOCK");
        }
    }

    ExtractionProcessExecutor(long terminateWaitMs) {
        this(terminateWaitMs, null, null);
    }

    private ExtractionProcessExecutor(long terminateWaitMs, Path launcher,
                                      Path childLock) {
        if (terminateWaitMs <= 0L) {
            throw new IllegalArgumentException(
                    "EXTRACTION_TERMINATE_WAIT_INVALID");
        }
        this.terminateWaitMs = terminateWaitMs;
        this.launcher = launcher;
        this.childLock = childLock;
    }

    public static final class ChildNotReapedException extends IOException {
        private final ExtractionLock.Child child;

        ChildNotReapedException(String stage, ExtractionLock.Child child,
                                Throwable cause) {
            super("EXTRACTION_CHILD_NOT_REAPED stage=" + stage, cause);
            this.child = child;
        }

        ExtractionLock.Child child() {
            return child;
        }
    }

    private static final class ProcessChild implements ExtractionLock.Child {
        private final Process process;

        ProcessChild(Process process) {
            this.process = process;
        }

        @Override
        public boolean isAlive() {
            return process.isAlive();
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit)
                throws InterruptedException {
            return process.waitFor(timeout, unit);
        }

        @Override
        public void destroy() {
            process.destroy();
        }

        @Override
        public void destroyForcibly() {
            process.destroyForcibly();
        }
    }

    static boolean stopChild(ExtractionLock.Child child, long waitMs) {
        if (child == null || waitMs <= 0L) {
            return false;
        }
        try {
            try {
                child.destroy();
            } catch (RuntimeException ignored) {
            }
            if (waitUntilExit(child, waitMs)) {
                return true;
            }
            try {
                child.destroyForcibly();
            } catch (RuntimeException ignored) {
            }
            if (waitUntilExit(child, waitMs)) {
                return true;
            }
            return !child.isAlive();
        } catch (RuntimeException | Error ignored) {
            try {
                return !child.isAlive();
            } catch (RuntimeException | Error ignoredAgain) {
                return false;
            }
        }
    }

    private static boolean waitUntilExit(ExtractionLock.Child child,
                                         long timeoutMs) {
        long deadline = System.nanoTime() +
                TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        boolean interrupted = false;
        try {
            while (true) {
                if (!child.isAlive()) {
                    return true;
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    return !child.isAlive();
                }
                try {
                    if (child.waitFor(remaining, TimeUnit.NANOSECONDS)) {
                        return true;
                    }
                } catch (InterruptedException exc) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public ExtractionEngine.ToolResult run(String stage, List<String> argv,
                                           Path cwd, Path logFile,
                                           ExtractionEngine.Listener listener)
            throws IOException {
        if (stage == null || argv == null || argv.isEmpty() ||
                cwd == null || logFile == null || listener == null) {
            throw new IOException("EXTRACTION_PROCESS_ARGUMENT_NULL");
        }
        for (String arg : argv) {
            if (arg == null) {
                throw new IOException("EXTRACTION_PROCESS_ARGUMENT_NULL");
            }
        }
        if (!Files.isDirectory(cwd, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_PROCESS_CWD");
        }
        if (Files.isSymbolicLink(logFile)) {
            throw new IOException("EXTRACTION_LOG_UNSAFE");
        }
        if (logFile.getParent() == null ||
                !Files.isDirectory(logFile.getParent(),
                        LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_LOG_DIR");
        }
        List<String> command = new ArrayList<>();
        if (launcher != null) {
            command.add(launcher.toString());
            command.add("exec-locked");
            command.add(childLock.toString());
        }
        command.addAll(argv);
        Process process = new ProcessBuilder(command)
                .directory(cwd.toFile())
                .redirectErrorStream(true)
                .start();
        ExtractionLock.Child child = new ProcessChild(process);
        Thread drainer = null;
        try {
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
            }
            final AtomicReference<IOException> logError =
                    new AtomicReference<>();
            drainer = new Thread(
                    () -> drain(process, logFile, logError, listener),
                    "extraction-log");
            drainer.setDaemon(true);
            drainer.start();
            boolean cancelled = false;
            boolean interrupted = false;
            long lastHeartbeat = System.currentTimeMillis();
            while (true) {
                if (listener.isCancelled()) {
                    cancelled = true;
                    break;
                }
                try {
                    if (process.waitFor(POLL_MS, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                } catch (InterruptedException exc) {
                    interrupted = true;
                    break;
                }
                long now = System.currentTimeMillis();
                if (now - lastHeartbeat >= HEARTBEAT_MS) {
                    listener.heartbeat();
                    lastHeartbeat = now;
                }
            }
            if ((cancelled || interrupted) &&
                    !stopChild(child, terminateWaitMs)) {
                throw new ChildNotReapedException(stage, child, null);
            }
            int exit = awaitExit(child, process, drainer, terminateWaitMs);
            if (exit < 0 && child.isAlive()) {
                throw new ChildNotReapedException(stage, child, null);
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
                return new ExtractionEngine.ToolResult(exit, true);
            }
            IOException logFailure = logError.get();
            if (logFailure != null) {
                throw new IOException("EXTRACTION_LOG_FAILED stage=" + stage,
                        logFailure);
            }
            return new ExtractionEngine.ToolResult(exit, cancelled);
        } catch (ChildNotReapedException exc) {
            throw exc;
        } catch (IOException | RuntimeException exc) {
            if (!stopChild(child, terminateWaitMs)) {
                throw new ChildNotReapedException(stage, child, exc);
            }
            join(drainer, terminateWaitMs);
            throw exc;
        } catch (Error err) {
            if (!stopChild(child, terminateWaitMs)) {
                throw new ChildNotReapedException(stage, child, err);
            }
            join(drainer, terminateWaitMs);
            throw err;
        }
    }

    private static int awaitExit(ExtractionLock.Child child,
                                 Process process, Thread drainer,
                                 long waitMs) {
        int exit = -1;
        try {
            if (child.isAlive() && !waitUntilExit(child, waitMs)) {
                try {
                    child.destroyForcibly();
                } catch (RuntimeException ignored) {
                }
                waitUntilExit(child, waitMs);
            }
            if (!process.isAlive()) {
                try {
                    exit = process.exitValue();
                } catch (IllegalThreadStateException ignored) {
                }
            }
        } catch (RuntimeException ignored) {
        }
        join(drainer, waitMs);
        if (drainer != null && drainer.isAlive()) {
            try {
                process.getInputStream().close();
            } catch (IOException | RuntimeException ignored) {
            }
            join(drainer, waitMs);
        }
        if (exit < 0 && !process.isAlive()) {
            try {
                exit = process.exitValue();
            } catch (IllegalThreadStateException ignored) {
            }
        }
        return exit;
    }

    private static void drain(Process process, Path logFile,
                              AtomicReference<IOException> error,
                              ExtractionEngine.Listener listener) {
        long written = 0L;
        long contentLimit = MAX_LOG_BYTES - TRUNCATED.length;
        boolean truncated = false;
        long kept = 0L;
        byte[] line = new byte[512];
        int lineLength = 0;
        boolean lineOverflow = false;
        try (InputStream in = process.getInputStream();
             OutputStream out = Files.newOutputStream(logFile,
                     StandardOpenOption.CREATE,
                     StandardOpenOption.TRUNCATE_EXISTING,
                     StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                for (int i = 0; i < read; i++) {
                    byte value = buffer[i];
                    if (value == '\n') {
                        if (!lineOverflow && lineLength > 0) {
                            scanProgressLine(line, lineLength, listener,
                                    error);
                            if (truncated && namesSource(line, lineLength) &&
                                    kept + lineLength + 1 <=
                                            MAX_KEPT_BYTES) {
                                out.write(line, 0, lineLength);
                                out.write('\n');
                                kept += lineLength + 1;
                            }
                        }
                        lineLength = 0;
                        lineOverflow = false;
                    } else if (lineLength < line.length) {
                        line[lineLength++] = value;
                    } else {
                        lineOverflow = true;
                    }
                }
                long room = contentLimit - written;
                int allowed = (int) Math.max(0L, Math.min(read, room));
                if (allowed > 0) {
                    out.write(buffer, 0, allowed);
                    written += allowed;
                }
                if (allowed < read && !truncated) {
                    truncated = true;
                    out.write(TRUNCATED);
                    written += TRUNCATED.length;
                }
                out.flush();
            }
        } catch (IOException exc) {
            try {
                if (process.isAlive()) {
                    error.compareAndSet(null, exc);
                }
            } catch (RuntimeException ignored) {
                error.compareAndSet(null, exc);
            }
        }
    }

    private static boolean namesSource(byte[] line, int length) {
        String start = SourceProblem.LINE_START;
        return length > start.length() && start.equals(new String(line, 0,
                start.length(), StandardCharsets.US_ASCII));
    }

    private static void scanProgressLine(byte[] buffer, int length,
                                         ExtractionEngine.Listener listener,
                                         AtomicReference<IOException> error) {
        int end = length;
        if (end > 0 && buffer[end - 1] == '\r') {
            end--;
        }
        if (end <= 0) {
            return;
        }
        String line = new String(buffer, 0, end,
                StandardCharsets.US_ASCII);
        if (!line.startsWith("COMPANION_MMAP_PROGRESS ")) {
            return;
        }
        String[] parts = line.split(" ", -1);
        if (parts.length != 8 ||
                !"COMPANION_MMAP_PROGRESS".equals(parts[0]) ||
                !"v1".equals(parts[1])) {
            return;
        }
        int mapId = token(parts[2], "map=");
        int done = token(parts[3], "done=");
        int total = token(parts[4], "total=");
        int generated = token(parts[5], "generated=");
        int skipped = token(parts[6], "skipped=");
        int reused = token(parts[7], "reused=");
        int max = 10000000;
        if (mapId < 0 || mapId > 1000000 || total < 0 || total > max ||
                done < 0 || done > total || generated < 0 ||
                skipped < 0 || reused < 0 || generated > max ||
                skipped > max || reused > max ||
                generated + skipped + reused != done) {
            return;
        }
        try {
            listener.mmapTileProgress(mapId, done, total, generated,
                    skipped, reused);
        } catch (RuntimeException exc) {
            error.compareAndSet(null, new IOException(
                    "EXTRACTION_PROGRESS_LISTENER", exc));
        }
    }

    private static int token(String value, String prefix) {
        if (value == null || !value.startsWith(prefix)) {
            return -1;
        }
        String digits = value.substring(prefix.length());
        if (digits.isEmpty() || digits.length() > 8) {
            return -1;
        }
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
        }
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException exc) {
            return -1;
        }
    }

    private static void join(Thread drainer, long timeoutMs) {
        if (drainer == null || timeoutMs <= 0L) {
            return;
        }
        long deadline = System.nanoTime() +
                TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        boolean interrupted = false;
        try {
            while (drainer.isAlive()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    return;
                }
                long millis = remaining / 1_000_000L;
                int nanos = (int) (remaining % 1_000_000L);
                if (millis <= 0L && nanos <= 0) {
                    return;
                }
                try {
                    drainer.join(millis, nanos);
                } catch (InterruptedException exc) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
