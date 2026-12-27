package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Persists bounded extraction UI status across activity and process restarts. */
public final class ExtractionStatusStore {
    public static final String FORMAT = "loa-extraction-status/v3";
    public static final String CONTROL_NONE = "NONE";
    public static final String CONTROL_PAUSE = "PAUSE";
    public static final String CONTROL_CANCEL = "CANCEL";

    private static final long MAX_BYTES = 4096L;
    private static final int MAX_REASON = 240;
    private static final SecureRandom RANDOM = new SecureRandom();

    public static final class Stored {
        public final String runId;
        public final long runSeq;
        public final String state;
        public final String control;
        public final String attempt;
        public final String reason;
        public final boolean legacy;

        Stored(String runId, long runSeq, String state, String control,
               String attempt, String reason, boolean legacy) {
            this.runId = runId;
            this.runSeq = runSeq;
            this.state = state;
            this.control = control;
            this.attempt = attempt;
            this.reason = reason;
            this.legacy = legacy;
        }
    }

    private ExtractionStatusStore() {
    }

    public static Stored read(Path path) throws IOException {
        if (path == null) {
            throw new IOException("EXTRACTION_STATUS_NULL");
        }
        if (Files.isSymbolicLink(path)) {
            throw new IOException("EXTRACTION_STATUS_UNSAFE");
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(path) > MAX_BYTES) {
            throw new IOException("EXTRACTION_STATUS_UNSAFE");
        }
        List<String> lines = Files.readAllLines(path,
                StandardCharsets.UTF_8);
        if (lines.isEmpty()) {
            throw new IOException("EXTRACTION_STATUS_INVALID");
        }
        if (lines.get(0).startsWith("format=")) {
            return readV3(lines);
        }
        return readLegacy(lines);
    }

    private static Stored readLegacy(List<String> lines) throws IOException {
        if (lines.size() > 2) {
            throw new IOException("EXTRACTION_STATUS_INVALID");
        }
        String state = lines.get(0).trim();
        if (!validState(state)) {
            throw new IOException("EXTRACTION_STATUS_INVALID");
        }
        String reason = lines.size() == 2 ?
                cleanReason(lines.get(1)) : "";
        return new Stored("", 0L, state, CONTROL_NONE, "", reason, true);
    }

    private static Stored readV3(List<String> lines) throws IOException {
        Map<String, String> fields = new HashMap<>();
        for (String line : lines) {
            int eq = line.indexOf('=');
            if (eq <= 0) {
                throw new IOException("EXTRACTION_STATUS_INVALID");
            }
            String key = line.substring(0, eq);
            String value = line.substring(eq + 1);
            if (fields.put(key, value) != null) {
                throw new IOException("EXTRACTION_STATUS_INVALID");
            }
        }
        if (fields.size() != 7 ||
                !FORMAT.equals(fields.get("format"))) {
            throw new IOException("EXTRACTION_STATUS_INVALID");
        }
        String state = fields.get("state");
        String control = fields.get("control");
        String runId = fields.get("run_id");
        String attempt = fields.get("attempt");
        if (!validState(state) || !validControl(control) ||
                !validRunId(runId) || attempt == null ||
                !validAttempt(state, attempt)) {
            throw new IOException("EXTRACTION_STATUS_INVALID");
        }
        long runSeq = parseSeq(fields.get("run_seq"));
        if (!ExtractionAvailability.RUNNING.equals(state) &&
                !CONTROL_NONE.equals(control)) {
            throw new IOException("EXTRACTION_STATUS_INVALID");
        }
        String reason = fields.containsKey("reason") ?
                cleanReason(fields.get("reason")) : null;
        if (reason == null) {
            throw new IOException("EXTRACTION_STATUS_INVALID");
        }
        return new Stored(runId, runSeq, state, control, attempt, reason,
                false);
    }

    public static void write(Path path, String state, String reason)
            throws IOException {
        String normalized = state == null ? "" : state.trim();
        if (!validState(normalized)) {
            throw new IOException("EXTRACTION_STATUS_INVALID");
        }
        String runId = randomRunId();
        String attempt = ExtractionAvailability.AVAILABLE.equals(normalized) ||
                ExtractionAvailability.QUEUED.equals(normalized) ?
                "" : runId;
        write(path, new Stored(runId, 1L, normalized, CONTROL_NONE,
                attempt, reason, false));
    }

    public static void write(Path path, Stored stored) throws IOException {
        if (path == null) {
            throw new IOException("EXTRACTION_STATUS_NULL");
        }
        if (stored == null) {
            throw new IOException("EXTRACTION_STATUS_INVALID");
        }
        String state = stored.state == null ? "" :
                stored.state.trim();
        String control = stored.control == null ? "" :
                stored.control.trim();
        String attempt = stored.attempt == null ? "" :
                stored.attempt.trim();
        if (!validState(state) || !validControl(control) ||
                !validRunId(stored.runId) || stored.runSeq <= 0L ||
                !validAttempt(state, attempt) ||
                (!ExtractionAvailability.RUNNING.equals(state) &&
                        !CONTROL_NONE.equals(control))) {
            throw new IOException("EXTRACTION_STATUS_INVALID");
        }
        String cleaned = cleanReason(stored.reason);
        String text = "format=" + FORMAT + "\n" +
                "run_id=" + stored.runId + "\n" +
                "run_seq=" + stored.runSeq + "\n" +
                "state=" + state + "\n" +
                "control=" + control + "\n" +
                "attempt=" + attempt + "\n" +
                "reason=" + cleaned + "\n";
        FileModes.writeAtomic(path,
                text.getBytes(StandardCharsets.UTF_8));
    }

    public static void clear(Path path) throws IOException {
        if (path == null) {
            throw new IOException("EXTRACTION_STATUS_NULL");
        }
        if (Files.isSymbolicLink(path)) {
            throw new IOException("EXTRACTION_STATUS_UNSAFE");
        }
        Files.deleteIfExists(path);
    }

    public static boolean validRunId(String runId) {
        return runId != null && runId.matches("[0-9a-f]{16}");
    }

    public static boolean validControl(String control) {
        return CONTROL_NONE.equals(control) || CONTROL_PAUSE.equals(control) ||
                CONTROL_CANCEL.equals(control);
    }

    static String randomRunId() {
        byte[] bytes = new byte[8];
        RANDOM.nextBytes(bytes);
        StringBuilder out = new StringBuilder(16);
        for (byte value : bytes) {
            out.append(Character.forDigit((value >>> 4) & 0x0f, 16));
            out.append(Character.forDigit(value & 0x0f, 16));
        }
        return out.toString();
    }

    private static boolean validState(String state) {
        return ExtractionAvailability.AVAILABLE.equals(state) ||
                ExtractionAvailability.RUNNING.equals(state) ||
                ExtractionAvailability.PAUSED.equals(state) ||
                ExtractionAvailability.FAILED.equals(state) ||
                ExtractionAvailability.COMPLETED.equals(state) ||
                ExtractionAvailability.QUEUED.equals(state);
    }

    private static boolean validAttempt(String state, String attempt) {
        if (ExtractionAvailability.AVAILABLE.equals(state) ||
                ExtractionAvailability.QUEUED.equals(state) ||
                ExtractionAvailability.FAILED.equals(state) ||
                ExtractionAvailability.COMPLETED.equals(state)) {
            return attempt.isEmpty() ||
                    (attempt.matches("[A-Za-z0-9._-]{1,64}") &&
                            !".".equals(attempt) && !"..".equals(attempt));
        }
        return attempt.matches("[A-Za-z0-9._-]{1,64}") &&
                !".".equals(attempt) && !"..".equals(attempt);
    }

    private static long parseSeq(String raw) throws IOException {
        if (raw == null || raw.isEmpty()) {
            throw new IOException("EXTRACTION_STATUS_INVALID");
        }
        try {
            long value = Long.parseLong(raw);
            if (value <= 0L) {
                throw new IOException("EXTRACTION_STATUS_INVALID");
            }
            return value;
        } catch (NumberFormatException exc) {
            throw new IOException("EXTRACTION_STATUS_INVALID", exc);
        }
    }

    private static String cleanReason(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.length() > MAX_REASON) {
            trimmed = trimmed.substring(0, MAX_REASON);
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c >= 32 && c != 127) {
                out.append(c);
            }
        }
        return out.toString().trim();
    }
}
