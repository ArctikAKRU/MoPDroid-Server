package org.loa.companion.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Durable run identity, control and child-lock coordination for extraction. */
public final class ExtractionRunStore {
    private static final Object CONTROLLER = new Object();
    private static final String QUARANTINE_NAME =
            "extraction-progress.quarantine";
    private static final long MAX_QUARANTINE_BYTES = 4096L;
    private static final Pattern ATTEMPT_NAME =
            Pattern.compile("r-([1-9][0-9]{0,18})-([0-9a-f]{16})");

    private interface Locked<T> {
        T run() throws IOException;
    }

    private static final class Raw {
        final ExtractionStatusStore.Stored status;
        final boolean corrupt;
        final String error;

        Raw(ExtractionStatusStore.Stored status, boolean corrupt,
            String error) {
            this.status = status;
            this.corrupt = corrupt;
            this.error = error;
        }
    }

    public static final class Snapshot {
        public final ExtractionStatusStore.Stored status;
        public final ExtractionProgress progress;
        public final boolean corrupt;
        public final boolean childBusy;
        public final boolean parentBusy;
        public final String error;

        Snapshot(ExtractionStatusStore.Stored status,
                 ExtractionProgress progress, boolean corrupt,
                 boolean childBusy, boolean parentBusy, String error) {
            this.status = status;
            this.progress = progress;
            this.corrupt = corrupt;
            this.childBusy = childBusy;
            this.parentBusy = parentBusy;
            this.error = error;
        }
    }

    public static final class Run {
        public final String runId;
        public final long runSeq;
        public final String attempt;
        public final boolean resume;
        public final boolean thermalResume;
        public final int priorPercent;
        public final Path childLock;

        Run(String runId, long runSeq, String attempt, boolean resume,
            boolean thermalResume, int priorPercent, Path childLock) {
            this.runId = runId;
            this.runSeq = runSeq;
            this.attempt = attempt;
            this.resume = resume;
            this.thermalResume = thermalResume;
            this.priorPercent = priorPercent;
            this.childLock = childLock;
        }

        /** Workers for the MMaps; fewer after the phone got too hot. */
        public int workers() {
            return workersFor(thermalResume);
        }
    }

    private static int workersFor(boolean thermalResume) {
        return thermalResume ? 1 : 2;
    }

    public static final class Start {
        public final Run run;
        public final boolean cancelled;
        public final ExtractionStatusStore.Stored status;
        public final ExtractionProgress progress;

        Start(Run run, boolean cancelled,
              ExtractionStatusStore.Stored status,
              ExtractionProgress progress) {
            this.run = run;
            this.cancelled = cancelled;
            this.status = status;
            this.progress = progress;
        }
    }

    public static final class Transition {
        public final boolean accepted;
        public final boolean changed;
        public final boolean terminal;
        public final ExtractionStatusStore.Stored status;
        public final ExtractionProgress progress;

        Transition(boolean accepted, boolean changed, boolean terminal,
                   ExtractionStatusStore.Stored status,
                   ExtractionProgress progress) {
            this.accepted = accepted;
            this.changed = changed;
            this.terminal = terminal;
            this.status = status;
            this.progress = progress;
        }
    }

    public static final class Finish {
        public final boolean stale;
        public final boolean cancelled;
        public final boolean paused;
        public final ExtractionStatusStore.Stored status;
        public final ExtractionProgress progress;

        Finish(boolean stale, boolean cancelled, boolean paused,
               ExtractionStatusStore.Stored status,
               ExtractionProgress progress) {
            this.stale = stale;
            this.cancelled = cancelled;
            this.paused = paused;
            this.status = status;
            this.progress = progress;
        }
    }

    private ExtractionRunStore() {
    }

    public static Path attemptsDir(CompanionLayout layout) {
        return layout.stateDir().resolve("extraction-runs");
    }

    public static Path attemptDir(CompanionLayout layout, String attempt) {
        return attemptsDir(layout).resolve(attempt);
    }

    public static Path childLockPath(CompanionLayout layout, String attempt) {
        return attemptDir(layout, attempt).resolve("child.lock");
    }

    public static Snapshot read(CompanionLayout layout) {
        Raw raw = readRaw(layout);
        if (raw.corrupt) {
            return new Snapshot(null, null, true, false, false, raw.error);
        }
        ExtractionProgress prior;
        try {
            prior = matchProgress(raw.status, readProgressSafe(layout));
        } catch (IOException exc) {
            return new Snapshot(raw.status, null, true, false, false,
                    safeMessage(exc));
        }
        boolean childBusy = raw.status != null &&
                !raw.status.attempt.isEmpty() &&
                childLockBusy(layout, raw.status.attempt);
        return new Snapshot(raw.status, prior, false, childBusy, false, "");
    }

    public static Snapshot reconcileIfIdle(CompanionLayout layout, long now) {
        try {
            return withLock(layout, () -> reconcileLocked(layout, now));
        } catch (IOException exc) {
            return new Snapshot(null, null, true, false, false,
                    safeMessage(exc));
        }
    }

    private static Snapshot reconcileLocked(CompanionLayout layout, long now)
            throws IOException {
        Raw raw = readRaw(layout);
        if (raw.corrupt) {
            return new Snapshot(null, null, true, false, false, raw.error);
        }
        ExtractionStatusStore.Stored status = raw.status;
        ExtractionProgress prior = matchProgress(status,
                readProgressSafe(layout));
        boolean childBusy = status != null && !status.attempt.isEmpty() &&
                childLockBusy(layout, status.attempt);
        boolean parentBusy = parentLockBusy(layout);
        if (status != null && !status.legacy &&
                ExtractionAvailability.RUNNING.equals(status.state) &&
                !ExtractionStatusStore.CONTROL_NONE.equals(status.control) &&
                !childBusy && !parentBusy) {
            if (ExtractionStatusStore.CONTROL_CANCEL.equals(status.control)) {
                ExtractionProgress base = baseProgress(status, prior, now,
                        ExtractionProgress.UNKNOWN_FREE_BYTES);
                ExtractionProgress failed =
                    base.failedDelta(0L, now, "Cancelled");
                discardResumeState(layout);
                writeProgressQuiet(layout, failed);
                status = new ExtractionStatusStore.Stored(status.runId,
                        status.runSeq, ExtractionAvailability.FAILED,
                        ExtractionStatusStore.CONTROL_NONE, status.attempt,
                        "Cancelled", false);
                ExtractionStatusStore.write(layout.extractionStatusFile(),
                        status);
                return new Snapshot(status, failed, false, false, false, "");
            }
            if (ExtractionStatusStore.CONTROL_PAUSE.equals(status.control)) {
                ExtractionProgress base = baseProgress(status, prior, now,
                        ExtractionProgress.UNKNOWN_FREE_BYTES);
                String keep = ExtractionThermal.pauseMessageForReason(
                        status.reason);
                if (keep.isEmpty() && base.message != null &&
                        base.message.startsWith(
                                ExtractionThermal.PAUSE_PREFIX)) {
                    keep = base.message;
                }
                ExtractionProgress paused = base.pausedDelta(0L, now, keep);
                writeProgressQuiet(layout, paused);
                status = new ExtractionStatusStore.Stored(status.runId,
                        status.runSeq, ExtractionAvailability.PAUSED,
                        ExtractionStatusStore.CONTROL_NONE, status.attempt,
                        "Paused", false);
                ExtractionStatusStore.write(layout.extractionStatusFile(),
                        status);
                return new Snapshot(status, paused, false, false, false, "");
            }
        }
        return new Snapshot(status, prior, false, childBusy, parentBusy, "");
    }

    public static Start start(CompanionLayout layout, String expectedRunId,
                              long now, long freeBytes,
                              int temperatureDeciC) throws IOException {
        return withLock(layout, () -> startLocked(layout, expectedRunId,
                now, freeBytes, temperatureDeciC));
    }

    private static Start startLocked(CompanionLayout layout,
                                     String expectedRunId, long now,
                                     long freeBytes,
                                     int temperatureDeciC)
            throws IOException {
        Raw raw = readRaw(layout);
        if (raw.corrupt) {
            throw new IOException("EXTRACTION_STATUS_RECOVERY_REQUIRED");
        }
        ExtractionStatusStore.Stored previous = raw.status;
        String priorRunId = previous == null || previous.legacy ? "" :
                previous.runId;
        if (expectedRunId == null || !expectedRunId.equals(priorRunId)) {
            throw new IOException("EXTRACTION_RUN_STALE");
        }
        ExtractionProgress prior = matchProgress(previous,
                readProgressSafe(layout));
        boolean resume = false;
        boolean thermalResume = false;
        if (previous != null) {
            boolean interrupted =
                    ExtractionAvailability.FAILED.equals(previous.state) ||
                    ExtractionAvailability.PAUSED.equals(previous.state) ||
                    ExtractionAvailability.RUNNING.equals(previous.state);
            Path stateFile = layout.extractionWorkDir().resolve("state.txt");
            resume = interrupted &&
                    !Files.isSymbolicLink(stateFile) &&
                    Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS);
            thermalResume = resume &&
                    (ExtractionThermal.parseReason(previous.reason) !=
                            ExtractionProgress.UNKNOWN_TEMPERATURE ||
                     prior != null && prior.message != null &&
                             prior.message.startsWith(
                                     ExtractionThermal.PAUSE_PREFIX));
        }
        long baseSeq = maxKnownSeq(layout, previous,
                readProgressSafe(layout));
        long nextSeq = incrementSeq(baseSeq);
        retireAttempts(layout);
        if (previous != null && !previous.legacy &&
                ExtractionAvailability.RUNNING.equals(previous.state) &&
                ExtractionStatusStore.CONTROL_CANCEL.equals(
                        previous.control)) {
            ExtractionProgress base = baseProgress(previous, prior, now,
                    freeBytes);
            ExtractionProgress failed =
                    base.failedDelta(0L, now, "Cancelled");
            discardResumeState(layout);
            writeProgressQuiet(layout, failed);
            ExtractionStatusStore.Stored terminal =
                    new ExtractionStatusStore.Stored(previous.runId,
                            previous.runSeq, ExtractionAvailability.FAILED,
                            ExtractionStatusStore.CONTROL_NONE,
                            previous.attempt, "Cancelled", false);
            ExtractionStatusStore.write(layout.extractionStatusFile(),
                    terminal);
            return new Start(null, true, terminal, failed);
        }
        if (previous != null && !previous.legacy &&
                ExtractionAvailability.RUNNING.equals(previous.state) &&
                ExtractionStatusStore.CONTROL_PAUSE.equals(
                        previous.control)) {
            ExtractionProgress base = baseProgress(previous, prior, now,
                    freeBytes);
            String keep = ExtractionThermal.pauseMessageForReason(
                    previous.reason);
            ExtractionProgress paused = base.pausedDelta(0L, now, keep);
            writeProgressQuiet(layout, paused);
            ExtractionStatusStore.Stored pausedStatus =
                    new ExtractionStatusStore.Stored(previous.runId,
                            previous.runSeq, ExtractionAvailability.PAUSED,
                            ExtractionStatusStore.CONTROL_NONE,
                            previous.attempt, "Paused", false);
            ExtractionStatusStore.write(layout.extractionStatusFile(),
                    pausedStatus);
        }
        String runId = newRunId(layout);
        String attempt = "r-" + nextSeq + "-" + runId;
        createAttempt(layout, attempt);
        ExtractionStatusStore.Stored running =
                new ExtractionStatusStore.Stored(runId, nextSeq,
                        ExtractionAvailability.RUNNING,
                        ExtractionStatusStore.CONTROL_NONE, attempt, "",
                        false);
        ExtractionStatusStore.write(layout.extractionStatusFile(), running);
        int priorPercent = resume && prior != null &&
                prior.overallPercent >= 0 && prior.overallPercent < 100 ?
                prior.resumedPercent() : -1;
        ExtractionProgress progress;
        if (resume && prior != null && !prior.legacy()) {
            String base = thermalResume ?
                    "Resuming after thermal pause with reduced workers" :
                    "Resuming: rechecking saved stages and receipts";
            String message = priorPercent >= 0 ?
                    base + "; earlier progress was " + priorPercent + "%" :
                    base + "; only verified work is reused";
            progress = prior.resumedRun(runId, nextSeq, now, freeBytes,
                    temperatureDeciC, message, workersFor(thermalResume));
        } else {
            progress = ExtractionProgress.initial(runId, nextSeq, now,
                    freeBytes);
            progress = progress.activity(now, freeBytes, temperatureDeciC)
                    .withWorkers(workersFor(thermalResume), resume);
            if (resume) {
                String base = thermalResume ?
                        "Resuming after thermal pause with reduced workers" :
                        "Resuming: rechecking saved stages and receipts";
                progress = progress.withMessage(priorPercent >= 0 ?
                        base + "; earlier progress was " + priorPercent + "%" :
                        base + "; only verified work is reused");
            }
        }
        writeProgressQuiet(layout, progress);
        Path lock = childLockPath(layout, attempt);
        return new Start(new Run(runId, nextSeq, attempt, resume,
                thermalResume, priorPercent, lock), false, running,
                progress);
    }

    public static Transition pause(CompanionLayout layout,
                                   String expectedRunId, long now)
            throws IOException {
        return withLock(layout, () -> pauseLocked(layout, expectedRunId,
                now, ""));
    }

    public static Transition pauseThermal(CompanionLayout layout,
                                          String expectedRunId, long now,
                                          int temperatureDeciC)
            throws IOException {
        return withLock(layout, () -> pauseLocked(layout, expectedRunId,
                now, ExtractionThermal.encodedReason(temperatureDeciC)));
    }

    private static Transition pauseLocked(CompanionLayout layout,
                                          String expectedRunId, long now,
                                          String typedReason)
            throws IOException {
        Raw raw = readRaw(layout);
        if (raw.corrupt) {
            throw new IOException("EXTRACTION_STATUS_RECOVERY_REQUIRED");
        }
        ExtractionStatusStore.Stored status = raw.status;
        if (status == null || status.legacy ||
                !ExtractionAvailability.RUNNING.equals(status.state) ||
                expectedRunId == null ||
                !expectedRunId.equals(status.runId)) {
            return new Transition(false, false, false, status, null);
        }
        if (ExtractionStatusStore.CONTROL_CANCEL.equals(status.control)) {
            return new Transition(false, false, false, status, null);
        }
        if (ExtractionStatusStore.CONTROL_PAUSE.equals(status.control)) {
            return new Transition(true, false, false, status, null);
        }
        String pauseReason = typedReason == null ||
                typedReason.isEmpty() ? status.reason : typedReason;
        ExtractionStatusStore.Stored updated =
                new ExtractionStatusStore.Stored(status.runId,
                        status.runSeq, status.state,
                        ExtractionStatusStore.CONTROL_PAUSE, status.attempt,
                        pauseReason, false);
        ExtractionStatusStore.write(layout.extractionStatusFile(), updated);
        return new Transition(true, true, false, updated, null);
    }

    public static Transition cancel(CompanionLayout layout,
                                    String expectedRunId, long now,
                                    long freeBytes) throws IOException {
        return withLock(layout, () -> cancelLocked(layout, expectedRunId,
                now, freeBytes));
    }

    private static Transition cancelLocked(CompanionLayout layout,
                                           String expectedRunId, long now,
                                           long freeBytes)
            throws IOException {
        Raw raw = readRaw(layout);
        if (raw.corrupt) {
            throw new IOException("EXTRACTION_STATUS_RECOVERY_REQUIRED");
        }
        ExtractionStatusStore.Stored status = raw.status;
        if (status == null) {
            return new Transition(false, false, false, null, null);
        }
        ExtractionProgress prior = matchProgress(status,
                readProgressSafe(layout));
        if (status.legacy) {
            if (!ExtractionAvailability.PAUSED.equals(status.state) ||
                    expectedRunId == null || !expectedRunId.isEmpty()) {
                return new Transition(false, false, false, status, prior);
            }
            long seq = incrementSeq(maxKnownSeq(layout, status,
                    readProgressSafe(layout)));
            String runId = newRunId(layout);
            ExtractionProgress base = prior == null ?
                    ExtractionProgress.initial(runId, seq, now, freeBytes) :
                    prior.legacy() ? prior.bind(runId, seq) : prior;
            ExtractionProgress failed =
                    base.failedDelta(0L, now, "Cancelled");
            discardResumeState(layout);
            writeProgressQuiet(layout, failed);
            ExtractionStatusStore.Stored terminal =
                    new ExtractionStatusStore.Stored(runId, seq,
                            ExtractionAvailability.FAILED,
                            ExtractionStatusStore.CONTROL_NONE, "",
                            "Cancelled", false);
            ExtractionStatusStore.write(layout.extractionStatusFile(),
                    terminal);
            return new Transition(true, true, true, terminal, failed);
        }
        if (expectedRunId == null ||
                !expectedRunId.equals(status.runId)) {
            return new Transition(false, false, false, status, prior);
        }
        if (ExtractionAvailability.RUNNING.equals(status.state)) {
            if (ExtractionStatusStore.CONTROL_CANCEL.equals(status.control)) {
                return new Transition(true, false, false, status, prior);
            }
            ExtractionStatusStore.Stored updated =
                    new ExtractionStatusStore.Stored(status.runId,
                            status.runSeq, status.state,
                            ExtractionStatusStore.CONTROL_CANCEL,
                            status.attempt, status.reason, false);
            ExtractionStatusStore.write(layout.extractionStatusFile(),
                    updated);
            return new Transition(true, true, false, updated, prior);
        }
        if (ExtractionAvailability.PAUSED.equals(status.state)) {
            ExtractionProgress base = baseProgress(status, prior, now,
                    freeBytes);
            ExtractionProgress failed =
                    base.failedDelta(0L, now, "Cancelled");
            discardResumeState(layout);
            writeProgressQuiet(layout, failed);
            ExtractionStatusStore.Stored terminal =
                    new ExtractionStatusStore.Stored(status.runId,
                            status.runSeq, ExtractionAvailability.FAILED,
                            ExtractionStatusStore.CONTROL_NONE,
                            status.attempt, "Cancelled", false);
            ExtractionStatusStore.write(layout.extractionStatusFile(),
                    terminal);
            return new Transition(true, true, true, terminal, failed);
        }
        return new Transition(false, false, false, status, prior);
    }

    public static Finish finish(CompanionLayout layout, String runId,
                                String outcomeState, String reason,
                                long now, long freeBytes,
                                int temperatureDeciC,
                                ExtractionProgress latestProgress)
            throws IOException {
        return withLock(layout, () -> finishLocked(layout, runId,
                outcomeState, reason, now, freeBytes, temperatureDeciC,
                latestProgress));
    }

    private static Finish finishLocked(CompanionLayout layout, String runId,
                                       String outcomeState, String reason,
                                       long now, long freeBytes,
                                       int temperatureDeciC,
                                       ExtractionProgress latestProgress)
            throws IOException {
        Raw raw = readRaw(layout);
        if (raw.corrupt) {
            return new Finish(true, false, false, null, null);
        }
        ExtractionStatusStore.Stored status = raw.status;
        if (status == null || status.legacy || runId == null ||
                !runId.equals(status.runId) ||
                !ExtractionAvailability.RUNNING.equals(status.state)) {
            ExtractionProgress prior = matchProgress(status,
                    readProgressSafe(layout));
            return new Finish(true, false, false, status, prior);
        }
        ExtractionProgress prior = matchProgress(status,
                readProgressSafe(layout));
        ExtractionProgress base = matchingProgress(status,
                latestProgress) ? latestProgress :
                prior != null ? prior :
                        ExtractionProgress.initial(status.runId,
                                status.runSeq, now, freeBytes);
        boolean cancelled = false;
        boolean paused = false;
        String finalState;
        String finalReason;
        if (ExtractionStatusStore.CONTROL_CANCEL.equals(status.control)) {
            cancelled = true;
            finalState = ExtractionAvailability.FAILED;
            finalReason = "Cancelled";
        } else if (ExtractionStatusStore.CONTROL_PAUSE.equals(
                status.control)) {
            paused = true;
            finalState = ExtractionAvailability.PAUSED;
            finalReason = "Paused";
        } else if (ExtractionAvailability.COMPLETED.equals(outcomeState)) {
            finalState = ExtractionAvailability.COMPLETED;
            finalReason = "";
        } else if (ExtractionAvailability.PAUSED.equals(outcomeState)) {
            paused = true;
            finalState = ExtractionAvailability.PAUSED;
            finalReason = "Paused";
        } else {
            finalState = ExtractionAvailability.FAILED;
            finalReason = cleanOutcomeReason(reason);
            if ("Cancelled".equals(finalReason)) {
                cancelled = true;
            }
        }
        ExtractionProgress terminalProgress;
        if (ExtractionAvailability.COMPLETED.equals(finalState)) {
            terminalProgress = base.completedDelta(0L, now);
        } else if (ExtractionAvailability.PAUSED.equals(finalState)) {
            String pauseMessage = ExtractionThermal.pauseMessageForReason(
                    status.reason);
            if (pauseMessage.isEmpty()) {
                pauseMessage = reason == null ? "" : reason.trim();
                if ("Paused".equals(pauseMessage)) {
                    pauseMessage = "";
                }
            }
            terminalProgress = base.pausedDelta(0L, now, pauseMessage);
        } else {
            terminalProgress = base.failedDelta(0L, now, finalReason);
        }
        if (cancelled) {
            discardResumeState(layout);
        }
        writeProgressQuiet(layout, terminalProgress);
        ExtractionStatusStore.Stored terminal =
                new ExtractionStatusStore.Stored(status.runId,
                        status.runSeq, finalState,
                        ExtractionStatusStore.CONTROL_NONE, status.attempt,
                        finalReason, false);
        ExtractionStatusStore.write(layout.extractionStatusFile(), terminal);
        return new Finish(false, cancelled, paused, terminal,
                terminalProgress);
    }

    public static Finish completeCommitted(CompanionLayout layout,
                                           String runId, long now,
                                           long freeBytes,
                                           int temperatureDeciC,
                                           ExtractionProgress latestProgress)
            throws IOException {
        return withLock(layout, () -> {
            Raw raw = readRaw(layout);
            if (raw.corrupt) {
                return new Finish(true, false, false, null, null);
            }
            ExtractionStatusStore.Stored status = raw.status;
            if (status == null || status.legacy || runId == null ||
                    !runId.equals(status.runId) ||
                    !ExtractionAvailability.RUNNING.equals(status.state)) {
                ExtractionProgress prior = matchProgress(status,
                        readProgressSafe(layout));
                return new Finish(true, false, false, status, prior);
            }
            ExtractionProgress prior = matchProgress(status,
                    readProgressSafe(layout));
            ExtractionProgress base = matchingProgress(status,
                    latestProgress) ? latestProgress :
                    prior != null ? prior :
                            ExtractionProgress.initial(status.runId,
                                    status.runSeq, now, freeBytes);
            ExtractionProgress terminalProgress =
                    base.completedDelta(0L, now);
            writeProgressQuiet(layout, terminalProgress);
            ExtractionStatusStore.Stored terminal =
                    new ExtractionStatusStore.Stored(status.runId,
                            status.runSeq, ExtractionAvailability.COMPLETED,
                            ExtractionStatusStore.CONTROL_NONE,
                            status.attempt, "", false);
            ExtractionStatusStore.write(layout.extractionStatusFile(),
                    terminal);
            return new Finish(false, false, false, terminal,
                    terminalProgress);
        });
    }

    public static ExtractionStatusStore.Stored markAvailable(
            CompanionLayout layout) throws IOException {
        return withLock(layout, () -> {
            Raw raw = readRaw(layout);
            if (raw.corrupt) {
                throw new IOException(
                        "EXTRACTION_STATUS_RECOVERY_REQUIRED");
            }
            ExtractionStatusStore.Stored previous = raw.status;
            long baseSeq = maxKnownSeq(layout, previous,
                    readProgressSafe(layout));
            long seq = baseSeq == 0L ? 1L : incrementSeq(baseSeq);
            ExtractionStatusStore.Stored available =
                    new ExtractionStatusStore.Stored(newRunId(layout),
                            seq, ExtractionAvailability.AVAILABLE,
                            ExtractionStatusStore.CONTROL_NONE, "", "",
                            false);
            ExtractionStatusStore.write(layout.extractionStatusFile(),
                    available);
            return available;
        });
    }

    private static boolean matchingProgress(
            ExtractionStatusStore.Stored status,
            ExtractionProgress progress) {
        if (status == null || progress == null || status.legacy ||
                progress.legacy() ||
                !progress.runId.equals(status.runId) ||
                progress.runSeq > status.runSeq) {
            return false;
        }
        return true;
    }

    private static ExtractionProgress matchProgress(
            ExtractionStatusStore.Stored status,
            ExtractionProgress progress) {
        if (status == null || progress == null) {
            return null;
        }
        if (status.legacy) {
            return progress.legacy() ? progress : null;
        }
        return matchingProgress(status, progress) ? progress : null;
    }

    private static ExtractionProgress baseProgress(
            ExtractionStatusStore.Stored status,
            ExtractionProgress prior, long now, long freeBytes) {
        if (prior != null) {
            return status.legacy ? prior.bind(status.runId, status.runSeq) :
                    prior;
        }
        return ExtractionProgress.initial(status.runId, status.runSeq, now,
                freeBytes);
    }

    private static String cleanOutcomeReason(String reason) {
        String value = reason == null ? "" : reason.trim();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 32 && c != 127) {
                out.append(c);
            }
        }
        value = out.toString().trim();
        if (value.length() > 240) {
            value = value.substring(0, 240);
        }
        return value.isEmpty() ? "unknown error" : value;
    }

    private static Raw readRaw(CompanionLayout layout) {
        Path path = layout.extractionStatusFile();
        try {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return new Raw(null, false, "");
            }
            return new Raw(ExtractionStatusStore.read(path), false, "");
        } catch (IOException exc) {
            return new Raw(null, true, safeMessage(exc));
        }
    }

    private static ExtractionProgress readProgressSafe(
            CompanionLayout layout) throws IOException {
        Path path = layout.extractionProgressFile();
        try {
            return ExtractionProgress.read(path);
        } catch (IOException exc) {
            String message = exc.getMessage();
            if (message != null &&
                    message.contains("EXTRACTION_PROGRESS_UNSUPPORTED")) {
                throw new IOException("EXTRACTION_PROGRESS_UNSUPPORTED");
            }
            quarantineCorruptProgress(layout, path);
            return null;
        }
    }

    private static void quarantineCorruptProgress(CompanionLayout layout,
                                                  Path source) {
        try {
            if (Files.isSymbolicLink(source) ||
                    !Files.isRegularFile(source,
                            LinkOption.NOFOLLOW_LINKS) ||
                    Files.size(source) > MAX_QUARANTINE_BYTES) {
                return;
            }
            Path target = layout.stateDir().resolve(QUARANTINE_NAME);
            if (Files.isSymbolicLink(target) ||
                    Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            byte[] bytes = Files.readAllBytes(source);
            if (bytes.length <= MAX_QUARANTINE_BYTES) {
                FileModes.writeAtomic(target, bytes);
            }
        } catch (IOException ignored) {
        }
    }

    private static void writeProgressQuiet(CompanionLayout layout,
                                           ExtractionProgress progress) {
        try {
            ExtractionProgress.write(layout.extractionProgressFile(),
                    progress);
        } catch (IOException ignored) {
        }
    }

    private static void discardResumeState(CompanionLayout layout)
            throws IOException {
        Path stateFile = layout.extractionWorkDir().resolve("state.txt");
        if (Files.isSymbolicLink(stateFile)) {
            return;
        }
        if (!Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_RESUME_STATE_UNSAFE");
        }
        Files.deleteIfExists(stateFile);
    }

    private static long maxKnownSeq(CompanionLayout layout,
                                    ExtractionStatusStore.Stored status,
                                    ExtractionProgress progress)
            throws IOException {
        long max = 0L;
        if (status != null && !status.legacy && status.runSeq > 0L) {
            max = Math.max(max, status.runSeq);
        }
        if (progress != null && !progress.legacy() &&
                progress.runSeq > 0L) {
            max = Math.max(max, progress.runSeq);
        }
        Path attempts = attemptsDir(layout);
        if (Files.isSymbolicLink(attempts) ||
                (Files.exists(attempts, LinkOption.NOFOLLOW_LINKS) &&
                        !Files.isDirectory(attempts,
                                LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("EXTRACTION_RUN_ATTEMPT_UNSAFE");
        }
        if (Files.exists(attempts, LinkOption.NOFOLLOW_LINKS)) {
            try (java.util.stream.Stream<Path> entries =
                         Files.list(attempts)) {
                for (Path entry : (Iterable<Path>) entries::iterator) {
                    String name = entry.getFileName().toString();
                    Matcher matcher = ATTEMPT_NAME.matcher(name);
                    if (!matcher.matches()) {
                        continue;
                    }
                    try {
                        long seq = Long.parseLong(matcher.group(1));
                        if (seq > 0L) {
                            max = Math.max(max, seq);
                        }
                    } catch (NumberFormatException ignored) {
                        throw new IOException(
                                "EXTRACTION_RUN_SEQUENCE_INVALID");
                    }
                }
            }
        }
        return max;
    }

    private static long incrementSeq(long current) throws IOException {
        if (current < 0L || current == Long.MAX_VALUE) {
            throw new IOException("EXTRACTION_RUN_SEQUENCE_OVERFLOW");
        }
        return current + 1L;
    }

    private static String newRunId(CompanionLayout layout)
            throws IOException {
        Path attempts = attemptsDir(layout);
        for (int i = 0; i < 32; i++) {
            String candidate = ExtractionStatusStore.randomRunId();
            if (!Files.exists(attempts.resolve(candidate),
                    LinkOption.NOFOLLOW_LINKS)) {
                return candidate;
            }
        }
        throw new IOException("EXTRACTION_RUN_ID_FAILED");
    }

    private static void createAttempt(CompanionLayout layout,
                                      String attempt) throws IOException {
        Path root = attemptsDir(layout);
        FileModes.ensurePrivateDir(root);
        Path dir = root.resolve(attempt);
        Files.createDirectory(dir);
        FileModes.setMode(dir, FileModes.MODE_0700);
        Path lock = dir.resolve("child.lock");
        try (FileChannel channel = FileChannel.open(lock,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)) {
            FileModes.setMode(lock, FileModes.MODE_0600);
        }
        FileModes.fsyncDir(dir);
        FileModes.fsyncDir(root);
    }

    private static void retireAttempts(CompanionLayout layout)
            throws IOException {
        Path root = attemptsDir(layout);
        if (Files.isSymbolicLink(root)) {
            throw new IOException("EXTRACTION_RUN_ATTEMPT_UNSAFE");
        }
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_RUN_ATTEMPT_UNSAFE");
        }
        List<Path> entries = new ArrayList<>();
        try (java.util.stream.Stream<Path> stream = Files.list(root)) {
            for (Path entry : (Iterable<Path>) stream::iterator) {
                entries.add(entry);
            }
        }
        Collections.sort(entries);
        for (Path entry : entries) {
            String name = entry.getFileName().toString();
            if (!ATTEMPT_NAME.matcher(name).matches()) {
                throw new IOException("EXTRACTION_RUN_ATTEMPT_UNSAFE");
            }
            if (Files.isSymbolicLink(entry) ||
                    !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("EXTRACTION_RUN_ATTEMPT_UNSAFE");
            }
            retireAttemptDir(entry);
        }
    }

    private static void retireAttemptDir(Path dir) throws IOException {
        Path lock = dir.resolve("child.lock");
        if (Files.isSymbolicLink(lock)) {
            throw new IOException("EXTRACTION_RUN_ATTEMPT_UNSAFE");
        }
        if (!Files.exists(lock, LinkOption.NOFOLLOW_LINKS)) {
            deleteTree(dir);
            return;
        }
        if (!Files.isRegularFile(lock, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_RUN_ATTEMPT_UNSAFE");
        }
        FileChannel channel = null;
        FileLock held = null;
        try {
            try {
                channel = FileChannel.open(lock, StandardOpenOption.READ,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException exc) {
                throw new IOException("EXTRACTION_CHILD_BUSY", exc);
            }
            try {
                held = channel.tryLock();
            } catch (OverlappingFileLockException exc) {
                throw new IOException("EXTRACTION_CHILD_BUSY", exc);
            } catch (IOException exc) {
                throw new IOException("EXTRACTION_CHILD_BUSY", exc);
            }
            if (held == null) {
                throw new IOException("EXTRACTION_CHILD_BUSY");
            }
            deleteTree(dir);
        } finally {
            if (held != null) {
                try {
                    held.release();
                } catch (IOException ignored) {
                }
            }
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static boolean childLockBusy(CompanionLayout layout,
                                         String attempt) {
        return lockBusy(attemptDir(layout, attempt).resolve("child.lock"));
    }

    /** Whether another process holds the lock; anything unclear counts. */
    static boolean lockBusy(Path lock) {
        if (!Files.exists(lock, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (Files.isSymbolicLink(lock) ||
                !Files.isRegularFile(lock, LinkOption.NOFOLLOW_LINKS)) {
            return true;
        }
        FileChannel channel = null;
        FileLock held = null;
        try {
            channel = FileChannel.open(lock, StandardOpenOption.READ,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            held = channel.tryLock();
            return held == null;
        } catch (OverlappingFileLockException exc) {
            return true;
        } catch (IOException exc) {
            return true;
        } finally {
            if (held != null) {
                try {
                    held.release();
                } catch (IOException ignored) {
                }
            }
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static boolean parentLockBusy(CompanionLayout layout) {
        Path work = layout.extractionWorkDir().toAbsolutePath().normalize();
        if (ExtractionLock.held(work)) {
            return true;
        }
        Path parent = work.getParent();
        Path name = work.getFileName();
        if (parent == null || name == null) {
            return true;
        }
        return lockBusy(parent.resolve(name.toString() + ".lock"));
    }

    private static void deleteTree(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file,
                                             BasicFileAttributes attrs)
                    throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir,
                                                      IOException exc)
                    throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static <T> T withLock(CompanionLayout layout, Locked<T> action)
            throws IOException {
        if (layout == null) {
            throw new IOException("EXTRACTION_RUN_ARGUMENT_NULL");
        }
        synchronized (CONTROLLER) {
            layout.ensureLayout();
            Path lockPath = layout.stateDir().resolve("extraction-run.lock");
            FileModes.requireNotSymlink(lockPath);
            if (Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isRegularFile(lockPath,
                            LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("EXTRACTION_RUN_LOCK_UNSAFE");
            }
            try (FileChannel channel = FileChannel.open(lockPath,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                FileModes.setMode(lockPath, FileModes.MODE_0600);
                FileLock lock = channel.lock();
                try {
                    return action.run();
                } finally {
                    try {
                        lock.release();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    private static String safeMessage(Exception exc) {
        String message = exc.getMessage();
        return message == null || message.trim().isEmpty() ?
                exc.getClass().getSimpleName() : message.trim();
    }
}
