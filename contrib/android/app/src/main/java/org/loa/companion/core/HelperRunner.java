package org.loa.companion.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class HelperRunner {
    private static final int MAX_STREAM_BYTES = 2 * 1024 * 1024;
    private static final int MAX_STDIN_BYTES = 4096;

    public static final class Result {
        private static final java.util.regex.Pattern EMBEDDED_CODE =
                java.util.regex.Pattern.compile(
                        "(?:^|\\s)code=([A-Za-z0-9_]{1,64})(?:\\s|$)");
        public final int exitCode;
        public final boolean timedOut;
        public final String stdout;
        public final String stderr;

        Result(int exitCode, boolean timedOut, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.timedOut = timedOut;
            this.stdout = stdout;
            this.stderr = stderr;
        }

        public boolean ok() {
            return !timedOut && exitCode == 0;
        }

        public String errorCode() {
            String found = "";
            for (String line : stderr.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("CODE=") || trimmed.startsWith("code=")) {
                    String candidate = trimmed.substring(5);
                    if (candidate.matches("[A-Za-z0-9_]{1,64}")) {
                        found = candidate;
                    }
                }
                java.util.regex.Matcher matcher =
                        EMBEDDED_CODE.matcher(trimmed);
                while (matcher.find()) {
                    String candidate = matcher.group(1);
                    if (candidate.matches("[A-Za-z0-9_]{1,64}")) {
                        found = candidate;
                    }
                }
            }
            return found;
        }

        public String safeStage() {
            for (String line : stderr.split("\n")) {
                if (line.matches("DETAIL=stage=[a-z0-9_]{1,70}( errno=[A-Z0-9_]{1,24})?( numeric=[0-9]{1,5})?")) {
                    return " [" + line.substring(7) + "]";
                }
            }
            return "";
        }

        public String redactedSummary() {
            if (ok()) {
                return "ok";
            }
            StringBuilder out = new StringBuilder();
            if (timedOut) {
                out.append("timeout");
            } else {
                out.append("failed exit=").append(exitCode);
            }
            String code = errorCode();
            if (!code.isEmpty()) {
                out.append(" code=").append(code);
            }
            return out.toString() + safeStage();
        }
    }

    private HelperRunner() {
    }

    public static Result status(Path backendHelper, Path backendConfig)
            throws IOException {
        return status(backendHelper, backendConfig, Duration.ofSeconds(30));
    }

    public static Result status(Path backendHelper, Path backendConfig,
                                java.time.Duration timeout) throws IOException {
        return runBackend(backendHelper, backendConfig,
                new String[]{"status"}, timeout);
    }

    public static Result metrics(Path backendHelper, Path backendConfig)
            throws IOException {
        return metrics(backendHelper, backendConfig, Duration.ofSeconds(30));
    }

    public static Result metrics(Path backendHelper, Path backendConfig,
                                 java.time.Duration timeout) throws IOException {
        return runBackend(backendHelper, backendConfig,
                new String[]{"metrics"}, timeout);
    }

    public static Result readiness(Path backendHelper, Path backendConfig)
            throws IOException {
        return readiness(backendHelper, backendConfig,
                java.time.Duration.ofSeconds(90));
    }

    public static Result readiness(Path backendHelper, Path backendConfig,
                                   java.time.Duration timeout) throws IOException {
        return runBackend(backendHelper, backendConfig,
                new String[]{"readiness"}, timeout);
    }

    public static Result start(Path backendHelper, Path backendConfig,
                               java.time.Duration timeout) throws IOException {
        return start(backendHelper, backendConfig, timeout, false);
    }

    public static Result start(Path backendHelper, Path backendConfig,
                               java.time.Duration timeout,
                               boolean allowPending) throws IOException {
        return runBackend(backendHelper, backendConfig,
                allowPending ? new String[]{"start", "explicit"} :
                        new String[]{"start"}, timeout);
    }

    public static Result prepare(Path backendHelper, Path backendConfig,
                                 java.time.Duration timeout,
                                 boolean allowPending) throws IOException {
        return runBackend(backendHelper, backendConfig,
                allowPending ? new String[]{"prepare", "explicit"} :
                        new String[]{"prepare"}, timeout);
    }

    public static Result stop(Path backendHelper, Path backendConfig,
                              Integer timeoutSeconds) throws IOException {
        if (timeoutSeconds == null) {
            return stopDefault(backendHelper, backendConfig);
        }
        if (timeoutSeconds < 1 || timeoutSeconds > 120) {
            throw new IOException("INVALID_STOP_TIMEOUT");
        }
        return runBackend(backendHelper, backendConfig,
                new String[]{"stop", Integer.toString(timeoutSeconds)},
                java.time.Duration.ofSeconds(timeoutSeconds + 45L));
    }

    public static Result stopDefault(Path backendHelper, Path backendConfig)
            throws IOException {
        return stopDefault(backendHelper, backendConfig,
                java.time.Duration.ofSeconds(150));
    }

    public static Result stopDefault(Path backendHelper, Path backendConfig,
                                     java.time.Duration timeout) throws IOException {
        return runBackend(backendHelper, backendConfig,
                new String[]{"stop", "default"}, timeout);
    }

    private static Result runBackend(Path backendHelper, Path backendConfig,
                                     String[] args, java.time.Duration timeout)
            throws IOException {
        requireExecutable(backendHelper, "BACKEND_HELPER");
        Path config = requireAbsFile(backendConfig, "BACKEND_CONFIG");
        List<String> argv = new ArrayList<>();
        argv.add(backendHelper.toAbsolutePath().normalize().toString());
        for (String arg : args) {
            argv.add(arg);
        }
        return runProcess(argv, backendEnv(config), timeout);
    }

    static Map<String, String> backendEnv(Path config) {
        java.util.Map<String, String> env =
                new java.util.LinkedHashMap<>(System.getenv());
        env.put("COMPANION_BACKEND_CONFIG", config.toString());
        Path configDir = config.getParent();
        if (configDir != null && configDir.getParent() != null) {
            Path appFiles = configDir.getParent();
            env.put("MYSQL_UNIX_PORT",
                    appFiles.resolve("run").resolve("db.sock").toString());
            env.put("TMPDIR", appFiles.resolve("db").resolve("tmp").toString());
            env.put("HOME", appFiles.toString());
        }
        env.remove("LD_PRELOAD");
        return env;
    }

    private static boolean waitMonitored(Process process, long timeoutMillis,
                                         Monitor monitor)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() +
                TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        for (;;) {
            long left = TimeUnit.NANOSECONDS.toMillis(
                    deadline - System.nanoTime());
            if (process.waitFor(Math.max(0L, Math.min(1000L, left)),
                    TimeUnit.MILLISECONDS)) {
                return true;
            }
            if (left <= 0L) {
                return false;
            }
            try {
                monitor.check();
            } catch (IOException | RuntimeException exc) {
                // Reaped before returning, so its locks are free for a retry.
                process.destroyForcibly();
                process.waitFor(30, TimeUnit.SECONDS);
                throw exc;
            }
        }
    }

    public static Result runProcess(List<String> argv, Map<String, String> env,
                                    java.time.Duration timeout) throws IOException {
        return runProcess(argv, env, timeout, null);
    }

    public static Result runProcess(List<String> argv, Map<String, String> env,
                                    java.time.Duration timeout, byte[] stdin)
            throws IOException {
        return runProcess(argv, env, timeout, stdin, null);
    }

    /** Called about once a second while a helper runs; throwing stops it. */
    public interface Monitor {
        void check() throws IOException;

        /** On the reader thread. These lines are not part of the output. */
        default void progress(StagingProgress progress) {
        }
    }

    public static Result runProcess(List<String> argv, Map<String, String> env,
                                    java.time.Duration timeout, byte[] stdin,
                                    Monitor monitor) throws IOException {
        if (argv == null || argv.isEmpty()) {
            throw new IOException("EMPTY_ARGV");
        }
        if (stdin != null && stdin.length > MAX_STDIN_BYTES) {
            throw new IOException("STDIN_TOO_LARGE");
        }
        if (timeout == null || timeout.isNegative() || timeout.isZero() ||
                timeout.toMillis() < 1 || timeout.toMillis() > 7_200_000L) {
            throw new IOException("INVALID_TIMEOUT");
        }
        for (String arg : argv) {
            if (arg == null || arg.indexOf('\n') >= 0 || arg.indexOf('\r') >= 0 ||
                    arg.indexOf('\0') >= 0) {
                throw new IOException("INVALID_ARGUMENT");
            }
        }
        ProcessBuilder builder = new ProcessBuilder(argv);
        if (env != null) {
            builder.environment().clear();
            builder.environment().putAll(env);
        }
        Process process;
        try {
            process = builder.start();
        } catch (IOException exc) {
            throw new IOException("HELPER_EXEC_FAILED", exc);
        }
        StreamDrain outDrain = new StreamDrain(process.getInputStream(),
                monitor);
        StreamDrain errDrain = new StreamDrain(process.getErrorStream(), null);
        Thread outThread = new Thread(outDrain, "companion-helper-stdout");
        Thread errThread = new Thread(errDrain, "companion-helper-stderr");
        outThread.setDaemon(true);
        errThread.setDaemon(true);
        outThread.start();
        errThread.start();
        try (OutputStream input = process.getOutputStream()) {
            if (stdin != null) {
                input.write(stdin);
                input.flush();
            }
        } catch (IOException ignored) {
            // Helper may exit before consuming optional private stdin.
        }
        boolean finished;
        try {
            finished = monitor == null ?
                    process.waitFor(timeout.toMillis(),
                            TimeUnit.MILLISECONDS) :
                    waitMonitored(process, timeout.toMillis(), monitor);
        } catch (InterruptedException exc) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("HELPER_INTERRUPTED", exc);
        }
        if (!finished) {
            process.destroyForcibly();
            try {
                process.waitFor(1, TimeUnit.SECONDS);
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
            }
            try {
                process.getInputStream().close();
            } catch (IOException ignored) {
            }
            try {
                process.getErrorStream().close();
            } catch (IOException ignored) {
            }
        }
        joinQuietly(outThread, finished ? 5000 : 500);
        joinQuietly(errThread, finished ? 5000 : 500);
        int exit = finished ? process.exitValue() : -1;
        return new Result(exit, !finished, outDrain.text(), errDrain.text());
    }

    public static void requireExecutable(Path path, String label) throws IOException {
        if (path == null) {
            throw new IOException(label + "_NULL");
        }
        Path absolute = path.toAbsolutePath().normalize();
        if (!Files.isRegularFile(absolute) || Files.isSymbolicLink(absolute)) {
            throw new IOException(label + "_MISSING");
        }
        if (!Files.isExecutable(absolute)) {
            throw new IOException(label + "_NOT_EXECUTABLE");
        }
    }

    public static Path requireAbsFile(Path path, String label) throws IOException {
        if (path == null) {
            throw new IOException(label + "_NULL");
        }
        Path absolute = path.toAbsolutePath().normalize();
        if (!absolute.isAbsolute() || !Files.isRegularFile(absolute) ||
                Files.isSymbolicLink(absolute)) {
            throw new IOException(label + "_MISSING");
        }
        return absolute;
    }

    private static void joinQuietly(Thread thread, long timeoutMillis) {
        try {
            thread.join(timeoutMillis);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class StreamDrain implements Runnable {
        private static final int MAX_PROGRESS_LINE = 256;

        private final InputStream input;
        private final Monitor monitor;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private boolean truncated = false;

        StreamDrain(InputStream input, Monitor monitor) {
            this.input = input;
            this.monitor = monitor;
        }

        @Override
        public void run() {
            byte[] chunk = new byte[8192];
            try (InputStream stream = input) {
                while (true) {
                    int read = stream.read(chunk);
                    if (read < 0) {
                        break;
                    }
                    if (monitor == null) {
                        keep(chunk, read);
                    } else {
                        split(chunk, read);
                    }
                }
            } catch (IOException ignored) {
                // Stream closes on process exit or forced termination.
            }
            keepLine();
        }

        private void keep(byte[] bytes, int count) {
            synchronized (buffer) {
                int room = MAX_STREAM_BYTES - buffer.size();
                if (room > 0) {
                    buffer.write(bytes, 0, Math.min(count, room));
                }
                if (count > room) {
                    truncated = true;
                }
            }
        }

        private void keepLine() {
            byte[] bytes = line.toByteArray();
            line.reset();
            keep(bytes, bytes.length);
        }

        /** Hands progress lines on; hours of them must not fill the buffer. */
        private void split(byte[] bytes, int count) {
            for (int i = 0; i < count; i++) {
                if (bytes[i] == '\n') {
                    StagingProgress progress = StagingProgress.parse(new String(
                            line.toByteArray(), StandardCharsets.UTF_8));
                    if (progress != null) {
                        line.reset();
                        try {
                            monitor.progress(progress);
                        } catch (RuntimeException ignored) {
                            // Display only; the helper's output must go on.
                        }
                        continue;
                    }
                }
                line.write(bytes[i]);
                if (bytes[i] == '\n' || line.size() > MAX_PROGRESS_LINE) {
                    keepLine();
                }
            }
        }

        String text() {
            synchronized (buffer) {
                byte[] bytes = buffer.toByteArray();
                String text = new String(bytes, StandardCharsets.UTF_8);
                return truncated ? text + "\n[truncated]\n" : text;
            }
        }
    }
}
