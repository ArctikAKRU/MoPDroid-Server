package org.loa.companion.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class ImportProgress {
    public static final String FILE_NAME = "import-progress.txt";
    public static final String FORMAT_PREFIX = "loa-import-progress/v";
    public static final String FORMAT = "loa-import-progress/v1";

    public static final String STATE_RUNNING = "running";
    public static final String STATE_FAILED = "failed";
    public static final String STATE_CANCELLED = "cancelled";
    public static final String STATE_COMPLETED = "completed";

    public static final String ROUTE_DATA = "data";
    public static final String ROUTE_ORIGINAL = "original";

    public static final String STAGE_PREFLIGHT = "preflight";
    public static final String STAGE_COPY = "copy";
    public static final String STAGE_MANIFEST = "manifest";
    public static final String STAGE_STAGE = "stage";
    public static final String STAGE_CLEANUP = "cleanup";
    public static final String STAGE_DATABASE = "database";
    public static final String STAGE_RECHECK = "recheck";
    public static final String STAGE_VERIFY = "verify";
    public static final String STAGE_PERSIST = "persist";
    public static final String STAGE_COMPLETE = "complete";

    private static final String[] DATA_STAGES = new String[]{
            STAGE_PREFLIGHT, STAGE_COPY, STAGE_MANIFEST, STAGE_STAGE,
            STAGE_CLEANUP, STAGE_DATABASE, STAGE_COMPLETE
    };
    private static final int[] DATA_WEIGHTS = new int[]{
            2, 38, 18, 22, 5, 15, 0
    };
    private static final String[] ORIGINAL_STAGES = new String[]{
            STAGE_PREFLIGHT, STAGE_COPY, STAGE_RECHECK, STAGE_VERIFY,
            STAGE_PERSIST, STAGE_COMPLETE
    };
    private static final int[] ORIGINAL_WEIGHTS = new int[]{
            3, 42, 10, 25, 20, 0
    };

    private static final int MAX_BYTES = 4096;
    private static final int MAX_MESSAGE = 160;
    private static final int MAX_UNITS = 10000000;

    public final String runId;
    public final long runSeq;
    public final String route;
    public final String locale;
    public final String state;
    public final String stage;
    public final int stageDone;
    public final int stageTotal;
    public final int overallPercent;
    public final long updatedAtMillis;
    public final String code;
    public final String message;

    private ImportProgress(String runId, long runSeq, String route,
                           String locale, String state, String stage,
                           int stageDone, int stageTotal,
                           int overallPercent, long updatedAtMillis,
                           String code, String message) {
        this.runId = runId;
        this.runSeq = runSeq;
        this.route = route;
        this.locale = locale;
        this.state = state;
        this.stage = stage;
        this.stageDone = stageDone;
        this.stageTotal = stageTotal;
        this.overallPercent = overallPercent;
        this.updatedAtMillis = updatedAtMillis;
        this.code = code;
        this.message = message;
    }

    public static ImportProgress initial(String runId, long runSeq,
                                         String route, String locale,
                                         long nowMillis) throws IOException {
        if (!validRunId(runId) || runSeq <= 0L || !validRoute(route)) {
            throw new IOException("IMPORT_PROGRESS_INVALID");
        }
        return new ImportProgress(runId, runSeq, route,
                cleanLocale(locale), STATE_RUNNING, STAGE_PREFLIGHT,
                0, -1, -1, Math.max(0L, nowMillis), "",
                "Checking import source");
    }

    public ImportProgress advance(String stageKey, int done, int total,
                                  String nextMessage, long nowMillis)
            throws IOException {
        if (!STATE_RUNNING.equals(state)) {
            throw new IOException("IMPORT_PROGRESS_NOT_RUNNING");
        }
        if (STAGE_COMPLETE.equals(stageKey)) {
            throw new IOException("IMPORT_PROGRESS_STAGE_ORDER");
        }
        int index = stageIndex(route, stageKey);
        int current = stageIndex(route, stage);
        if (index < 0 || current < 0) {
            throw new IOException("IMPORT_PROGRESS_INVALID");
        }
        if (index < current || index > current + 1) {
            throw new IOException("IMPORT_PROGRESS_STAGE_ORDER");
        }
        int safeTotal = total <= 0 ? -1 :
                Math.min(total, MAX_UNITS);
        int safeDone = Math.max(0, Math.min(done, MAX_UNITS));
        if (safeTotal > 0) {
            safeDone = Math.min(safeDone, safeTotal);
        }
        if (index == current) {
            if (safeTotal > 0 && stageTotal <= 0) {
                // The operation finished and supplied its final total.
            } else if (safeTotal <= 0 && stageTotal > 0) {
                safeTotal = stageTotal;
                safeDone = Math.min(safeDone, safeTotal);
            } else {
                safeDone = Math.max(safeDone, stageDone);
                if (safeTotal > 0 && stageTotal > 0) {
                    safeTotal = Math.max(safeTotal, stageTotal);
                }
            }
        }
        int overall = overallFor(route, stageKey, safeDone, safeTotal);
        if (overall >= 100) {
            overall = 99;
        }
        return new ImportProgress(runId, runSeq, route, locale,
                STATE_RUNNING, stageKey, safeDone, safeTotal, overall,
                Math.max(updatedAtMillis, Math.max(0L, nowMillis)), code,
                cleanMessage(nextMessage));
    }

    public ImportProgress withMessage(String nextMessage,
                                      long nowMillis) {
        return new ImportProgress(runId, runSeq, route, locale, state,
                stage, stageDone, stageTotal, overallPercent,
                Math.max(updatedAtMillis, Math.max(0L, nowMillis)), code,
                cleanMessage(nextMessage));
    }

    public ImportProgress rebind(String nextRunId, long nextSeq,
                                 long nowMillis) throws IOException {
        if (!validRunId(nextRunId) || nextSeq <= 0L) {
            throw new IOException("IMPORT_PROGRESS_INVALID");
        }
        if (STATE_COMPLETED.equals(state)) {
            throw new IOException("IMPORT_PROGRESS_COMPLETE");
        }
        int percent = overallPercent >= 0 && overallPercent < 100 ?
                overallPercent : -1;
        String next = "Resuming interrupted import: checking saved stages" +
                (percent >= 0 ?
                        "; earlier progress was " + percent + "%" : "");
        return new ImportProgress(nextRunId, nextSeq, route, locale,
                STATE_RUNNING, stage, stageDone, stageTotal, percent,
                Math.max(updatedAtMillis, Math.max(0L, nowMillis)), "",
                cleanMessage(next));
    }

    public ImportProgress restartStage(String stageKey, String reason,
                                       long nowMillis) throws IOException {
        if (!STATE_RUNNING.equals(state)) {
            throw new IOException("IMPORT_PROGRESS_NOT_RUNNING");
        }
        int target = stageIndex(route, stageKey);
        int current = stageIndex(route, stage);
        if (target < 0 || current < 0) {
            throw new IOException("IMPORT_PROGRESS_INVALID");
        }
        if (STAGE_COMPLETE.equals(stageKey) || target > current) {
            throw new IOException("IMPORT_PROGRESS_STAGE_ORDER");
        }
        return new ImportProgress(runId, runSeq, route, locale,
                STATE_RUNNING, stageKey, 0, -1, -1,
                Math.max(updatedAtMillis, Math.max(0L, nowMillis)), "",
                cleanMessage(reason));
    }

    public ImportProgress fail(String outcomeCode, String nextMessage,
                               long nowMillis) {
        String safeCode = cleanCode(outcomeCode);
        String nextState = "CANCELLED".equals(safeCode) ?
                STATE_CANCELLED : STATE_FAILED;
        int percent = overallPercent >= 100 ? 99 : overallPercent;
        return new ImportProgress(runId, runSeq, route, locale, nextState,
                stage, stageDone, stageTotal, percent,
                Math.max(updatedAtMillis, Math.max(0L, nowMillis)),
                safeCode, cleanMessage(nextMessage));
    }

    public ImportProgress complete(long nowMillis) throws IOException {
        if (!STATE_RUNNING.equals(state)) {
            throw new IOException("IMPORT_PROGRESS_NOT_RUNNING");
        }
        boolean ready;
        if (ROUTE_DATA.equals(route)) {
            ready = STAGE_DATABASE.equals(stage) && stageTotal > 0 &&
                    stageDone >= stageTotal;
        } else {
            ready = STAGE_PERSIST.equals(stage) && stageTotal > 0 &&
                    stageDone >= stageTotal;
        }
        if (!ready) {
            throw new IOException("IMPORT_PROGRESS_INCOMPLETE");
        }
        return new ImportProgress(runId, runSeq, route, locale,
                STATE_COMPLETED, STAGE_COMPLETE, 1, 1, 100,
                Math.max(updatedAtMillis, Math.max(0L, nowMillis)), "",
                "Import complete");
    }

    public boolean stageComplete(String stageKey) {
        int target = stageIndex(route, stageKey);
        int current = stageIndex(route, stage);
        if (target < 0 || current < 0) {
            return false;
        }
        if (current > target) {
            return true;
        }
        return current == target && stageTotal > 0 &&
                stageDone >= stageTotal;
    }

    public static boolean validRunId(String value) {
        return value != null && value.matches("[0-9a-f]{8,32}");
    }

    public static boolean validRoute(String value) {
        return ROUTE_DATA.equals(value) || ROUTE_ORIGINAL.equals(value);
    }

    public static String[] stagesFor(String route) {
        if (ROUTE_DATA.equals(route)) {
            return DATA_STAGES.clone();
        }
        if (ROUTE_ORIGINAL.equals(route)) {
            return ORIGINAL_STAGES.clone();
        }
        return new String[0];
    }

    public static int stageIndex(String route, String stageKey) {
        String[] stages = stagesFor(route);
        for (int i = 0; i < stages.length; i++) {
            if (stages[i].equals(stageKey)) {
                return i;
            }
        }
        return -1;
    }

    private static int[] weightsFor(String route) {
        if (ROUTE_DATA.equals(route)) {
            return DATA_WEIGHTS;
        }
        if (ROUTE_ORIGINAL.equals(route)) {
            return ORIGINAL_WEIGHTS;
        }
        return new int[0];
    }

    private static int overallFor(String route, String stageKey,
                                  int done, int total) {
        if (total <= 0) {
            return -1;
        }
        String[] stages = stagesFor(route);
        int[] weights = weightsFor(route);
        int index = stageIndex(route, stageKey);
        if (index < 0 || index >= weights.length) {
            return -1;
        }
        int before = 0;
        for (int i = 0; i < index; i++) {
            before += weights[i];
        }
        int fraction = done >= total ? weights[index] :
                (int) (weights[index] * (long) done / total);
        return Math.max(0, Math.min(100, before + fraction));
    }

    public static void write(Path path, ImportProgress progress)
            throws IOException {
        if (path == null || progress == null) {
            throw new IOException("IMPORT_PROGRESS_NULL");
        }
        if (!validRunId(progress.runId) || progress.runSeq <= 0L ||
                !validRoute(progress.route) || !validState(progress.state) ||
                stageIndex(progress.route, progress.stage) < 0 ||
                !validLocale(progress.locale)) {
            throw new IOException("IMPORT_PROGRESS_INVALID");
        }
        if (STATE_COMPLETED.equals(progress.state)) {
            if (!STAGE_COMPLETE.equals(progress.stage) ||
                    progress.overallPercent != 100 ||
                    progress.stageDone != 1 || progress.stageTotal != 1) {
                throw new IOException("IMPORT_PROGRESS_INVALID");
            }
        } else if (STAGE_COMPLETE.equals(progress.stage) ||
                progress.overallPercent > 99) {
            throw new IOException("IMPORT_PROGRESS_INVALID");
        }
        FileModes.requireNotSymlink(path);
        StringBuilder out = new StringBuilder();
        out.append("format=").append(FORMAT).append('\n');
        out.append("run_id=").append(progress.runId).append('\n');
        out.append("run_seq=").append(progress.runSeq).append('\n');
        out.append("route=").append(progress.route).append('\n');
        out.append("locale=").append(progress.locale).append('\n');
        out.append("state=").append(progress.state).append('\n');
        out.append("stage=").append(progress.stage).append('\n');
        out.append("stage_done=").append(progress.stageDone).append('\n');
        out.append("stage_total=").append(progress.stageTotal).append('\n');
        out.append("overall_percent=").append(progress.overallPercent)
                .append('\n');
        out.append("updated_at=").append(progress.updatedAtMillis)
                .append('\n');
        out.append("code=").append(progress.code).append('\n');
        out.append("message=").append(progress.message).append('\n');
        byte[] data = out.toString().getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_BYTES) {
            throw new IOException("IMPORT_PROGRESS_TOO_LARGE");
        }
        FileModes.writeAtomic(path, data);
    }

    static final class FormatException extends IOException {
        FormatException(String message) {
            super(message);
        }

        FormatException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    static final class UnsupportedVersionException extends IOException {
        UnsupportedVersionException(String message) {
            super(message);
        }
    }

    static byte[] readBounded(Path path) throws IOException {
        if (path == null) {
            throw new IOException("IMPORT_PROGRESS_NULL");
        }
        try {
            if (Files.isSymbolicLink(path)) {
                throw new IOException("IMPORT_PROGRESS_UNSAFE");
            }
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("IMPORT_PROGRESS_MISSING");
            }
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("IMPORT_PROGRESS_UNSAFE");
            }
            if (Files.size(path) > MAX_BYTES) {
                throw new IOException("IMPORT_PROGRESS_TOO_LARGE");
            }
            byte[] data = Files.readAllBytes(path);
            if (data.length > MAX_BYTES) {
                throw new IOException("IMPORT_PROGRESS_TOO_LARGE");
            }
            return data;
        } catch (IOException exc) {
            String message = exc.getMessage();
            if (message != null &&
                    message.startsWith("IMPORT_PROGRESS_")) {
                throw exc;
            }
            throw new IOException("IMPORT_PROGRESS_READ_FAILED", exc);
        } catch (SecurityException exc) {
            throw new IOException("IMPORT_PROGRESS_READ_FAILED", exc);
        }
    }

    public static ImportProgress read(Path path) throws IOException {
        byte[] raw = readBounded(path);
        try {
            return parse(raw);
        } catch (UnsupportedVersionException exc) {
            throw new IOException("IMPORT_PROGRESS_UNSUPPORTED", exc);
        } catch (FormatException exc) {
            throw new IOException("IMPORT_PROGRESS_INVALID", exc);
        }
    }

    static ImportProgress parse(byte[] raw)
            throws FormatException, UnsupportedVersionException {
        if (raw == null || raw.length > MAX_BYTES) {
            throw new FormatException("IMPORT_PROGRESS_INVALID");
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException exc) {
            throw new FormatException("IMPORT_PROGRESS_INVALID", exc);
        }
        int firstEnd = text.indexOf('\n');
        String firstLine = firstEnd < 0 ? text :
                text.substring(0, firstEnd);
        if (firstLine.startsWith("format=" + FORMAT_PREFIX) &&
                !firstLine.equals("format=" + FORMAT)) {
            throw new UnsupportedVersionException(
                    "IMPORT_PROGRESS_UNSUPPORTED");
        }
        if (!text.endsWith("\n") || text.indexOf('\r') >= 0 ||
                text.indexOf('\0') >= 0) {
            throw new FormatException("IMPORT_PROGRESS_INVALID");
        }
        Map<String, String> fields = new HashMap<>();
        String[] lines = text.substring(0, text.length() - 1).split("\n", -1);
        if (lines.length != 13) {
            throw new FormatException("IMPORT_PROGRESS_INVALID");
        }
        for (String line : lines) {
            int eq = line.indexOf('=');
            if (eq <= 0) {
                throw new FormatException("IMPORT_PROGRESS_INVALID");
            }
            if (fields.put(line.substring(0, eq),
                    line.substring(eq + 1)) != null) {
                throw new FormatException("IMPORT_PROGRESS_INVALID");
            }
        }
        Set<String> expected = new HashSet<>(Arrays.asList(
                "format", "run_id", "run_seq", "route", "locale",
                "state", "stage", "stage_done", "stage_total",
                "overall_percent", "updated_at", "code", "message"));
        if (!fields.keySet().equals(expected) ||
                !FORMAT.equals(fields.get("format"))) {
            throw new FormatException("IMPORT_PROGRESS_INVALID");
        }
        String runId = fields.get("run_id");
        long runSeq = parseLong(fields.get("run_seq"), 1L,
                Long.MAX_VALUE);
        String route = fields.get("route");
        String locale = fields.get("locale");
        String state = fields.get("state");
        String stage = fields.get("stage");
        if (!validRunId(runId) || !validRoute(route) ||
                !validLocale(locale) || !validState(state) ||
                stageIndex(route, stage) < 0) {
            throw new FormatException("IMPORT_PROGRESS_INVALID");
        }
        int done = parseInt(fields.get("stage_done"), 0, MAX_UNITS);
        int total = parseInt(fields.get("stage_total"), -1, MAX_UNITS);
        if (total == 0 || (total > 0 && done > total) ||
                (total < 0 && total != -1)) {
            throw new FormatException("IMPORT_PROGRESS_INVALID");
        }
        int overall = parseInt(fields.get("overall_percent"), -1, 100);
        long updated = parseLong(fields.get("updated_at"), 0L,
                Long.MAX_VALUE);
        String code = fields.get("code");
        String message = fields.get("message");
        if (code.length() > 32 || message.length() > MAX_MESSAGE ||
                code.indexOf('\n') >= 0 || message.indexOf('\n') >= 0) {
            throw new FormatException("IMPORT_PROGRESS_INVALID");
        }
        if (STATE_COMPLETED.equals(state)) {
            if (!STAGE_COMPLETE.equals(stage) || overall != 100 ||
                    done != 1 || total != 1) {
                throw new FormatException("IMPORT_PROGRESS_INVALID");
            }
        } else if (STAGE_COMPLETE.equals(stage) || overall > 99) {
            throw new FormatException("IMPORT_PROGRESS_INVALID");
        }
        return new ImportProgress(runId, runSeq, route, locale, state,
                stage, done, total, overall, updated, code, message);
    }

    private static boolean validState(String state) {
        return STATE_RUNNING.equals(state) || STATE_FAILED.equals(state) ||
                STATE_CANCELLED.equals(state) ||
                STATE_COMPLETED.equals(state);
    }

    private static String cleanLocale(String locale) throws IOException {
        if (locale == null) {
            return "";
        }
        if (!validLocale(locale)) {
            throw new IOException("IMPORT_PROGRESS_INVALID");
        }
        return locale;
    }

    private static boolean validLocale(String locale) {
        return locale != null && locale.matches("[A-Za-z0-9_-]{0,32}");
    }

    private static String cleanCode(String code) {
        if (code == null) {
            return "FAILED";
        }
        String value = code.trim().toUpperCase().replaceAll(
                "[^A-Z0-9_]", "_");
        if (value.isEmpty()) {
            return "FAILED";
        }
        return value.length() > 32 ? value.substring(0, 32) : value;
    }

    private static String cleanMessage(String message) {
        if (message == null) {
            return "";
        }
        String value = message.replace('\r', ' ').replace('\n', ' ')
                .trim();
        if (value.length() > MAX_MESSAGE) {
            return value.substring(0, MAX_MESSAGE);
        }
        return value;
    }

    private static int parseInt(String value, int min, int max)
            throws FormatException {
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < min || parsed > max) {
                throw new FormatException("IMPORT_PROGRESS_INVALID");
            }
            return parsed;
        } catch (NumberFormatException exc) {
            throw new FormatException("IMPORT_PROGRESS_INVALID", exc);
        }
    }

    private static long parseLong(String value, long min, long max)
            throws FormatException {
        try {
            long parsed = Long.parseLong(value);
            if (parsed < min || parsed > max) {
                throw new FormatException("IMPORT_PROGRESS_INVALID");
            }
            return parsed;
        } catch (NumberFormatException exc) {
            throw new FormatException("IMPORT_PROGRESS_INVALID", exc);
        }
    }
}
