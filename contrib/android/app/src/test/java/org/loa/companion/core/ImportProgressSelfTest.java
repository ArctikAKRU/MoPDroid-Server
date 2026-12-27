package org.loa.companion.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Host-side checks for durable import progress and single-worker ownership. */
final class ImportProgressSelfTest {
    private interface Action {
        void run() throws Exception;
    }

    private static int cases = 0;

    private ImportProgressSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "lockprobe".equals(args[0])) {
            CompanionLayout layout = new CompanionLayout(
                    Paths.get(args[1]));
            try {
                ImportRunStore.Handle handle = ImportRunStore.begin(layout,
                        ImportProgress.ROUTE_DATA, "", false, 1L);
                handle.close();
                System.out.println("LOCK_PROBE_ACQUIRED");
            } catch (IOException exc) {
                System.out.println("LOCK_PROBE_BUSY " + exc.getMessage());
            }
            System.out.flush();
            Thread.sleep(100L);
            return;
        }
        if (args.length == 2 && "killprobe".equals(args[0])) {
            CompanionLayout layout = new CompanionLayout(
                    Paths.get(args[1]));
            ImportRunStore.Handle handle = ImportRunStore.begin(layout,
                    ImportProgress.ROUTE_DATA, "", false, 1L);
            ImportRunStore.advance(handle,
                    ImportProgress.STAGE_PREFLIGHT, 1, 1,
                    "preflight done", 2L);
            System.out.println("KILL_PROBE_READY");
            System.out.flush();
            Thread.sleep(60000L);
            handle.close();
            return;
        }
        Path tmp = Files.createTempDirectory("loa-import-selftest-");
        try {
            test(tmp);
        } finally {
            deleteTree(tmp);
        }
        System.out.println("IMPORT_PROGRESS_SELF_TEST_PASS cases=" + cases);
    }

    static void test(Path tmp) throws Exception {
        testProgress(tmp);
        testStore(tmp);
    }

    private static void testProgress(Path tmp) throws Exception {
        long now = 9_000_000L;
        String runId = "0123456789abcdef";
        ImportProgress data = ImportProgress.initial(runId, 1L,
                ImportProgress.ROUTE_DATA, "", now);
        check(ImportProgress.STATE_RUNNING.equals(data.state) &&
                ImportProgress.STAGE_PREFLIGHT.equals(data.stage) &&
                data.stageTotal == -1 && data.overallPercent == -1,
                "import initial progress is indeterminate preflight");
        data = data.advance(ImportProgress.STAGE_PREFLIGHT, 1, 1,
                "Source checked", now + 1L);
        check(data.overallPercent == 2 &&
                data.stageComplete(ImportProgress.STAGE_PREFLIGHT),
                "import preflight completes below full progress");
        data = data.advance(ImportProgress.STAGE_COPY, 5, -1,
                "Copying files", now + 2L);
        check(data.overallPercent == -1 && data.stageTotal == -1 &&
                !data.stageComplete(ImportProgress.STAGE_COPY),
                "import unknown copy total stays indeterminate");
        data = data.advance(ImportProgress.STAGE_COPY, 1, 1,
                "Source copied", now + 3L);
        check(data.overallPercent == 40 &&
                data.stageComplete(ImportProgress.STAGE_COPY),
                "import source copy handoff stays below full progress");
        final ImportProgress beforeBack = data;
        expectFail(() -> beforeBack.advance(
                ImportProgress.STAGE_PREFLIGHT, 1, 1, "Back", now + 4L),
                "IMPORT_PROGRESS_STAGE_ORDER");
        expectFail(() -> beforeBack.advance(
                ImportProgress.STAGE_CLEANUP, 1, 1, "Skip", now + 4L),
                "IMPORT_PROGRESS_STAGE_ORDER");
        data = data.advance(ImportProgress.STAGE_MANIFEST, 1, 1,
                "Manifest generated", now + 4L);
        check(data.overallPercent == 58, "import manifest cumulative weight");
        data = data.advance(ImportProgress.STAGE_STAGE, 1, 1,
                "Staged and verified", now + 5L);
        check(data.overallPercent == 80, "import staging cumulative weight");
        data = data.advance(ImportProgress.STAGE_CLEANUP, 1, 1,
                "Import root cleaned", now + 6L);
        check(data.overallPercent == 85, "import cleanup cumulative weight");
        expectFail(() -> beforeBack.complete(now + 7L),
                "IMPORT_PROGRESS_INCOMPLETE");
        data = data.advance(ImportProgress.STAGE_DATABASE, 0, -1,
                "Preparing database", now + 7L);
        check(data.overallPercent == -1,
                "import database preparation is indeterminate");
        data = data.advance(ImportProgress.STAGE_DATABASE, 1, 1,
                "Database ready", now + 8L);
        check(data.overallPercent == 99,
                "import holds 100 until completed transition");
        data = data.complete(now + 9L);
        check(ImportProgress.STATE_COMPLETED.equals(data.state) &&
                ImportProgress.STAGE_COMPLETE.equals(data.stage) &&
                data.overallPercent == 100,
                "import completion reserves 100 percent");
        casePass("progress_stage_order_and_100_reserved");

        Path dir = tmp.resolve("import-progress");
        CompanionLayout layout = new CompanionLayout(dir);
        layout.ensureLayout();
        Path path = layout.importProgressFile();
        ImportProgress.write(path, data);
        ImportProgress stored = ImportProgress.read(path);
        check(stored.state.equals(data.state) &&
                stored.stage.equals(ImportProgress.STAGE_COMPLETE) &&
                stored.overallPercent == 100 &&
                stored.runId.equals(runId),
                "import completed progress round trips");

        ImportProgress original = ImportProgress.initial(
                "fedcba9876543210", 4L,
                ImportProgress.ROUTE_ORIGINAL, "enUS", now);
        original = original.advance(ImportProgress.STAGE_PREFLIGHT,
                1, 1, "Preflight", now + 1L);
        original = original.advance(ImportProgress.STAGE_COPY, 3, -1,
                "Copying archives", now + 2L);
        check(original.overallPercent == -1 &&
                original.locale.equals("enUS"),
                "import original copy is indeterminate and keeps locale");
        original = original.advance(ImportProgress.STAGE_COPY, 1, 1,
                "Archives copied", now + 3L);
        original = original.advance(ImportProgress.STAGE_RECHECK, 1, 1,
                "Source unchanged", now + 4L);
        original = original.advance(ImportProgress.STAGE_VERIFY, 1, 1,
                "Private copy verified", now + 5L);
        original = original.advance(ImportProgress.STAGE_PERSIST, 1, 1,
                "Source persisted", now + 6L);
        check(original.overallPercent == 99,
                "import original awaits completion for 100");
        original = original.complete(now + 7L);
        check(original.overallPercent == 100,
                "import original completes after final verification");

        ImportProgress incomplete = ImportProgress.initial(
                "1111222233334444", 2L,
                ImportProgress.ROUTE_DATA, "", now);
        expectFail(() -> incomplete.complete(now + 1L),
                "IMPORT_PROGRESS_INCOMPLETE");
        ImportProgress rewound = beforeBack.restartStage(
                ImportProgress.STAGE_COPY, "Saved staged data missing", now);
        check(rewound.stage.equals(ImportProgress.STAGE_COPY) &&
                rewound.stageDone == 0 && rewound.overallPercent == -1 &&
                rewound.message.contains("missing"),
                "import restartStage rewinds with explanation");
        expectFail(() -> beforeBack.restartStage(
                ImportProgress.STAGE_MANIFEST, "forward", now),
                "IMPORT_PROGRESS_STAGE_ORDER");
        casePass("progress_routes_and_restart_stage");
    }

    private static void testStore(Path tmp) throws Exception {
        long now = 9_100_000L;
        CompanionLayout layout = new CompanionLayout(
                tmp.resolve("import-store"));
        layout.ensureLayout();
        ImportRunStore.Handle first = ImportRunStore.begin(layout,
                ImportProgress.ROUTE_DATA, "", false, now);
        check(first.runSeq == 1L &&
                ImportProgress.STAGE_PREFLIGHT.equals(
                        first.progress().stage) &&
                first.progress().overallPercent == -1,
                "import begin creates durable running record");
        byte[] firstRecord = Files.readAllBytes(
                layout.importProgressFile());
        expectFail(() -> ImportRunStore.begin(layout,
                ImportProgress.ROUTE_DATA, "", false, now + 1L),
                "IMPORT_ALREADY_RUNNING");
        check(Arrays.equals(firstRecord,
                Files.readAllBytes(layout.importProgressFile())),
                "second start in process leaves record unchanged");
        casePass("start_busy_same_process_record_unchanged");

        ImportRunStore.advance(first, ImportProgress.STAGE_PREFLIGHT,
                1, 1, "Preflight", now + 2L);
        ImportRunStore.advance(first, ImportProgress.STAGE_COPY,
                1, 1, "Copied", now + 3L);
        check(first.progress().overallPercent == 40,
                "import store persists copy handoff progress");
        String firstId = first.runId;
        first.close();
        check(Files.exists(layout.stateDir().resolve(
                ImportRunStore.LOCK_NAME)),
                "lock file retained after release");
        ImportRunStore.Handle resumed = ImportRunStore.begin(layout,
                ImportProgress.ROUTE_DATA, "", true, now + 10L);
        check(resumed.runSeq == 2L &&
                !resumed.runId.equals(firstId) &&
                ImportProgress.STAGE_COPY.equals(
                        resumed.progress().stage) &&
                resumed.progress().stageDone == 1 &&
                resumed.progress().overallPercent == 40 &&
                resumed.progress().message.contains("interrupted") &&
                resumed.progress().message.contains("40%"),
                "import resume continues saved stage with interruption " +
                        "explanation");
        casePass("process_death_shown_interrupted_not_cancelled");

        expectFail(() -> ImportRunStore.advance(first,
                ImportProgress.STAGE_MANIFEST, 1, 1, "Stale", now + 11L),
                "IMPORT_RUN_STALE");
        expectFail(() -> ImportRunStore.failCode(first, "FAILED",
                "Stale", now + 11L), "IMPORT_RUN_STALE");
        expectFail(() -> ImportRunStore.message(first, "Stale",
                now + 11L), "IMPORT_RUN_STALE");
        ImportProgress current = ImportProgress.read(
                layout.importProgressFile());
        check(current.runId.equals(resumed.runId) &&
                current.runSeq == 2L &&
                !current.message.contains("Stale"),
                "stale import attempt cannot overwrite newer record");
        casePass("old_attempt_reports_rejected_without_record_change");
        expectFail(() -> ImportRunStore.begin(layout,
                ImportProgress.ROUTE_DATA, "", false, now + 12L),
                "IMPORT_ALREADY_RUNNING");

        ImportRunStore.advance(resumed, ImportProgress.STAGE_MANIFEST,
                1, 1, "Manifest", now + 12L);
        ImportRunStore.advance(resumed, ImportProgress.STAGE_STAGE,
                1, 1, "Staged", now + 13L);
        check(ImportRunStore.stageComplete(resumed,
                ImportProgress.STAGE_STAGE),
                "import store reports completed stage");
        ImportRunStore.advance(resumed, ImportProgress.STAGE_CLEANUP,
                1, 1, "Cleaned", now + 14L);
        ImportRunStore.advance(resumed, ImportProgress.STAGE_DATABASE,
                0, -1, "Preparing database", now + 15L);
        ImportRunStore.advance(resumed, ImportProgress.STAGE_DATABASE,
                1, 1, "Database ready", now + 16L);
        ImportProgress finished = ImportRunStore.finish(resumed,
                now + 17L);
        check(ImportProgress.STATE_COMPLETED.equals(finished.state) &&
                finished.overallPercent == 100,
                "import finish only after database completion");
        ImportProgress afterTerminal = ImportRunStore.failCode(resumed,
                "FAILED", "late", now + 18L);
        check(ImportProgress.STATE_COMPLETED.equals(
                afterTerminal.state) &&
                afterTerminal.code.isEmpty(),
                "terminal outcome immutable within attempt");
        expectFail(() -> ImportRunStore.advance(resumed,
                ImportProgress.STAGE_COPY, 1, 1, "late", now + 18L),
                "IMPORT_RUN_NOT_RUNNING");
        resumed.close();
        casePass("finish_and_terminal_immutable");

        CompanionLayout failures = new CompanionLayout(
                tmp.resolve("import-failures"));
        failures.ensureLayout();
        ImportRunStore.Handle failed = ImportRunStore.begin(failures,
                ImportProgress.ROUTE_DATA, "", false, now);
        ImportProgress sourceChanged = ImportRunStore.fail(failed,
                new IOException("EXTRACTION_SOURCE_CHANGED"), "changed",
                now + 1L);
        check(ImportProgress.STATE_FAILED.equals(sourceChanged.state) &&
                ImportRunStore.OUTCOME_SOURCE_CHANGED.equals(
                        sourceChanged.code) &&
                sourceChanged.overallPercent <= 99,
                "import failure records source changed");
        ImportProgress secondFail = ImportRunStore.failCode(failed,
                "NO_SPACE", "late", now + 2L);
        check(ImportProgress.STATE_FAILED.equals(secondFail.state) &&
                ImportRunStore.OUTCOME_SOURCE_CHANGED.equals(
                        secondFail.code),
                "failed outcome immutable within attempt");
        failed.close();
        ImportRunStore.Handle cancelled = ImportRunStore.begin(failures,
                ImportProgress.ROUTE_DATA, "", false, now + 2L);
        ImportProgress stopped = ImportRunStore.fail(cancelled,
                new IOException("IMPORT_CANCELLED copied=1"), "cancelled",
                now + 3L);
        check(ImportProgress.STATE_CANCELLED.equals(stopped.state) &&
                ImportRunStore.OUTCOME_CANCELLED.equals(stopped.code),
                "import cancel records distinct cancelled state");
        cancelled.close();
        ImportRunStore.Handle revoked = ImportRunStore.begin(failures,
                ImportProgress.ROUTE_DATA, "", false, now + 4L);
        ImportProgress grant = ImportRunStore.fail(revoked,
                new IOException("IMPORT_OPEN_FAILED"), "grant", now + 5L);
        check(ImportRunStore.OUTCOME_GRANT_REVOKED.equals(grant.code),
                "import failure records revoked grant");
        revoked.close();
        ImportRunStore.Handle full = ImportRunStore.begin(failures,
                ImportProgress.ROUTE_DATA, "", false, now + 6L);
        ImportProgress space = ImportRunStore.fail(full,
                new IOException("LOW_SPACE need=10"), "space", now + 7L);
        check(ImportRunStore.OUTCOME_NO_SPACE.equals(space.code),
                "import failure records full storage");
        full.close();
        ImportRunStore.Handle other = ImportRunStore.begin(failures,
                ImportProgress.ROUTE_DATA, "", false, now + 8L);
        ImportProgress generic = ImportRunStore.fail(other,
                new RuntimeException("boom"), "failed", now + 9L);
        check(ImportRunStore.OUTCOME_FAILED.equals(generic.code),
                "import failure defaults to failed outcome");
        other.close();
        casePass("failure_outcomes_distinct");

        testCrossProcessLock(tmp.resolve("import-xproc"), now);
        testCancelKeepsLock(tmp.resolve("import-cancel"), now);
        testFaultInjectionAndCrashBoundaries(tmp.resolve("import-crash"),
                now);
        testStaleAttemptRace(tmp.resolve("import-race"), now);
        testRecoveryDecisions(tmp.resolve("import-recovery"));

        CompanionLayout corrupt = new CompanionLayout(
                tmp.resolve("import-corrupt"));
        corrupt.ensureLayout();
        byte[] statusBytes = "status-before\n".getBytes(
                StandardCharsets.UTF_8);
        byte[] extractionBytes = "extraction-before\n".getBytes(
                StandardCharsets.UTF_8);
        Files.write(corrupt.extractionStatusFile(), statusBytes);
        Files.write(corrupt.extractionProgressFile(), extractionBytes);
        byte[] corruptBytes = ("format=loa-import-progress/v1\n" +
                "run_id=deadbeef\n").getBytes(StandardCharsets.UTF_8);
        Files.write(corrupt.importProgressFile(), corruptBytes);
        expectFail(() -> ImportRunStore.begin(corrupt,
                ImportProgress.ROUTE_DATA, "", false, now),
                "IMPORT_PROGRESS_RECOVERY_REQUIRED");
        check(Arrays.equals(statusBytes,
                Files.readAllBytes(corrupt.extractionStatusFile())) &&
                Arrays.equals(extractionBytes,
                        Files.readAllBytes(corrupt.extractionProgressFile())),
                "truncated import record leaves extraction files unchanged");
        Path quarantine = corrupt.stateDir().resolve(
                "import-progress.quarantine");
        check(Arrays.equals(corruptBytes,
                Files.readAllBytes(quarantine)),
                "corrupt import record quarantined once");
        byte[] secondCorrupt = "garbage\n".getBytes(
                StandardCharsets.UTF_8);
        Files.write(corrupt.importProgressFile(), secondCorrupt);
        expectFail(() -> ImportRunStore.begin(corrupt,
                ImportProgress.ROUTE_DATA, "", false, now),
                "IMPORT_PROGRESS_RECOVERY_REQUIRED_QUARANTINE_NOT_UPDATED");
        check(Arrays.equals(corruptBytes,
                Files.readAllBytes(quarantine)),
                "quarantine copy stays bounded to first corrupt record");
        casePass("corrupt_record_quarantined_without_touching_extraction");

        CompanionLayout race = new CompanionLayout(
                tmp.resolve("import-quarantine-race"));
        race.ensureLayout();
        byte[] originalCorrupt = "not-a-record\n".getBytes(
                StandardCharsets.UTF_8);
        Files.write(race.importProgressFile(), originalCorrupt);
        final ImportProgress replacement = ImportProgress.initial(
                "0123456789abcdef", 1L, ImportProgress.ROUTE_DATA, "", now);
        ImportRunStore.setTestReadFault(new ImportRunStore.ReadFault() {
            @Override
            public void beforeQuarantine(Path path) throws IOException {
                ImportProgress.write(path, replacement);
            }
        });
        try {
            expectFail(() -> ImportRunStore.begin(race,
                    ImportProgress.ROUTE_DATA, "", false, now),
                    "IMPORT_PROGRESS_RECOVERY_REQUIRED");
        } finally {
            ImportRunStore.setTestReadFault(null);
        }
        check(Arrays.equals(originalCorrupt,
                Files.readAllBytes(race.stateDir().resolve(
                        "import-progress.quarantine"))),
                "quarantine preserves bytes captured by first read");
        check(replacement.runId.equals(
                ImportProgress.read(race.importProgressFile()).runId),
                "replacement valid record remains untouched");
        casePass("quarantine_preserves_original_bytes_if_replaced");

        Path mutDir = tmp.resolve("import-mutations");
        CompanionLayout mutations = new CompanionLayout(mutDir);
        mutations.ensureLayout();
        String baseRecord = "format=loa-import-progress/v1\n" +
                "run_id=0123456789abcdef\nrun_seq=1\nroute=data\n" +
                "locale=\nstate=running\nstage=preflight\n" +
                "stage_done=0\nstage_total=-1\noverall_percent=-1\n" +
                "updated_at=1\ncode=\nmessage=Checking\n";
        String[] mutationsList = new String[]{
                baseRecord.replace("run_seq=1", "run_seq=not-a-number"),
                baseRecord.replace("stage_done=0", "stage_done=-1"),
                baseRecord.replace("stage_total=-1", "stage_total=0"),
                baseRecord.replace("overall_percent=-1",
                        "overall_percent=101"),
                baseRecord.replace("state=running", "state=bogus"),
                baseRecord.replace("stage=preflight", "stage=bogus"),
                baseRecord.replace("route=data", "route=bogus"),
                baseRecord + "duplicate=1\n" + "message=dup\n",
                baseRecord.replace("message=Checking", "message=bad\r"),
                baseRecord.replace("message=Checking", "message=bad\0"),
                baseRecord.replace("updated_at=1",
                        "updated_at=999999999999999999999999999999")};
        for (String mutated : mutationsList) {
            Files.write(mutations.importProgressFile(),
                    mutated.getBytes(StandardCharsets.UTF_8));
            expectFail(() -> ImportProgress.read(
                    mutations.importProgressFile()),
                    "IMPORT_PROGRESS_");
        }
        casePass("mutated_fields_controlled_recovery");

        Path unsafeDir = tmp.resolve("import-read-error");
        CompanionLayout unsafe = new CompanionLayout(unsafeDir);
        unsafe.ensureLayout();
        Files.createDirectory(unsafe.importProgressFile());
        expectFail(() -> ImportRunStore.begin(unsafe,
                ImportProgress.ROUTE_DATA, "", false, now),
                "IMPORT_PROGRESS_UNSAFE");
        check(Files.isDirectory(unsafe.importProgressFile()) &&
                !Files.exists(unsafe.stateDir().resolve(
                        "import-progress.quarantine")),
                "unsafe record reported without quarantine or file change");

        CompanionLayout readError = new CompanionLayout(
                tmp.resolve("import-read-fault"));
        readError.ensureLayout();
        ImportRunStore.Handle seeded = ImportRunStore.begin(readError,
                ImportProgress.ROUTE_DATA, "", false, now);
        ImportRunStore.advance(seeded, ImportProgress.STAGE_PREFLIGHT,
                1, 1, "preflight", now + 1L);
        seeded.close();
        byte[] validRecord = Files.readAllBytes(
                readError.importProgressFile());
        ImportRunStore.setTestReadFault(new ImportRunStore.ReadFault() {
            @Override
            public void beforeRead(Path path) throws IOException {
                throw new IOException("SYNTHETIC_READ_ERROR");
            }
        });
        try {
            expectFail(() -> ImportRunStore.begin(readError,
                    ImportProgress.ROUTE_DATA, "", false, now + 2L),
                    "IMPORT_PROGRESS_READ_FAILED");
        } finally {
            ImportRunStore.setTestReadFault(null);
        }
        check(Arrays.equals(validRecord,
                Files.readAllBytes(readError.importProgressFile())) &&
                !Files.exists(readError.stateDir().resolve(
                        "import-progress.quarantine")),
                "read fault leaves valid record and no quarantine");
        casePass("read_error_no_quarantine_record_unchanged");

        Path future = corrupt.importProgressFile();
        byte[] futureBytes = ("format=" + ImportProgress.FORMAT_PREFIX +
                "99\nrun_id=0123456789abcdef\nfuture=1\n")
                .getBytes(StandardCharsets.UTF_8);
        Files.write(future, futureBytes);
        expectFail(() -> ImportRunStore.begin(corrupt,
                ImportProgress.ROUTE_DATA, "", false, now),
                "IMPORT_PROGRESS_UNSUPPORTED");
        check(Arrays.equals(futureBytes, Files.readAllBytes(future)),
                "unknown future import record preserved and reported " +
                        "unsupported");
        casePass("future_version_preserved_unsupported");

        Path every = tmp.resolve("import-truncation");
        CompanionLayout truncation = new CompanionLayout(every);
        truncation.ensureLayout();
        Files.write(truncation.extractionStatusFile(), statusBytes);
        Files.write(truncation.extractionProgressFile(), extractionBytes);
        String valid = "format=loa-import-progress/v1\n" +
                "run_id=0123456789abcdef\nrun_seq=1\nroute=data\n" +
                "locale=\nstate=running\nstage=preflight\n" +
                "stage_done=0\nstage_total=-1\noverall_percent=-1\n" +
                "updated_at=1\ncode=\nmessage=Checking\n";
        byte[] validBytes = valid.getBytes(StandardCharsets.UTF_8);
        for (int len = 0; len < validBytes.length; len++) {
            Files.write(truncation.importProgressFile(),
                    Arrays.copyOf(validBytes, len));
            expectFail(() -> ImportProgress.read(
                    truncation.importProgressFile()),
                    len == 0 ? "IMPORT_PROGRESS_INVALID" :
                            "IMPORT_PROGRESS_");
            check(Arrays.equals(statusBytes,
                    Files.readAllBytes(truncation.extractionStatusFile())) &&
                    Arrays.equals(extractionBytes,
                    Files.readAllBytes(
                            truncation.extractionProgressFile())),
                    "truncated record leaves extraction files unchanged");
        }
        casePass("record_truncated_every_byte_offset");
        Files.deleteIfExists(truncation.importProgressFile());
        Files.deleteIfExists(truncation.stateDir().resolve(
                "import-progress.quarantine"));
        ImportRunStore.Handle recovered = ImportRunStore.begin(truncation,
                ImportProgress.ROUTE_DATA, "", false, now + 1L);
        check(Arrays.equals(statusBytes,
                Files.readAllBytes(truncation.extractionStatusFile())) &&
                Arrays.equals(extractionBytes,
                        Files.readAllBytes(
                                truncation.extractionProgressFile())),
                "import recovery lock release preserves extraction files");
        recovered.close();
        casePass("lock_release_preserves_unrelated_files");
    }

    private static void testCrossProcessLock(Path dir, long now)
            throws Exception {
        CompanionLayout layout = new CompanionLayout(dir);
        layout.ensureLayout();
        ImportRunStore.Handle held = ImportRunStore.begin(layout,
                ImportProgress.ROUTE_DATA, "", false, now);
        byte[] record = Files.readAllBytes(layout.importProgressFile());
        String java = Paths.get(System.getProperty("java.home"), "bin",
                "java").toString();
        String classpath = System.getProperty("java.class.path");
        Process child = new ProcessBuilder(java,
                "-Djava.home=" + System.getProperty("java.home"),
                "-cp", classpath,
                "org.loa.companion.core.ImportProgressSelfTest",
                "lockprobe", layout.root().toAbsolutePath().toString())
                .redirectErrorStream(true)
                .start();
        AtomicReference<Throwable> pollError = new AtomicReference<>();
        AtomicBoolean polled = new AtomicBoolean(false);
        Thread poller = new Thread(() -> {
            while (child.isAlive()) {
                try {
                    ImportProgress status = ImportRunStore.read(layout);
                    if (status == null) {
                        throw new IOException("status disappeared");
                    }
                    polled.set(true);
                } catch (Throwable exc) {
                    pollError.set(exc);
                    break;
                }
                Thread.yield();
            }
        });
        poller.start();
        byte[] output = child.getInputStream().readAllBytes();
        check(child.waitFor(10L, TimeUnit.SECONDS) && child.exitValue() == 0,
                "cross-process lock probe exits cleanly");
        poller.join(10000L);
        check(!poller.isAlive(), "status poller exited");
        check(pollError.get() == null && polled.get(),
                "in-process status polling succeeded while child probed: " +
                        pollError.get());
        String text = new String(output, StandardCharsets.UTF_8);
        check(text.contains("LOCK_PROBE_BUSY") &&
                text.contains("IMPORT_ALREADY_RUNNING"),
                "second process reports busy: " + text);
        check(Arrays.equals(record,
                Files.readAllBytes(layout.importProgressFile())),
                "second process leaves record unchanged");
        held.close();
        casePass("start_busy_second_process_record_unchanged");

        Path realParent = Files.createDirectories(
                dir.resolve("alias-real-parent"));
        Path realRoot = Files.createDirectories(realParent.resolve("root"));
        Path aliasParent = Files.createSymbolicLink(
                dir.resolve("alias-parent"), realParent);
        CompanionLayout direct = new CompanionLayout(realRoot);
        CompanionLayout alias = new CompanionLayout(
                aliasParent.resolve("root"));
        ImportRunStore.Handle directHandle = ImportRunStore.begin(direct,
                ImportProgress.ROUTE_DATA, "", false, now + 20L);
        ImportRunStore.advance(directHandle,
                ImportProgress.STAGE_PREFLIGHT, 1, 1, "preflight",
                now + 21L);
        expectFail(() -> ImportRunStore.begin(alias,
                ImportProgress.ROUTE_DATA, "", false, now + 22L),
                "IMPORT_ALREADY_RUNNING");
        ImportRunStore.advance(directHandle, ImportProgress.STAGE_COPY,
                1, 1, "copy", now + 23L);
        check(ImportProgress.STAGE_COPY.equals(
                directHandle.progress().stage),
                "alias busy start does not release existing process lock");
        directHandle.close();
        ImportRunStore.Handle aliasHandle = ImportRunStore.begin(alias,
                ImportProgress.ROUTE_DATA, "", false, now + 24L);
        aliasHandle.close();
        casePass("lock_identity_alias_same_directory_busy");

        CompanionLayout killLayout = new CompanionLayout(
                dir.resolve("kill-child"));
        killLayout.ensureLayout();
        Process killChild = new ProcessBuilder(java,
                "-Djava.home=" + System.getProperty("java.home"),
                "-cp", classpath,
                "org.loa.companion.core.ImportProgressSelfTest",
                "killprobe", killLayout.root().toAbsolutePath().toString())
                .redirectErrorStream(true)
                .start();
        BufferedReader reader = new BufferedReader(new InputStreamReader(
                killChild.getInputStream(), StandardCharsets.UTF_8));
        String ready = reader.readLine();
        check("KILL_PROBE_READY".equals(ready),
                "kill probe child wrote durable stage: " + ready);
        check(killChild.isAlive(), "kill probe child alive before kill");
        killChild.destroyForcibly();
        check(killChild.waitFor(10L, TimeUnit.SECONDS) &&
                !killChild.isAlive(), "kill probe child halted");
        reader.close();
        ImportRunStore.Handle resumedKill = ImportRunStore.begin(
                killLayout, ImportProgress.ROUTE_DATA, "", true,
                now + 30L);
        check(ImportProgress.STATE_RUNNING.equals(
                resumedKill.progress().state) &&
                resumedKill.progress().stageComplete(
                        ImportProgress.STAGE_PREFLIGHT) &&
                resumedKill.progress().overallPercent < 100,
                "child process kill releases lock and resumes durable stage");
        resumedKill.close();
        casePass("child_process_kill_releases_lock_and_resumes");
    }

    private static void testCancelKeepsLock(Path dir, long now)
            throws Exception {
        CompanionLayout layout = new CompanionLayout(dir);
        layout.ensureLayout();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch stop = new CountDownLatch(1);
        AtomicBoolean cancelRequested = new AtomicBoolean(false);
        AtomicReference<Throwable> workerError = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                ImportRunStore.Handle handle = ImportRunStore.begin(layout,
                        ImportProgress.ROUTE_DATA, "", false, now);
                ImportRunStore.advance(handle,
                        ImportProgress.STAGE_PREFLIGHT, 1, 1, "preflight",
                        now + 1L);
                started.countDown();
                while (!cancelRequested.get()) {
                    Thread.sleep(5L);
                }
                stop.await(10L, TimeUnit.SECONDS);
                ImportRunStore.fail(handle,
                        new IOException("IMPORT_CANCELLED"),
                        "Cancelled", now + 2L);
                handle.close();
            } catch (Throwable exc) {
                workerError.set(exc);
            }
        });
        worker.start();
        check(started.await(10L, TimeUnit.SECONDS),
                "cancel worker started");
        cancelRequested.set(true);
        expectFail(() -> ImportRunStore.begin(layout,
                ImportProgress.ROUTE_DATA, "", false, now + 3L),
                "IMPORT_ALREADY_RUNNING");
        stop.countDown();
        worker.join(10000L);
        check(!worker.isAlive(), "cancel worker exited");
        check(workerError.get() == null,
                "cancel worker error " + workerError.get());
        ImportProgress cancelled = ImportProgress.read(
                layout.importProgressFile());
        check(ImportProgress.STATE_CANCELLED.equals(cancelled.state),
                "cancel recorded after worker exit");
        ImportRunStore.Handle next = ImportRunStore.begin(layout,
                ImportProgress.ROUTE_DATA, "", false, now + 4L);
        next.close();
        casePass("cancel_keeps_lock_until_worker_exits");
    }

    private static void testFaultInjectionAndCrashBoundaries(Path dir,
                                                             long now)
            throws Exception {
        CompanionLayout layout = new CompanionLayout(dir.resolve("fault"));
        layout.ensureLayout();
        ImportRunStore.Handle handle = ImportRunStore.begin(layout,
                ImportProgress.ROUTE_DATA, "", false, now);
        ImportRunStore.advance(handle, ImportProgress.STAGE_PREFLIGHT,
                1, 1, "preflight", now + 1L);
        final ImportRunStore.FaultInjector[] state =
                new ImportRunStore.FaultInjector[1];
        state[0] = new ImportRunStore.FaultInjector() {
            @Override
            public void beforeWrite(String operation,
                                    ImportProgress next) throws IOException {
                throw new IOException("FAULT_STORAGE_FULL");
            }
        };
        ImportRunStore.setTestFault(state[0]);
        try {
            expectFail(() -> ImportRunStore.advance(handle,
                    ImportProgress.STAGE_COPY, 1, 1, "copy", now + 2L),
                    "FAULT_STORAGE_FULL");
        } finally {
            ImportRunStore.setTestFault(null);
        }
        ImportProgress previous = ImportProgress.read(
                layout.importProgressFile());
        check(ImportProgress.STAGE_PREFLIGHT.equals(previous.stage) &&
                previous.stageComplete(ImportProgress.STAGE_PREFLIGHT),
                "failed record write leaves previous record readable");
        handle.close();
        casePass("storage_full_on_record_write_keeps_previous");

        CompanionLayout renameLayout = new CompanionLayout(
                dir.resolve("after-rename-finish"));
        renameLayout.ensureLayout();
        ImportRunStore.Handle renameHandle = ImportRunStore.begin(
                renameLayout, ImportProgress.ROUTE_DATA, "", false, now);
        String[] renameStages = ImportProgress.stagesFor(
                ImportProgress.ROUTE_DATA);
        advanceThrough(renameHandle, renameStages,
                renameStages.length - 2, now);
        ImportRunStore.setTestFault(new ImportRunStore.FaultInjector() {
            @Override
            public void beforeWrite(String operation,
                                    ImportProgress next) {
            }

            @Override
            public void afterWrite(String operation,
                                   ImportProgress next) throws IOException {
                if ("finish".equals(operation)) {
                    throw new IOException("FAULT_AFTER_RENAME");
                }
            }
        });
        try {
            expectFail(() -> ImportRunStore.finish(renameHandle,
                    now + 50L), "FAULT_AFTER_RENAME");
        } finally {
            ImportRunStore.setTestFault(null);
        }
        byte[] durableTerminal = Files.readAllBytes(
                renameLayout.importProgressFile());
        ImportProgress terminal = ImportRunStore.fail(renameHandle,
                new IOException("late failure"), "late failure", now + 51L);
        check(ImportProgress.STATE_COMPLETED.equals(terminal.state) &&
                terminal.overallPercent == 100,
                "durable terminal adopted after post-rename failure");
        check(Arrays.equals(durableTerminal,
                Files.readAllBytes(renameLayout.importProgressFile())),
                "late failure does not overwrite durable completion");
        renameHandle.close();
        casePass("post_rename_finish_failure_adopts_durable_terminal");

        CompanionLayout afterLayout = new CompanionLayout(
                dir.resolve("after-write"));
        afterLayout.ensureLayout();
        ImportRunStore.Handle after = ImportRunStore.begin(afterLayout,
                ImportProgress.ROUTE_DATA, "", false, now);
        ImportRunStore.advance(after, ImportProgress.STAGE_PREFLIGHT,
                1, 1, "preflight", now + 1L);
        state[0] = new ImportRunStore.FaultInjector() {
            @Override
            public void beforeWrite(String operation,
                                    ImportProgress next) {
            }

            @Override
            public void afterWrite(String operation,
                                   ImportProgress next) throws IOException {
                throw new IOException("FAULT_KILL_AFTER_WRITE");
            }
        };
        ImportRunStore.setTestFault(state[0]);
        try {
            expectFail(() -> ImportRunStore.advance(after,
                    ImportProgress.STAGE_COPY, 1, 1, "copy", now + 2L),
                    "FAULT_KILL_AFTER_WRITE");
        } finally {
            ImportRunStore.setTestFault(null);
        }
        after.close();
        ImportRunStore.Handle resumedAfter = ImportRunStore.begin(
                afterLayout, ImportProgress.ROUTE_DATA, "", true,
                now + 3L);
        check(ImportProgress.STAGE_COPY.equals(
                resumedAfter.progress().stage) &&
                resumedAfter.progress().stageComplete(
                        ImportProgress.STAGE_COPY) &&
                resumedAfter.progress().overallPercent == 40 &&
                !ImportProgress.STATE_COMPLETED.equals(
                        resumedAfter.progress().state),
                "crash after stage write resumes durable stage below 100");
        resumedAfter.close();
        casePass("kill_after_stage_write_resumes_durable_stage");

        String[] dataStages = ImportProgress.stagesFor(
                ImportProgress.ROUTE_DATA);
        for (int i = 0; i < dataStages.length - 2; i++) {
            String target = dataStages[i + 1];
            CompanionLayout beforeLayout = new CompanionLayout(
                    dir.resolve("before-" + target));
            beforeLayout.ensureLayout();
            ImportRunStore.Handle before = ImportRunStore.begin(
                    beforeLayout, ImportProgress.ROUTE_DATA, "", false,
                    now);
            advanceThrough(before, dataStages, i, now);
            ImportRunStore.setTestFault(new ImportRunStore.FaultInjector() {
                @Override
                public void beforeWrite(String operation,
                                        ImportProgress next)
                        throws IOException {
                    if ("advance".equals(operation)) {
                        throw new IOException("FAULT_KILL_BEFORE_WRITE");
                    }
                }
            });
            try {
                expectFail(() -> ImportRunStore.advance(before, target,
                        1, 1, "killed", now + 5L),
                        "FAULT_KILL_BEFORE_WRITE");
            } finally {
                ImportRunStore.setTestFault(null);
            }
            before.close();
            ImportRunStore.Handle resumed = ImportRunStore.begin(
                    beforeLayout, ImportProgress.ROUTE_DATA, "", true,
                    now + 6L);
            check(resumed.progress().stageComplete(dataStages[i]) &&
                    !resumed.progress().stageComplete(target) &&
                    resumed.progress().overallPercent < 100,
                    "kill before " + target + " stage write resumes "
                            + dataStages[i]);
            resumed.close();

            CompanionLayout afterStageLayout = new CompanionLayout(
                    dir.resolve("after-" + target));
            afterStageLayout.ensureLayout();
            ImportRunStore.Handle afterStage = ImportRunStore.begin(
                    afterStageLayout, ImportProgress.ROUTE_DATA, "", false,
                    now);
            advanceThrough(afterStage, dataStages, i, now);
            final String targetStage = target;
            ImportRunStore.setTestFault(new ImportRunStore.FaultInjector() {
                @Override
                public void beforeWrite(String operation,
                                        ImportProgress next) {
                }

                @Override
                public void afterWrite(String operation,
                                       ImportProgress next)
                        throws IOException {
                    if ("advance".equals(operation) &&
                            targetStage.equals(next.stage)) {
                        throw new IOException("FAULT_KILL_AFTER_STAGE");
                    }
                }
            });
            try {
                expectFail(() -> ImportRunStore.advance(afterStage,
                        targetStage, 1, 1, "killed", now + 5L),
                        "FAULT_KILL_AFTER_STAGE");
            } finally {
                ImportRunStore.setTestFault(null);
            }
            afterStage.close();
            ImportRunStore.Handle resumedStage = ImportRunStore.begin(
                    afterStageLayout, ImportProgress.ROUTE_DATA, "", true,
                    now + 6L);
            check(resumedStage.progress().stageComplete(targetStage) &&
                    resumedStage.progress().overallPercent < 100,
                    "kill after " + target + " stage write resumes at "
                            + targetStage);
            resumedStage.close();
        }
        casePass("kill_before_and_after_each_data_stage_write");

        String[] originalStages = ImportProgress.stagesFor(
                ImportProgress.ROUTE_ORIGINAL);
        CompanionLayout origLayout = new CompanionLayout(
                dir.resolve("original-boundary"));
        origLayout.ensureLayout();
        ImportRunStore.Handle orig = ImportRunStore.begin(origLayout,
                ImportProgress.ROUTE_ORIGINAL, "enUS", false, now);
        advanceThrough(orig, originalStages, 0, now);
        ImportRunStore.setTestFault(new ImportRunStore.FaultInjector() {
            @Override
            public void beforeWrite(String operation,
                                    ImportProgress next) {
            }

            @Override
            public void afterWrite(String operation,
                                   ImportProgress next) throws IOException {
                if ("advance".equals(operation) &&
                        ImportProgress.STAGE_COPY.equals(next.stage)) {
                    throw new IOException("FAULT_KILL_COPY");
                }
            }
        });
        try {
            expectFail(() -> ImportRunStore.advance(orig,
                    ImportProgress.STAGE_COPY, 1, 1, "copy", now + 4L),
                    "FAULT_KILL_COPY");
        } finally {
            ImportRunStore.setTestFault(null);
        }
        orig.close();
        ImportRunStore.Handle origResumed = ImportRunStore.begin(origLayout,
                ImportProgress.ROUTE_ORIGINAL, "enUS", true, now + 5L);
        check(origResumed.progress().stageComplete(
                ImportProgress.STAGE_COPY) &&
                origResumed.progress().overallPercent < 100,
                "original route resumes after copy without false completion");
        origResumed.close();
        casePass("original_route_stage_boundary_resume");
    }

    private static void advanceThrough(ImportRunStore.Handle handle,
                                       String[] stages, int last,
                                       long now) throws Exception {
        for (int i = 0; i <= last; i++) {
            if (i == 0) {
                ImportRunStore.advance(handle, stages[i], 1, 1,
                        "advance", now + i);
            } else if (ImportProgress.STAGE_DATABASE.equals(stages[i]) ||
                    ImportProgress.STAGE_VERIFY.equals(stages[i]) ||
                    ImportProgress.STAGE_PERSIST.equals(stages[i])) {
                ImportRunStore.advance(handle, stages[i], 1, 1,
                        "advance", now + i);
            } else {
                ImportRunStore.advance(handle, stages[i], 1, 1,
                        "advance", now + i);
            }
        }
    }

    private static void testStaleAttemptRace(Path dir, long now)
            throws Exception {
        CompanionLayout layout = new CompanionLayout(dir);
        layout.ensureLayout();
        ImportRunStore.Handle first = ImportRunStore.begin(layout,
                ImportProgress.ROUTE_DATA, "", false, now);
        advanceThrough(first, ImportProgress.stagesFor(
                ImportProgress.ROUTE_DATA),
                ImportProgress.stagesFor(ImportProgress.ROUTE_DATA).length
                        - 2, now);
        first.close();
        ImportRunStore.Handle current = ImportRunStore.begin(layout,
                ImportProgress.ROUTE_DATA, "", true, now + 10L);
        final AtomicReference<Throwable> staleError =
                new AtomicReference<>();
        final AtomicReference<Throwable> currentError =
                new AtomicReference<>();
        CountDownLatch go = new CountDownLatch(1);
        Thread stale = new Thread(() -> {
            try {
                go.await(5L, TimeUnit.SECONDS);
                ImportRunStore.advance(first,
                        ImportProgress.STAGE_CLEANUP, 1, 1, "stale",
                        now + 11L);
            } catch (Throwable exc) {
                staleError.set(exc);
            }
        });
        Thread active = new Thread(() -> {
            try {
                go.await(5L, TimeUnit.SECONDS);
                ImportRunStore.failCode(current, "FAILED", "active",
                        now + 11L);
            } catch (Throwable exc) {
                currentError.set(exc);
            }
        });
        stale.start();
        active.start();
        go.countDown();
        stale.join(10000L);
        active.join(10000L);
        check(staleError.get() != null &&
                String.valueOf(staleError.get().getMessage())
                        .contains("IMPORT_RUN_STALE"),
                "stale worker rejected under lock");
        check(currentError.get() == null,
                "active worker outcome " + currentError.get());
        ImportProgress stored = ImportProgress.read(
                layout.importProgressFile());
        check(stored.runId.equals(current.runId) &&
                ImportProgress.STATE_FAILED.equals(stored.state) &&
                "active".equals(stored.message),
                "old attempt cannot overwrite new attempt under race");
        current.close();
        casePass("stale_attempt_atomic_under_concurrent_worker");
    }

    private static void testRecoveryDecisions(Path dir) throws Exception {
        long now = 9_300_000L;
        ImportProgress data = ImportProgress.initial("0123456789abcdef", 1L,
                ImportProgress.ROUTE_DATA, "", now);
        data = data.advance(ImportProgress.STAGE_PREFLIGHT, 1, 1,
                "preflight", now + 1L);
        data = data.advance(ImportProgress.STAGE_COPY, 1, 1, "copy",
                now + 2L);
        data = data.advance(ImportProgress.STAGE_MANIFEST, 1, 1,
                "manifest", now + 3L);
        data = data.advance(ImportProgress.STAGE_STAGE, 1, 1, "stage",
                now + 4L);
        data = data.advance(ImportProgress.STAGE_CLEANUP, 1, 1, "cleanup",
                now + 5L);
        data = data.advance(ImportProgress.STAGE_DATABASE, 0, -1, "db",
                now + 6L);
        final ImportProgress afterCleanup = data;
        ImportRecovery.Decision markerMissing = ImportRecovery.evaluate(
                afterCleanup, evidence(false, false, false, false));
        check(ImportProgress.STAGE_COPY.equals(markerMissing.stage) &&
                markerMissing.reason.contains("missing or invalid"),
                "missing marker after cleanup returns to copy with reason");
        ImportRecovery.Decision markerPresent = ImportRecovery.evaluate(
                afterCleanup, evidence(true, false, false, false));
        check(!markerPresent.rewinds(),
                "verified staged marker skips recopy after cleanup");
        ImportProgress stagedOnly = ImportProgress.initial(
                "0123456789abcdef", 1L, ImportProgress.ROUTE_DATA, "",
                now).advance(ImportProgress.STAGE_PREFLIGHT, 1, 1, "p",
                now + 1L).advance(ImportProgress.STAGE_COPY, 1, 1, "c",
                now + 2L).advance(ImportProgress.STAGE_MANIFEST, 1, 1, "m",
                now + 3L).advance(ImportProgress.STAGE_STAGE, 1, 1, "s",
                now + 4L);
        ImportRecovery.Decision restage = ImportRecovery.evaluate(stagedOnly,
                evidence(false, true, false, false));
        check(ImportProgress.STAGE_STAGE.equals(restage.stage),
                "invalid staged data restages from present private copy");
        ImportRecovery.Decision recopy = ImportRecovery.evaluate(stagedOnly,
                evidence(false, false, false, false));
        check(ImportProgress.STAGE_COPY.equals(recopy.stage),
                "invalid staged data without private copy returns to copy");

        ImportProgress original = ImportProgress.initial(
                "abcdef0123456789", 1L, ImportProgress.ROUTE_ORIGINAL,
                "enUS", now);
        original = original.advance(ImportProgress.STAGE_PREFLIGHT, 1, 1,
                "p", now + 1L);
        original = original.advance(ImportProgress.STAGE_COPY, 1, 1, "c",
                now + 2L);
        original = original.advance(ImportProgress.STAGE_RECHECK, 1, 1,
                "r", now + 3L);
        ImportRecovery.Decision originalMissing = ImportRecovery.evaluate(
                original, evidence(false, false, false, false));
        check(ImportProgress.STAGE_COPY.equals(originalMissing.stage),
                "missing original private copy returns to copy");
        original = original.advance(ImportProgress.STAGE_VERIFY, 1, 1, "v",
                now + 4L);
        original = original.advance(ImportProgress.STAGE_PERSIST, 1, 1, "s",
                now + 5L);
        ImportRecovery.Decision persistedMissing = ImportRecovery.evaluate(
                original, evidence(false, false, true, false));
        check(ImportProgress.STAGE_VERIFY.equals(persistedMissing.stage),
                "missing persisted verification proof re-verifies");
        ImportRecovery.Decision persistedMissingNoFiles =
                ImportRecovery.evaluate(original,
                        evidence(false, false, false, false));
        check(ImportProgress.STAGE_COPY.equals(
                persistedMissingNoFiles.stage),
                "missing private files and proof returns to copy");
        ImportRecovery.Decision persistedOk = ImportRecovery.evaluate(
                original, evidence(false, false, true, true));
        check(!persistedOk.rewinds(),
                "persisted proof with private copy skips earlier stages");
        casePass("crash_window_marker_and_manifest_decide_resume");
    }

    private static ImportRecovery.Evidence evidence(final boolean staged,
                                                    final boolean temp,
                                                    final boolean original,
                                                    final boolean persisted) {
        return new ImportRecovery.Evidence() {
            @Override
            public boolean stagedDataValid() {
                return staged;
            }

            @Override
            public boolean tempSourcePresent() {
                return temp;
            }

            @Override
            public boolean privateSourcePresent() {
                return original;
            }

            @Override
            public boolean persistedSourceValid() {
                return persisted;
            }
        };
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        List<Path> paths = new ArrayList<>();
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.forEach(paths::add);
        }
        paths.sort((a, b) -> b.getNameCount() - a.getNameCount());
        for (Path path : paths) {
            Files.deleteIfExists(path);
        }
    }

    private static void casePass(String name) {
        cases++;
        System.out.println("IMPORT_CASE_PASS name=" + name);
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
}
