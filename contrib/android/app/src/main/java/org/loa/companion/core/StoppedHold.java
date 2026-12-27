package org.loa.companion.core;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Keeps a verified stopped server stopped until it is closed. The helper holds
 * the locks of the server; it lets go when its input ends, also when the app
 * is ended.
 */
public final class StoppedHold implements Closeable {
    private static final String HELD = "COMPANION_STOPPED_HELD";
    private static final int ANSWER_SECONDS = 60;

    private final Process process;

    private StoppedHold(Process process) {
        this.process = process;
    }

    public static StoppedHold acquire(Path backendHelper, Path backendConfig)
            throws IOException {
        HelperRunner.requireExecutable(backendHelper, "BACKEND_HELPER");
        Path config = HelperRunner.requireAbsFile(backendConfig,
                "BACKEND_CONFIG");
        ProcessBuilder builder = new ProcessBuilder(
                backendHelper.toAbsolutePath().normalize().toString(), "hold");
        builder.environment().clear();
        builder.environment().putAll(HelperRunner.backendEnv(config));
        // One line either way: held, or the code of the refusal.
        builder.redirectErrorStream(true);
        Process process;
        try {
            process = builder.start();
        } catch (IOException exc) {
            throw new IOException("HELPER_EXEC_FAILED", exc);
        }
        StoppedHold hold = new StoppedHold(process);
        String answer = "";
        try {
            answer = hold.answer();
        } finally {
            if (!HELD.equals(answer)) {
                process.destroyForcibly();
                hold.close();
            }
        }
        if (!HELD.equals(answer)) {
            throw new IOException(answer.matches("CODE=[A-Z0-9_]{1,64}") ?
                    answer.substring(5) : "RUNTIME_STATE_UNKNOWN");
        }
        return hold;
    }

    private String answer() throws IOException {
        FutureTask<String> line = new FutureTask<>(() -> new BufferedReader(
                new InputStreamReader(process.getInputStream(),
                        StandardCharsets.US_ASCII)).readLine());
        Thread reader = new Thread(line, "companion-hold");
        reader.setDaemon(true);
        reader.start();
        try {
            String text = line.get(ANSWER_SECONDS, TimeUnit.SECONDS);
            return text == null ? "" : text;
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            throw new IOException("HELPER_INTERRUPTED", exc);
        } catch (ExecutionException | TimeoutException exc) {
            return "";
        }
    }

    /** Right before something is changed. */
    public void verify() throws IOException {
        if (!process.isAlive()) {
            throw new IOException("RUNTIME_HOLD_LOST");
        }
    }

    @Override
    public void close() {
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // It has ended already.
        }
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException exc) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }
}
