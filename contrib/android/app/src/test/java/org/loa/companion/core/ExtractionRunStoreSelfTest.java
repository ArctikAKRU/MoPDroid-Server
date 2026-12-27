package org.loa.companion.core;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Host-side checks for run identity, control CAS and child lock ownership. */
final class ExtractionRunStoreSelfTest {
    private interface Action {
        void run() throws Exception;
    }

    private ExtractionRunStoreSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 4 && "orphanopen".equals(args[0])) {
            Path lockPath = Paths.get(args[1]);
            Path ready = Paths.get(args[2]);
            Path go = Paths.get(args[3]);
            try (FileChannel channel = FileChannel.open(lockPath,
                    StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                Files.write(ready, "ready\n".getBytes(
                        StandardCharsets.UTF_8));
                long deadline = System.currentTimeMillis() + 10000L;
                while (!Files.exists(go) &&
                        System.currentTimeMillis() < deadline) {
                    Thread.sleep(10L);
                }
                FileLock held = channel.tryLock();
                if (held == null) {
                    System.exit(5);
                }
                boolean stillPresent = Files.exists(lockPath,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS);
                held.release();
                System.exit(stillPresent ? 4 : 0);
            }
        }
        if (args.length == 2 && "lockprobe".equals(args[0])) {
            Path lockPath = Paths.get(args[1]);
            try (FileChannel channel = FileChannel.open(lockPath,
                    StandardOpenOption.WRITE)) {
                FileLock held = channel.tryLock();
                if (held == null) {
                    System.exit(3);
                }
                held.release();
            }
            System.exit(0);
        }
        if (args.length == 3 && "childlockhold".equals(args[0])) {
            Path lockPath = Paths.get(args[1]);
            Path ready = Paths.get(args[2]);
            try (FileChannel channel = FileChannel.open(lockPath,
                    StandardOpenOption.WRITE)) {
                FileLock held = channel.lock();
                Files.write(ready, "ready\n".getBytes(
                        StandardCharsets.UTF_8));
                Thread.sleep(60000L);
                held.release();
            }
            return;
        }
        throw new IllegalArgumentException("usage: childlockhold lock ready");
    }

    static void test(Path tmp) throws Exception {
        testProgressLegacy(tmp);
        testStartCas(tmp);
        testOrphanBarrier(tmp);
        testCommitPoint(tmp);
        testController(tmp);
        testThermalPauseOutcome(tmp);
        testRepairedSource(tmp);
        testProcessWrapper(tmp);
    }

    private static void testStartCas(Path tmp) throws Exception {
        long now = 7_000_000L;
        long freeBytes = 1_000_000_000L;

        Path missingDir = tmp.resolve("start-cas-missing");
        CompanionLayout missing = new CompanionLayout(missingDir);
        missing.ensureLayout();
        expectFail(() -> ExtractionRunStore.start(missing,
                "0000000000000000", now, freeBytes, 300),
                "EXTRACTION_RUN_STALE");
        check(!Files.exists(missing.extractionStatusFile()),
                "start cas missing status preserves empty state");
        ExtractionRunStore.Start fresh = ExtractionRunStore.start(missing,
                "", now, freeBytes, 300);
        check(fresh.run != null && !fresh.run.resume,
                "start cas missing accepts empty expected id");

        Path legacyDir = tmp.resolve("start-cas-legacy");
        CompanionLayout legacy = new CompanionLayout(legacyDir);
        legacy.ensureLayout();
        Path legacyStatus = legacy.extractionStatusFile();
        Files.write(legacyStatus, ("failed\nInterrupted\n")
                .getBytes(StandardCharsets.UTF_8));
        byte[] legacyBytes = Files.readAllBytes(legacyStatus);
        expectFail(() -> ExtractionRunStore.start(legacy,
                "0000000000000000", now, freeBytes, 300),
                "EXTRACTION_RUN_STALE");
        check(Arrays.equals(legacyBytes,
                Files.readAllBytes(legacyStatus)),
                "start cas legacy rejects non-empty expected id");
        ExtractionRunStore.Start upgraded = ExtractionRunStore.start(legacy,
                "", now, freeBytes, 300);
        check(upgraded.run != null,
                "start cas legacy accepts empty expected id");

        Path mismatchDir = tmp.resolve("start-cas-mismatch");
        CompanionLayout mismatch = new CompanionLayout(mismatchDir);
        mismatch.ensureLayout();
        ExtractionRunStore.Start running = ExtractionRunStore.start(mismatch,
                "", now, freeBytes, 300);
        Path statusPath = mismatch.extractionStatusFile();
        Path progressPath = mismatch.extractionProgressFile();
        byte[] statusBytes = Files.readAllBytes(statusPath);
        byte[] progressBytes = Files.readAllBytes(progressPath);
        expectFail(() -> ExtractionRunStore.start(mismatch, "",
                now + 1L, freeBytes, 300), "EXTRACTION_RUN_STALE");
        expectFail(() -> ExtractionRunStore.start(mismatch,
                "0000000000000000", now + 1L, freeBytes, 300),
                "EXTRACTION_RUN_STALE");
        check(Arrays.equals(statusBytes, Files.readAllBytes(statusPath)) &&
                Arrays.equals(progressBytes,
                        Files.readAllBytes(progressPath)),
                "start cas rejections leave status and progress unchanged");
        ExtractionRunStore.Start matching = ExtractionRunStore.start(mismatch,
                running.run.runId, now + 2L, freeBytes, 300);
        check(matching.run != null &&
                matching.run.runSeq == 2L,
                "start cas matching expected id starts next run");

        Path corruptDir = tmp.resolve("start-cas-corrupt");
        CompanionLayout corrupt = new CompanionLayout(corruptDir);
        corrupt.ensureLayout();
        Path corruptStatus = corrupt.extractionStatusFile();
        Files.write(corruptStatus, "not-a-status\n"
                .getBytes(StandardCharsets.UTF_8));
        byte[] corruptBytes = Files.readAllBytes(corruptStatus);
        expectFail(() -> ExtractionRunStore.start(corrupt, "",
                now, freeBytes, 300),
                "EXTRACTION_STATUS_RECOVERY_REQUIRED");
        expectFail(() -> ExtractionRunStore.start(corrupt,
                "0000000000000000", now, freeBytes, 300),
                "EXTRACTION_STATUS_RECOVERY_REQUIRED");
        check(Arrays.equals(corruptBytes,
                Files.readAllBytes(corruptStatus)),
                "start cas corrupt status preserved");
        assertions++;
    }

    private static void testOrphanBarrier(Path tmp) throws Exception {
        Path dir = tmp.resolve("run-store-orphan");
        CompanionLayout layout = new CompanionLayout(dir);
        layout.ensureLayout();
        long now = 7_500_000L;
        long freeBytes = 1_000_000_000L;
        ExtractionRunStore.Start first = ExtractionRunStore.start(layout,
                "", now, freeBytes, 300);
        Path ready = dir.resolve("orphan-ready");
        Path go = dir.resolve("orphan-go");
        Process orphan = startOrphanOpener(first.run.childLock, ready, go);
        try {
            waitForFile(ready, 5000L);
            ExtractionRunStore.Start next = ExtractionRunStore.start(layout,
                    first.run.runId, now + 1L, freeBytes, 300);
            check(next.run != null &&
                    !Files.exists(first.run.childLock,
                            java.nio.file.LinkOption.NOFOLLOW_LINKS),
                    "run store retires opened child lock");
            Files.write(go, "go\n".getBytes(StandardCharsets.UTF_8));
            check(orphan.waitFor() == 0,
                    "run store retired child lock rejects old descriptor");
        } finally {
            orphan.destroyForcibly();
            orphan.waitFor(5L, TimeUnit.SECONDS);
        }
        assertions++;
    }

    private static void testCommitPoint(Path tmp) throws Exception {
        Path dir = tmp.resolve("run-store-commit");
        CompanionLayout layout = new CompanionLayout(dir);
        layout.ensureLayout();
        long now = 8_000_000L;
        long freeBytes = 1_000_000_000L;
        ExtractionRunStore.Start started = ExtractionRunStore.start(layout,
                "", now, freeBytes, 300);
        ExtractionRunStore.cancel(layout, started.run.runId, now + 1L,
                freeBytes);
        ExtractionRunStore.Finish committed =
                ExtractionRunStore.completeCommitted(layout,
                        started.run.runId, now + 2L, freeBytes, 300, null);
        check(!committed.stale && !committed.cancelled &&
                committed.status != null &&
                ExtractionAvailability.COMPLETED.equals(
                        committed.status.state) &&
                ExtractionStatusStore.CONTROL_NONE.equals(
                        committed.status.control) &&
                committed.progress != null &&
                ExtractionProgress.STATE_COMPLETED.equals(
                        committed.progress.state),
                "run store committed publication beats late cancel");
        ExtractionRunStore.Transition lateCancel =
                ExtractionRunStore.cancel(layout, started.run.runId,
                        now + 3L, freeBytes);
        check(!lateCancel.accepted &&
                ExtractionAvailability.COMPLETED.equals(
                        lateCancel.status.state),
                "run store late cancel after commit rejected");
        ExtractionStatusStore.Stored completed =
                ExtractionStatusStore.read(layout.extractionStatusFile());
        byte[] statusBytes = Files.readAllBytes(
                layout.extractionStatusFile());
        ExtractionRunStore.Finish stale =
                ExtractionRunStore.completeCommitted(layout,
                        started.run.runId, now + 4L, freeBytes, 300, null);
        check(stale.stale && completed != null &&
                ExtractionAvailability.COMPLETED.equals(completed.state) &&
                Arrays.equals(statusBytes, Files.readAllBytes(
                        layout.extractionStatusFile())),
                "run store stale commit is a no-op");
        assertions++;
    }

    private static void testProgressLegacy(Path tmp) throws Exception {
        Path dir = tmp.resolve("run-store-progress-legacy");
        Files.createDirectories(dir);
        Path path = dir.resolve(ExtractionProgress.FILE_NAME);
        Files.write(path, ("format=" + ExtractionProgress.LEGACY_FORMAT +
                "\nstate=paused\nstage=maps\nstage_done=1\n" +
                "stage_total=2\noverall_percent=7\nelapsed_ms=1000\n" +
                "updated_at_ms=1000\nfree_bytes=100\ntemp_deci_c=" +
                ExtractionProgress.UNKNOWN_TEMPERATURE +
                "\neta_seconds=-1\nmessage=\n")
                .getBytes(StandardCharsets.UTF_8));
        ExtractionProgress legacy = ExtractionProgress.read(path);
        check(legacy != null && legacy.legacy() && legacy.paused() &&
                "".equals(legacy.runId) && legacy.runSeq == 0L,
                "progress legacy v1 read");
        ExtractionProgress bound = legacy.bind("fedcba9876543210", 9L);
        check(!bound.legacy() && "fedcba9876543210".equals(bound.runId) &&
                bound.runSeq == 9L, "progress legacy bind");
        ExtractionProgress.write(path, bound);
        ExtractionProgress rebound = ExtractionProgress.read(path);
        check(rebound != null && !rebound.legacy() &&
                "fedcba9876543210".equals(rebound.runId) &&
                rebound.runSeq == 9L, "progress legacy rewrite v2");
        check(ExtractionStatusStore.validRunId(rebound.runId) &&
                rebound.running() == false && rebound.paused(),
                "progress v2 bound identity");
        assertions++;
    }

    private static void testController(Path tmp) throws Exception {
        Path dir = tmp.resolve("extraction-run-store");
        CompanionLayout layout = new CompanionLayout(dir);
        layout.ensureLayout();
        Path statusPath = layout.extractionStatusFile();
        Path progressPath = layout.extractionProgressFile();
        long now = 5_000_000L;
        long freeBytes = 1_000_000_000L;
        ExtractionRunStore.Start first = ExtractionRunStore.start(layout,
                "", now, freeBytes, 300);
        check(!first.cancelled && first.run != null,
                "run store first start");
        String runId1 = first.run.runId;
        check(ExtractionStatusStore.validRunId(runId1) &&
                first.run.runSeq == 1L && !first.run.resume &&
                Files.isRegularFile(first.run.childLock),
                "run store first identity and child lock");
        ExtractionStatusStore.Stored status =
                ExtractionStatusStore.read(statusPath);
        check(status != null && !status.legacy &&
                ExtractionAvailability.RUNNING.equals(status.state) &&
                ExtractionStatusStore.CONTROL_NONE.equals(status.control) &&
                runId1.equals(status.runId) && status.runSeq == 1L &&
                first.run.attempt.equals(status.attempt),
                "run store first status");
        ExtractionProgress progress = ExtractionProgress.read(progressPath);
        check(progress != null && !progress.legacy() &&
                runId1.equals(progress.runId) && progress.runSeq == 1L &&
                progress.running(), "run store first progress");

        ExtractionRunStore.Transition wrongPause =
                ExtractionRunStore.pause(layout, "0000000000000000",
                        now + 1L);
        check(!wrongPause.accepted && !wrongPause.changed &&
                ExtractionStatusStore.CONTROL_NONE.equals(
                        wrongPause.status.control),
                "run store pause wrong id no-op");
        ExtractionRunStore.Transition pause =
                ExtractionRunStore.pause(layout, runId1, now + 1L);
        check(pause.accepted && pause.changed && !pause.terminal &&
                ExtractionStatusStore.CONTROL_PAUSE.equals(
                        pause.status.control),
                "run store pause persisted control");
        ExtractionRunStore.Transition pauseAgain =
                ExtractionRunStore.pause(layout, runId1, now + 2L);
        check(pauseAgain.accepted && !pauseAgain.changed &&
                ExtractionStatusStore.CONTROL_PAUSE.equals(
                        pauseAgain.status.control),
                "run store pause idempotent");
        ExtractionRunStore.Transition wrongCancel =
                ExtractionRunStore.cancel(layout, "0000000000000000",
                        now + 2L, freeBytes);
        check(!wrongCancel.accepted && !wrongCancel.changed,
                "run store cancel wrong id no-op");
        ExtractionRunStore.Transition cancel =
                ExtractionRunStore.cancel(layout, runId1, now + 3L,
                        freeBytes);
        check(cancel.accepted && cancel.changed && !cancel.terminal &&
                ExtractionStatusStore.CONTROL_CANCEL.equals(
                        cancel.status.control),
                "run store cancel persists control");
        ExtractionRunStore.Transition pauseAfterCancel =
                ExtractionRunStore.pause(layout, runId1, now + 4L);
        check(!pauseAfterCancel.accepted &&
                ExtractionStatusStore.CONTROL_CANCEL.equals(
                        pauseAfterCancel.status.control),
                "run store cancel beats pause");
        ExtractionRunStore.Finish cancelled =
                ExtractionRunStore.finish(layout, runId1,
                        ExtractionAvailability.COMPLETED, "", now + 5L,
                        freeBytes, 300, progress);
        check(!cancelled.stale && cancelled.cancelled &&
                !cancelled.paused && cancelled.status != null &&
                ExtractionAvailability.FAILED.equals(
                        cancelled.status.state) &&
                ExtractionStatusStore.CONTROL_NONE.equals(
                        cancelled.status.control) &&
                "Cancelled".equals(cancelled.status.reason) &&
                runId1.equals(cancelled.status.runId) &&
                cancelled.status.runSeq == 1L &&
                cancelled.progress != null &&
                ExtractionProgress.STATE_FAILED.equals(
                        cancelled.progress.state),
                "run store cancel beats result");
        ExtractionRunStore.Finish stale =
                ExtractionRunStore.finish(layout, runId1,
                        ExtractionAvailability.COMPLETED, "", now + 6L,
                        freeBytes, 300, null);
        check(stale.stale && stale.status != null &&
                ExtractionAvailability.FAILED.equals(stale.status.state),
                "run store stale finish no-op");

        Path stateFile = layout.extractionWorkDir().resolve("state.txt");
        check(!Files.exists(stateFile),
                "run store cancel discards resume state");
        ExtractionRunStore.Start second = ExtractionRunStore.start(layout,
                runId1, now + 10L, freeBytes, 300);
        check(!second.cancelled && second.run != null &&
                !runId1.equals(second.run.runId) &&
                second.run.runSeq == 2L && !second.run.resume &&
                Files.isRegularFile(second.run.childLock),
                "run store cancelled run does not resume");
        writeFile(stateFile, new byte[]{'1'});
        check(!Files.exists(first.run.childLock),
                "run store retired previous attempt");
        ExtractionRunStore.Transition pause2 =
                ExtractionRunStore.pauseThermal(layout, second.run.runId,
                        now + 11L, 452);
        String thermalDetail = ExtractionThermal.pauseMessage(452);
        check(pause2.accepted && pause2.changed &&
                ExtractionThermal.parseReason(pause2.status.reason) == 452 &&
                thermalDetail.equals(ExtractionThermal.pauseMessageForReason(
                        pause2.status.reason)),
                "run store thermal pause persists typed reason");
        ExtractionRunStore.Finish paused =
                ExtractionRunStore.finish(layout, second.run.runId,
                        ExtractionAvailability.COMPLETED, "",
                        now + 12L, freeBytes, 300, null);
        check(!paused.stale && !paused.cancelled && paused.paused &&
                ExtractionAvailability.PAUSED.equals(
                        paused.status.state) &&
                "Paused".equals(paused.status.reason) &&
                paused.progress != null &&
                ExtractionProgress.STATE_PAUSED.equals(
                        paused.progress.state) &&
                thermalDetail.equals(paused.progress.message) &&
                Files.isRegularFile(stateFile),
                "run store pause beats result and keeps thermal message");

        ExtractionProgress midPaused = ExtractionProgress.initial(
                second.run.runId, second.run.runSeq, now + 13L, freeBytes)
                .advance("mmaps", 0, 2, now + 14L)
                .mmapProgress(860, 64, 128, 64, 0, 0, 1, 2, 64, 256, 0,
                        false, 5000L, now + 14L, freeBytes, 300)
                .pausedDelta(0L, now + 15L, thermalDetail);
        ExtractionProgress.write(progressPath, midPaused);
        ExtractionRunStore.Start third = ExtractionRunStore.start(layout,
                second.run.runId, now + 20L, freeBytes, 300);
        check(!third.cancelled && third.run.runSeq == 3L &&
                third.run.resume && third.run.thermalResume &&
                third.run.priorPercent == 26 &&
                third.progress != null &&
                third.progress.running() &&
                third.run.runId.equals(third.progress.runId) &&
                third.progress.runSeq == third.run.runSeq &&
                third.progress.overallPercent == 26 &&
                third.progress.elapsedMillis ==
                        midPaused.elapsedMillis &&
                third.progress.stageElapsedMillis ==
                        midPaused.stageElapsedMillis &&
                third.progress.mmapMapId == 860 &&
                third.progress.mmapMapDone == 64 &&
                third.progress.mmapTilesDone == 64 &&
                third.progress.mmapTilesTotal == 256 &&
                third.run.workers() == 1 && second.run.workers() == 2 &&
                third.progress.etaSeconds == -1 &&
                third.progress.etaText().startsWith("Recalculating") &&
                third.progress.message.contains("reduced workers") &&
                third.progress.message.contains("earlier progress was 26%"),
                "run store third resume preserves progress and mmap " +
                        "checkpoint");
        ExtractionProgress.write(progressPath, third.progress);
        ExtractionRunStore.pauseThermal(layout, third.run.runId,
                now + 21L, 453);
        String reconciledThermal = ExtractionThermal.pauseMessage(453);
        ExtractionRunStore.Snapshot reconciledPause =
                ExtractionRunStore.reconcileIfIdle(layout, now + 22L);
        check(!reconciledPause.corrupt &&
                !reconciledPause.childBusy &&
                reconciledPause.status != null &&
                ExtractionAvailability.PAUSED.equals(
                        reconciledPause.status.state) &&
                ExtractionStatusStore.CONTROL_NONE.equals(
                        reconciledPause.status.control) &&
                reconciledPause.progress != null &&
                reconciledPause.progress.paused() &&
                reconciledThermal.equals(
                        reconciledPause.progress.message),
                "run store reconcile derives thermal message from reason");
        ExtractionRunStore.Transition cancelPaused =
                ExtractionRunStore.cancel(layout, third.run.runId,
                        now + 23L, freeBytes);
        check(cancelPaused.accepted && cancelPaused.terminal &&
                cancelPaused.status != null &&
                ExtractionAvailability.FAILED.equals(
                        cancelPaused.status.state) &&
                "Cancelled".equals(cancelPaused.status.reason) &&
                cancelPaused.progress != null &&
                ExtractionProgress.STATE_FAILED.equals(
                        cancelPaused.progress.state),
                "run store cancel paused terminal");

        ExtractionRunStore.Start fourth = ExtractionRunStore.start(layout,
                third.run.runId, now + 30L, freeBytes, 300);
        check(!fourth.cancelled && fourth.run.runSeq == 4L,
                "run store fourth sequence");
        ExtractionRunStore.cancel(layout, fourth.run.runId, now + 31L,
                freeBytes);
        ExtractionRunStore.Snapshot reconciledCancel =
                ExtractionRunStore.reconcileIfIdle(layout, now + 32L);
        check(!reconciledCancel.corrupt &&
                reconciledCancel.status != null &&
                ExtractionAvailability.FAILED.equals(
                        reconciledCancel.status.state) &&
                "Cancelled".equals(reconciledCancel.status.reason) &&
                reconciledCancel.progress != null &&
                ExtractionProgress.STATE_FAILED.equals(
                        reconciledCancel.progress.state),
                "run store reconcile idle cancel control");

        ExtractionRunStore.Start fifth = ExtractionRunStore.start(layout,
                fourth.run.runId, now + 40L, freeBytes, 300);
        check(!fifth.cancelled && fifth.run.runSeq == 5L,
                "run store fifth sequence");
        byte[] beforeStale = Files.readAllBytes(statusPath);
        expectFail(() -> ExtractionRunStore.start(layout,
                fourth.run.runId, now + 40L, freeBytes, 300),
                "EXTRACTION_RUN_STALE");
        check(Arrays.equals(beforeStale,
                Files.readAllBytes(statusPath)),
                "run store stale start preserves status");
        ExtractionRunStore.cancel(layout, fifth.run.runId, now + 41L,
                freeBytes);
        byte[] statusBeforeBusy = Files.readAllBytes(statusPath);
        Path ready = dir.resolve("child-ready");
        Process child = startChildLockHolder(fifth.run.childLock, ready);
        try {
            waitForFile(ready, 5000L);
            check(child.isAlive(), "run store child lock holder alive");
            ExtractionRunStore.Snapshot busy =
                    ExtractionRunStore.reconcileIfIdle(layout, now + 42L);
            check(!busy.corrupt && busy.childBusy &&
                    busy.status != null &&
                    ExtractionAvailability.RUNNING.equals(
                            busy.status.state) &&
                    ExtractionStatusStore.CONTROL_CANCEL.equals(
                            busy.status.control),
                    "run store child busy blocks reconcile");
            expectFail(() -> ExtractionRunStore.start(layout,
                    fifth.run.runId, now + 43L, freeBytes, 300),
                    "EXTRACTION_CHILD_BUSY");
            check(Arrays.equals(statusBeforeBusy,
                    Files.readAllBytes(statusPath)),
                    "run store child busy preserves status");
        } finally {
            child.destroyForcibly();
            child.waitFor(5L, TimeUnit.SECONDS);
            Files.deleteIfExists(ready);
        }
        ExtractionRunStore.Snapshot afterChild =
                ExtractionRunStore.reconcileIfIdle(layout, now + 44L);
        check(!afterChild.corrupt && !afterChild.childBusy &&
                afterChild.status != null &&
                ExtractionAvailability.FAILED.equals(
                        afterChild.status.state) &&
                "Cancelled".equals(afterChild.status.reason),
                "run store reconcile after child exits");

        ExtractionStatusStore.Stored available =
                ExtractionRunStore.markAvailable(layout);
        check(ExtractionStatusStore.validRunId(available.runId) &&
                ExtractionAvailability.AVAILABLE.equals(available.state) &&
                ExtractionStatusStore.CONTROL_NONE.equals(
                        available.control) && available.attempt.isEmpty() &&
                available.runSeq > afterChild.status.runSeq,
                "run store mark available");
        ExtractionRunStore.Snapshot availableSnapshot =
                ExtractionRunStore.reconcileIfIdle(layout, now + 50L);
        check(!availableSnapshot.corrupt &&
                availableSnapshot.status != null &&
                ExtractionAvailability.AVAILABLE.equals(
                        availableSnapshot.status.state),
                "run store available snapshot");

        byte[] corruptBytes = "broken-status\nsecond line\n"
                .getBytes(StandardCharsets.UTF_8);
        writeFile(statusPath, corruptBytes);
        ExtractionRunStore.Snapshot corrupt =
                ExtractionRunStore.reconcileIfIdle(layout, now + 51L);
        check(corrupt.corrupt && corrupt.status == null &&
                Arrays.equals(corruptBytes,
                        Files.readAllBytes(statusPath)),
                "run store corrupt status preserved");
        expectFail(() -> ExtractionRunStore.start(layout, "", now + 52L,
                freeBytes, 300), "EXTRACTION_STATUS_RECOVERY_REQUIRED");
        expectFail(() -> ExtractionRunStore.cancel(layout, "", now + 52L,
                freeBytes), "EXTRACTION_STATUS_RECOVERY_REQUIRED");
        check(Arrays.equals(corruptBytes, Files.readAllBytes(statusPath)),
                "run store corrupt status unchanged after rejects");

        ExtractionStatusStore.clear(statusPath);
        writeFile(statusPath, "paused\nPaused\n"
                .getBytes(StandardCharsets.UTF_8));
        ExtractionStatusStore.Stored legacy =
                ExtractionStatusStore.read(statusPath);
        check(legacy != null && legacy.legacy &&
                "".equals(legacy.runId) && legacy.runSeq == 0L &&
                ExtractionAvailability.PAUSED.equals(legacy.state),
                "run store legacy status read");
        ExtractionRunStore.Transition legacyCancel =
                ExtractionRunStore.cancel(layout, "", now + 60L,
                        freeBytes);
        check(legacyCancel.accepted && legacyCancel.terminal &&
                legacyCancel.status != null &&
                !legacyCancel.status.legacy &&
                ExtractionStatusStore.validRunId(
                        legacyCancel.status.runId) &&
                ExtractionAvailability.FAILED.equals(
                        legacyCancel.status.state) &&
                "Cancelled".equals(legacyCancel.status.reason) &&
                legacyCancel.progress != null &&
                legacyCancel.status.runId.equals(
                        legacyCancel.progress.runId) &&
                legacyCancel.progress.runSeq ==
                        legacyCancel.status.runSeq,
                "run store legacy paused cancel migration");
        long seqBeforeLoss = legacyCancel.status.runSeq;
        ExtractionStatusStore.clear(statusPath);
        ExtractionRunStore.Start lostStatus = ExtractionRunStore.start(
                layout, "", now + 70L, freeBytes, 300);
        check(!lostStatus.cancelled &&
                lostStatus.run.runSeq == seqBeforeLoss + 1L,
                "run store status loss sequence recovery");
        ExtractionLock parentHold =
                ExtractionLock.acquire(layout.extractionWorkDir());
        try {
            ExtractionRunStore.Transition parentPaused =
                    ExtractionRunStore.pause(layout,
                            lostStatus.run.runId, now + 71L);
            check(parentPaused.accepted && parentPaused.changed &&
                    parentPaused.status != null &&
                    ExtractionStatusStore.CONTROL_PAUSE.equals(
                            parentPaused.status.control),
                    "run store parent lock pause persisted");
            ExtractionRunStore.Snapshot busy =
                    ExtractionRunStore.reconcileIfIdle(
                            layout, now + 72L);
            check(!busy.corrupt && busy.parentBusy &&
                    !busy.childBusy && busy.status != null &&
                    ExtractionAvailability.RUNNING.equals(
                            busy.status.state) &&
                    ExtractionStatusStore.CONTROL_PAUSE.equals(
                            busy.status.control),
                    "run store parent lock blocks reconcile");
            Path work = layout.extractionWorkDir().toAbsolutePath()
                    .normalize();
            Path parentLock = work.getParent().resolve(
                    work.getFileName().toString() + ".lock");
            Process probe = startLockProbe(parentLock);
            check(probe.waitFor() == 3,
                    "run store reconcile probe preserves parent lock");
        } finally {
            parentHold.close();
        }
        ExtractionRunStore.Snapshot released =
                ExtractionRunStore.reconcileIfIdle(layout, now + 73L);
        check(!released.corrupt && !released.parentBusy &&
                !released.childBusy && released.status != null &&
                ExtractionAvailability.PAUSED.equals(
                        released.status.state) &&
                ExtractionStatusStore.CONTROL_NONE.equals(
                        released.status.control),
                "run store parent lock release finalizes pause");
        assertions++;
    }

    private static void testThermalPauseOutcome(Path tmp) throws Exception {
        Path dir = tmp.resolve("thermal-outcome");
        CompanionLayout layout = new CompanionLayout(dir);
        layout.ensureLayout();
        long now = 8_000_000L;
        long freeBytes = 1_000_000_000L;
        ExtractionRunStore.Start start = ExtractionRunStore.start(layout, "",
                now, freeBytes, 450);
        Path stateFile = layout.extractionWorkDir().resolve("state.txt");
        writeFile(stateFile, new byte[]{'1'});
        String detail = ExtractionThermal.pauseFailureMessage(452);
        ExtractionRunStore.Finish paused = ExtractionRunStore.finish(layout,
                start.run.runId, ExtractionAvailability.PAUSED, detail,
                now + 1L, freeBytes, 450, null);
        check(!paused.stale && !paused.cancelled && paused.paused &&
                paused.status != null &&
                ExtractionAvailability.PAUSED.equals(paused.status.state) &&
                "Paused".equals(paused.status.reason) &&
                paused.progress != null &&
                ExtractionProgress.STATE_PAUSED.equals(
                        paused.progress.state) &&
                detail.equals(paused.progress.message) &&
                Files.isRegularFile(stateFile),
                "unpersisted thermal pause still stops as recoverable pause");
    }

    /** A bad game file ends a run; the repaired folder starts a new one. */
    private static void testRepairedSource(Path tmp) throws Exception {
        CompanionLayout layout = new CompanionLayout(
                tmp.resolve("repaired-source"));
        layout.ensureLayout();
        long now = 9_000_000L;
        long freeBytes = 1_000_000_000L;
        ExtractionRunStore.Start first = ExtractionRunStore.start(layout, "",
                now, freeBytes, 300);
        check(!first.run.resume, "first run starts at the beginning");
        Path stateFile = layout.extractionWorkDir().resolve("state.txt");
        writeFile(stateFile, new byte[]{'1'});
        String reason = "EXTRACTION_SOURCE_DAMAGED stage=map_0 " +
                "kind=archive_damaged error=105 archives=Data/world.MPQ";
        ExtractionRunStore.Finish failed = ExtractionRunStore.finish(layout,
                first.run.runId, ExtractionAvailability.FAILED, reason,
                now + 1L, freeBytes, 300, null);
        check(ExtractionAvailability.FAILED.equals(failed.status.state) &&
                reason.equals(failed.status.reason) &&
                Files.isRegularFile(stateFile),
                "the reason is kept with the finished stages");
        // The same copy again goes on where it stopped.
        ExtractionRunStore.Start same = ExtractionRunStore.start(layout,
                first.run.runId, now + 2L, freeBytes, 300);
        check(same.run.resume, "an unchanged copy is resumed");
        ExtractionRunStore.finish(layout, same.run.runId,
                ExtractionAvailability.FAILED, reason, now + 3L, freeBytes,
                300, null);
        // A folder copied anew is another source. What the old one left is
        // not reused, though it is still there.
        ExtractionStatusStore.Stored available =
                ExtractionRunStore.markAvailable(layout);
        check(Files.isRegularFile(stateFile) &&
                available.reason.isEmpty() &&
                !ExtractionRunStore.start(layout, available.runId, now + 4L,
                        freeBytes, 300).run.resume,
                "a repaired folder starts at the beginning");
    }

    private static void testProcessWrapper(Path tmp) throws Exception {
        Path dir = tmp.resolve("extraction-process-wrapper");
        Files.createDirectories(dir);
        Path lock = dir.resolve("child.lock");
        writeFile(lock, new byte[0]);
        Path launcher = dir.resolve("launcher.sh");
        writeExecutable(launcher, "#!/bin/sh\n" +
                "[ \"$1\" = \"exec-locked\" ] || exit 9\n" +
                "[ -f \"$2\" ] || exit 8\n" +
                "shift 2\n" +
                "exec \"$@\"\n");
        Path script = dir.resolve("tool.sh");
        writeExecutable(script, "#!/bin/sh\n" +
                "printf 'wrapper-ok:%s\\n' \"$1\"\n");
        Path log = dir.resolve("wrapper.log");
        ExtractionProcessExecutor wrapped = new ExtractionProcessExecutor(
                launcher.toAbsolutePath(), lock.toAbsolutePath());
        ExtractionEngine.Listener listener = new ExtractionEngine.Listener() {
            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public void heartbeat() {
            }

            @Override
            public void progress(String stage, int completed, int total) {
            }
        };
        ExtractionEngine.ToolResult result = wrapped.run("wrapped",
                Arrays.asList(script.toAbsolutePath().toString(),
                        "arg one"), dir, log, listener);
        check(result.exitCode == 0 && !result.cancelled &&
                readText(log).contains("wrapper-ok:arg one"),
                "process executor wrapper command");
        expectFail(() -> new ExtractionProcessExecutor(
                Paths.get("relative-launcher"), lock.toAbsolutePath()),
                "EXTRACTION_PROCESS_LOCK_ARGUMENT");
        expectFail(() -> new ExtractionProcessExecutor(
                launcher.toAbsolutePath(),
                dir.resolve("missing.lock").toAbsolutePath()),
                "EXTRACTION_CHILD_LOCK");
        assertions++;
    }

    private static Process startLockProbe(Path lockPath) throws IOException {
        String java = Paths.get(System.getProperty("java.home"), "bin",
                "java").toString();
        String classpath = System.getProperty("java.class.path");
        return new ProcessBuilder(java, "-cp", classpath,
                "org.loa.companion.core.ExtractionRunStoreSelfTest",
                "lockprobe", lockPath.toAbsolutePath().toString())
                .redirectErrorStream(true)
                .start();
    }

    private static Process startOrphanOpener(Path lockPath, Path ready,
                                             Path go) throws IOException {
        String java = Paths.get(System.getProperty("java.home"), "bin",
                "java").toString();
        String classpath = System.getProperty("java.class.path");
        return new ProcessBuilder(java, "-cp", classpath,
                "org.loa.companion.core.ExtractionRunStoreSelfTest",
                "orphanopen", lockPath.toAbsolutePath().toString(),
                ready.toAbsolutePath().toString(),
                go.toAbsolutePath().toString())
                .redirectErrorStream(true)
                .start();
    }

    private static Process startChildLockHolder(Path lockPath, Path ready)
            throws IOException {
        String java = Paths.get(System.getProperty("java.home"), "bin",
                "java").toString();
        String classpath = System.getProperty("java.class.path");
        return new ProcessBuilder(java, "-cp", classpath,
                "org.loa.companion.core.ExtractionRunStoreSelfTest",
                "childlockhold", lockPath.toAbsolutePath().toString(),
                ready.toAbsolutePath().toString())
                .redirectErrorStream(true)
                .start();
    }

    private static void waitForFile(Path path, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(path)) {
                return;
            }
            Thread.sleep(20L);
        }
        throw new AssertionError("TIMEOUT_WAITING_FOR " + path);
    }

    private static void writeFile(Path path, byte[] data) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, data);
    }

    private static void writeExecutable(Path path, String content)
            throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
        try {
            Files.setPosixFilePermissions(path,
                    PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) {
            path.toFile().setExecutable(true, true);
        }
    }

    private static String readText(Path path) throws IOException {
        return new String(Files.readAllBytes(path),
                StandardCharsets.UTF_8);
    }

    private static void expectFail(Action action, String expected)
            throws Exception {
        try {
            action.run();
        } catch (Exception exc) {
            String message = exc.getMessage();
            check(message != null && message.contains(expected),
                    "expected " + expected + " got " + message);
            return;
        }
        throw new AssertionError("Expected failure " + expected);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static int assertions = 0;
}
