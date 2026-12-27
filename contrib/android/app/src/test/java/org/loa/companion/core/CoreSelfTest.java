package org.loa.companion.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public final class CoreSelfTest {
    private interface Action {
        void run() throws Exception;
    }

    private static int assertions = 0;

    static void count() {
        assertions++;
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 9 && "attemptcrash".equals(args[0])) {
            final String target = args[8];
            ExtractionAttempt.testFault = point -> {
                if (target.equals(point)) {
                    Runtime.getRuntime().halt(77);
                }
            };
            FakeExtractionExecutor executor = new FakeExtractionExecutor(18273);
            ExtractionEngine engine = new ExtractionEngine(
                    new ExtractionEngine.Config(
                            Paths.get(args[1]), Paths.get(args[2]),
                            Paths.get(args[3]), "enUS",
                            ExtractionEngine.TARGET_BUILD, true, 2,
                            Paths.get(args[4]), Paths.get(args[5]),
                            Paths.get(args[6]), Paths.get(args[7])),
                    executor, new FakeExtractionListener());
            try {
                engine.run(false);
            } catch (Throwable exc) {
                exc.printStackTrace();
                System.exit(78);
            }
            System.exit(0);
        }
        if (args.length == 2 && "lockprobe".equals(args[0])) {
            try (ExtractionLock probe =
                         ExtractionLock.acquire(Paths.get(args[1]))) {
                System.out.println("LOCK_PROBE_ACQUIRED");
                return;
            } catch (IOException exc) {
                System.out.println("LOCK_PROBE_BUSY " + exc.getMessage());
                System.exit(2);
            }
        }
        if (args.length == 7 && "recoverysequence".equals(args[0])) {
            runRecoverySequence(args);
            return;
        }
        if (args.length == 5 && "manifest".equals(args[0])) {
            GameDataManifest.Result result = GameDataManifest.generate(
                    Paths.get(args[1]), args[2], args[3]);
            result.write(Paths.get(args[4]));
            System.out.println("MANIFEST_OK files=" + result.fileCount +
                    " sha256=" + result.sha256);
            return;
        }
        if (args.length != 0 && !(args.length == 1 && "selftest".equals(args[0]))) {
            throw new IllegalArgumentException("usage: CoreSelfTest [selftest]");
        }
        Path tmp = Files.createTempDirectory("loa-core-selftest-");
        try {
            testLayout(tmp);
            testSettings(tmp);
            testPlayerbotConfig(tmp);
            testBackendConfig(tmp);
            testHelperRunner(tmp);
            testControlHelper(tmp);
            testPowerState(tmp);
            testManifest(tmp);
            testGameDataInspectionAndRepair(tmp);
            testOperations(tmp);
            testNativePublication(tmp);
            testSetupState(tmp);
            testBackupCatalog(tmp);
            testBackupExporter(tmp);
            testAppEnd(tmp);
            testBackupTransfer(tmp);
            testTransferSession(tmp);
            testBackupGuard();
            testStatusSummary();
            testDashboardState();
            testDashboardReviewCases();
            testNavigationAndCache();
            testExtractionAvailability();
            testExtractionFinalization(tmp);
            testRetainedFinalization(tmp);
            testHelperMonitor(tmp);
            testExtractionStatusStore(tmp);
            testExtractionProgress(tmp);
            testTimeRemaining(tmp);
            testExtractionNote();
            testExtractionGate();
            testBatteryGuide(tmp);
            testConfigFiles(tmp);
            testDesiredRun(tmp);
            testAfterAppEnd();
            testPressureLog(tmp);
            testExtractionThermal();
            ExtractionRunStoreSelfTest.test(tmp);
            ImportProgressSelfTest.test(tmp);
            CharacterTransferSelfTest.test(tmp);
            testExtractionState(tmp);
            testTerrainCoverage(tmp);
            testExtractionStorage(tmp);
            testExtractionLock(tmp);
            testExtractionEngine(tmp);
            testMmapSkips(tmp);
            testObjectMaps(tmp);
            testSolidObjects(tmp);
            testTilesAfterImport();
            testGameDataGaps(tmp);
            testMmapReplay(tmp);
            testGameDataExport(tmp);
            testExtractionAttempt(tmp);
            testExtractionFlatAttempt(tmp);
            testExtractionFlatRecoveryRerun(tmp);
            testExtractionFlatCrash(tmp);
            testSourceFingerprint(tmp);
            testExtractionProcessExecutor(tmp);
            testRefreshSession();
            testReadinessCache();
            testBackendActionGate();
            testTimedWakeLease();
            testSafImport(tmp);
            testSourceValidation(tmp);
            testDatabasePackage(tmp);
            testRuntimeAssets(tmp);
            testAccountAdmin();
            testAccountGuide(tmp);
            testServerLifecycle(tmp);
            testPortSync(tmp);
            testServerFileBytes(tmp);
            testLocalNetwork(tmp);
            testKeptPorts(tmp);
            testFailureHints();
            testFailureRecord(tmp);
            System.out.println("CORE_SELF_TEST_PASS assertions=" + assertions);
        } finally {
            deleteTree(tmp);
        }
    }

    private static void runRecoverySequence(String[] args) throws Exception {
        Path files = Paths.get(args[1]);
        Path libs = Paths.get(args[2]).toAbsolutePath().normalize();
        Path helper = Paths.get(args[3]).toAbsolutePath().normalize();
        int authPort = Integer.parseInt(args[4]);
        int worldPort = Integer.parseInt(args[5]);
        boolean explicit = Boolean.parseBoolean(args[6]);
        CompanionLayout layout = new CompanionLayout(files);
        layout.ensureLayout();
        CompanionSettings settings = CompanionSettings.load(
                layout.settingsFile());
        settings.authPort = authPort;
        settings.worldPort = worldPort;
        settings.startupTimeout = 60;
        settings.shutdownTimeout = 15;
        settings.restartAttempts = 0;
        settings.restartBackoff = 1;
        settings.idleTimeout = 0;
        settings.batteryStopPercent = 0;
        settings.batteryStartMinPercent = 0;
        settings.onPowerSave = "ignore";
        settings.powerDebounce = 30;
        settings.powerStateMaxAge = 120;
        settings.playerbotsBots = 0;
        settings.save(layout.settingsFile());
        BackendConfig.create(layout, libs, settings)
                .write(layout.backendConfig());
        boolean allowPending = explicit;
        try {
            HelperRunner.Result prepared = HelperRunner.prepare(
                    helper, layout.backendConfig(),
                    Duration.ofSeconds(180), allowPending);
            check(prepared.ok(),
                    "RECOVERY_SEQUENCE_PREPARE_FAILED " +
                            prepared.redactedSummary());
            check(!prepared.stdout.contains("COMPANION_PREPARE_RUNNING"),
                    "RECOVERY_SEQUENCE_UNEXPECTED_RUNNING");
            PlayerbotConfig.sync(
                    layout.runtimeDir().resolve("templates/playerbots.conf.in"),
                    layout.configDir().resolve("playerbots.conf"),
                    settings.playerbotsBots);
            settings = CompanionSettings.load(layout.settingsFile());
            PortSync.RealmUpdater updater = (oldPort, newPort) ->
                    CompanionOperations.updateRealmPort(layout, libs,
                            oldPort, newPort);
            PortSync.recover(layout, settings, libs, updater);
            settings = CompanionSettings.load(layout.settingsFile());
            CompanionOperations.rebaseClient(layout,
                    libs.resolve("libmariadb_cli.so"));
            if (explicit) {
                ServerLifecycle.clearManualStop(layout);
            }
            long timeout = Math.min(7200L,
                    settings.startBudgetSeconds() +
                            settings.shutdownTimeout + 120L);
            HelperRunner.Result started = HelperRunner.start(
                    helper, layout.backendConfig(),
                    Duration.ofSeconds(timeout), allowPending);
            check(started.ok(),
                    "RECOVERY_SEQUENCE_START_FAILED " +
                            started.redactedSummary());
            System.out.println("COMPANION_RECOVERY_SEQUENCE_OK");
        } catch (Exception exc) {
            System.out.println("COMPANION_RECOVERY_SEQUENCE_FAILED " +
                    exc.getMessage());
            throw exc;
        }
    }

    private static void testLayout(Path tmp) throws Exception {
        Path files = tmp.resolve("layout-files");
        CompanionLayout layout = new CompanionLayout(files);
        layout.ensureLayout();
        check(Files.isDirectory(layout.configDir()));
        check(Files.isDirectory(layout.dbDataDir()));
        check(Files.isDirectory(layout.controlDir()));
        check(Files.isDirectory(layout.extractionOutputDir()));
        check(Files.isDirectory(layout.extractionWorkDir()));
        check(layout.extractionStatusFile().startsWith(layout.stateDir()));
        check(layout.gameManifestPending().startsWith(layout.configDir()));
        check(layout.socketPath().toString().endsWith("/run/db.sock"));
        expectPerms(layout.configDir(), "rwx------");
        Path link = tmp.resolve("layout-link");
        Files.createSymbolicLink(link, files);
        expectFail(() -> new CompanionLayout(link), "FILES_DIR_SYMLINK");
        String longName = "x".repeat(120);
        Path longRoot = tmp.resolve(longName).resolve("files");
        CompanionLayout longLayout = new CompanionLayout(longRoot);
        expectFail(longLayout::socketPath, "SOCKET_PATH_TOO_LONG");
        expectFail(() -> longLayout.ensureLayout(), "SOCKET_PATH_TOO_LONG");
        expectFail(() -> layout.requireWithin(tmp.resolve("outside")),
                "PATH_OUTSIDE_LAYOUT");
        expectFail(() -> new CompanionLayout(null), "FILES_DIR_NULL");
        FileModes.ensurePrivateDir(tmp.resolve("symlink-target"));
        Path linkDir = files.resolve("db");
        deleteTree(linkDir);
        Files.createSymbolicLink(linkDir, tmp.resolve("symlink-target"));
        expectFail(layout::ensureLayout, "SYMLINK_REJECTED");
        assertions++;
    }

    private static void testSettings(Path tmp) throws Exception {
        Path root = tmp.resolve("settings");
        Files.createDirectories(root);
        Path path = root.resolve("settings.conf");
        CompanionSettings defaults = CompanionSettings.defaults();
        defaults.validate();
        check(defaults.startBudgetSeconds() == 364 + 1500 + 3 * 30 + 30);
        CompanionSettings slow = CompanionSettings.defaults();
        slow.startupTimeout = 1000;
        check(slow.startBudgetSeconds() == 3270 + 3 * 30 + 30);
        check(defaults.playerbotsBots == 50);
        defaults.idleTimeout = 900;
        defaults.batteryStopPercent = 20;
        defaults.batteryStartMinPercent = 30;
        defaults.onPowerSave = "stop";
        defaults.save(path);
        expectPerms(path, "rw-------");
        CompanionSettings loaded = CompanionSettings.load(path);
        check(loaded.idleTimeout == 900);
        check(loaded.batteryStopPercent == 20);
        check(loaded.batteryStartMinPercent == 30);
        check("stop".equals(loaded.onPowerSave));
        String diag = loaded.diagnosticsSummary();
        check(diag.contains("auth_port=3724") &&
                diag.contains("idle_timeout=900") &&
                diag.contains("battery_stop_percent=20") &&
                diag.contains("battery_start_min_percent=30") &&
                diag.contains("on_power_save=stop") &&
                diag.contains("playerbots_bots=50"));
        check(!diag.contains("\n"));
        check(!CompanionSettings.backendChanged(CompanionSettings.defaults(),
                CompanionSettings.defaults()));
        CompanionSettings changed = CompanionSettings.defaults();
        check(CompanionSettings.backendChanged(CompanionSettings.defaults(),
                loaded));
        changed.authPort += 1;
        check(CompanionSettings.backendChanged(
                CompanionSettings.defaults(), changed));
        changed = CompanionSettings.defaults();
        changed.idleTimeout = 60;
        check(CompanionSettings.backendChanged(
                CompanionSettings.defaults(), changed));
        changed = CompanionSettings.defaults();
        changed.onPowerSave = "stop";
        check(CompanionSettings.backendChanged(
                CompanionSettings.defaults(), changed));
        expectFail(() -> CompanionSettings.backendChanged(null,
                CompanionSettings.defaults()), "SETTINGS_ARGUMENT_NULL");

        CompanionSettings bad = CompanionSettings.defaults();
        bad.authPort = bad.worldPort;
        expectFail(bad::validate, "CONFIG_INVALID");
        bad = CompanionSettings.defaults();
        bad.controlPort = bad.authPort;
        expectFail(bad::validate, "CONFIG_INVALID");
        bad = CompanionSettings.defaults();
        bad.startupTimeout = 3600;
        bad.restartAttempts = 20;
        expectFail(bad::validate, "start budget");
        bad = CompanionSettings.defaults();
        bad.onPowerSave = "pause";
        expectFail(bad::validate, "on_power_save");
        bad = CompanionSettings.defaults();
        bad.batteryStopPercent = 101;
        expectFail(bad::validate, "battery_stop_percent");
        bad = CompanionSettings.defaults();
        bad.playerbotsBots = -1;
        expectFail(bad::validate, "playerbots_bots");
        bad = CompanionSettings.defaults();
        bad.playerbotsBots = 1001;
        expectFail(bad::validate, "playerbots_bots");
        CompanionSettings bots = CompanionSettings.defaults();
        bots.playerbotsBots = 0;
        Path botsPath = root.resolve("bots.conf");
        bots.save(botsPath);
        check(CompanionSettings.load(botsPath).playerbotsBots == 0);
        Path oldSettings = root.resolve("old.conf");
        Files.write(oldSettings,
                "format=loa-companion-settings/v1\nauth_port=3724\n".getBytes());
        check(CompanionSettings.load(oldSettings).playerbotsBots == 0);
        Path unknown = root.resolve("unknown.conf");
        Files.write(unknown, "format=loa-companion-settings/v1\nbogus=1\n".getBytes());
        expectFail(() -> CompanionSettings.load(unknown), "SETTINGS_UNKNOWN_KEY");
        Path duplicate = root.resolve("duplicate.conf");
        Files.write(duplicate, "auth_port=3724\nauth_port=3725\n".getBytes());
        expectFail(() -> CompanionSettings.load(duplicate), "SETTINGS_DUPLICATE");
        Path badFormat = root.resolve("format.conf");
        Files.write(badFormat, "format=v2\n".getBytes());
        expectFail(() -> CompanionSettings.load(badFormat), "SETTINGS_FORMAT_INVALID");
        Path link = root.resolve("link.conf");
        Files.createSymbolicLink(link, path);
        expectFail(() -> defaults.save(link), "SYMLINK_REJECTED");
        expectFail(() -> CompanionSettings.load(link), "SYMLINK_REJECTED");
        assertions++;
    }

    private static void testBackendConfig(Path tmp) throws Exception {
        Path files = tmp.resolve("backend-files");
        CompanionLayout layout = new CompanionLayout(files);
        layout.ensureLayout();
        Path libs = tmp.resolve("native-libs");
        Files.createDirectories(libs);
        CompanionSettings settings = CompanionSettings.defaults();
        BackendConfig config = BackendConfig.create(layout, libs, settings);
        Map<String, String> values = config.values();
        for (String key : new String[]{
                "runtime", "config_dir", "db_data_dir", "run_dir", "state_dir",
                "log_dir", "game_data_dir", "game_manifest", "socket", "mariadbd",
                "authserver", "worldserver", "mariadb_cli", "source_dir",
                "playerbots_dir", "auth_port", "world_port", "startup_timeout",
                "shutdown_timeout", "restart_attempts", "restart_backoff",
                "idle_timeout", "battery_stop_percent",
                "battery_start_min_percent", "on_power_save", "power_debounce",
                "power_state_max_age", "power_state_file", "activity_file"}) {
            check(values.containsKey(key));
        }
        check(values.get("runtime").equals(
                libs.resolve("libcompanion_runtime.so").toString()));
        check(values.get("playerbots_dir").equals(layout.runtimeDir()
                .resolve("modules/mod_playerbots").toString()));
        check(values.get("power_state_file").startsWith(
                layout.runDir().toString()));
        check(values.get("state_dir").equals(layout.stateDir().toString()));
        config.write(layout.backendConfig());
        expectPerms(layout.backendConfig(), "rw-------");
        String rendered = Files.readString(layout.backendConfig());
        check(rendered.startsWith("format=loa-backend-config/v1\n"));
        check(rendered.contains("auth_port=3724\n"));
        String[] lines = rendered.split("\n");
        String previous = "";
        for (int i = 1; i < lines.length; i++) {
            int eq = lines[i].indexOf('=');
            check(eq > 0);
            String key = lines[i].substring(0, eq);
            check(key.compareTo(previous) > 0);
            previous = key;
        }
        Path updatedLibs = tmp.resolve("native-libs-updated");
        Files.createDirectories(updatedLibs);
        BackendConfig updated = BackendConfig.create(layout, updatedLibs,
                settings);
        check(updated.values().get("runtime").equals(
                updatedLibs.resolve("libcompanion_runtime.so").toString()));
        updated.write(layout.backendConfig());
        String rewritten = Files.readString(layout.backendConfig());
        check(rewritten.contains(updatedLibs.resolve(
                "libcompanion_runtime.so").toString()));
        check(!rewritten.contains(libs.resolve(
                "libcompanion_runtime.so").toString()));
        Path badTarget = layout.configDir().resolve("link.conf");
        Files.createSymbolicLink(badTarget, layout.backendConfig());
        expectFail(() -> config.write(badTarget), "CONFIG_SYMLINK");
        CompanionSettings equalPorts = CompanionSettings.defaults();
        equalPorts.worldPort = equalPorts.authPort;
        expectFail(() -> BackendConfig.create(layout, libs, equalPorts),
                "CONFIG_INVALID");
        assertions++;
    }

    private static void testHelperRunner(Path tmp) throws Exception {
        Path root = tmp.resolve("helper dir with space");
        Files.createDirectories(root);
        Path config = root.resolve("backend.conf");
        Files.writeString(config, "format=loa-backend-config/v1\n");
        Path script = root.resolve("fake-backend.sh");
        Files.writeString(script,
                "#!/bin/sh\n" +
                "if [ \"$1\" = \"status\" ]; then\n" +
                "  printf '{\"ok\":true}'\n" +
                "  printf 'ENV=%s\\n' \"${COMPANION_BACKEND_CONFIG:-}\"\n" +
                "  exit 0\n" +
                "fi\n" +
                "if [ \"$1\" = \"readiness\" ]; then\n" +
                "  printf 'SECRET_TOKEN\\n' >&2\n" +
                "  printf 'CODE=AUTH_PORT_IN_USE\\n' >&2\n" +
                "  exit 2\n" +
                "fi\n" +
                "if [ \"$1\" = \"start\" ]; then sleep 5; fi\n" +
                "exit 0\n");
        script.toFile().setExecutable(true);
        HelperRunner.Result ok = HelperRunner.status(script, config,
                java.time.Duration.ofSeconds(5));
        check(ok.ok());
        check(ok.stdout.contains("{\"ok\":true}"));
        check(ok.stdout.contains("ENV=" + config.toAbsolutePath()));
        check(ok.redactedSummary().equals("ok"));
        HelperRunner.Result fail = HelperRunner.readiness(script, config,
                java.time.Duration.ofSeconds(5));
        check(!fail.ok());
        check(fail.exitCode == 2);
        check("AUTH_PORT_IN_USE".equals(fail.errorCode()));
        check(!fail.redactedSummary().contains("SECRET_TOKEN"));
        check(fail.redactedSummary().contains("code=AUTH_PORT_IN_USE"));
        long start = System.nanoTime();
        HelperRunner.Result timeout = HelperRunner.start(script, config,
                java.time.Duration.ofMillis(300));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        check(timeout.timedOut);
        check(!timeout.ok());
        check(elapsedMs < 3000);
        check(timeout.redactedSummary().startsWith("timeout"));
        Path argsScript = root.resolve("args-backend.sh");
        Files.writeString(argsScript,
                "#!/bin/sh\nprintf 'ARGS=%s\\n' \"$*\"\n");
        argsScript.toFile().setExecutable(true);
        HelperRunner.Result implicitStart = HelperRunner.start(argsScript,
                config, java.time.Duration.ofSeconds(3));
        check(implicitStart.ok() &&
                implicitStart.stdout.contains("ARGS=start\n"));
        HelperRunner.Result explicitStart = HelperRunner.start(argsScript,
                config, java.time.Duration.ofSeconds(3), true);
        check(explicitStart.ok() &&
                explicitStart.stdout.contains("ARGS=start explicit\n"));
        HelperRunner.Result prepare = HelperRunner.prepare(argsScript,
                config, java.time.Duration.ofSeconds(3), false);
        check(prepare.ok() &&
                prepare.stdout.contains("ARGS=prepare\n"));
        HelperRunner.Result explicitPrepare = HelperRunner.prepare(argsScript,
                config, java.time.Duration.ofSeconds(3), true);
        check(explicitPrepare.ok() &&
                explicitPrepare.stdout.contains("ARGS=prepare explicit\n"));
        expectFail(() -> HelperRunner.stop(script, config, 0),
                "INVALID_STOP_TIMEOUT");
        expectFail(() -> HelperRunner.stop(script, config, 121),
                "INVALID_STOP_TIMEOUT");
        Path symlink = root.resolve("link-backend.sh");
        Files.createSymbolicLink(symlink, script);
        expectFail(() -> HelperRunner.requireExecutable(symlink, "BACKEND_HELPER"),
                "BACKEND_HELPER_MISSING");
        expectFail(() -> HelperRunner.requireAbsFile(symlink, "BACKEND_CONFIG"),
                "BACKEND_CONFIG_MISSING");
        Path envScript = root.resolve("env-backend.sh");
        Files.writeString(envScript,
                "#!/bin/sh\nprintf 'LD=%s\\n' \"${LD_PRELOAD-unset}\"\n");
        envScript.toFile().setExecutable(true);
        java.util.Map<String, String> env = new java.util.LinkedHashMap<>();
        env.put("LD_PRELOAD", "/tmp/evil.so");
        HelperRunner.Result direct = HelperRunner.runProcess(
                Arrays.asList(envScript.toString()), env,
                java.time.Duration.ofSeconds(3));
        check(direct.ok() && direct.stdout.contains("LD=/tmp/evil.so"));
        Path stdinScript = root.resolve("stdin-helper.sh");
        Files.writeString(stdinScript,
                "#!/bin/sh\nIFS= read -r value\n" +
                "printf 'STDIN=%s\\n' \"$value\"\n");
        stdinScript.toFile().setExecutable(true);
        byte[] secret = "private-value\n".getBytes(StandardCharsets.US_ASCII);
        HelperRunner.Result withInput = HelperRunner.runProcess(
                Arrays.asList(stdinScript.toString()), env,
                java.time.Duration.ofSeconds(3), secret);
        check(withInput.ok() &&
                withInput.stdout.contains("STDIN=private-value"));
        Arrays.fill(secret, (byte) 0);
        expectFail(() -> HelperRunner.runProcess(
                Arrays.asList(stdinScript.toString()), env,
                java.time.Duration.ofSeconds(3), new byte[4097]),
                "STDIN_TOO_LARGE");
        Path catScript = root.resolve("cat-helper.sh");
        Files.writeString(catScript, "#!/bin/sh\nexec cat\n");
        catScript.toFile().setExecutable(true);
        HelperRunner.Result closed = HelperRunner.runProcess(
                Arrays.asList(catScript.toString()), env,
                java.time.Duration.ofSeconds(3));
        check(closed.ok() && closed.stdout.isEmpty());
        Path markerHelper = root.resolve("marker-helper.sh");
        Files.writeString(markerHelper,
                "#!/bin/sh\n" +
                "printf 'COMPANION_DB_WORLD_IMPORT_FAIL " +
                "code=WORLD_SQL_CHANGED detail=chunk=1\\n' >&2\n" +
                "exit 1\n");
        markerHelper.toFile().setExecutable(true);
        HelperRunner.Result marked = HelperRunner.runProcess(
                Arrays.asList(markerHelper.toString()), env,
                java.time.Duration.ofSeconds(3));
        check(!marked.ok());
        check("WORLD_SQL_CHANGED".equals(marked.errorCode()));
        check(marked.redactedSummary().contains("code=WORLD_SQL_CHANGED"));
        HelperRunner.Result staged = new HelperRunner.Result(1, false, "",
                "DETAIL=stage=socket errno=EACCES\n" +
                        "DETAIL=stage=socket secret=hidden\n" +
                        "DETAIL=stage=BadCase\n");
        check(" [stage=socket errno=EACCES]".equals(staged.safeStage()));
        check(staged.redactedSummary().contains(
                "[stage=socket errno=EACCES]"));
        check(!staged.redactedSummary().contains("secret"));
        HelperRunner.Result numericStage = new HelperRunner.Result(1, false,
                "", "DETAIL=stage=db_start numeric=42\n");
        check(" [stage=db_start numeric=42]".equals(numericStage.safeStage()));
        HelperRunner.Result unsafeStage = new HelperRunner.Result(1, false,
                "", "DETAIL=stage=socket secret=hidden\n");
        check(unsafeStage.safeStage().isEmpty());
        check(!unsafeStage.redactedSummary().contains("secret"));
        HelperRunner.Result trailingStage = new HelperRunner.Result(1, false,
                "", "DETAIL=stage=socket extra=1\n");
        check(trailingStage.safeStage().isEmpty());
        check(!trailingStage.redactedSummary().contains("extra"));
        HelperRunner.Result digitErrno = new HelperRunner.Result(1, false,
                "", "DETAIL=stage=socket errno=E2BIG\n");
        check(" [stage=socket errno=E2BIG]".equals(digitErrno.safeStage()));
        HelperRunner.Result lowercaseErrno = new HelperRunner.Result(1, false,
                "", "DETAIL=stage=socket errno=eacces\n");
        check(lowercaseErrno.safeStage().isEmpty());
        HelperRunner.Result duplicateFields = new HelperRunner.Result(1, false,
                "", "DETAIL=stage=socket errno=EACCES errno=EPERM\n");
        check(duplicateFields.safeStage().isEmpty());
        HelperRunner.Result trailingSpace = new HelperRunner.Result(1, false,
                "", "DETAIL=stage=socket errno=EACCES \n");
        check(trailingSpace.safeStage().isEmpty());
        HelperRunner.Result overflowNumeric = new HelperRunner.Result(1, false,
                "", "DETAIL=stage=socket numeric=123456\n");
        check(overflowNumeric.safeStage().isEmpty());
        assertions++;
    }

    private static void testControlHelper(Path tmp) throws Exception {
        Path root = tmp.resolve("control-test");
        Files.createDirectories(root);
        Path controlDir = root.resolve("control");
        Files.createDirectories(controlDir);
        Path control = root.resolve("fake-control.sh");
        Files.writeString(control,
                "#!/bin/sh\n" +
                "if [ \"$1\" = \"pair\" ]; then\n" +
                "  printf 'PAIRING_CODE=ABCD2345\\nPAIRING_EXPIRES_AT=123456\\n'\n" +
                "  exit 0\n" +
                "fi\n" +
                "if [ \"$1\" = \"revoke\" ]; then\n" +
                "  for a in \"$@\"; do last=\"$a\"; done\n" +
                "  if [ \"$last\" = \"client1\" ]; then echo CLIENT_REVOKED; exit 0; fi\n" +
                "  echo CLIENT_NOT_FOUND; exit 1\n" +
                "fi\n" +
                "exit 9\n");
        control.toFile().setExecutable(true);
        Path backend = root.resolve("fake-backend.sh");
        Files.writeString(backend, "#!/bin/sh\nexit 0\n");
        backend.toFile().setExecutable(true);
        ControlHelper.Pairing pairing = ControlHelper.pair(control, controlDir,
                "control", "game client", 120);
        check("ABCD2345".equals(pairing.code));
        check(pairing.expiresAt == 123456L);
        check(ControlHelper.revoke(control, controlDir, "client1"));
        check(!ControlHelper.revoke(control, controlDir, "missing"));
        expectFail(() -> ControlHelper.revoke(control, controlDir, "../bad"),
                "INVALID_CLIENT_ID");
        expectFail(() -> ControlHelper.pair(control, controlDir, "admin",
                "label", 120), "INVALID_SCOPE");
        expectFail(() -> ControlHelper.pair(control, controlDir, "read",
                "label\nx", 120), "INVALID_LABEL");
        expectFail(() -> ControlHelper.pair(control, controlDir, "read",
                "label", 5), "INVALID_TTL");
        List<String> argv = ControlHelper.serveArgv(control, controlDir, backend,
                "127.0.0.1", 49152, 10, 0, 15);
        check(argv.get(0).equals(control.toAbsolutePath().toString()));
        check(argv.get(1).equals("serve"));
        check(argv.contains("--backend-helper"));
        check(argv.contains("--control-dir"));
        expectFail(() -> ControlHelper.serveArgv(control, controlDir, backend,
                "0.0.0.0", 49152, 10, 0, 15), "NON_LOOPBACK_BIND");
        expectFail(() -> ControlHelper.serveArgv(control, controlDir, backend,
                "127.0.0.1", 70000, 10, 0, 15), "INVALID_PORT");
        expectFail(() -> ControlHelper.serveArgv(control, controlDir, backend,
                "127.0.0.1", 49152, 10, 0, 0), "INVALID_CONTROL_OPTION");
        assertions++;
    }

    private static void testPowerState(Path tmp) throws Exception {
        Path run = tmp.resolve("power-run");
        Files.createDirectories(run);
        Path power = run.resolve("power-state");
        PowerState.write(power, 7, true, 85, false);
        check(Files.readString(power).equals(
                "version=1\nseq=7\nplugged=1\nlevel=85\npower_save=0\n"));
        expectPerms(power, "rw-------");
        check(PowerState.readSeq(power) == 7);
        PowerState.write(power, 8, false, 15, true);
        check(PowerState.readSeq(power) == 8);
        Path activity = run.resolve("activity");
        PowerState.writeActivity(activity, 42);
        check(Files.readString(activity).equals("seq=42\n"));
        check(PowerState.readSeq(activity) == 42);
        expectFail(() -> PowerState.write(power, 1, false, 101, false),
                "INVALID_BATTERY_LEVEL");
        expectFail(() -> PowerState.write(power, -1, false, 50, false),
                "INVALID_POWER_SEQ");
        Path link = run.resolve("link.state");
        Files.createSymbolicLink(link, power);
        expectFail(() -> PowerState.writeActivity(link, 1), "SYMLINK_REJECTED");
        assertions++;
    }

    private static void testManifest(Path tmp) throws Exception {
        Path data = tmp.resolve("game-data");
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            Files.createDirectories(data.resolve(root));
        }
        Files.write(data.resolve("dbc/Test.dbc"), dbcFixture());
        Files.write(data.resolve("dbc/Empty.dbc"), new byte[0]);
        Files.write(data.resolve("maps/0001_01_02.map"), new byte[]{1, 2, 3});
        Files.write(data.resolve("vmaps/0001_01_02.vmtile"), new byte[]{4});
        Files.write(data.resolve("mmaps/0001_01_02.mmtile"), new byte[]{5});
        Files.write(data.resolve("cameras/0001.cam"), new byte[]{6});
        GameDataManifest.Result result = GameDataManifest.generate(
                data, "enUS", "selftest \u00e9");
        check(result.fileCount == 6);
        // The reasons for tiles without a movement map belong to the set.
        MmapSkips.publish(data, Collections.singletonMap("0001_01_03.map",
                "no_data"));
        check(GameDataManifest.generate(data, "enUS", "x").canonicalJson
                .contains("\"" + MmapSkips.SIDECAR_REL + "\""));
        MmapSkips.publish(data, Collections.emptyMap());
        check(!Files.exists(data.resolve(MmapSkips.SIDECAR_REL)));
        List<String> seen = new ArrayList<>();
        check(GameDataManifest.generate(data, "enUS", "selftest \u00e9",
                (files, bytes) -> seen.add(files + "/" + bytes)).sha256
                .equals(result.sha256));
        long size = 0L;
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            try (java.util.stream.Stream<Path> walk = Files.walk(
                    data.resolve(root))) {
                for (Path file : walk.filter(Files::isRegularFile).collect(
                        java.util.stream.Collectors.toList())) {
                    size += Files.size(file);
                }
            }
        }
        check(seen.size() == 6 && seen.get(5).equals("6/" + size),
                seen.toString());
        int[] calls = new int[1];
        expectFail(() -> GameDataManifest.generate(data, "enUS", "x",
                (files, bytes) -> {
                    calls[0]++;
                    throw new IOException("IMPORT_CANCELLED");
                }), "IMPORT_CANCELLED");
        check(calls[0] == 1);
        check(result.coverage("dbc") == 2);
        check(result.coverage("maps") == 1);
        Path out = tmp.resolve("manifest.json");
        result.write(out);
        expectPerms(out, "rw-------");
        check(Files.readString(out).equals(result.canonicalJson + "\n"));
        check(result.canonicalJson.contains("\"build\":18414"));
        check(result.canonicalJson.contains("\"schema\":\"loa-game-data-manifest/v1\""));
        check(result.canonicalJson.contains("selftest \\u00e9"));
        check(result.sha256.equals(sha256(result.canonicalJson)));

        Path db2Data = tmp.resolve("game-data-db2");
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            Files.createDirectories(db2Data.resolve(root));
        }
        Files.write(db2Data.resolve("dbc/Test.db2"), db2Fixture(18414, 0, 0));
        GameDataManifest.Result db2 = GameDataManifest.generate(
                db2Data, "enUS", "selftest");
        check(db2.coverage("dbc") == 1);

        Path missingRoot = tmp.resolve("game-data-missing");
        Files.createDirectories(missingRoot.resolve("dbc"));
        expectFail(() -> GameDataManifest.generate(missingRoot, "enUS", "x"),
                "NOT_DIRECTORY maps");

        Path empty = tmp.resolve("game-data-empty");
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            Files.createDirectories(empty.resolve(root));
        }
        expectFail(() -> GameDataManifest.generate(empty, "enUS", "x"),
                "EMPTY_MANIFEST");

        Path zero = tmp.resolve("game-data-zero");
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            Files.createDirectories(zero.resolve(root));
        }
        Files.write(zero.resolve("maps/0001_01_02.map"), new byte[0]);
        expectFail(() -> GameDataManifest.generate(zero, "enUS", "x"),
                "ZERO_SIZE");

        Path badDbc = fixtureWith(tmp, "bad-dbc", "dbc/Bad.dbc",
                "NOTWDBC12345678901234567890".getBytes(StandardCharsets.US_ASCII));
        expectFail(() -> GameDataManifest.generate(badDbc, "enUS", "x"),
                "BAD_DBC_MAGIC");

        Path truncated = fixtureWith(tmp, "trunc-dbc", "dbc/Short.dbc",
                Arrays.copyOf(dbcFixture(), 24));
        expectFail(() -> GameDataManifest.generate(truncated, "enUS", "x"),
                "TRUNCATED_DBC");

        Path trailing = fixtureWith(tmp, "trail-dbc", "dbc/Trail.dbc",
                appendByte(dbcFixture(), (byte) 1));
        expectFail(() -> GameDataManifest.generate(trailing, "enUS", "x"),
                "TRAILING_DBC");

        Path badDb2 = fixtureWith(tmp, "bad-db2", "dbc/Bad.db2",
                "NOTWDB2".getBytes(StandardCharsets.US_ASCII));
        expectFail(() -> GameDataManifest.generate(badDb2, "enUS", "x"),
                "SHORT_DB2_HEADER");

        Path placeholder = fixtureWith(tmp, "placeholder", "maps/0860_29_25.map",
                new byte[256]);
        expectFail(() -> GameDataManifest.generate(placeholder, "enUS", "x"),
                "PLACEHOLDER_MAP_REJECTED");

        Path symlinkData = tmp.resolve("game-data-symlink");
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            Files.createDirectories(symlinkData.resolve(root));
        }
        Files.write(tmp.resolve("outside.bin"), new byte[]{1});
        Files.createSymbolicLink(symlinkData.resolve("cameras/0001.cam"),
                tmp.resolve("outside.bin"));
        expectFail(() -> GameDataManifest.generate(symlinkData, "enUS", "x"),
                "SYMLINK_REJECTED");

        Path collision = tmp.resolve("game-data-collision");
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            Files.createDirectories(collision.resolve(root));
        }
        Files.write(collision.resolve("dbc/A.dbc"), new byte[0]);
        Files.write(collision.resolve("dbc/a.dbc"), new byte[0]);
        expectFail(() -> GameDataManifest.generate(collision, "enUS", "x"),
                "CASE_COLLISION");

        expectFail(() -> GameDataManifest.generate(data, "en", "x"),
                "INVALID_LOCALE");
        expectFail(() -> GameDataManifest.generate(data, "enUS", "   "),
                "INVALID_GENERATOR");
        assertions++;
    }

    private static void testGameDataInspectionAndRepair(Path tmp)
            throws Exception {
        Path source = writeGameFixture(tmp.resolve("inspect-source"));
        GameDataManifest.Result generated = GameDataManifest.generate(
                source, "enUS", "inspect-test");
        Path manifestPath = tmp.resolve("inspect-manifest.json");
        generated.write(manifestPath);
        GameDataManifest.Stored stored = GameDataManifest.read(manifestPath);
        check(stored.canonicalJson.equals(generated.canonicalJson),
                "stored manifest canonical matches generated");
        check(stored.sha256.equals(generated.sha256));
        check(stored.fileCount == 5);
        check(stored.coverage("dbc") == 1 &&
                stored.coverage("maps") == 1 &&
                stored.coverage("vmaps") == 1 &&
                stored.coverage("mmaps") == 1 &&
                stored.coverage("cameras") == 1);
        check(stored.markerJson().contains(
                "\"schema\":\"loa-game-data-staged/v1\""));
        CompanionLayout markerLayout = new CompanionLayout(
                tmp.resolve("inspect-marker-layout"));
        markerLayout.ensureLayout();
        generated.write(markerLayout.gameManifest());
        Path markerPath = markerLayout.gameDataDir().resolve(
                ".loa-game-data-staged.json");
        Files.writeString(markerPath, stored.markerJson() + "\n");
        check(CompanionOperations.hasStagedGameDataMarker(markerLayout) &&
                CompanionOperations.hasValidStagedMarker(markerLayout),
                "staged marker matches manifest identity");
        Files.writeString(markerPath, stored.markerJson().replace(
                stored.sha256, "0".repeat(64)) + "\n");
        check(!CompanionOperations.hasValidStagedMarker(markerLayout),
                "staged marker rejected when manifest digest differs");
        Files.writeString(markerPath, stored.markerJson().replace(
                "\"files\":5", "\"files\":4") + "\n");
        check(!CompanionOperations.hasValidStagedMarker(markerLayout),
                "staged marker rejected when file count differs");
        Files.writeString(markerPath, stored.markerJson() + "\n");
        Files.writeString(markerLayout.gameManifest(), "{\"schema\":\"bad\"}\n");
        check(!CompanionOperations.hasValidStagedMarker(markerLayout),
                "staged marker rejected when manifest invalid");
        expectFail(() -> GameDataManifest.read(manifestPath
                        .resolveSibling("missing-inspect-manifest.json")),
                "MANIFEST_NOT_FILE");
        Path badManifest = tmp.resolve("bad-inspect-manifest.json");
        Files.writeString(badManifest,
                generated.canonicalJson.replace("\"build\":18414",
                        "\"build\":18415"));
        expectFail(() -> GameDataManifest.read(badManifest),
                "MANIFEST_BUILD_INVALID");

        GameDataInspection.Report ready = GameDataInspection.inspect(
                source, stored, true);
        check(ready.ready(), "fresh fixture inspects ready");
        check(ready.rows().size() == 4);
        check(ready.row(GameDataInspection.Category.TABLES).ready == 1 &&
                ready.row(GameDataInspection.Category.MAPS).ready == 2 &&
                ready.row(GameDataInspection.Category.MAPS).expected == 2 &&
                ready.row(GameDataInspection.Category.COLLISION).ready == 1 &&
                ready.row(GameDataInspection.Category.MOVEMENT).ready == 1);
        check(ready.describe().contains("Game data check: Ready"));
        check(ready.describe().contains("Tables: Ready (1/1 ready)"));

        Files.writeString(source.resolve("dbc/Extra.dbc"), "extra\n");
        GameDataInspection.Report extra = GameDataInspection.inspect(
                source, stored, true);
        check(extra.state == GameDataInspection.State.DAMAGED &&
                extra.extraPaths().contains("dbc/Extra.dbc"),
                "extra file reported");
        check(extra.row(GameDataInspection.Category.TABLES).extra == 1);
        Files.delete(source.resolve("dbc/Extra.dbc"));

        Files.delete(source.resolve("vmaps/tile.vmtile"));
        GameDataInspection.Report missing = GameDataInspection.inspect(
                source, stored, true);
        check(missing.state == GameDataInspection.State.MISSING);
        check(missing.fileState("vmaps/tile.vmtile").state ==
                GameDataInspection.State.MISSING);
        check(missing.fileState("vmaps/tile.vmtile").reason ==
                GameDataInspection.Reason.ABSENT);
        Files.write(source.resolve("vmaps/tile.vmtile"), new byte[]{4});

        byte[] badHeader = dbcFixture();
        badHeader[0] = (byte) 'X';
        Files.write(source.resolve("dbc/Test.dbc"), badHeader);
        GameDataInspection.Report damaged = GameDataInspection.inspect(
                source, stored, true);
        check(damaged.state == GameDataInspection.State.DAMAGED);
        GameDataInspection.FileStatus damagedDbc =
                damaged.fileState("dbc/Test.dbc");
        check(damagedDbc.state == GameDataInspection.State.DAMAGED &&
                damagedDbc.reason == GameDataInspection.Reason.HEADER,
                "corrupt dbc header classified damaged");
        writeGameFixture(source);

        Files.write(source.resolve("maps/tile.map"), new byte[]{1, 2, 4});
        GameDataInspection.Report version = GameDataInspection.inspect(
                source, stored, true);
        check(version.state == GameDataInspection.State.WRONG_VERSION);
        check(version.fileState("maps/tile.map").state ==
                GameDataInspection.State.WRONG_VERSION);
        check(version.fileState("maps/tile.map").reason ==
                GameDataInspection.Reason.HASH);

        Path outside = tmp.resolve("inspect-outside.dbc");
        Files.write(outside, dbcFixture());
        Files.delete(source.resolve("dbc/Test.dbc"));
        Files.createSymbolicLink(source.resolve("dbc/Test.dbc"), outside);
        GameDataInspection.Report unsafe = GameDataInspection.inspect(
                source, stored, true);
        check(unsafe.fileState("dbc/Test.dbc").reason ==
                GameDataInspection.Reason.UNSAFE);
        expectFail(() -> GameDataInspection.inspect(null, stored, true),
                "GAME_DATA_INSPECT_ARGUMENT");

        final Map<String, List<SafImport.Doc>> safTree = new HashMap<>();
        List<SafImport.Doc> safRootDocs = new ArrayList<>();
        safRootDocs.add(new SafImport.Doc("sg", "Wrapper",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safTree.put("saf-root", safRootDocs);
        List<SafImport.Doc> safGameDocs = new ArrayList<>();
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            safGameDocs.add(new SafImport.Doc("g-" + rootName, rootName,
                    SafImport.MIME_TYPE_DIRECTORY, 0L));
        }
        safTree.put("sg", safGameDocs);
        SafImport.TreeSource safSource = new SafImport.TreeSource() {
            @Override
            public List<SafImport.Doc> children(String parentDocId) {
                return safTree.get(parentDocId);
            }

            @Override
            public InputStream open(String docId) {
                return new ByteArrayInputStream(new byte[]{1});
            }
        };
        GameDataInspection.TreeRootSearch safFound =
                GameDataInspection.findDataRoot(safSource, "saf-root");
        check("sg".equals(safFound.docId) &&
                "Wrapper".equals(safFound.rel) && !safFound.ambiguous &&
                !safFound.hasDataFolder && !safFound.rootHasData,
                "nested SAF game-data root found");
        List<SafImport.Doc> safDataRoot = new ArrayList<>();
        safDataRoot.add(new SafImport.Doc("sd", "Data",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safTree.put("saf-data", safDataRoot);
        List<SafImport.Doc> safDataFiles = new ArrayList<>();
        safDataFiles.add(new SafImport.Doc("sdw", "world.MPQ",
                "application/octet-stream", 64L));
        safTree.put("sd", safDataFiles);
        GameDataInspection.TreeRootSearch safData =
                GameDataInspection.findDataRoot(safSource, "saf-data");
        check(safData.docId == null && safData.hasDataFolder &&
                !safData.ambiguous, "SAF Data folder reported before copy");
        List<SafImport.Doc> safAmbiguousRoot = new ArrayList<>();
        safAmbiguousRoot.add(new SafImport.Doc("sa1", "One",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safAmbiguousRoot.add(new SafImport.Doc("sa2", "Two",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safTree.put("saf-ambiguous", safAmbiguousRoot);
        List<SafImport.Doc> safGameOne = new ArrayList<>();
        List<SafImport.Doc> safGameTwo = new ArrayList<>();
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            safGameOne.add(new SafImport.Doc("g1-" + rootName, rootName,
                    SafImport.MIME_TYPE_DIRECTORY, 0L));
            safGameTwo.add(new SafImport.Doc("g2-" + rootName, rootName,
                    SafImport.MIME_TYPE_DIRECTORY, 0L));
        }
        safTree.put("sa1", safGameOne);
        safTree.put("sa2", safGameTwo);
        GameDataInspection.TreeRootSearch safAmbiguous =
                GameDataInspection.findDataRoot(safSource, "saf-ambiguous");
        check(safAmbiguous.docId == null && safAmbiguous.ambiguous &&
                safAmbiguous.candidates.size() == 2,
                "ambiguous SAF game-data root requires choice");
        List<SafImport.Doc> safPartialRoot = new ArrayList<>();
        safPartialRoot.add(new SafImport.Doc("sp1", "PartialOne",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safPartialRoot.add(new SafImport.Doc("sp2", "PartialTwo",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safTree.put("saf-partial", safPartialRoot);
        safTree.put("sp1", Arrays.asList(
                new SafImport.Doc("sp1-dbc", "dbc",
                        SafImport.MIME_TYPE_DIRECTORY, 0L),
                new SafImport.Doc("sp1-maps", "maps",
                        SafImport.MIME_TYPE_DIRECTORY, 0L)));
        safTree.put("sp2", Arrays.asList(
                new SafImport.Doc("sp2-dbc", "dbc",
                        SafImport.MIME_TYPE_DIRECTORY, 0L),
                new SafImport.Doc("sp2-maps", "maps",
                        SafImport.MIME_TYPE_DIRECTORY, 0L)));
        GameDataInspection.TreeRootSearch safPartial =
                GameDataInspection.findDataRoot(safSource, "saf-partial");
        check(safPartial.docId == null && safPartial.ambiguous &&
                safPartial.candidates.size() == 2,
                "ambiguous partial SAF roots require choice");
        List<SafImport.Doc> safMixedRoot = new ArrayList<>();
        safMixedRoot.add(new SafImport.Doc("sm-complete", "Complete",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safMixedRoot.add(new SafImport.Doc("sm-partial", "Partial",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safTree.put("saf-mixed", safMixedRoot);
        safTree.put("sm-complete", safGameOne);
        safTree.put("sm-partial", Arrays.asList(
                new SafImport.Doc("smp-dbc", "dbc",
                        SafImport.MIME_TYPE_DIRECTORY, 0L),
                new SafImport.Doc("smp-maps", "maps",
                        SafImport.MIME_TYPE_DIRECTORY, 0L)));
        GameDataInspection.TreeRootSearch safMixed =
                GameDataInspection.findDataRoot(safSource, "saf-mixed");
        check("sm-complete".equals(safMixed.docId) &&
                !safMixed.ambiguous, "complete SAF root beats partial");
        List<SafImport.Doc> safMapsWrapper = new ArrayList<>();
        safMapsWrapper.add(new SafImport.Doc("smw-maps", "maps",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safTree.put("saf-maps-wrapper", safMapsWrapper);
        List<SafImport.Doc> safMapsInner = new ArrayList<>();
        safMapsInner.add(new SafImport.Doc("smw-actual", "Actual",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safTree.put("smw-maps", safMapsInner);
        safTree.put("smw-actual", safGameTwo);
        GameDataInspection.TreeRootSearch safMaps =
                GameDataInspection.findDataRoot(safSource,
                        "saf-maps-wrapper");
        check("smw-actual".equals(safMaps.docId) &&
                "maps/Actual".equals(safMaps.rel) && !safMaps.ambiguous,
                "wrapper named maps is searched for nested game root");
        List<SafImport.Doc> safEmptyDataRoot = new ArrayList<>();
        safEmptyDataRoot.add(new SafImport.Doc("sed-data", "Data",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safTree.put("saf-empty-data", safEmptyDataRoot);
        safTree.put("sed-data", Arrays.asList(new SafImport.Doc("sed-note",
                "readme.txt", "text/plain", 8L)));
        GameDataInspection.TreeRootSearch safEmptyData =
                GameDataInspection.findDataRoot(safSource,
                        "saf-empty-data");
        check(safEmptyData.docId == null && !safEmptyData.hasDataFolder &&
                !safEmptyData.ambiguous,
                "unrelated Data folder is not treated as original source");
        List<SafImport.Doc> safWithData = new ArrayList<>(safGameOne);
        safWithData.add(new SafImport.Doc("swd-data", "Data",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safTree.put("saf-with-data", safWithData);
        safTree.put("swd-data", Arrays.asList(new SafImport.Doc("swd-world",
                "world.MPQ", "application/octet-stream", 64L)));
        GameDataInspection.TreeRootSearch safWithDataFound =
                GameDataInspection.findDataRoot(safSource, "saf-with-data");
        check("saf-with-data".equals(safWithDataFound.docId) &&
                safWithDataFound.rootHasData && safWithDataFound.hasDataFolder,
                "nested root carrying Data is flagged for route rejection");
        List<SafImport.Doc> safCycle = new ArrayList<>();
        safCycle.add(new SafImport.Doc("saf-cycle", "Loop",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safTree.put("saf-cycle-root", safCycle);
        safTree.put("saf-cycle", safCycle);
        expectFail(() -> GameDataInspection.findDataRoot(safSource,
                "saf-cycle-root"), "IMPORT_QUERY_CYCLE");
        List<SafImport.Doc> safHuge = new ArrayList<>();
        for (int i = 0; i <= 1024; i++) {
            String name = "file-" + i + ".txt";
            safHuge.add(new SafImport.Doc("shuge-" + i, name,
                    "application/octet-stream", 1L));
        }
        safTree.put("saf-huge", safHuge);
        expectFail(() -> GameDataInspection.findDataRoot(safSource,
                "saf-huge"), "GAME_DATA_ROOT_SCAN_LIMIT");
        List<SafImport.Doc> d3Root = new ArrayList<>();
        d3Root.add(new SafImport.Doc("d3a", "a",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safTree.put("saf-depth3", d3Root);
        safTree.put("d3a", Arrays.asList(new SafImport.Doc("d3b", "b",
                SafImport.MIME_TYPE_DIRECTORY, 0L)));
        safTree.put("d3b", Arrays.asList(new SafImport.Doc("d3c", "c",
                SafImport.MIME_TYPE_DIRECTORY, 0L)));
        safTree.put("d3c", safGameOne);
        GameDataInspection.TreeRootSearch depth3 =
                GameDataInspection.findDataRoot(safSource, "saf-depth3");
        check("d3c".equals(depth3.docId) && "a/b/c".equals(depth3.rel) &&
                !depth3.ambiguous, "Route 1 depth 3 root found");
        List<SafImport.Doc> d4Root = new ArrayList<>();
        d4Root.add(new SafImport.Doc("d4a", "a",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        safTree.put("saf-depth4", d4Root);
        safTree.put("d4a", Arrays.asList(new SafImport.Doc("d4b", "b",
                SafImport.MIME_TYPE_DIRECTORY, 0L)));
        safTree.put("d4b", Arrays.asList(new SafImport.Doc("d4c", "c",
                SafImport.MIME_TYPE_DIRECTORY, 0L)));
        safTree.put("d4c", Arrays.asList(new SafImport.Doc("d4d", "d",
                SafImport.MIME_TYPE_DIRECTORY, 0L)));
        safTree.put("d4d", safGameTwo);
        GameDataInspection.TreeRootSearch depth4 =
                GameDataInspection.findDataRoot(safSource, "saf-depth4");
        check(depth4.docId == null && !depth4.ambiguous,
                "Route 1 depth 4 root is not discovered");

        Path searchBase = tmp.resolve("inspect-search");
        Path nested = writeGameFixture(
                searchBase.resolve("wrapper/game-data"));
        GameDataInspection.RootSearch found =
                GameDataInspection.findDataRoot(searchBase);
        check(found.root != null && !found.ambiguous &&
                found.root.equals(nested.toAbsolutePath().normalize()),
                "nested generated root found");
        Path ambiguousBase = tmp.resolve("inspect-ambiguous");
        writeGameFixture(ambiguousBase.resolve("one"));
        writeGameFixture(ambiguousBase.resolve("two"));
        GameDataInspection.RootSearch ambiguous =
                GameDataInspection.findDataRoot(ambiguousBase);
        check(ambiguous.root == null && ambiguous.ambiguous &&
                ambiguous.candidates.size() == 2,
                "ambiguous root requires user choice");
        Path emptySearch = tmp.resolve("inspect-empty-search");
        Files.createDirectories(emptySearch);
        GameDataInspection.RootSearch none =
                GameDataInspection.findDataRoot(emptySearch);
        check(none.root == null && !none.ambiguous);
        expectFail(() -> GameDataInspection.findDataRoot(outside),
                "GAME_DATA_ROOT_UNSAFE");

        CompanionLayout layout = new CompanionLayout(
                tmp.resolve("repair-layout"));
        layout.ensureLayout();
        Path repairSource = writeGameFixture(tmp.resolve("repair-source"));
        GameDataManifest.Result repairManifest = GameDataManifest.generate(
                repairSource, "enUS", "repair-test");
        repairManifest.write(layout.gameManifest());
        GameDataManifest.Stored repairStored =
                GameDataManifest.read(layout.gameManifest());
        writeGameFixture(layout.gameDataDir());
        Path marker = layout.gameDataDir().resolve(
                ".loa-game-data-staged.json");
        Files.writeString(marker, repairStored.markerJson() + "\n");
        Files.write(layout.gameDataDir().resolve("maps/tile.map"),
                new byte[]{9, 9, 9});
        Files.delete(layout.gameDataDir().resolve("vmaps/tile.vmtile"));
        Files.writeString(layout.gameDataDir().resolve(
                "mmaps/extra.mmtile"), "extra\n");
        GameDataRepair.Plan plan = GameDataRepair.plan(
                layout.gameDataDir(), layout.gameManifest(), repairSource);
        check(plan.kind == GameDataRepair.Kind.EXACT_FILES &&
                plan.reason.equals("READY") && plan.canApply(),
                "exact repair plan ready");
        check(plan.replacementPaths.contains("maps/tile.map") &&
                plan.replacementPaths.contains("vmaps/tile.vmtile") &&
                plan.replacementPaths.size() == 2);
        check(plan.quarantinePaths.contains("maps/tile.map") &&
                plan.quarantinePaths.contains("mmaps/extra.mmtile"));
        check(plan.sourceProblems.isEmpty() && plan.reused >= 3);
        check(plan.describe().contains("EXACT_FILES"));
        final boolean[] sawNoMarker = new boolean[]{false};
        GameDataRepair.Verifier verifier = (verifyLayout, manifest) -> {
            check(!Files.exists(verifyLayout.gameDataDir().resolve(
                    ".loa-game-data-staged.json"),
                    LinkOption.NOFOLLOW_LINKS),
                    "marker withdrawn during verification");
            GameDataInspection.Report checkReport =
                    GameDataInspection.inspect(
                            verifyLayout.gameDataDir(), manifest, true);
            check(checkReport.ready(), "repaired data ready before marker: " + checkReport.describe());
            sawNoMarker[0] = true;
        };
        GameDataRepair.Result repaired = GameDataRepair.repair(
                layout, repairSource, verifier);
        check(sawNoMarker[0] && repaired.repaired && repaired.replaced == 2 &&
                repaired.quarantined == 2 && repaired.reused >= 3,
                "selective repair result");
        check(GameDataInspection.inspect(layout.gameDataDir(),
                repairStored, true).ready(), "repaired target ready");
        check(Files.readString(marker).equals(
                repairStored.markerJson() + "\n"),
                "marker published from trusted manifest");
        check(!Files.exists(layout.gameRepairJournal()));
        check(!Files.exists(layout.gameRepairWorkDir().resolve("maps")) &&
                !Files.exists(layout.gameRepairWorkDir().resolve("vmaps")),
                "repair work files cleaned");
        check(Files.exists(layout.gameRepairQuarantineDir()
                .resolve("maps/tile.map")) &&
                Files.exists(layout.gameRepairQuarantineDir()
                        .resolve("mmaps/extra.mmtile")),
                "damaged and extra files quarantined outside data");
        SetupState.Snapshot afterRepair = SetupState.evaluate(layout);
        check(afterRepair.gameDataValid && !afterRepair.repairRequired);

        Files.delete(marker);
        GameDataRepair.Plan missingMarkerPlan = GameDataRepair.plan(
                layout.gameDataDir(), layout.gameManifest(), null);
        check(missingMarkerPlan.kind == GameDataRepair.Kind.NONE &&
                missingMarkerPlan.reason.equals("ALREADY_READY") &&
                missingMarkerPlan.markerNeedsPublish &&
                missingMarkerPlan.actionable(false),
                "missing marker is repairable without rewriting data");
        final boolean[] republishVerified = new boolean[]{false};
        GameDataRepair.Result republished = GameDataRepair.repair(layout,
                null, (verifyLayout, manifest) -> {
                    check(GameDataInspection.inspect(
                            verifyLayout.gameDataDir(), manifest, true)
                            .ready());
                    republishVerified[0] = true;
                });
        check(republishVerified[0] && republished.repaired &&
                republished.replaced == 0 &&
                Files.readString(marker).equals(
                        repairStored.markerJson() + "\n"),
                "missing marker restored after verification");
        Files.writeString(marker, "{}\n");
        check(GameDataRepair.plan(layout.gameDataDir(),
                layout.gameManifest(), null).markerNeedsPublish,
                "invalid marker detected for republish");
        GameDataRepair.repair(layout, null,
                (verifyLayout, manifest) -> { });
        check(Files.readString(marker).equals(
                repairStored.markerJson() + "\n"),
                "invalid marker replaced from trusted manifest");

        Files.delete(marker);
        Path markerOutside = tmp.resolve("repair-marker-outside.json");
        Files.writeString(markerOutside, repairStored.markerJson() + "\n");
        Files.createSymbolicLink(marker, markerOutside);
        GameDataRepair.Plan unsafeMarkerPlan = GameDataRepair.plan(
                layout.gameDataDir(), layout.gameManifest(), null);
        check(unsafeMarkerPlan.kind == GameDataRepair.Kind.REGENERATE &&
                unsafeMarkerPlan.reason.equals("TARGET_UNSAFE") &&
                !unsafeMarkerPlan.actionable(true),
                "unsafe marker blocks repair");
        expectFail(() -> GameDataRepair.repair(layout, null,
                (verifyLayout, manifest) -> {
                    throw new IOException("UNEXPECTED_MARKER_VERIFY");
                }), "REPAIR_BLOCKED");
        check(Files.isSymbolicLink(marker) &&
                Files.readString(markerOutside).equals(
                        repairStored.markerJson() + "\n") &&
                !Files.exists(layout.gameRepairJournal()),
                "unsafe marker left untouched without journal");
        Files.delete(marker);

        CompanionLayout blockedLayout = new CompanionLayout(
                tmp.resolve("repair-blocked-layout"));
        blockedLayout.ensureLayout();
        Path blockedSource = writeGameFixture(
                tmp.resolve("repair-blocked-source"));
        GameDataManifest.Result blockedManifest =
                GameDataManifest.generate(blockedSource, "enUS",
                        "repair-blocked");
        blockedManifest.write(blockedLayout.gameManifest());
        GameDataManifest.Stored blockedStored = GameDataManifest.read(
                blockedLayout.gameManifest());
        writeGameFixture(blockedLayout.gameDataDir());
        Path blockedMarker = blockedLayout.gameDataDir().resolve(
                ".loa-game-data-staged.json");
        Files.writeString(blockedMarker, blockedStored.markerJson() + "\n");
        Files.delete(blockedLayout.gameDataDir().resolve(
                "maps/tile.map"));
        Files.write(blockedSource.resolve("maps/tile.map"),
                new byte[]{1, 2, 4});
        GameDataRepair.Plan blockedPlan = GameDataRepair.plan(
                blockedLayout.gameDataDir(),
                blockedLayout.gameManifest(), blockedSource);
        check(blockedPlan.kind == GameDataRepair.Kind.COMPLETE_SOURCE &&
                blockedPlan.reason.equals("SOURCE_INCOMPATIBLE") &&
                !blockedPlan.canApply() &&
                !blockedPlan.sourceProblems.isEmpty(),
                "subset repair rejects incompatible source");
        expectFail(() -> GameDataRepair.repair(blockedLayout,
                blockedSource, (verifyLayout, manifest) -> {
                    throw new IOException("UNEXPECTED_VERIFY");
                }), "REPAIR_BLOCKED");
        check(Files.exists(blockedMarker) &&
                !Files.exists(blockedLayout.gameDataDir().resolve(
                        "maps/tile.map")) &&
                !Files.exists(blockedLayout.gameRepairJournal()),
                "blocked repair leaves target untouched");

        CompanionLayout recoveryLayout = new CompanionLayout(
                tmp.resolve("repair-recovery-layout"));
        recoveryLayout.ensureLayout();
        Path recoverySource = writeGameFixture(
                tmp.resolve("repair-recovery-source"));
        GameDataManifest.Result recoveryManifest =
                GameDataManifest.generate(recoverySource, "enUS",
                        "repair-recovery");
        recoveryManifest.write(recoveryLayout.gameManifest());
        GameDataManifest.Stored recoveryStored = GameDataManifest.read(
                recoveryLayout.gameManifest());
        writeGameFixture(recoveryLayout.gameDataDir());
        Files.writeString(recoveryLayout.gameDataDir().resolve(
                ".loa-game-data-staged.json"),
                recoveryStored.markerJson() + "\n");
        Files.delete(recoveryLayout.gameDataDir().resolve(
                "vmaps/tile.vmtile"));
        final boolean[] failFirst = new boolean[]{true};
        GameDataRepair.Verifier failOnce = (verifyLayout, manifest) -> {
            check(!Files.exists(verifyLayout.gameDataDir().resolve(
                    ".loa-game-data-staged.json"),
                    LinkOption.NOFOLLOW_LINKS));
            if (failFirst[0]) {
                failFirst[0] = false;
                throw new IOException("VERIFY_FAILED_TEST");
            }
            check(GameDataInspection.inspect(verifyLayout.gameDataDir(),
                    manifest, true).ready());
        };
        expectFail(() -> GameDataRepair.repair(recoveryLayout,
                recoverySource, failOnce), "VERIFY_FAILED_TEST");
        check(Files.exists(recoveryLayout.gameRepairJournal()),
                "failed verification leaves repair journal");
        check(!Files.exists(recoveryLayout.gameDataDir().resolve(
                ".loa-game-data-staged.json")),
                "marker stays withdrawn after failed verification");
        check(Files.readString(recoveryLayout.gameRepairJournal())
                .contains("format=loa-game-data-repair/v1"));
        check(SetupState.REPAIR_GAME_REPAIR_PENDING.equals(
                SetupState.evaluate(recoveryLayout).repairCode),
                "setup reports pending repair while journal exists");
        check(GameDataInspection.inspect(recoveryLayout.gameDataDir(),
                recoveryStored, true).ready(),
                "installed files remain inspectable after verify failure");
        GameDataRepair.Result recovered = GameDataRepair.repair(
                recoveryLayout, recoverySource, failOnce);
        check(recovered.repaired && recovered.replaced == 0 &&
                recovered.reused == 5,
                "recovery verifies existing files and closes journal");
        check(!Files.exists(recoveryLayout.gameRepairJournal()));
        check(Files.readString(recoveryLayout.gameDataDir().resolve(
                ".loa-game-data-staged.json")).equals(
                recoveryStored.markerJson() + "\n"));
        SetupState.Snapshot afterRecovery =
                SetupState.evaluate(recoveryLayout);
        check(afterRecovery.gameDataValid &&
                !afterRecovery.repairRequired);

        CompanionLayout invalidJournal = new CompanionLayout(
                tmp.resolve("repair-invalid-journal"));
        invalidJournal.ensureLayout();
        Files.writeString(invalidJournal.gameRepairJournal(), "bogus\n");
        check(SetupState.REPAIR_GAME_REPAIR_INVALID.equals(
                SetupState.evaluate(invalidJournal).repairCode));
        assertions++;
    }

    private static Path writeGameFixture(Path root) throws Exception {
        for (String name : GameDataManifest.REQUIRED_ROOTS) {
            Files.createDirectories(root.resolve(name));
        }
        Files.write(root.resolve("dbc/Test.dbc"), dbcFixture());
        Files.write(root.resolve("maps/tile.map"), new byte[]{1, 2, 3});
        Files.write(root.resolve("vmaps/tile.vmtile"), new byte[]{4});
        Files.write(root.resolve("mmaps/tile.mmtile"), new byte[]{5});
        Files.write(root.resolve("cameras/tile.cam"), new byte[]{6});
        return root;
    }

    private static void testPlayerbotConfig(Path tmp) throws Exception {
        Path root = tmp.resolve("playerbots-config");
        Files.createDirectories(root);
        Path template = root.resolve("playerbots.conf.in");
        Files.writeString(template,
                "[playerbots]\n" +
                "AiPlayerbot.Enabled = {{PLAYERBOTS_ENABLED}}\n" +
                "AiPlayerbot.RandomBotAutologin = " +
                "{{PLAYERBOTS_RANDOM_AUTOLOGIN}}\n" +
                "AiPlayerbot.RandomBotAccountCount = " +
                "{{PLAYERBOTS_RANDOM_ACCOUNT_COUNT}}\n" +
                "AiPlayerbot.MinRandomBots = " +
                "{{PLAYERBOTS_MIN_RANDOM_BOTS}}\n" +
                "AiPlayerbot.MaxRandomBots = " +
                "{{PLAYERBOTS_MAX_RANDOM_BOTS}}\n" +
                "AiPlayerbot.AddClassAccountPoolSize = " +
                "{{PLAYERBOTS_ADDCLASS_ACCOUNT_POOL}}\n" +
                "AiPlayerbot.DeleteRandomBotAccounts = 0\n" +
                "AiPlayerbot.DisabledWithoutRealPlayer = 0\n" +
                "AiPlayerbot.RandomBotLoginAtStartup = " +
                "{{PLAYERBOTS_RANDOM_LOGIN_AT_STARTUP}}\n" +
                "Custom.Setting = 7\n");
        Path config = root.resolve("playerbots.conf");
        check(PlayerbotConfig.sync(template, config, 50));
        expectPerms(config, "rw-------");
        String text = new String(Files.readAllBytes(config),
                StandardCharsets.UTF_8);
        for (String needle : new String[]{
                "AiPlayerbot.Enabled = 1",
                "AiPlayerbot.RandomBotAutologin = 1",
                "AiPlayerbot.RandomBotAccountCount = 1",
                "AiPlayerbot.MinRandomBots = 50",
                "AiPlayerbot.MaxRandomBots = 50",
                "AiPlayerbot.AddClassAccountPoolSize = 0",
                "AiPlayerbot.DeleteRandomBotAccounts = 0",
                "AiPlayerbot.DisabledWithoutRealPlayer = 0",
                "AiPlayerbot.RandomBotLoginAtStartup = 1",
                "Custom.Setting = 7"}) {
            check(text.contains(needle), "PLAYERBOTS_SYNC_MISSING " + needle);
        }
        // A bot account must not have its name as the password; this also
        // reaches installations made before.
        Files.writeString(config, text + "AiPlayerbot.RandomBotRandomPassword" +
                " = 0\n");
        check(PlayerbotConfig.sync(template, config, 50) &&
                Files.readString(config).contains(
                        "AiPlayerbot.RandomBotRandomPassword = 1") &&
                !Files.readString(config).contains("Password = 0"));
        check(PlayerbotConfig.sync(template, config, 0));
        text = new String(Files.readAllBytes(config), StandardCharsets.UTF_8);
        for (String needle : new String[]{
                "AiPlayerbot.Enabled = 0",
                "AiPlayerbot.RandomBotAutologin = 0",
                "AiPlayerbot.RandomBotAccountCount = 0",
                "AiPlayerbot.MinRandomBots = 0",
                "AiPlayerbot.MaxRandomBots = 0",
                "AiPlayerbot.RandomBotLoginAtStartup = 0",
                "Custom.Setting = 7"}) {
            check(text.contains(needle), "PLAYERBOTS_DISABLE_MISSING " + needle);
        }
        check(!PlayerbotConfig.sync(template, config, 0));
        Path minimal = root.resolve("minimal.conf");
        Files.writeString(minimal,
                "[playerbots]\nAiPlayerbot.Enabled = 1\nCustom.Setting = 9\n");
        check(PlayerbotConfig.sync(template, minimal, 12));
        String minimalText = new String(Files.readAllBytes(minimal),
                StandardCharsets.UTF_8);
        check(minimalText.contains("AiPlayerbot.MinRandomBots = 12") &&
                minimalText.contains("AiPlayerbot.MaxRandomBots = 12") &&
                minimalText.contains("Custom.Setting = 9"),
                "PLAYERBOTS_APPEND_FAILED");
        Path duplicate = root.resolve("duplicate.conf");
        Files.writeString(duplicate,
                "[playerbots]\nAiPlayerbot.Enabled = 1\n" +
                "AiPlayerbot.Enabled = 0\n");
        expectFail(() -> PlayerbotConfig.sync(template, duplicate, 5),
                "PLAYERBOTS_CONFIG_DUPLICATE");
        Path empty = root.resolve("empty.conf");
        Files.writeString(empty, "");
        expectFail(() -> PlayerbotConfig.sync(template, empty, 5),
                "PLAYERBOTS_CONFIG_INVALID");
        Path unresolved = root.resolve("unresolved.in");
        Files.writeString(unresolved,
                "[playerbots]\nAiPlayerbot.Enabled = {{PLAYERBOTS_ENABLED}}\n" +
                "Unknown = {{OTHER_VALUE}}\n");
        expectFail(() -> PlayerbotConfig.sync(unresolved,
                root.resolve("unresolved.conf"), 5),
                "PLAYERBOTS_TEMPLATE_UNRESOLVED");
        Path link = root.resolve("link.conf");
        Files.createSymbolicLink(link, config);
        expectFail(() -> PlayerbotConfig.sync(template, link, 5),
                "SYMLINK_REJECTED");
        expectFail(() -> PlayerbotConfig.sync(template, config, -1),
                "INVALID_PLAYERBOTS_BOTS");
        expectFail(() -> PlayerbotConfig.sync(template, config, 1001),
                "INVALID_PLAYERBOTS_BOTS");
        assertions++;
    }

    private static void testOperations(Path tmp) throws Exception {
        Path files = tmp.resolve("ops-files");
        CompanionLayout layout = new CompanionLayout(files);
        layout.ensureLayout();
        Path libs = tmp.resolve("ops-libs");
        Files.createDirectories(libs);
        Path dummy = libs.resolve("libmariadbd.so");
        Files.writeString(dummy, "#!/bin/sh\nexit 0\n");
        dummy.toFile().setExecutable(true);
        Path dummyClient = libs.resolve("libmariadb_cli.so");
        Files.writeString(dummyClient, "#!/bin/sh\nexit 0\n");
        dummyClient.toFile().setExecutable(true);
        CompanionSettings settings = CompanionSettings.defaults();
        Path helper = tmp.resolve("ops-helper.sh");
        Files.writeString(helper,
                "#!/bin/sh\nprintf 'ARGS=%s\\n' \"$*\"\ncommand=$1\n" +
                        "while [ $# -gt 1 ]; do\n case \"$1\" in\n" +
                        "  --manifest) next=$2 ;;\n" +
                        "  --live-manifest) live=$2 ;;\n" +
                        "  --pending) pending=$2 ;;\n esac\n shift\ndone\n" +
                        "[ \"$command\" != recover ] || " +
                        "rm \"$pending\" || exit 3\n" +
                        "[ \"$command\" != publish ] || " +
                        "cp \"$next\" \"$live\" || exit 3\n" +
                        "printf 'COMPANION_DATA_STAGE_OK\\n" +
                        "COMPANION_DATA_VERIFY_OK\\n" +
                        "COMPANION_DATA_PUBLISH_OK\\n" +
                        "COMPANION_DATA_RECOVER_OK\\n'\n");
        helper.toFile().setExecutable(true);
        HelperRunner.Result init = CompanionOperations.initDatabase(
                helper, layout, libs, settings, 0);
        check(init.ok());
        check(init.stdout.contains("init --runtime-dir " +
                layout.runtimeDir().toString()));
        check(init.stdout.contains("--socket " + layout.socketPath().toString()));
        check(init.stdout.contains("--auth-port 3724 --world-port 8085"));
        check(init.stdout.contains("--playerbots-bots 0"));
        HelperRunner.Result defaultInit = CompanionOperations.initDatabase(
                helper, layout, libs, settings, 50);
        check(defaultInit.ok());
        check(defaultInit.stdout.contains("--playerbots-bots 50"));
        expectFail(() -> CompanionOperations.initDatabase(
                helper, layout, libs, settings, -1), "INVALID_PLAYERBOTS_BOTS");
        Path source = tmp.resolve("ops-source");
        Files.createDirectories(source);
        Files.writeString(layout.gameManifest(), "{}\n");
        HelperRunner.Result stage = CompanionOperations.stageGameData(
                helper, layout, source);
        check(stage.ok());
        check(stage.stdout.contains("stage --anchor " +
                layout.root().toString() + " --manifest " +
                layout.gameManifest().toString()));
        check(stage.stdout.contains("--target " +
                layout.gameDataStagingDir().toString() + " --live " +
                layout.gameDataDir().toString() + " --state "),
                "staging never targets the published directory");
        check(stage.stdout.contains("--require-terrain-coverage"));
        HelperRunner.Result verify = CompanionOperations.verifyGameData(
                helper, layout);
        check(verify.ok());
        check(verify.stdout.contains("verify --anchor " +
                layout.root().toString() + " --manifest " +
                layout.gameManifest().toString()));
        check(verify.stdout.contains("--require-marker " +
                "--require-terrain-coverage"));
        HelperRunner.Result repairVerify =
                CompanionOperations.verifyGameDataForRepair(helper, layout);
        check(repairVerify.ok() &&
                repairVerify.stdout.contains("verify --anchor " +
                        layout.root().toString() + " --manifest " +
                        layout.gameManifest().toString()) &&
                !repairVerify.stdout.contains("--require-marker") &&
                repairVerify.stdout.contains("--require-terrain-coverage"),
                "repair verification omits marker requirement");
        Path pendingManifest = layout.gameManifestPending();
        Files.writeString(pendingManifest, "{}\n");
        HelperRunner.Result pendingStage = CompanionOperations.stageGameData(
                helper, layout, source, pendingManifest);
        check(pendingStage.ok() && pendingStage.stdout.contains(
                "stage --anchor " + layout.root().toString() +
                        " --manifest " + pendingManifest.toString()),
                "pending manifest stage");
        HelperRunner.Result pendingVerify = CompanionOperations.verifyGameData(
                helper, layout, pendingManifest);
        check(pendingVerify.ok() && pendingVerify.stdout.contains(
                "verify --anchor " + layout.root().toString() +
                        " --manifest " + pendingManifest.toString()),
                "pending manifest verify");
        ExtractionStatusStore.write(layout.extractionStatusFile(),
                ExtractionAvailability.RUNNING, "");
        check(CompanionOperations.hasRunningExtraction(layout),
                "running extraction status detected");
        ExtractionStatusStore.write(layout.extractionStatusFile(),
                ExtractionAvailability.FAILED, "interrupted");
        check(!CompanionOperations.hasRunningExtraction(layout),
                "failed extraction status not running");
        expectFail(() -> ExtractionStatusStore.write(
                layout.extractionStatusFile(), "bogus", ""),
                "EXTRACTION_STATUS_INVALID");

        Path verifiedSource = tmp.resolve("ops-verified-source");
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            Files.createDirectories(verifiedSource.resolve(root));
        }
        Files.write(verifiedSource.resolve("dbc/Test.dbc"), dbcFixture());
        Files.write(verifiedSource.resolve("maps/0001_01_02.map"),
                new byte[]{1, 2, 3});
        GameDataManifest.Result verifiedManifest =
                GameDataManifest.generate(verifiedSource, "enUS", "ops-test");
        // The scripted helpers report success without building a tree.
        Files.createDirectories(layout.gameDataStagingDir());
        CompanionOperations.stageVerifiedGameData(
                helper, layout, verifiedSource, verifiedManifest);
        check(Files.isRegularFile(layout.gameManifest()),
                "verified manifest published");
        check(!Files.exists(layout.gameManifestPending()),
                "pending manifest removed after success");
        check(Files.readString(layout.gameManifest()).equals(
                verifiedManifest.canonicalJson + "\n"),
                "published manifest matches verified canonical bytes");
        Files.writeString(layout.gameManifestPending(), "{}\n");
        check(!CompanionOperations.hasGameDataManifest(layout),
                "pending manifest blocks published readiness");
        Files.delete(layout.gameManifestPending());
        check(CompanionOperations.hasGameDataManifest(layout),
                "published manifest returned after pending cleanup");
        Path failVerify = tmp.resolve("ops-fail-verify.sh");
        Files.writeString(failVerify,
                "#!/bin/sh\ncase \"$1\" in\n" +
                        "  stage) printf 'COMPANION_DATA_STAGE_OK\\n' ;;\n" +
                        "  verify) printf 'COMPANION_DATA_VERIFY_FAILED\\n'; " +
                        "exit 7 ;;\n" +
                        "  *) exit 2 ;;\nesac\n");
        failVerify.toFile().setExecutable(true);
        expectFail(() -> CompanionOperations.stageVerifiedGameData(
                failVerify, layout, verifiedSource, verifiedManifest),
                "DATA_VERIFY_FAILED");
        check(Files.isRegularFile(layout.gameManifest()) &&
                Files.readString(layout.gameManifest()).equals(
                        verifiedManifest.canonicalJson + "\n"),
                "previous verified manifest retained on verify failure");
        check(!Files.exists(layout.gameManifestPending()),
                "pending manifest removed on verify failure");
        CompanionOperations.stageVerifiedGameData(
                helper, layout, verifiedSource, verifiedManifest);
        check(Files.isRegularFile(layout.gameManifest()),
                "verified manifest republished after failure test");
        expectFail(() -> CompanionOperations.stageVerifiedGameData(
                helper, layout, verifiedSource, verifiedManifest,
                () -> {
                    throw new IOException("EXTRACTION_CANCELLED");
                }), "EXTRACTION_CANCELLED");
        check(Files.isRegularFile(layout.gameManifest()),
                "previous verified manifest retained on cancellation");
        check(!Files.exists(layout.gameManifestPending()),
                "pending manifest removed on cancellation");
        CompanionOperations.stageVerifiedGameData(
                helper, layout, verifiedSource, verifiedManifest);
        check(Files.isRegularFile(layout.gameManifest()),
                "verified manifest republished after cancellation test");
        expectFail(() -> CompanionOperations.stageVerifiedGameData(
                helper, layout, verifiedSource, verifiedManifest, null,
                () -> {
                    throw new IOException("EXTRACTION_SOURCE_CHANGED");
                }), "EXTRACTION_SOURCE_CHANGED");
        check(Files.isRegularFile(layout.gameManifest()),
                "previous verified manifest retained on final check failure");
        check(!Files.exists(layout.gameManifestPending()),
                "pending manifest removed on final check failure");
        final boolean[] cancelledDuringFinalCheck = new boolean[]{false};
        expectFail(() -> CompanionOperations.stageVerifiedGameData(
                helper, layout, verifiedSource, verifiedManifest,
                () -> {
                    if (cancelledDuringFinalCheck[0]) {
                        throw new IOException("EXTRACTION_CANCELLED");
                    }
                },
                () -> {
                    cancelledDuringFinalCheck[0] = true;
                }), "EXTRACTION_CANCELLED");
        check(Files.isRegularFile(layout.gameManifest()),
                "previous verified manifest retained on post-final-check cancel");
        check(!Files.exists(layout.gameManifestPending()),
                "pending manifest removed on post-final-check cancel");
        CompanionOperations.stageVerifiedGameData(
                helper, layout, verifiedSource, verifiedManifest);
        check(Files.isRegularFile(layout.gameManifest()),
                "verified manifest republished after final check test");
        Path backup = tmp.resolve("ops-backup");
        Files.writeString(backup, "#!/bin/sh\nprintf 'ARGS=%s\\n' \"$*\"\n");
        backup.toFile().setExecutable(true);
        HelperRunner.Result backupResult = CompanionOperations.backup(
                backup, layout, "backup-1");
        check(backupResult.ok());
        check(backupResult.stdout.contains("backup --config-dir " +
                layout.configDir().toString()));
        check(backupResult.stdout.contains("--backup-dir " +
                layout.dbBackupsDir().resolve("backup-1").toString()));
        expectFail(() -> CompanionOperations.backup(
                backup, layout, "../escape"), "INVALID_BACKUP_NAME");
        expectFail(() -> CompanionOperations.backup(
                backup, layout, "."), "INVALID_BACKUP_NAME");
        expectFail(() -> CompanionOperations.restore(
                backup, layout, "missing"), "BACKUP_DIR_MISSING");
        Files.createDirectories(layout.dbBackupsDir().resolve("backup-2"));
        HelperRunner.Result restore = CompanionOperations.restore(
                backup, layout, "backup-2");
        check(restore.ok());
        check(restore.stdout.contains("restore --config-dir"));
        Files.createDirectories(layout.dbBackupsDir().resolve("backup-1"));
        Files.writeString(layout.dbBackupsDir().resolve("not-a-dir"), "x");
        Path backupLink = layout.dbBackupsDir().resolve("backup-link");
        Files.createSymbolicLink(backupLink,
                layout.dbBackupsDir().resolve("backup-1"));
        List<String> backups = CompanionOperations.listBackups(layout);
        check(backups.contains("backup-1"));
        check(backups.contains("backup-2"));
        check(!backups.contains("backup-link"));
        check(!backups.contains("not-a-dir"));
        check(!CompanionOperations.hasCompletedDbInit(layout));
        Files.writeString(layout.dbDataDir().resolve(".loa-init-complete"),
                "format=loa-db-init/v1\nengine_version=11.8.10-MariaDB\n");
        check(CompanionOperations.hasCompletedDbInit(layout));
        check(CompanionOperations.hasGameDataManifest(layout));
        check(!CompanionOperations.hasStagedGameDataMarker(layout));
        Files.writeString(layout.gameDataDir().resolve(
                ".loa-game-data-staged.json"), "{}\n");
        check(CompanionOperations.hasStagedGameDataMarker(layout));
        Path accountHelper = tmp.resolve("ops-account.sh");
        Files.writeString(accountHelper,
                "#!/bin/sh\n" +
                "if [ \"$1\" = \"account-create\" ]; then\n" +
                "  IFS= read -r pw\n" +
                "  printf 'ARGS=%s\\n' \"$*\"\n" +
                "  printf 'PW_LEN=%s\\n' \"${#pw}\"\n" +
                "  printf 'COMPANION_DB_ACCOUNT_OK username=PLAYER_ONE id=7\\n'\n" +
                "  exit 0\n" +
                "fi\n" +
                "exit 2\n");
        accountHelper.toFile().setExecutable(true);
        HelperRunner.Result accountResult = CompanionOperations.createAccount(
                accountHelper, layout, libs, "Player_One", " a! ");
        check(accountResult.ok());
        check(accountResult.stdout.contains("account-create --config-dir " +
                layout.configDir().toString()));
        check(accountResult.stdout.contains("--run-dir " +
                layout.runDir().toString()));
        check(accountResult.stdout.contains("--mariadb-cli " +
                dummyClient.toString()));
        check(accountResult.stdout.contains("--socket " +
                layout.socketPath().toString()));
        check(accountResult.stdout.contains("--username PLAYER_ONE"));
        check(accountResult.stdout.contains("PW_LEN=4"));
        check(!accountResult.stdout.contains(" a! "));
        // Rights only for the choice, also when the name is admin.
        check(!accountResult.stdout.contains("--role"));
        check(!CompanionOperations.createAccount(accountHelper, layout, libs,
                "admin", "x").stdout.contains("--role"));
        check(CompanionOperations.createAccount(accountHelper, layout, libs,
                "Player_One", " a! ", true).stdout.contains(
                "--username PLAYER_ONE --role gm\n"));
        check(accountResult.stdout.contains("COMPANION_DB_ACCOUNT_OK"));
        expectFail(() -> CompanionOperations.createAccount(
                accountHelper, null, libs, "Player_One", " a! "),
                "ACCOUNT_ARGUMENT_NULL");
        expectFail(() -> CompanionOperations.createAccount(
                accountHelper, layout, libs, "bad-name", " a! "),
                "INVALID_ACCOUNT_USERNAME");
        expectFail(() -> CompanionOperations.createAccount(
                accountHelper, layout, libs, "Player_One",
                new String(new char[17]).replace('\0', 'a')),
                "INVALID_ACCOUNT_PASSWORD");
        expectFail(() -> CompanionOperations.createAccount(
                accountHelper, layout, libs, "a", "\0short"),
                "INVALID_ACCOUNT_PASSWORD");
        Path worldSql = layout.dbTmpDir().resolve(
                DatabasePackage.WORLD_SQL_NAME);
        Files.writeString(worldSql, "DROP TABLE IF EXISTS t;\n");
        Path importHelper = tmp.resolve("ops-import.sh");
        Files.writeString(importHelper,
                "#!/bin/sh\n" +
                "printf 'ARGS=%s\\n' \"$*\"\n" +
                "printf 'COMPANION_DB_WORLD_IMPORT_OK tables=238\\n'\n");
        importHelper.toFile().setExecutable(true);
        HelperRunner.Result imported = CompanionOperations.importWorldDatabase(
                importHelper, layout, libs, worldSql, false, null);
        check(imported.ok());
        check(imported.stdout.contains("import-world --config-dir " +
                layout.configDir().toString()));
        check(imported.stdout.contains("--db-data-dir " +
                layout.dbDataDir().toString()));
        check(imported.stdout.contains("--world-sql " + worldSql.toString()));
        check(imported.stdout.contains("--mariadb-cli " +
                dummyClient.toString()));
        check(!imported.stdout.contains("--progress") &&
                !imported.stdout.contains("--discard-unfinished"));
        check(CompanionOperations.importWorldDatabase(importHelper, layout,
                libs, worldSql, true, null).stdout.contains(
                " --discard-unfinished\n"));
        String counts = "COMPANION_DB_PROGRESS pass=world files=1/4 " +
                "bytes=25/100";
        Files.writeString(importHelper, "#!/bin/sh\necho '" + counts +
                "'\nprintf 'ARGS=%s\\n' \"$*\"\n" +
                "printf 'COMPANION_DB_WORLD_IMPORT_OK tables=238\\n'\n");
        final long[] part = new long[3];
        HelperRunner.Result shown = CompanionOperations.importWorldDatabase(
                importHelper, layout, libs, worldSql, false,
                new HelperRunner.Monitor() {
                    @Override
                    public void check() {
                    }

                    @Override
                    public void progress(StagingProgress value) {
                        part[0] = value.files;
                        part[1] = value.bytes;
                        part[2] = value.totalBytes;
                    }
                });
        check(shown.ok() && part[0] == 1L && part[1] == 25L &&
                part[2] == 100L, "database counts reach the app");
        check(shown.stdout.startsWith("ARGS=import-world ") &&
                shown.stdout.contains(" --progress\n"), shown.stdout);
        expectFail(() -> CompanionOperations.importWorldDatabase(
                importHelper, null, libs, worldSql, false, null),
                "WORLD_IMPORT_ARGUMENT_NULL");
        expectFail(() -> CompanionOperations.importWorldDatabase(
                importHelper, layout, libs,
                Paths.get("relative-world.sql"), false, null),
                "WORLD_SQL_UNSAFE");
        expectFail(() -> CompanionOperations.importWorldDatabase(
                importHelper, layout, libs,
                layout.dbTmpDir().resolve("missing.sql"), false, null),
                "WORLD_SQL_MISSING");
        Path worldLink = layout.dbTmpDir().resolve("world-link.sql");
        Files.createSymbolicLink(worldLink, worldSql);
        expectFail(() -> CompanionOperations.importWorldDatabase(
                importHelper, layout, libs, worldLink, false, null),
                "WORLD_SQL_UNSAFE");
        Path outsideWorld = tmp.resolve("outside-world.sql");
        Files.writeString(outsideWorld, "DROP TABLE IF EXISTS t;\n");
        expectFail(() -> CompanionOperations.importWorldDatabase(
                importHelper, layout, libs, outsideWorld, false, null),
                "WORLD_SQL_UNSAFE");
        assertions++;
    }

    private static Path fixtureWith(Path tmp, String name, String rel,
                                    byte[] content) throws IOException {
        Path data = tmp.resolve("game-data-" + name);
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            Files.createDirectories(data.resolve(root));
        }
        Files.write(data.resolve(rel), content);
        return data;
    }

    private static GameDataManifest.Result writeNativeSet(Path root,
                                                          String variant)
            throws Exception {
        deleteTree(root);
        for (String name : GameDataManifest.REQUIRED_ROOTS) {
            Files.createDirectories(root.resolve(name));
        }
        Files.write(root.resolve("dbc/Test.dbc"), dbcFixture());
        Files.writeString(root.resolve("maps/0001_01_01.map"),
                "map-" + variant);
        Files.writeString(root.resolve("vmaps/only-" + variant + ".vmtile"),
                variant);
        Files.writeString(root.resolve("dbc/terrain-coverage.json"),
                "{\"schema\":\"loa-terrain-coverage/v1\"," +
                        "\"target_build\":18414,\"header_build\":18414," +
                        "\"expected_tiles\":1,\"present_tiles\":1," +
                        "\"maps_expected\":1,\"maps_present\":1," +
                        "\"expected_tiles_sha256\":\"" +
                        GameDataManifest.sha256Hex("maps/0001_01_01.map\n"
                                .getBytes(StandardCharsets.UTF_8)) +
                        "\",\"result\":\"pass\",\"build_override\":false}\n");
        return GameDataManifest.generate(root, "enUS", "native-" + variant);
    }

    /** Drives the real native helper through the production Java path. */
    private static void testNativePublication(Path tmp) throws Exception {
        String configured = System.getProperty("loa.companion.data.helper", "");
        if (configured.isEmpty()) {
            System.out.println("NATIVE_PUBLICATION_SKIPPED no_helper");
            return;
        }
        Path helper = java.nio.file.Paths.get(configured);
        // Android exposes the private files directory below a symlinked parent.
        Path real = Files.createDirectories(tmp.resolve("native-real"));
        Path alias = Files.createSymbolicLink(tmp.resolve("native-alias"), real);
        CompanionLayout layout = new CompanionLayout(alias.resolve("files"));
        layout.ensureLayout();
        Path live = layout.gameDataDir();
        Path source = layout.extractionOutputDir();
        Path markerFile = live.resolve(".loa-game-data-staged.json");

        CompanionOperations.requireStagingPreflight(helper, layout);
        Path lock = layout.stateDir().resolve("game-data-stage.state.lock");
        Files.delete(lock);
        Files.createDirectory(lock);
        expectFail(() -> CompanionOperations.requireStagingPreflight(helper,
                layout), "INVALID_LOCK_PATH");
        Files.delete(lock);

        GameDataManifest.Result first = writeNativeSet(source, "a");
        List<String> passes = new ArrayList<>();
        CompanionOperations.stageVerifiedGameData(helper, layout, source, first,
                new CompanionOperations.CancellationCheck() {
                    @Override
                    public void check() {
                    }

                    @Override
                    public void progress(StagingProgress part) {
                        if (part.files == part.totalFiles &&
                                part.bytes == part.totalBytes) {
                            passes.add(part.pass + part.files);
                        }
                    }
                });
        check(passes.equals(Arrays.asList("source" + first.fileCount,
                "copy" + first.fileCount, "staged" + first.fileCount,
                "verify" + first.fileCount)), passes.toString());
        check(CompanionOperations.hasGameDataManifest(layout) &&
                CompanionOperations.hasValidStagedMarker(layout) &&
                Files.exists(live.resolve("vmaps/only-a.vmtile")) &&
                !Files.exists(layout.gameDataStagingDir()) &&
                !Files.exists(layout.gameDataPreviousDir()) &&
                !Files.exists(layout.gameManifestNext()),
                "first native publication");
        check(!CompanionOperations.recoverPublication(helper, layout),
                "nothing to recover after a clean publication");

        GameDataManifest.Result second = writeNativeSet(source, "b");
        expectFail(() -> CompanionOperations.stageVerifiedGameData(helper,
                layout, source, second, null, () -> {
                    throw new IOException("EXTRACTION_SOURCE_CHANGED");
                }), "EXTRACTION_SOURCE_CHANGED");
        check(CompanionOperations.hasGameDataManifest(layout) &&
                CompanionOperations.hasValidStagedMarker(layout) &&
                CompanionOperations.verifyGameData(helper, layout).ok() &&
                Files.exists(live.resolve("vmaps/only-a.vmtile")),
                "published set stays usable when the final check fails");

        // Process death between retiring the old set and switching the new one,
        // followed by the launch-time layout pass recreating an empty directory.
        second.write(layout.gameManifestPending());
        Files.move(live, layout.gameDataPreviousDir());
        layout.ensureLayout();
        check(!CompanionOperations.hasGameDataManifest(layout),
                "interrupted publication blocks readiness");
        check(CompanionOperations.recoverPublication(helper, layout) &&
                CompanionOperations.hasGameDataManifest(layout) &&
                CompanionOperations.hasValidStagedMarker(layout) &&
                CompanionOperations.verifyGameData(helper, layout).ok(),
                "previous set restored after interruption");

        CompanionOperations.stageVerifiedGameData(helper, layout, source, second);
        check(CompanionOperations.hasValidStagedMarker(layout) &&
                GameDataManifest.read(layout.gameManifest()).sha256.equals(
                        second.sha256) &&
                !Files.exists(live.resolve("vmaps/only-a.vmtile")) &&
                Files.exists(live.resolve("vmaps/only-b.vmtile")),
                "retry publishes the replacement set without old files");

        Object markerKey = Files.readAttributes(markerFile,
                java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        CompanionOperations.stageVerifiedGameData(helper, layout, source, second);
        check(markerKey.equals(Files.readAttributes(markerFile,
                java.nio.file.attribute.BasicFileAttributes.class).fileKey()) &&
                !Files.exists(layout.gameDataStagingDir()),
                "republishing the intact live set copies nothing");

        Files.writeString(live.resolve("maps/0001_01_01.map"), "damaged");
        CompanionOperations.stageVerifiedGameData(helper, layout, source, second);
        check(CompanionOperations.verifyGameData(helper, layout).ok(),
                "damaged live set is replaced by the same manifest");

        // An older version staged in place and left its pending manifest behind.
        CompanionLayout legacy = new CompanionLayout(
                alias.resolve("legacy-files"));
        legacy.ensureLayout();
        Files.createDirectories(legacy.gameDataDir().resolve("maps"));
        second.write(legacy.gameManifestPending());
        check(!CompanionOperations.recoverPublication(helper, legacy) &&
                Files.exists(legacy.gameManifestPending()) &&
                !CompanionOperations.hasGameDataManifest(legacy),
                "legacy in-place staging stays blocked and untouched");
        GameDataManifest.Result replacement = writeNativeSet(
                legacy.extractionOutputDir(), "d");
        CompanionOperations.stageVerifiedGameData(helper, legacy,
                legacy.extractionOutputDir(), replacement);
        check(CompanionOperations.hasGameDataManifest(legacy) &&
                CompanionOperations.hasValidStagedMarker(legacy),
                "publishing over a legacy partial set succeeds");

        GameDataManifest.Result third = writeNativeSet(source, "c");
        expectFail(() -> CompanionOperations.stageVerifiedGameData(helper,
                layout, source, third, null, () -> {
                    throw new IOException("EXTRACTION_CANCELLED");
                }), "EXTRACTION_CANCELLED");
        check(Files.exists(layout.gameDataStagingDir()),
                "cancelled staging is still present");
        CompanionOperations.discardStaging(helper, layout);
        CompanionOperations.discardStaging(helper, layout);
        check(!Files.exists(layout.gameDataStagingDir()) &&
                CompanionOperations.verifyGameData(helper, layout).ok(),
                "discard frees staging and keeps published data");
        System.out.println("NATIVE_PUBLICATION_PASS");
    }

    private static byte[] dbcFixture() {
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(25)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buffer.put((byte) 'W').put((byte) 'D').put((byte) 'B').put((byte) 'C');
        buffer.putInt(1).putInt(4).putInt(4).putInt(1);
        buffer.put(new byte[4]).put((byte) 0);
        return buffer.array();
    }

    private static byte[] db2Fixture(int build, int minIndex, int maxIndex) {
        int headerSize = build > 12880 ? 48 : 32;
        int indexSize = maxIndex == 0 ? 0 : (maxIndex - minIndex + 1) * 6;
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(
                        headerSize + indexSize + 4 + 1)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buffer.put((byte) 'W').put((byte) 'D').put((byte) 'B').put((byte) '2');
        buffer.putInt(1).putInt(4).putInt(4).putInt(1).putInt(0)
                .putInt(build).putInt(0);
        if (build > 12880) {
            buffer.putInt(minIndex).putInt(maxIndex).putInt(0).putInt(0);
            for (int i = 0; i < indexSize; i++) {
                buffer.put((byte) 0);
            }
        }
        buffer.put(new byte[4]).put((byte) 0);
        return buffer.array();
    }

    private static byte[] appendByte(byte[] data, byte value) {
        byte[] result = Arrays.copyOf(data, data.length + 1);
        result[data.length] = value;
        return result;
    }

    private static final class TestSource implements SafImport.TreeSource {
        final Map<String, List<SafImport.Doc>> children = new HashMap<>();
        final Map<String, byte[]> files = new HashMap<>();
        TestListener cancelOnReadListener;
        String cancelOnReadId;

        @Override
        public List<SafImport.Doc> children(String parentDocId)
                throws IOException {
            return children.get(parentDocId);
        }

        @Override
        public InputStream open(String docId) throws IOException {
            byte[] data = files.get(docId);
            if (data == null) {
                return null;
            }
            if (docId.equals(cancelOnReadId) && cancelOnReadListener != null) {
                final TestListener listener = cancelOnReadListener;
                return new InputStream() {
                    private int pos;
                    private boolean triggered;

                    @Override
                    public int read() {
                        return pos >= data.length ? -1 : data[pos++] & 0xff;
                    }

                    @Override
                    public int read(byte[] buffer, int off, int len) {
                        if (pos >= data.length) {
                            return -1;
                        }
                        if (!triggered) {
                            triggered = true;
                            listener.cancelled = true;
                        }
                        int count = Math.min(len,
                                Math.min(1024, data.length - pos));
                        System.arraycopy(data, pos, buffer, off, count);
                        pos += count;
                        return count;
                    }
                };
            }
            return new ByteArrayInputStream(data);
        }

        void addDir(String parentId, String id, String name) {
            childList(parentId).add(new SafImport.Doc(id, name,
                    SafImport.MIME_TYPE_DIRECTORY, -1));
            childList(id);
        }

        void addFile(String parentId, String id, String name, byte[] data) {
            addFile(parentId, id, name, data, -1L);
        }

        void addFile(String parentId, String id, String name, byte[] data,
                     long lastModified) {
            childList(parentId).add(new SafImport.Doc(id, name,
                    "application/octet-stream", data.length, lastModified));
            files.put(id, data);
        }

        private List<SafImport.Doc> childList(String parentId) {
            List<SafImport.Doc> list = children.get(parentId);
            if (list == null) {
                list = new ArrayList<>();
                children.put(parentId, list);
            }
            return list;
        }
    }

    private static final class TestListener implements SafImport.Listener {
        boolean cancelled;
        int heartbeats;
        int progressCalls;
        boolean cancelAfterFirst;

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public void heartbeat() {
            heartbeats++;
        }

        @Override
        public void progress(SafImport.Progress progress) {
            progressCalls++;
            if (cancelAfterFirst && progressCalls == 1) {
                cancelled = true;
            }
        }
    }

    private static TestSource importSource() {
        TestSource source = new TestSource();
        source.addDir("tree-root", "d-dbc", "dbc");
        source.addDir("tree-root", "d-maps", "maps");
        source.addFile("tree-root", "f-root", "root.txt",
                "abc".getBytes(StandardCharsets.UTF_8));
        source.addFile("d-dbc", "f-test", "Test.dbc",
                "1234".getBytes(StandardCharsets.UTF_8));
        source.addFile("d-dbc", "f-empty", "Empty.dbc", new byte[0]);
        source.addDir("d-dbc", "d-sub", "sub");
        source.addFile("d-sub", "f-nested", "Nested.dbc",
                "12345".getBytes(StandardCharsets.UTF_8));
        source.addFile("d-maps", "f-map", "0001_01_02.map",
                new byte[]{1, 2});
        return source;
    }

    private static void assertNoTemp(Path root) throws Exception {
        final boolean[] found = new boolean[]{false};
        Files.walk(root).forEach(path -> {
            String name = path.getFileName().toString();
            if (name.startsWith(".loa-import-") ||
                    name.startsWith(".loa-state-")) {
                found[0] = true;
            }
        });
        check(!found[0]);
    }

    private static String readText(Path path) throws Exception {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void testBackupCatalog(Path tmp) throws Exception {
        Path files = tmp.resolve("backup-catalog-files");
        CompanionLayout layout = new CompanionLayout(files);
        layout.ensureLayout();
        Path backups = layout.dbBackupsDir();
        Files.createDirectories(backups);
        Files.setPosixFilePermissions(backups,
                PosixFilePermissions.fromString("rwx------"));
        writeBackupFixture(backups, "backup-20261221-120000", true, true, true,
                "rw-------");
        writeBackupFixture(backups, "backup-20261221-130000", true, false,
                false, "rw-------");
        writeBackupFixture(backups, "backup-20261221-140000", true, true, true,
                "rw-r--r--");
        Path target = tmp.resolve("backup-link-target");
        Files.createDirectories(target);
        Files.createSymbolicLink(backups.resolve("backup-symlink"), target);

        List<BackupCatalog.Entry> entries = BackupCatalog.scan(layout);
        check(entries.size() == 3);
        check("backup-20261221-140000".equals(entries.get(0).name));
        check(!entries.get(0).usable);
        check("BACKUP_PERMISSIONS".equals(entries.get(0).reason));
        check("backup-20261221-130000".equals(entries.get(1).name));
        check(!entries.get(1).usable);
        check("BACKUP_INCOMPLETE".equals(entries.get(1).reason));
        check("backup-20261221-120000".equals(entries.get(2).name));
        check(entries.get(2).usable);
        check("".equals(entries.get(2).reason));
        BackupCatalog.Entry latest = BackupCatalog.latestUsable(entries);
        check(latest != null &&
                "backup-20261221-120000".equals(latest.name));
        String formatted = BackupCatalog.format(entries);
        check(formatted.startsWith("Backups, newest first:"));
        check(formatted.contains("- backup-20261221-140000 [unusable: " +
                "BACKUP_PERMISSIONS]"));
        check(formatted.contains("- backup-20261221-120000 (latest usable)"));
        check(formatted.indexOf("backup-20261221-140000") <
                formatted.indexOf("backup-20261221-130000"));
        check(formatted.indexOf("backup-20261221-130000") <
                formatted.indexOf("backup-20261221-120000"));

        Path tamper = backups.resolve("backup-20261221-150000");
        writeBackupFixture(backups, "backup-20261221-150000", true, true, true,
                "rw-------");
        Path manifest = tamper.resolve("manifest.txt");
        Files.write(manifest, (new String(Files.readAllBytes(manifest),
                StandardCharsets.UTF_8) + "\n").getBytes(
                StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(manifest,
                PosixFilePermissions.fromString("rw-------"));
        BackupCatalog.Entry tampered = BackupCatalog.inspect(layout,
                "backup-20261221-150000");
        check(!tampered.usable);
        check("BACKUP_TAMPERED".equals(tampered.reason));
        check("backup-20261221-120000".equals(
                BackupCatalog.latestUsable(BackupCatalog.scan(layout)).name));

        check(!BackupCatalog.inspect(layout, "../escape").usable);
        check("BACKUP_DIR".equals(
                BackupCatalog.inspect(layout, "../escape").reason));
        check(!BackupCatalog.inspect(layout, "backup-symlink").usable);

        List<BackupCatalog.Entry> many = new ArrayList<BackupCatalog.Entry>();
        for (int i = 0; i < 23; i++) {
            many.add(new BackupCatalog.Entry(
                    String.format("backup-20261221-%06d", i), true, ""));
        }
        String capped = BackupCatalog.format(many);
        check(capped.contains("... 3 older hidden"));
        check(capped.indexOf("backup-20261221-000022") >= 0);
        check(capped.indexOf("backup-20261221-000002") < 0);
        check("No backups found".equals(BackupCatalog.format(
                new ArrayList<BackupCatalog.Entry>())));
        check(BackupCatalog.latestUsable(
                new ArrayList<BackupCatalog.Entry>()) == null);

        List<BackupCatalog.Entry> unsorted =
                new ArrayList<BackupCatalog.Entry>();
        unsorted.add(new BackupCatalog.Entry("backup-20261221-100000", true, ""));
        unsorted.add(new BackupCatalog.Entry("backup-20261221-300000", true, ""));
        unsorted.add(new BackupCatalog.Entry("backup-20261221-200000", true, ""));
        String ordered = BackupCatalog.format(unsorted);
        check(ordered.indexOf("backup-20261221-300000") <
                ordered.indexOf("backup-20261221-200000"));
        check(ordered.indexOf("backup-20261221-200000") <
                ordered.indexOf("backup-20261221-100000"));
        check("backup-20261221-300000".equals(
                BackupCatalog.latestUsable(unsorted).name));

        List<BackupCatalog.Entry> badOnly =
                new ArrayList<BackupCatalog.Entry>();
        badOnly.add(new BackupCatalog.Entry("backup-20261221-100000", false,
                "BACKUP_INCOMPLETE"));
        check(BackupCatalog.latestUsable(badOnly) == null);
        check(BackupCatalog.format(badOnly).contains(
                "[unusable: BACKUP_INCOMPLETE]"));

        Path symlinkBackup = backups.resolve("backup-20261221-160000");
        writeBackupFixture(backups, "backup-20261221-160000", true, true, true,
                "rw-------");
        Path manifestTarget = tmp.resolve("outside-manifest.txt");
        Files.write(manifestTarget, Files.readAllBytes(
                symlinkBackup.resolve("manifest.txt")));
        Files.delete(symlinkBackup.resolve("manifest.txt"));
        Files.createSymbolicLink(symlinkBackup.resolve("manifest.txt"),
                manifestTarget);
        BackupCatalog.Entry linkedManifest = BackupCatalog.inspect(layout,
                "backup-20261221-160000");
        check(!linkedManifest.usable);
        check("BACKUP_TAMPERED".equals(linkedManifest.reason));

        Path oversized = backups.resolve("backup-20261221-170000");
        writeBackupFixture(backups, "backup-20261221-170000", true, true, true,
                "rw-------");
        byte[] large = new byte[8 * 1024 * 1024 + 1];
        Arrays.fill(large, (byte) 'x');
        Files.write(oversized.resolve("manifest.txt"), large);
        Files.setPosixFilePermissions(oversized.resolve("manifest.txt"),
                PosixFilePermissions.fromString("rw-------"));
        BackupCatalog.Entry tooLarge = BackupCatalog.inspect(layout,
                "backup-20261221-170000");
        check(!tooLarge.usable);
        check("BACKUP_TAMPERED".equals(tooLarge.reason));
        assertions++;
    }

    private static void writeBackupFixture(Path backups, String name,
                                           boolean complete, boolean writeManifest,
                                           boolean writeCompletion,
                                           String manifestMode)
            throws Exception {
        Path dir = backups.resolve(name);
        Files.createDirectories(dir.resolve("db"));
        Files.createDirectories(dir.resolve("config"));
        Files.setPosixFilePermissions(dir,
                PosixFilePermissions.fromString("rwx------"));
        Files.setPosixFilePermissions(dir.resolve("db"),
                PosixFilePermissions.fromString("rwx------"));
        Files.setPosixFilePermissions(dir.resolve("config"),
                PosixFilePermissions.fromString("rwx------"));
        TreeMap<String, byte[]> files = new TreeMap<String, byte[]>();
        files.put("config/mariadb.cnf",
                "[mysqld]\n".getBytes(StandardCharsets.UTF_8));
        files.put("config/authserver.conf",
                "LogLevel=3\n".getBytes(StandardCharsets.UTF_8));
        files.put("config/worldserver.conf",
                "LogLevel=3\n".getBytes(StandardCharsets.UTF_8));
        files.put("config/playerbots.conf",
                "AiPlayerbot.Enabled=1\n".getBytes(StandardCharsets.UTF_8));
        files.put("config/db-credentials",
                "format=loa-db-credentials/v1\n".getBytes(StandardCharsets.UTF_8));
        files.put("db/.loa-init-complete",
                "format=loa-db-init/v1\nengine_version=11.8.10-MariaDB\n"
                        .getBytes(StandardCharsets.UTF_8));
        files.put("db/mariadb_upgrade_info",
                "11.8.10-MariaDB\n".getBytes(StandardCharsets.UTF_8));
        if (complete) {
            files.put("db/ibdata1",
                    "synthetic".getBytes(StandardCharsets.UTF_8));
        }
        StringBuilder manifest = new StringBuilder(
                "format=loa-backup-manifest/v1\n");
        TreeMap<String, Boolean> entries = new TreeMap<String, Boolean>();
        entries.put("config", Boolean.TRUE);
        entries.put("db", Boolean.TRUE);
        for (String rel : files.keySet()) {
            entries.put(rel, Boolean.FALSE);
        }
        for (java.util.Map.Entry<String, Boolean> entry : entries.entrySet()) {
            if (entry.getValue()) {
                manifest.append("d\t-\t0700\t0\t").append(entry.getKey())
                        .append("\n");
            } else {
                byte[] data = files.get(entry.getKey());
                manifest.append("f\t").append(sha256Bytes(data))
                        .append("\t0600\t").append(data.length).append("\t")
                        .append(entry.getKey()).append("\n");
            }
        }
        for (java.util.Map.Entry<String, byte[]> entry : files.entrySet()) {
            Path path = dir.resolve(entry.getKey());
            Files.write(path, entry.getValue());
            Files.setPosixFilePermissions(path,
                    PosixFilePermissions.fromString("rw-------"));
        }
        byte[] manifestBytes = manifest.toString().getBytes(
                StandardCharsets.UTF_8);
        if (writeManifest) {
            Path manifestPath = dir.resolve("manifest.txt");
            Files.write(manifestPath, manifestBytes);
            Files.setPosixFilePermissions(manifestPath,
                    PosixFilePermissions.fromString(manifestMode));
        }
        if (writeCompletion) {
            String sha = writeManifest ? sha256Bytes(manifestBytes) :
                    sha256Bytes("unwritten".getBytes(StandardCharsets.UTF_8));
            Path completion = dir.resolve(".loa-backup-complete");
            Files.write(completion, ("format=loa-db-backup/v1\n" +
                    "engine_version=11.8.10-MariaDB\n" +
                    "manifest_sha256=" + sha + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            Files.setPosixFilePermissions(completion,
                    PosixFilePermissions.fromString("rw-------"));
        }
    }

    private static void testBackupExporter(Path tmp) throws Exception {
        Path files = tmp.resolve("backup-export-files");
        CompanionLayout layout = new CompanionLayout(files);
        layout.ensureLayout();
        Path backups = layout.dbBackupsDir();
        Files.createDirectories(backups);
        Files.setPosixFilePermissions(backups,
                PosixFilePermissions.fromString("rwx------"));
        final String name = "backup-20261221-120000";
        writeBackupFixture(backups, name, true, true, true, "rw-------");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        BackupExporter.export(layout, name, out);
        Map<String, byte[]> entries = new TreeMap<String, byte[]>();
        ZipInputStream zip = new ZipInputStream(
                new ByteArrayInputStream(out.toByteArray()));
        try {
            for (;;) {
                ZipEntry entry = zip.getNextEntry();
                if (entry == null) {
                    break;
                }
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                int n;
                while ((n = zip.read(buffer)) >= 0) {
                    data.write(buffer, 0, n);
                }
                entries.put(entry.getName(), data.toByteArray());
                zip.closeEntry();
            }
        } finally {
            zip.close();
        }
        check(entries.containsKey("manifest.txt"));
        check(entries.containsKey(".loa-backup-complete"));
        check(entries.containsKey("db/"));
        check(entries.containsKey("config/"));
        check(entries.containsKey("config/authserver.conf"));
        check(entries.containsKey("db/ibdata1"));
        check("synthetic".equals(new String(entries.get("db/ibdata1"),
                StandardCharsets.UTF_8)));
        check(entries.size() == 12);

        final Path tamper = backups.resolve("backup-20261221-130000");
        writeBackupFixture(backups, "backup-20261221-130000", true, true,
                true, "rw-------");
        Files.write(tamper.resolve("db/ibdata1"),
                "synthetic!".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(tamper.resolve("db/ibdata1"),
                PosixFilePermissions.fromString("rw-------"));
        expectFail(() -> BackupExporter.export(layout,
                "backup-20261221-130000", new ByteArrayOutputStream()),
                "BACKUP_TAMPERED");

        final Path extra = backups.resolve("backup-20261221-140000");
        writeBackupFixture(backups, "backup-20261221-140000", true, true,
                true, "rw-------");
        Files.write(extra.resolve("db/unlisted"),
                "x".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(extra.resolve("db/unlisted"),
                PosixFilePermissions.fromString("rw-------"));
        expectFail(() -> BackupExporter.export(layout,
                "backup-20261221-140000", new ByteArrayOutputStream()),
                "BACKUP_TAMPERED");

        final Path perms = backups.resolve("backup-20261221-150000");
        writeBackupFixture(backups, "backup-20261221-150000", true, true,
                true, "rw-------");
        Files.setPosixFilePermissions(perms.resolve("db/ibdata1"),
                PosixFilePermissions.fromString("rw-r--r--"));
        expectFail(() -> BackupExporter.export(layout,
                "backup-20261221-150000", new ByteArrayOutputStream()),
                "BACKUP_PERMISSIONS");

        writeBackupFixture(backups, "backup-20261221-160000", true, true,
                false, "rw-------");
        expectFail(() -> BackupExporter.export(layout,
                "backup-20261221-160000", new ByteArrayOutputStream()),
                "BACKUP_INCOMPLETE");
        expectFail(() -> BackupExporter.export(layout, "missing",
                new ByteArrayOutputStream()), "BACKUP_DIR");
        expectFail(() -> BackupExporter.export(layout, name, null),
                "EXPORT_OUTPUT_NULL");
    }

    private static java.util.LinkedHashMap<String, byte[]> readZip(byte[] zip)
            throws Exception {
        java.util.LinkedHashMap<String, byte[]> out =
                new java.util.LinkedHashMap<>();
        ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip));
        for (ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
            out.put(entry.getName(), in.readAllBytes());
        }
        return out;
    }

    private static byte[] writeZip(Map<String, byte[]> entries)
            throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip =
                     new java.util.zip.ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    /** The manifest and its marker as another device would have made them. */
    private static void reseal(Map<String, byte[]> zip, String engine)
            throws Exception {
        StringBuilder manifest = new StringBuilder(
                "format=loa-backup-manifest/v1\n");
        for (Map.Entry<String, byte[]> entry :
                new TreeMap<>(zip).entrySet()) {
            String name = entry.getKey();
            if (name.endsWith("/")) {
                manifest.append("d\t-\t0700\t0\t").append(name, 0,
                        name.length() - 1).append('\n');
            } else if (name.contains("/")) {
                manifest.append("f\t").append(sha256Bytes(entry.getValue()))
                        .append("\t0600\t").append(entry.getValue().length)
                        .append('\t').append(name).append('\n');
            }
        }
        byte[] text = manifest.toString().getBytes(StandardCharsets.UTF_8);
        zip.put("manifest.txt", text);
        zip.put(".loa-backup-complete", ("format=loa-db-backup/v1\n" +
                "engine_version=" + engine + "\nmanifest_sha256=" +
                sha256Bytes(text) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private interface ZipChange {
        void apply(java.util.LinkedHashMap<String, byte[]> zip)
                throws Exception;
    }

    private static void testAppEnd(Path tmp) throws Exception {
        CompanionLayout layout = new CompanionLayout(tmp.resolve("app-end"));
        check(AppEnd.unfinished(layout) == 0L);
        AppEnd.serverStarts(layout, 5000L);
        check(AppEnd.unfinished(layout) == 5000L);
        AppEnd.serverStarts(layout, 7000L);
        check(AppEnd.unfinished(layout) == 7000L);
        AppEnd.serverEnded(layout);
        AppEnd.serverEnded(layout);
        check(AppEnd.unfinished(layout) == 0L);
        Path mark = layout.stateDir().resolve("server-session.txt");
        for (String text : new String[]{"", "started=5\n",
                "format=loa-server-session/v1\nstarted=x\n",
                "format=loa-server-session/v2\nstarted=5\n",
                "format=loa-server-session/v1\nstarted=-5\n"}) {
            Files.writeString(mark, text);
            check(AppEnd.unfinished(layout) == 0L, text);
        }
        Files.delete(mark);
        Path other = tmp.resolve("app-end-other");
        Files.writeString(other,
                "format=loa-server-session/v1\nstarted=5\n");
        Files.createSymbolicLink(mark, other);
        check(AppEnd.unfinished(layout) == 0L);
        expectFail(() -> AppEnd.serverStarts(layout, 1L), "SYMLINK");

        // Android's numbers, checked against ApplicationExitInfo.
        String[][] codes = {{"0", "APP_ENDED_OTHER"},
                {"2", "APP_ENDED_BY_SIGNAL"}, {"3", "APP_ENDED_LOW_MEMORY"},
                {"4", "APP_ENDED_CRASH"}, {"5", "APP_ENDED_CRASH"},
                {"6", "APP_ENDED_CRASH"}, {"9", "APP_ENDED_RESOURCES"},
                {"10", "APP_ENDED_BY_USER"}, {"11", "APP_ENDED_BY_USER"},
                {"13", "APP_ENDED_OTHER"}, {"16", "APP_ENDED_UPDATE"},
                {"99", "APP_ENDED_OTHER"}, {"-7", "APP_ENDED_OTHER"}};
        for (String[] item : codes) {
            AppEnd end = new AppEnd(1L, Integer.parseInt(item[0]), 0, 100, 0L,
                    null);
            check(end.code().equals(item[1]), item[0] + " " + end.code());
            check(!FailureHints.hint(end.code()).isEmpty() &&
                    AppEnd.isLoss(end.code()));
        }
        for (String code : new String[]{"SERVER_ENDED_UNSEEN",
                "RUNTIME_KILLED"}) {
            check(!FailureHints.hint(code).isEmpty(), code);
        }
        check(!AppEnd.isLoss("RUNTIME_KILLED") && !AppEnd.isLoss(""));

        AppEnd before = new AppEnd(1000L, 10, 0, 100, 0L, "stop");
        AppEnd killed = new AppEnd(1766597700000L, 3, 9, 125, 215040L,
                "killed /data/user/0/secret/path \"mem\"\nnow");
        AppEnd later = new AppEnd(1766597800000L, 16, 0, 400, 1L, "x");
        check(killed.line().equals("2025-12-24T17:35:00Z low_memory status=9 " +
                "importance=125 rss_mb=210 (killed mem now)"), killed.line());
        java.util.List<AppEnd> ends = Arrays.asList(later, killed, before);
        String steps = "creature_templates@12 creature_text_locales@64";
        FailureRecord nothing = AppEnd.recorded("", "", 1L);
        check(!nothing.hasFailure() &&
                !AppEnd.recorded("not a code", "stage=x", 1L).hasFailure());
        FailureRecord loss = AppEnd.loss(2000L, ends, steps,
                FailureRecord.create("WORLD_EXITED", "", 1500L), nothing,
                3000L);
        check(loss.isOpen() && loss.diagnosticValue().equals(
                "APP_ENDED_LOW_MEMORY[stage=app_low_memory_loading_" +
                        "creature_text_locales numeric=9]") &&
                loss.recordedAtMillis() == killed.atMillis,
                loss.diagnosticValue());
        // A cause the app still saw itself stays first.
        check(AppEnd.loss(2000L, ends, "", FailureRecord.create(
                "RUNTIME_KILLED", "", 2500L), nothing, 3000L)
                .diagnosticValue().equals(
                "RUNTIME_KILLED; retry APP_ENDED_LOW_MEMORY" +
                        "[stage=app_low_memory numeric=9]"));
        FailureRecord unseen = AppEnd.loss(2000L, Arrays.asList(before), "x y",
                null, nothing, 3000L);
        check(unseen.isOpen() && unseen.recordedAtMillis() == 3000L &&
                unseen.diagnosticValue().equals("SERVER_ENDED_UNSEEN[stage=" +
                        "app_end_not_recorded]"), unseen.diagnosticValue());
        // Too long for the format of a stage: shortened, not dropped.
        check(AppEnd.loss(2000L, Arrays.asList(new AppEnd(2500L, 9, -1, 0, 0L,
                "")), "a".repeat(40) + "@5", null, nothing, 1L).detail()
                .length() == 78);
        // The server failed by itself: that is the cause, not the app's end.
        FailureRecord own = AppEnd.recorded("WORLD_EXITED",
                "stage=world_signal_db_table_or_column_missing numeric=6",
                2400L);
        String cause = "WORLD_EXITED[stage=world_signal_db_table_or_" +
                "column_missing numeric=6]";
        check(own.diagnosticValue().equals(cause), own.diagnosticValue());
        FailureRecord failed = AppEnd.loss(2000L, ends, steps, null, own,
                3000L);
        check(failed.isOpen() && failed.diagnosticValue().equals(cause) &&
                failed.recordedAtMillis() == 2400L, failed.diagnosticValue());
        check(AppEnd.loss(2000L, ends, steps, FailureRecord.create(
                "START_TIMEOUT", "", 2500L), own, 3000L).diagnosticValue()
                .equals("START_TIMEOUT"));
        check(AppEnd.report(FailureRecord.empty(), own,
                java.util.Collections.<AppEnd>emptyList(), "", "").equals(
                "server_recorded_failure=" + cause + "\n"));
        String report = AppEnd.report(loss, nothing, ends, steps,
                "db=300 free=90");
        check(report.contains("last_service_failure=APP_ENDED_LOW_MEMORY[") &&
                report.contains("loading_steps_at_second=" + steps + "\n") &&
                report.contains("last_memory_mb=db=300 free=90\n") &&
                report.split("app_process_end=", -1).length == 4, report);
        check(AppEnd.report(FailureRecord.empty(), nothing,
                java.util.Collections.<AppEnd>emptyList(), "", "").isEmpty());
    }

    /**
     * Android refuses Files.getFileStore for every path, with the exception
     * a security manager can raise here for this one call.
     */
    @SuppressWarnings({"deprecation", "removal"})
    private static void withoutFileStores(Path any, Action action)
            throws Exception {
        System.setSecurityManager(new SecurityManager() {
            @Override
            public void checkPermission(java.security.Permission permission) {
                if ("getFileStoreAttributes".equals(permission.getName())) {
                    throw new SecurityException("getFileStore");
                }
            }
        });
        try {
            boolean refused = false;
            try {
                Files.getFileStore(any);
            } catch (SecurityException exc) {
                refused = true;
            }
            check(refused, "this stands for Android");
            action.run();
        } finally {
            System.setSecurityManager(null);
        }
    }

    /** A storage that answers what the test says. */
    private static java.io.File disk(long total, long... free) {
        return new java.io.File("/") {
            private int asked;

            @Override
            public long getUsableSpace() {
                return free[Math.min(asked++, free.length - 1)];
            }

            @Override
            public long getTotalSpace() {
                return total;
            }
        };
    }

    private static void testBackupTransfer(Path tmp) throws Exception {
        CompanionLayout old = new CompanionLayout(tmp.resolve("moved-old"));
        old.ensureLayout();
        writeBackupFixture(old.dbBackupsDir(), "backup-1", true, true, true,
                "rw-------");
        ByteArrayOutputStream exported = new ByteArrayOutputStream();
        BackupExporter.export(old, "backup-1", exported);
        final byte[] good = exported.toByteArray();
        CompanionLayout layout = new CompanionLayout(tmp.resolve("moved-new"));
        layout.ensureLayout();
        Path dir = BackupTransfer.dir(layout);
        Path live = layout.dbDataDir().resolve("live");
        Files.writeString(live, "this device");
        long[] read = new long[1];
        DatabasePackage.Listener listener = bytes -> read[0] = bytes;

        check(BackupTransfer.state(null).stage == BackupTransfer.Stage.NONE &&
                BackupTransfer.state(layout).stage ==
                        BackupTransfer.Stage.NONE);
        BackupTransfer.discard(layout);
        BackupTransfer.unpack(layout, new ByteArrayInputStream(good), listener);
        check(read[0] > 0 && BackupTransfer.state(layout).stage ==
                BackupTransfer.Stage.UNPACKED);
        check("synthetic".equals(Files.readString(dir.resolve("db/ibdata1"))));
        expectPerms(dir, "rwx------");
        expectPerms(dir.resolve("db"), "rwx------");
        expectPerms(dir.resolve("db/ibdata1"), "rw-------");
        try (java.util.stream.Stream<Path> all = Files.walk(dir)) {
            check(all.noneMatch(path -> path.toString().contains("config") ||
                    path.toString().contains("credentials")),
                    "the other device's configuration was written");
        }
        check(CompanionOperations.listBackups(layout).isEmpty(),
                "an ordinary restore could use it");

        withoutFileStores(tmp, () -> BackupTransfer.unpack(layout,
                new ByteArrayInputStream(good), listener));
        check(BackupTransfer.state(layout).stage ==
                BackupTransfer.Stage.UNPACKED && "synthetic".equals(
                        Files.readString(dir.resolve("db/ibdata1"))),
                "unpacked on Android");
        // Full, too little, enough for the first look only, and no answer:
        // each stops, and nothing of it stays.
        long reserve = BackupTransfer.RESERVE_BYTES;
        String low = "TRANSFER_STORAGE_LOW";
        String unknown = "TRANSFER_STORAGE_UNKNOWN";
        Object[][] disks = {{disk(1L << 40, 0L), low},
                {disk(1L << 40, reserve - 1L), low},
                {disk(1L << 40, reserve), low},
                {disk(1L << 40, reserve, 0L), low},
                {disk(0L, 0L), unknown}, {disk(1L << 40, -1L), unknown},
                {disk(0L, 1L << 40, 0L), unknown},
                {tmp.resolve("no-such-disk").toFile(), unknown}};
        for (Object[] item : disks) {
            read[0] = 0L;
            expectFail(() -> BackupTransfer.unpack(layout,
                    new ByteArrayInputStream(good), listener,
                    (java.io.File) item[0]), (String) item[1]);
            check(BackupTransfer.state(layout).stage ==
                    BackupTransfer.Stage.NONE && !Files.exists(dir) &&
                    "this device".equals(Files.readString(live)),
                    "nothing is left");
        }
        check(FailureHints.hint(unknown).contains("nothing was unpacked") &&
                !FailureHints.hint(unknown).equals(FailureHints.hint(low)));
        long needed = 0L;
        for (Map.Entry<String, byte[]> entry : readZip(good).entrySet()) {
            needed += entry.getKey().startsWith("db/") ?
                    entry.getValue().length : 0L;
        }
        final long exactly = reserve + needed;
        expectFail(() -> BackupTransfer.unpack(layout,
                new ByteArrayInputStream(good), listener,
                disk(1L << 40, exactly - 1L)), low);
        BackupTransfer.unpack(layout, new ByteArrayInputStream(good), listener,
                disk(1L << 40, exactly));
        check(BackupTransfer.state(layout).stage ==
                BackupTransfer.Stage.UNPACKED, "room for exactly this");

        // Any order, no directory entries and an extra depth are fine.
        java.util.LinkedHashMap<String, byte[]> plain = readZip(good);
        plain.put("db/world/", new byte[0]);
        plain.put("db/world/x.ibd", new byte[70000]);
        reseal(plain, "11.8.10-MariaDB");
        java.util.LinkedHashMap<String, byte[]> last =
                new java.util.LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : plain.entrySet()) {
            if (entry.getKey().contains("/") && !entry.getKey().endsWith("/")) {
                last.put(entry.getKey(), entry.getValue());
            }
        }
        last.put("manifest.txt", plain.get("manifest.txt"));
        last.put(".loa-backup-complete", plain.get(".loa-backup-complete"));
        BackupTransfer.unpack(layout, new ByteArrayInputStream(writeZip(last)),
                listener);
        check(Files.size(dir.resolve("db/world/x.ibd")) == 70000L &&
                BackupTransfer.state(layout).stage ==
                        BackupTransfer.Stage.UNPACKED);

        Map<String, ZipChange> damaged = new TreeMap<>();
        damaged.put("a byte changed", zip -> zip.put("db/ibdata1",
                "syntheticX".substring(1).getBytes(StandardCharsets.UTF_8)));
        damaged.put("longer", zip -> zip.put("db/ibdata1", new byte[5000]));
        damaged.put("a file missing", zip -> zip.remove("db/ibdata1"));
        damaged.put("a setting missing", zip ->
                zip.remove("config/db-credentials"));
        damaged.put("a file more", zip -> zip.put("db/more", new byte[1]));
        damaged.put("no marker", zip -> zip.remove(".loa-backup-complete"));
        damaged.put("no manifest", zip -> zip.remove("manifest.txt"));
        damaged.put("another manifest", zip -> zip.put("manifest.txt",
                (new String(zip.get("manifest.txt"), StandardCharsets.UTF_8) +
                        "\n").getBytes(StandardCharsets.UTF_8)));
        damaged.put("file and directory", zip -> {
            zip.remove("db/ibdata1");
            zip.put("db/ibdata1/", new byte[0]);
        });
        damaged.put("incomplete backup", zip -> {
            zip.remove("db/mariadb_upgrade_info");
            reseal(zip, "11.8.10-MariaDB");
        });
        for (Map.Entry<String, ZipChange> entry : damaged.entrySet()) {
            refuseTransfer(layout, good, entry.getValue(), "TRANSFER_DAMAGED",
                    entry.getKey());
        }
        for (String name : new String[]{"world.sql", "db/../../escape",
                "/db/x", "db\\x", "../db/x", "db//x", "other/x",
                "db/" + "d/".repeat(20) + "x"}) {
            refuseTransfer(layout, good, zip -> {
                zip.put(name, new byte[1]);
                zip.remove("manifest.txt");
            }, "TRANSFER_NOT_A_BACKUP", name);
        }
        check(!Files.exists(layout.root().resolve("escape")) &&
                !Files.exists(layout.dbDir().resolve("escape")));
        refuseTransfer(layout, good, zip -> reseal(zip, "12.0.1-MariaDB"),
                "TRANSFER_ENGINE_VERSION", "engine");
        refuseTransfer(layout, good, java.util.HashMap::clear,
                "TRANSFER_NOT_A_BACKUP", "empty");
        expectFail(() -> BackupTransfer.unpack(layout,
                new ByteArrayInputStream(Arrays.copyOf(good, good.length / 2)),
                listener), "TRANSFER_DAMAGED");
        // The manifest asks for more than the phone can have.
        refuseTransfer(layout, good, zip -> {
            byte[] text = new String(zip.get("manifest.txt"),
                    StandardCharsets.UTF_8).replace("\t9\tdb/ibdata1",
                    "\t" + (Long.MAX_VALUE / 2) + "\tdb/ibdata1")
                    .getBytes(StandardCharsets.UTF_8);
            java.util.LinkedHashMap<String, byte[]> rest =
                    new java.util.LinkedHashMap<>(zip);
            zip.clear();
            zip.put("manifest.txt", text);
            rest.remove("manifest.txt");
            zip.putAll(rest);
        }, "TRANSFER_STORAGE_LOW", "size");
        // An entry that is larger than the manifest says stops at once, not
        // when the storage is full.
        java.util.LinkedHashMap<String, byte[]> large = readZip(good);
        byte[] noise = new byte[8 * 1024 * 1024];
        new java.util.Random(1).nextBytes(noise);
        byte[] text = large.remove("manifest.txt");
        java.util.LinkedHashMap<String, byte[]> first =
                new java.util.LinkedHashMap<>();
        first.put("manifest.txt", text);
        first.putAll(large);
        first.put("db/ibdata1", noise);
        byte[] bomb = writeZip(first);
        read[0] = 0L;
        expectFail(() -> BackupTransfer.unpack(layout,
                new ByteArrayInputStream(bomb), listener), "TRANSFER_DAMAGED");
        check(read[0] < 1024 * 1024, "read " + read[0]);
        expectFail(() -> BackupTransfer.unpack(layout,
                new ByteArrayInputStream(good), bytes -> {
                    throw new IOException("IMPORT_CANCELLED");
                }), "IMPORT_CANCELLED");
        check(!Files.exists(dir), "Cancel left files");

        // A link in place of the directory is removed, not followed.
        Path outside = Files.createDirectories(tmp.resolve("moved-outside"));
        Files.writeString(outside.resolve("source"), "keep");
        Files.createSymbolicLink(dir, outside);
        check(BackupTransfer.state(layout).stage == BackupTransfer.Stage.NONE);
        BackupTransfer.unpack(layout, new ByteArrayInputStream(good), listener);
        check(Files.exists(outside.resolve("source")) &&
                !Files.exists(outside.resolve("db")) &&
                !Files.isSymbolicLink(dir));
        check("this device".equals(Files.readString(live)));

        // Prepared and exchanged by stand-ins for the helpers.
        Path libs = Files.createDirectories(tmp.resolve("moved-libs"));
        Path calls = tmp.resolve("moved-calls");
        String log = "#!/bin/sh\necho \"$(basename $0) $*\" >> '" + calls +
                "'\n";
        String ready = "printf 'format=loa-transfer-ready/v1\\naccounts=2\\n" +
                "characters=1\\nbot_accounts=0\\nworld_port=9\\n' > '" +
                dir.resolve("ready") + "'\necho 'COMPANION_DB_TRANSFER_OK x'\n";
        Path database = libs.resolve("libcompanion_db.so");
        Path backup = libs.resolve("libcompanion_backup.so");
        for (String name : new String[]{"libmariadbd.so",
                "libmariadb_cli.so", "libcompanion_db.so",
                "libcompanion_backup.so"}) {
            Files.writeString(libs.resolve(name), log + "exit 1\n");
            libs.resolve(name).toFile().setExecutable(true);
        }
        Runnable nothing = () -> { };
        expectFail(() -> BackupTransfer.install(layout, libs, 9, "backup-2",
                nothing), "TRANSFER_MISSING");
        check(!Files.exists(calls), "replaced without a prepared database");
        Files.writeString(database, log +
                "echo 'X code=DB_ALREADY_RUNNING' >&2\nexit 1\n");
        expectFail(() -> BackupTransfer.prepare(layout, libs, 9),
                "DB_ALREADY_RUNNING");
        check(BackupTransfer.state(layout).stage ==
                BackupTransfer.Stage.UNPACKED, "worth another try");
        Files.writeString(database, log + ready);
        BackupTransfer.State state = BackupTransfer.prepare(layout, libs, 9);
        check(state.stage == BackupTransfer.Stage.READY && state.summary()
                .equals("2 accounts, 1 character and 0 bot accounts"),
                state.summary());
        String line = Files.readString(calls);
        check(line.contains("adopt-transfer") && line.contains(
                "--incoming-dir " + dir + " --world-port 9") &&
                line.contains("--runtime-dir " + layout.runtimeDir()), line);

        // Without a backup of this device nothing is replaced.
        Files.deleteIfExists(calls);
        Files.writeString(backup, log + "echo 'code=INSUFFICIENT_SPACE' >&2\n" +
                "exit 1\n");
        expectFail(() -> BackupTransfer.install(layout, libs, 9, "backup-2",
                nothing), "INSUFFICIENT_SPACE");
        check(!Files.readString(calls).contains("install-transfer"));
        // Settings changed in between: prepared once more, then exchanged.
        Path again = tmp.resolve("moved-again");
        Files.deleteIfExists(calls);
        Files.writeString(backup, log + "case $1 in backup) echo " +
                "COMPANION_BACKUP_OK;; install-transfer) if [ -e '" + again +
                "' ]; then echo COMPANION_TRANSFER_OK; else touch '" + again +
                "'; echo 'code=TRANSFER_STALE' >&2; exit 1; fi;; esac\n");
        int[] exchanging = new int[1];
        check("backup-2".equals(BackupTransfer.install(layout, libs, 9,
                "backup-2", () -> exchanging[0]++)) && exchanging[0] == 1);
        StringBuilder order = new StringBuilder();
        for (String call : Files.readAllLines(calls)) {
            order.append(call.split(" ")[1]).append(' ');
        }
        check("backup install-transfer adopt-transfer install-transfer "
                .contentEquals(order), order.toString());
        // Files that can never be used do not stay.
        Files.writeString(database, "#!/bin/sh\n" +
                "echo 'X code=TRANSFER_NEWER_VERSION' >&2\nexit 1\n");
        expectFail(() -> BackupTransfer.prepare(layout, libs, 9),
                "TRANSFER_NEWER_VERSION");
        check(!Files.exists(dir));

        // An interrupted exchange is ended by the helper, once.
        Files.deleteIfExists(calls);
        check(!CompanionOperations.recoverRestore(backup, layout) &&
                !Files.exists(calls));
        Files.writeString(layout.runDir().resolve(".restore-journal"), "x");
        Files.writeString(backup, log +
                "echo 'COMPANION_RESTORE_RECOVERED state=rolled_back'\n");
        check(CompanionOperations.recoverRestore(backup, layout) &&
                Files.readString(calls).contains(" recover --config-dir"));
        Files.writeString(backup, "#!/bin/sh\necho 'code=RUNTIME_ACTIVE' >&2\n" +
                "exit 1\n");
        expectFail(() -> CompanionOperations.recoverRestore(backup, layout),
                "RUNTIME_ACTIVE");
        for (String code : new String[]{"NOT_A_BACKUP", "DAMAGED",
                "STORAGE_LOW", "ENGINE_VERSION", "NEWER_VERSION",
                "WORLD_UNFINISHED", "OPEN_FAILED", "UNSAFE_FILE",
                "CONTENT_UNEXPECTED", "DATABASE_UNUSABLE", "FAILED"}) {
            check(!FailureHints.hint("TRANSFER_" + code).isEmpty(), code);
        }
    }

    private static void refuseTransfer(CompanionLayout layout, byte[] good,
                                       ZipChange change, String code,
                                       String what) throws Exception {
        java.util.LinkedHashMap<String, byte[]> zip = readZip(good);
        change.apply(zip);
        try {
            BackupTransfer.unpack(layout, new ByteArrayInputStream(
                    writeZip(zip)), bytes -> { });
        } catch (IOException exc) {
            check(code.equals(exc.getMessage()), what + ": " + exc);
            check(!Files.exists(BackupTransfer.dir(layout)),
                    what + " left files");
            return;
        }
        throw new AssertionError(what + " was accepted");
    }

    private static void testTransferSession(Path tmp) throws Exception {
        ImportSession session = new ImportSession();
        check(session.beginTransfer(1000L) && !session.begin(1L) &&
                session.transfer() && !session.databaseRunning() &&
                !session.continueWithDatabase(2L));
        ImportFeedback view = session.view(3000L);
        check(view.step.startsWith("Step 1 of 2: Unpacking") &&
                view.action == ImportFeedback.Action.CANCEL &&
                view.next.contains("not changed"), view.step);
        session.copy(ImportFeedback.Copy.unpacking(50L, 200L, 1L));
        check(session.view(3000L).percent == 25);
        session.cancel();
        check("Stopping".equals(session.view(3000L).heading) &&
                session.view(3000L).action == ImportFeedback.Action.NONE);
        for (ImportFeedback.Copy copy : new ImportFeedback.Copy[]{
                ImportFeedback.Copy.preparingTransfer(),
                ImportFeedback.Copy.savingDevice(),
                ImportFeedback.Copy.exchangingDevice()}) {
            session.copy(copy);
            view = session.view(3000L);
            check(view.action == ImportFeedback.Action.NONE &&
                    view.percent == ImportFeedback.BAR_BUSY &&
                    !"Stopping".equals(view.heading), view.step);
        }
        check(view.step.startsWith("Step 2 of 2: Replacing") &&
                !view.next.contains("not changed"), view.next);

        BackupTransfer.State ready = new BackupTransfer.State(
                BackupTransfer.Stage.READY, 1L, 2L, 3L);
        BackupTransfer.State open = new BackupTransfer.State(
                BackupTransfer.Stage.UNPACKED, 0L, 0L, 0L);
        ImportFeedback waiting = ImportFeedback.transferWaiting(ready);
        check(waiting.action == ImportFeedback.Action.TRANSFER_INSTALL &&
                waiting.detail.contains("1 account, 2 characters") &&
                waiting.next.startsWith("Nothing has been replaced"));
        session.end(waiting);
        CompanionLayout layout = new CompanionLayout(tmp.resolve("moved-s"));
        layout.ensureLayout();
        session.clearGameDataOutcome();
        check(session.settle(SetupState.evaluate(layout)) &&
                session.view(1L) == waiting && !waiting.asksForDatabase() &&
                session.databaseFailure() == null);
        session.forgetTransfer();
        check(session.view(1L) == null && session.outcomeSeen());
        check(ImportFeedback.transferStopped(true, "", BackupTransfer.State
                .NONE).action == ImportFeedback.Action.TRANSFER_CHOOSE);
        check(ImportFeedback.transferStopped(false, "why", open).action ==
                ImportFeedback.Action.TRANSFER_PREPARE);
        check(ImportFeedback.transferStopped(false, "why", ready).action ==
                ImportFeedback.Action.TRANSFER_INSTALL);
        ImportFeedback done = ImportFeedback.transferDone("backup-7", true);
        check(done.tone == ImportFeedback.Tone.DONE && done.detail.contains(
                "backup-7") && done.next.contains("start the server"));

        // The next app process finds what lies ready, once.
        ImportSession opened = new ImportSession();
        opened.reopenTransfer(BackupTransfer.State.NONE);
        check(opened.view(1L) == null && !opened.transfer());
        opened.reopenTransfer(open);
        check(opened.transfer() && opened.view(1L).action ==
                ImportFeedback.Action.TRANSFER_PREPARE);
        opened.reopenTransfer(ready);
        check(opened.view(1L).action == ImportFeedback.Action.TRANSFER_PREPARE);
        opened.refuse("busy");
        check(!opened.transfer(), "a refused import has its own card");
        check(opened.begin(5L) && !opened.transfer());
        opened.end(null);
        opened.reopenTransfer(ready);
        check(opened.view(1L) == null, "used sessions keep their own result");
    }

    private static void testBackupGuard() throws Exception {
        check("".equals(BackupGuard.stoppedFailure(
                new HelperRunner.Result(0, false, "{}", ""), "stopped")));
        for (String state : new String[]{"running", "starting", "stopping",
                "degraded"}) {
            check("RUNTIME_NOT_STOPPED".equals(BackupGuard.stoppedFailure(
                    new HelperRunner.Result(0, false, "{}", ""), state)));
        }
        for (String state : new String[]{"", "unknown", "bogus", null}) {
            check("RUNTIME_STATE_UNKNOWN".equals(
                    BackupGuard.stoppedFailure(
                            new HelperRunner.Result(0, false, "{}", ""),
                            state)));
        }
        check("RUNTIME_STATE_UNKNOWN".equals(BackupGuard.stoppedFailure(
                new HelperRunner.Result(1, false, "{}", "CODE=STATE_CORRUPT"),
                "stopped")));
        check("RUNTIME_STATE_UNKNOWN".equals(BackupGuard.stoppedFailure(
                new HelperRunner.Result(124, true, "", ""), "stopped")));
        check("RUNTIME_STATE_UNKNOWN".equals(
                BackupGuard.stoppedFailure(null, "stopped")));
        expectFail(() -> BackupGuard.requireStopped(
                new HelperRunner.Result(0, false, "{}", ""), "running"),
                "RUNTIME_NOT_STOPPED");
        BackupGuard.requireStopped(
                new HelperRunner.Result(0, false, "{}", ""), "stopped");
        assertions++;
    }

    private static void testStatusSummary() {
        List<StatusSummary.Item> allPass = new ArrayList<StatusSummary.Item>();
        allPass.add(new StatusSummary.Item("database_reachable", "pass", "OK"));
        allPass.add(new StatusSummary.Item("loopback_only_ports", "pass", "OK"));
        String proved = "auth=listening,world=listening,proof=verified";
        check(StatusSummary.shownId("loopback_only_ports", true, proved)
                .equals("loopback_only_ports"));
        check(StatusSummary.shownId("loopback_only_ports", true, proved +
                ",scope=local_network").equals("local_network_ports"));
        check(StatusSummary.shownId("loopback_only_ports", true, proved +
                ",scope=local_networks").equals("loopback_only_ports"));
        for (String detail : new String[]{"", null, proved,
                "auth port out of range,scope=local_network"}) {
            check(StatusSummary.shownId("loopback_only_ports", false, detail)
                    .equals("game_ports"), "no place without a proof");
        }
        check(StatusSummary.shownId("mmap_coverage", true,
                "x,scope=local_network").equals("mmap_coverage"));
        StatusSummary ready = StatusSummary.evaluate("running", "", allPass);
        check(ready.ready);
        check("READY".equals(ready.state));
        check("OK".equals(ready.code));
        check(ready.passed == 2 && ready.failed == 0 && ready.total == 2);
        check(ready.headline().contains("2/2 checks passed"));

        StatusSummary stopped = StatusSummary.evaluate("stopped", "", allPass);
        check(!stopped.ready);
        check("STOPPED".equals(stopped.state));
        check(!stopped.headline().contains("READY"));

        List<StatusSummary.Item> oneFail = new ArrayList<StatusSummary.Item>();
        oneFail.add(new StatusSummary.Item("database_reachable", "pass", "OK"));
        oneFail.add(new StatusSummary.Item("schema_current", "fail",
                "SCHEMA_NEWER_THAN_BINARY"));
        StatusSummary notReady = StatusSummary.evaluate("running", "", oneFail);
        check(!notReady.ready);
        check("NOT_READY".equals(notReady.state));
        check("SCHEMA_NEWER_THAN_BINARY".equals(notReady.code));
        check(notReady.headline().contains("failed 1"));
        check(notReady.headline().contains("SCHEMA_NEWER_THAN_BINARY"));

        List<StatusSummary.Item> oneWarn = new ArrayList<StatusSummary.Item>();
        oneWarn.add(new StatusSummary.Item("database_engine", "warn",
                "SUBSTITUTE_ENGINE"));
        oneWarn.add(new StatusSummary.Item("database_reachable", "pass", "OK"));
        StatusSummary degraded = StatusSummary.evaluate("running", "",
                oneWarn);
        check(!degraded.ready);
        check("DEGRADED".equals(degraded.state));
        check("SUBSTITUTE_ENGINE".equals(degraded.code));

        List<StatusSummary.Item> unknownStatus =
                new ArrayList<StatusSummary.Item>();
        unknownStatus.add(new StatusSummary.Item("tile_check", "weird", "OK"));
        StatusSummary invalid = StatusSummary.evaluate("running", "",
                unknownStatus);
        check(!invalid.ready);
        check("NOT_READY".equals(invalid.state));
        check("READINESS_STATUS_UNKNOWN".equals(invalid.code));

        StatusSummary empty = StatusSummary.evaluate("running", "",
                new ArrayList<StatusSummary.Item>());
        check(!empty.ready);
        check("NOT_READY".equals(empty.state));
        check("READINESS_ITEMS_EMPTY".equals(empty.code));

        StatusSummary starting = StatusSummary.evaluate("starting", "",
                allPass);
        check(!starting.ready && "STARTING".equals(starting.state));
        StatusSummary stopping = StatusSummary.evaluate("stopping", "",
                allPass);
        check(!stopping.ready && "STOPPING".equals(stopping.state));
        StatusSummary runtimeDegraded = StatusSummary.evaluate("degraded",
                "WORLD_EXITED", allPass);
        check(!runtimeDegraded.ready);
        check("DEGRADED".equals(runtimeDegraded.state));
        check("WORLD_EXITED".equals(runtimeDegraded.code));
        check(DashboardState.ageNote(false, 5L, true).isEmpty());
        check(DashboardState.ageNote(true, 35L, true).equals(
                "Checking again \u00b7 last update 35s ago"));
        check(DashboardState.ageNote(true, 35L, false).startsWith("Stale"));
        check(DashboardState.ageNote(true, 180L, true).startsWith("Stale"));
        check(DashboardState.ageNote(true, -1L, true).startsWith("Stale"));
        check("WORLD_EXITED".equals(StatusSummary.cause(
                "SUPERVISOR_IDENTITY_DEAD", "WORLD_EXITED")));
        check("SUPERVISOR_IDENTITY_DEAD".equals(StatusSummary.cause(
                "SUPERVISOR_IDENTITY_DEAD", "null")));
        check(StatusSummary.cause("null", null).isEmpty());
        check(FailureHints.userMessage("WORLD_EXITED").contains(
                "ended by itself"));
        check(!StatusSummary.evaluate("", "", allPass).ready);
        check("ERROR".equals(StatusSummary.evaluate(null, null, allPass).state));
        check("RUNTIME_STATE_UNKNOWN".equals(
                StatusSummary.evaluate("bogus", "", allPass).code));
        check("STOPPED".equals(
                StatusSummary.evaluate("stopped", "OLD_ERROR", allPass).state));

        check(StatusSummary.stale(100000L, 0L, 30000L));
        check(!StatusSummary.stale(100000L, 70000L, 30000L));
        check(StatusSummary.stale(100001L, 70000L, 30000L));
        check(StatusSummary.stale(100000L, 100001L, 30000L));
        check(StatusSummary.stale(100000L, 60000L, 0L));
        check(!StatusSummary.stale(100000L, 80000L, 0L));
        check(StatusSummary.stale(100000L, 69999L, 0L));
        assertions++;
    }

    private static void testDashboardState() {
        DashboardState.Input input = new DashboardState.Input();
        input.statusOk = true;
        input.readinessOk = true;
        input.readinessKnown = true;
        input.metricsOk = true;
        input.runtimeState = "running";
        input.databaseState = "running";
        input.authState = "running";
        input.worldState = "running";
        input.authReady = true;
        input.worldReady = true;
        input.readiness.add(new StatusSummary.Item("database_reachable",
                "pass", "OK"));
        input.uptimeSeconds = 3723L;
        input.memoryKb = 524288L;
        input.memorySource = "pss";
        input.playersOnline = 2L;
        input.activeBots = 17L;
        input.configuredBots = 50;
        input.coverage = DashboardState.COVERAGE_INCOMPLETE;
        input.temperatureSupported = true;
        input.temperatureC = 31.5;
        input.temperatureSource = "Battery sensor";
        input.observedWallMillis = 100000L;
        input.observedElapsedRealtime = 50000L;
        input.nowWallMillis = 105000L;
        DashboardState state = new DashboardState(input);
        check(DashboardState.PROCESS_RUNNING.equals(state.process));
        check(DashboardState.READINESS_READY.equals(state.readiness));
        check("Online, map data incomplete".equals(state.statusLabel));
        check(DashboardState.TONE_GOLD.equals(state.statusTone));
        check("01:02:03".equals(state.uptimeText));
        check("01:02:08".equals(state.uptimeTextAt(55000L)));
        check("--:--:--".equals(
                DashboardState.formatUptime(-1L)));
        check(state.database.healthy && state.authentication.healthy &&
                state.worldServer.healthy);
        check("Running \u00b7 Ready".equals(state.authentication.stateText));
        check("Running".equals(state.database.stateText));
        check(!state.database.stateText.contains("Not ready"));
        check(state.memory.available && "512".equals(state.memory.value) &&
                "MB".equals(state.memory.unit));
        check(state.temperature.available &&
                "31.5".equals(state.temperature.value));
        check(state.players.available && "2".equals(state.players.value));
        check(state.activeBots.available &&
                "17".equals(state.activeBots.value));
        check(state.activeBots.detail.contains("50"));
        check(!state.stale);
        check(DashboardState.ACTION_STOP.equals(state.actionKind));
        check(state.actionEnabled);

        input.coverage = DashboardState.COVERAGE_VERIFIED;
        DashboardState online = new DashboardState(input);
        check(online.statusWhile(false, true).equals(online.statusLabel) &&
                online.statusWhile(true, true).equals(online.statusLabel) &&
                "Stopping".equals(online.statusWhile(true, false)));
        // A tap on Start is not answered with "Stopped".
        DashboardState off = new DashboardState(new DashboardState.Input());
        check("Starting".equals(off.statusWhile(true, true)) &&
                off.statusWhile(false, true).equals(off.statusLabel));
        DashboardState.Service rest = new DashboardState.Service("World",
                "Stopped", false);
        check("Waiting to start".equals(DashboardState.serviceWhile(rest,
                true, true)) && "Stopped".equals(DashboardState.serviceWhile(
                rest, true, false)) && "Stopped".equals(
                DashboardState.serviceWhile(rest, false, true)));
        check("Online".equals(online.statusLabel));
        check(DashboardState.TONE_HEALTHY.equals(online.statusTone));

        input.coverage = DashboardState.COVERAGE_UNCHECKED;
        DashboardState unchecked = new DashboardState(input);
        check("Online, map data unchecked".equals(unchecked.statusLabel));
        check(DashboardState.TONE_GOLD.equals(unchecked.statusTone));

        input.readiness.clear();
        input.readiness.add(new StatusSummary.Item("schema_current", "fail",
                "SCHEMA_NEWER_THAN_BINARY"));
        input.coverage = DashboardState.COVERAGE_VERIFIED;
        DashboardState notReady = new DashboardState(input);
        check(DashboardState.READINESS_NOT_READY.equals(notReady.readiness));
        check("Running, not ready".equals(notReady.statusLabel));
        check(DashboardState.TONE_GOLD.equals(notReady.statusTone));
        check("Running".equals(notReady.database.stateText) &&
                notReady.database.healthy);
        check("Running \u00b7 Ready".equals(
                notReady.authentication.stateText));

        input.observedWallMillis = 100000L;
        input.nowWallMillis = 130001L;
        DashboardState stale = new DashboardState(input);
        check(stale.stale && stale.staleAgeSeconds == 30L);
        check(stale.memory.stale && stale.temperature.stale);

        DashboardState.Input stopped = new DashboardState.Input();
        stopped.statusOk = true;
        stopped.runtimeState = "stopped";
        stopped.databaseState = "stopped";
        stopped.authState = "stopped";
        stopped.worldState = "stopped";
        stopped.metricsOk = true;
        stopped.memoryKb = 0L;
        stopped.memorySource = "none";
        stopped.observedWallMillis = 10L;
        stopped.nowWallMillis = 10L;
        stopped.observedElapsedRealtime = 50000L;
        DashboardState stoppedState = new DashboardState(stopped);
        check(DashboardState.PROCESS_STOPPED.equals(stoppedState.process));
        check("Stopped".equals(stoppedState.statusLabel));
        check(!stoppedState.memory.available);
        check("--:--:--".equals(stoppedState.uptimeText));
        check(DashboardState.ACTION_START.equals(stoppedState.actionKind));
        check(!stoppedState.players.available &&
                !stoppedState.activeBots.available);
        check(!stoppedState.temperature.available &&
                "Unsupported".equals(stoppedState.temperature.value));

        DashboardState.Input starting = new DashboardState.Input();
        starting.statusOk = true;
        starting.runtimeState = "starting";
        starting.databaseState = "starting";
        starting.authState = "starting";
        starting.worldState = "starting";
        starting.observedWallMillis = 10L;
        starting.nowWallMillis = 10L;
        starting.observedElapsedRealtime = 50000L;
        DashboardState startingState = new DashboardState(starting);
        check(DashboardState.PROCESS_STARTING.equals(startingState.process));
        check("Starting".equals(startingState.statusLabel));
        check(DashboardState.ACTION_BUSY.equals(startingState.actionKind));
        check(!startingState.actionEnabled);
        check("Starting".equals(startingState.worldServer.stateText));
        starting.worldLoading = "item_set_names";
        DashboardState loadingState = new DashboardState(starting);
        check("Loading item set names".equals(loadingState.worldServer.stateText));
        check(loadingState.actionNote.startsWith("Loading item set names"));
        check(loadingState.actionNote.equals(loadingState.loadingNote));
        check(startingState.loadingNote.isEmpty());
        check(DashboardState.ACTION_BUSY.equals(loadingState.actionKind));
        starting.worldLoading = "Trainers: <b>";
        check("Starting".equals(new DashboardState(starting)
                .worldServer.stateText));

        DashboardState.Input stopping = new DashboardState.Input();
        stopping.statusOk = true;
        stopping.runtimeState = "stopping";
        stopping.observedWallMillis = 10L;
        stopping.nowWallMillis = 10L;
        stopping.observedElapsedRealtime = 50000L;
        DashboardState stoppingState = new DashboardState(stopping);
        check("Stopping".equals(stoppingState.statusLabel));
        check(!stoppingState.actionEnabled);

        DashboardState.Input degraded = new DashboardState.Input();
        degraded.statusOk = true;
        degraded.runtimeState = "degraded";
        degraded.databaseState = "running";
        degraded.lastError = "WORLD_EXITED";
        degraded.observedWallMillis = 10L;
        degraded.nowWallMillis = 10L;
        degraded.observedElapsedRealtime = 50000L;
        DashboardState degradedState = new DashboardState(degraded);
        check("Degraded".equals(degradedState.statusLabel));
        check("WORLD_EXITED".equals(degradedState.lastError));
        check(DashboardState.ACTION_STOP.equals(degradedState.actionKind));

        DashboardState.Input unknown = new DashboardState.Input();
        unknown.statusOk = false;
        DashboardState unknownState = new DashboardState(unknown);
        check(DashboardState.PROCESS_UNKNOWN.equals(unknownState.process));
        check(DashboardState.ACTION_RECHECK.equals(unknownState.actionKind));
        check(unknownState.actionEnabled);
        check(unknownState.stale);

        DashboardState.Input failed = new DashboardState.Input();
        failed.statusOk = true;
        failed.runtimeState = "failed";
        failed.observedWallMillis = 10L;
        failed.nowWallMillis = 10L;
        failed.observedElapsedRealtime = 50000L;
        DashboardState failedState = new DashboardState(failed);
        check("Failed".equals(failedState.statusLabel));
        check(DashboardState.TONE_GOLD.equals(failedState.statusTone));
        check(DashboardState.ACTION_START.equals(failedState.actionKind));
        check("Retry start".equals(failedState.actionLabel));
        check(DashboardTheme.BACKGROUND == 0xFF11151B);
        check(DashboardTheme.CARD == 0xFF1D252D);
        check(DashboardTheme.GOLD == 0xFFD9B978);
        check(DashboardTheme.HEADER == 0xFFF0DFBD);
        check(DashboardTheme.HEALTHY == 0xFF4ADE80);
        check(DashboardTheme.SECONDARY == 0xFFA1A1AA);
        check(DashboardTheme.CONTROL == 0xFF2C3038);
        check(DashboardTheme.DIVIDER == 0xFF343A40);

        check("Verified".length() > 0);
        check(DashboardState.COVERAGE_VERIFIED.equals(
                DashboardState.coverageFor(true,
                        DashboardState.COVERAGE_VERIFIED)));
        check(DashboardState.COVERAGE_INCOMPLETE.equals(
                DashboardState.coverageFor(true,
                        DashboardState.COVERAGE_INCOMPLETE)));
        check(DashboardState.COVERAGE_UNCHECKED.equals(
                DashboardState.coverageFor(true,
                        DashboardState.COVERAGE_UNCHECKED)));
        check(DashboardState.COVERAGE_UNCHECKED.equals(
                DashboardState.coverageFor(true, null)));
        check(DashboardState.COVERAGE_UNCHECKED.equals(
                DashboardState.coverageFor(false,
                        DashboardState.COVERAGE_VERIFIED)));
        List<StatusSummary.Item> dataPass = Arrays.asList(
                new StatusSummary.Item("manifest_complete", "pass", "OK"),
                new StatusSummary.Item("no_placeholder_tiles", "pass", "OK"),
                new StatusSummary.Item("mmap_coverage", "pass", "OK"));
        check(DashboardState.COVERAGE_UNCHECKED.equals(
                DashboardState.coverageFromReadiness(false, true, dataPass)));
        check(DashboardState.coverageFromReadiness(true, false, dataPass)
                == null);
        check(DashboardState.COVERAGE_VERIFIED.equals(
                DashboardState.coverageFromReadiness(true, true, dataPass)));
        List<StatusSummary.Item> dataIncomplete = Arrays.asList(
                new StatusSummary.Item("manifest_complete", "pass", "OK"),
                new StatusSummary.Item("no_placeholder_tiles", "fail",
                        "PLACEHOLDER_MAP"),
                new StatusSummary.Item("mmap_coverage", "pass", "OK"));
        check(DashboardState.COVERAGE_INCOMPLETE.equals(
                DashboardState.coverageFromReadiness(true, true,
                        dataIncomplete)));
        List<StatusSummary.Item> dataMissing = Arrays.asList(
                new StatusSummary.Item("manifest_complete", "pass", "OK"),
                new StatusSummary.Item("database_reachable", "pass", "OK"));
        check(DashboardState.coverageFromReadiness(true, true, dataMissing)
                == null);
        List<StatusSummary.Item> dataWarn = Arrays.asList(
                new StatusSummary.Item("manifest_complete", "pass", "OK"),
                new StatusSummary.Item("no_placeholder_tiles", "pass", "OK"),
                new StatusSummary.Item("mmap_coverage", "warn", "WARN"));
        check(DashboardState.coverageFromReadiness(true, true, dataWarn)
                == null);
        assertions++;
    }

    private static void testNavigationAndCache() {
        check(NavigationBack.backTarget(1, "", 3) == 0);
        check(NavigationBack.backTarget(2, "", 3) == 0);
        check(NavigationBack.backTarget(3, "", 3) == 0);
        check(NavigationBack.backTarget(0, "", 3) ==
                NavigationBack.NO_TARGET);
        check(NavigationBack.backTarget(3, "game", 3) == 3);
        check(NavigationBack.backTarget(3, "backups", 0) == 0);
        check(NavigationBack.backTarget(3, "game", 9) == 0);
        int tab = 3;
        String subscreen = "advanced";
        int commands = 0;
        for (int i = 0; i < 20; i++) {
            int target = NavigationBack.backTarget(tab, subscreen, 3);
            if (target != NavigationBack.NO_TARGET) {
                subscreen = "";
                tab = target;
                commands++;
            }
        }
        check(tab == 0 && subscreen.isEmpty() && commands == 2);

        DashboardCache cache = new DashboardCache();
        cache.observeSession("session-a", true);
        cache.observeUptime(100000L, 50L);
        cache.observeMemory(100000L, 2048L, "pss");
        cache.observePlayers(100000L, 2L);
        cache.observeActiveBots(100000L, 7L);
        DashboardCache.Snapshot snapshot = cache.snapshot(112000L);
        check(snapshot.anyAvailable());
        check(snapshot.uptime.available && snapshot.uptime.value == 50L);
        check(snapshot.uptime.ageSeconds == 12L);
        check(snapshot.memory.available && snapshot.memory.value == 2048L);
        check(snapshot.players.available && snapshot.players.value == 2L);
        check(snapshot.activeBots.available &&
                snapshot.activeBots.value == 7L);

        cache.observeSession("session-b", true);
        check(!cache.hasSamples());
        cache.observeUptime(1000L, 5L);
        cache.observeSession("session-b", false);
        check(!cache.hasSamples());

        DashboardState.Input checking = new DashboardState.Input();
        checking.checking = true;
        DashboardState checkingState = new DashboardState(checking);
        check("Checking status".equals(checkingState.statusLabel));
        check(DashboardState.ACTION_BUSY.equals(checkingState.actionKind));
        check(!checkingState.actionEnabled);
        check(DashboardState.PROCESS_UNKNOWN.equals(checkingState.process));

        DashboardState.Input unverified = runningInput();
        unverified.identity = "mismatch";
        unverified.identityVerified = false;
        unverified.recoverySafe = true;
        unverified.failureClass = "identity_lost";
        unverified.lastError = "SUPERVISOR_IDENTITY_MISMATCH";
        unverified.databaseState = "unverified";
        unverified.authState = "unverified";
        unverified.worldState = "unverified";
        DashboardState unverifiedState = new DashboardState(unverified);
        check(DashboardState.PROCESS_UNVERIFIED.equals(
                unverifiedState.process));
        check("Unverified".equals(unverifiedState.statusLabel));
        check(DashboardState.READINESS_UNKNOWN.equals(
                unverifiedState.readiness));
        check(DashboardState.ACTION_RECHECK.equals(
                unverifiedState.actionKind));
        check("Unverified".equals(unverifiedState.database.stateText));
        check(!unverifiedState.memory.available);
        check(unverifiedState.confirmedLost);
        check("".equals(unverifiedState.persistedState));

        DashboardState.Input recoverable = runningInput();
        recoverable.runtimeState = "degraded";
        recoverable.identity = "dead";
        recoverable.identityVerified = false;
        recoverable.recoverySafe = true;
        recoverable.failureClass = "identity_lost";
        recoverable.persistedState = "running";
        recoverable.lastError = "SUPERVISOR_IDENTITY_DEAD";
        recoverable.databaseState = "unverified";
        recoverable.authState = "unverified";
        recoverable.worldState = "unverified";
        DashboardState recoverableState = new DashboardState(recoverable);
        check(recoverableState.confirmedLost);
        check("running".equals(recoverableState.persistedState));
        check(DashboardState.PROCESS_UNVERIFIED.equals(
                recoverableState.process));
        check(DashboardState.ACTION_RECOVER.equals(
                recoverableState.actionKind));
        check("Recover server".equals(recoverableState.actionLabel));
        check(recoverableState.actionEnabled);
        check(FailureHints.RECOVERY_TAP_MESSAGE.equals(
                recoverableState.actionNote));
        check(FailureHints.RECOVERY_TAP_MESSAGE.equals(
                recoverableState.recoveryMessage));

        recoverable.recoveryRunning = true;
        recoverable.recoveryDataCheck = true;
        DashboardState recoveryCheck = new DashboardState(recoverable);
        check(DashboardState.ACTION_BUSY.equals(recoveryCheck.actionKind));
        check(!recoveryCheck.actionEnabled);
        check("Checking data".equals(recoveryCheck.statusLabel));
        check(FailureHints.RECOVERY_CHECKING_MESSAGE.equals(
                recoveryCheck.actionNote));
        check(FailureHints.RECOVERY_CHECKING_MESSAGE.equals(
                recoveryCheck.recoveryMessage));
        check(recoveryCheck.lastError.isEmpty());

        recoverable.recoveryDataCheck = false;
        DashboardState recoveryRestart = new DashboardState(recoverable);
        check("Restarting server".equals(recoveryRestart.statusLabel));
        check(FailureHints.RECOVERY_RESTARTING_MESSAGE.equals(
                recoveryRestart.actionNote));
        check(FailureHints.RECOVERY_RESTARTING_MESSAGE.equals(
                recoveryRestart.recoveryMessage));

        DashboardState.Input historical = runningInput();
        historical.runtimeState = "starting";
        historical.identityVerified = true;
        historical.failureClass = "none";
        historical.lastError = "SUPERVISOR_IDENTITY_DEAD";
        DashboardState historicalState = new DashboardState(historical);
        check(historicalState.lastErrorHistorical);
        check("SUPERVISOR_IDENTITY_DEAD".equals(
                historicalState.lastError));
        check(historicalState.recoveryMessage.isEmpty());

        DashboardState.Input verifiedRecovered = runningInput();
        verifiedRecovered.identity = "verified";
        verifiedRecovered.identityVerified = true;
        verifiedRecovered.failureClass = "none";
        verifiedRecovered.lastError = "SUPERVISOR_IDENTITY_DEAD";
        DashboardState verifiedState = new DashboardState(verifiedRecovered);
        check(verifiedState.lastError.isEmpty());
        check(!verifiedState.lastErrorHistorical);
        check(verifiedState.recoveryMessage.isEmpty());

        DashboardState.Input telemetryLost = runningInput();
        telemetryLost.runtimeState = "degraded";
        telemetryLost.identityVerified = true;
        telemetryLost.failureClass = "telemetry_unverified";
        telemetryLost.lastError = "RUNTIME_TELEMETRY_UNAVAILABLE";
        DashboardState telemetryState = new DashboardState(telemetryLost);
        check(!telemetryState.confirmedLost);
        check(!telemetryState.lastErrorHistorical);
        check(telemetryState.recoveryMessage.isEmpty());

        DashboardState.Input cleanStop = runningInput();
        cleanStop.runtimeState = "stopped";
        cleanStop.identity = "stopped";
        cleanStop.identityVerified = true;
        cleanStop.databaseState = "stopped";
        cleanStop.authState = "stopped";
        cleanStop.worldState = "stopped";
        cleanStop.lastError = "";
        DashboardState cleanStopState = new DashboardState(cleanStop);
        check(cleanStopState.recoveryMessage.isEmpty());
        check(DashboardState.ACTION_START.equals(cleanStopState.actionKind));

        DashboardState.Input recoverDegraded = runningInput();
        recoverDegraded.runtimeState = "degraded";
        recoverDegraded.identity = "zombie";
        recoverDegraded.identityVerified = false;
        recoverDegraded.recoverySafe = true;
        recoverDegraded.failureClass = "identity_lost";
        recoverDegraded.persistedState = "degraded";
        check(DashboardState.ACTION_RECOVER.equals(
                new DashboardState(recoverDegraded).actionKind));

        for (String badIdentity : new String[]{"unreadable", "missing",
                "malformed", "verified"}) {
            DashboardState.Input blocked = runningInput();
            blocked.identity = badIdentity;
            blocked.identityVerified = "verified".equals(badIdentity);
            blocked.recoverySafe = true;
            blocked.failureClass = "identity_lost";
            blocked.persistedState = "running";
            check(!new DashboardState(blocked).confirmedLost);
            check(DashboardState.ACTION_RECHECK.equals(
                    new DashboardState(blocked).actionKind));
        }
        for (String pendingPersisted : new String[]{"starting", "stopping"}) {
            DashboardState.Input pending = runningInput();
            pending.identity = "dead";
            pending.identityVerified = false;
            pending.recoverySafe = true;
            pending.failureClass = "identity_lost";
            pending.persistedState = pendingPersisted;
            DashboardState pendingState = new DashboardState(pending);
            check(DashboardState.ACTION_RECOVER.equals(
                    pendingState.actionKind));
            check(pendingState.actionNote.contains(
                    "cut off while it was starting or stopping"));
            check(pendingState.actionNote.contains("Tap Recover server"));
            check(!pendingState.actionNote.contains("Restart the device"));
            check(pendingState.actionNote.contains("Do not clear app data"));
        }
        for (String unsafePersisted : new String[]{"stopped", ""}) {
            DashboardState.Input blocked = runningInput();
            blocked.identity = "dead";
            blocked.identityVerified = false;
            blocked.recoverySafe = true;
            blocked.failureClass = "identity_lost";
            blocked.persistedState = unsafePersisted;
            check(DashboardState.ACTION_RECHECK.equals(
                    new DashboardState(blocked).actionKind));
        }
        DashboardState.Input notSafe = runningInput();
        notSafe.identity = "dead";
        notSafe.identityVerified = false;
        notSafe.recoverySafe = false;
        notSafe.failureClass = "identity_lost";
        notSafe.persistedState = "running";
        DashboardState notSafeState = new DashboardState(notSafe);
        check(DashboardState.ACTION_RECHECK.equals(notSafeState.actionKind));
        check(notSafeState.recoveryMessage.isEmpty());
        DashboardState.Input failedStart = runningInput();
        failedStart.runtimeState = "failed";
        failedStart.identityVerified = false;
        failedStart.failureClass = "none";
        failedStart.lastError = "GAME_DATA_NOT_READY";
        DashboardState failedStartState = new DashboardState(failedStart);
        check(!DashboardState.ACTION_RECOVER.equals(
                failedStartState.actionKind));
        check(!failedStartState.lastErrorHistorical);
        check(failedStartState.recoveryMessage.isEmpty());
        DashboardState.Input serviceFailure = runningInput();
        serviceFailure.runtimeState = "degraded";
        serviceFailure.identity = "verified";
        serviceFailure.identityVerified = true;
        serviceFailure.recoverySafe = true;
        serviceFailure.failureClass = "service";
        serviceFailure.persistedState = "degraded";
        check(!new DashboardState(serviceFailure).confirmedLost);

        DashboardState.Input cached = runningInput();
        cached.statusOk = false;
        cached.metricsOk = false;
        cached.uptimeSeconds = 120L;
        cached.uptimeCached = true;
        cached.uptimeCacheAgeSeconds = 45L;
        cached.memoryKb = 3072L;
        cached.memorySource = "pss";
        cached.memoryCached = true;
        cached.memoryCacheAgeSeconds = 45L;
        cached.playersOnline = 3L;
        cached.playersCached = true;
        cached.playersCacheAgeSeconds = 45L;
        cached.activeBots = 9L;
        cached.botsCached = true;
        cached.botsCacheAgeSeconds = 45L;
        DashboardState cachedState = new DashboardState(cached);
        check(DashboardState.PROCESS_UNKNOWN.equals(cachedState.process));
        check(cachedState.memory.available && cachedState.memory.stale);
        check(cachedState.memory.detail.contains("last verified"));
        check(cachedState.players.available && cachedState.players.stale);
        check(cachedState.activeBots.available &&
                cachedState.activeBots.stale);
        check(cachedState.uptimeSecondsAt(500000L) == 120L);
        check(DashboardState.ACTION_RECHECK.equals(cachedState.actionKind));
        assertions++;
    }

    private static DashboardState.Input runningInput() {
        DashboardState.Input input = new DashboardState.Input();
        input.statusOk = true;
        input.readinessOk = true;
        input.readinessKnown = true;
        input.metricsOk = true;
        input.runtimeState = "running";
        input.databaseState = "running";
        input.authState = "running";
        input.worldState = "running";
        input.authReady = true;
        input.worldReady = true;
        input.readiness.add(new StatusSummary.Item("database_reachable",
                "pass", "OK"));
        input.uptimeSeconds = 100L;
        input.memoryKb = 262144L;
        input.memorySource = "pss";
        input.playersOnline = 2L;
        input.activeBots = 5L;
        input.configuredBots = 50;
        input.coverage = DashboardState.COVERAGE_VERIFIED;
        input.observedWallMillis = 100000L;
        input.observedElapsedRealtime = 50000L;
        input.nowWallMillis = 100000L;
        input.staleAfterMillis = 30000L;
        return input;
    }

    private static void testDashboardReviewCases() {
        DashboardState.Input before = runningInput();
        before.nowWallMillis = 129999L;
        DashboardState beforeState = new DashboardState(before);
        check(!beforeState.stale, "stale before threshold");

        DashboardState.Input exact = runningInput();
        exact.nowWallMillis = 130000L;
        DashboardState exactState = new DashboardState(exact);
        check(!exactState.stale && exactState.staleAgeSeconds == 30L,
                "stale at threshold");

        DashboardState.Input after = runningInput();
        after.nowWallMillis = 130001L;
        DashboardState afterState = new DashboardState(after);
        check(afterState.stale && afterState.staleAgeSeconds == 30L,
                "stale after threshold");

        DashboardState.Input negative = runningInput();
        negative.nowWallMillis = 99999L;
        DashboardState negativeState = new DashboardState(negative);
        check(negativeState.stale && negativeState.staleAgeSeconds == -1L,
                "negative age is stale");

        DashboardState.Input wallA = runningInput();
        wallA.observedWallMillis = 100000L;
        wallA.nowWallMillis = 100000L;
        wallA.observedElapsedRealtime = 50000L;
        DashboardState.Input wallB = runningInput();
        wallB.observedWallMillis = 9000000L;
        wallB.nowWallMillis = 9000000L;
        wallB.observedElapsedRealtime = 50000L;
        DashboardState a = new DashboardState(wallA);
        DashboardState b = new DashboardState(wallB);
        check(a.uptimeTextAt(55000L).equals(b.uptimeTextAt(55000L)) &&
                "00:01:45".equals(a.uptimeTextAt(55000L)),
                "wall clock must not change uptime");

        DashboardState.Input zero = runningInput();
        zero.playersOnline = 0L;
        zero.activeBots = 0L;
        DashboardState zeroState = new DashboardState(zero);
        check(zeroState.players.available && "0".equals(zeroState.players.value),
                "measured zero players");
        check(zeroState.activeBots.available &&
                "0".equals(zeroState.activeBots.value),
                "measured zero bots");

        DashboardState.Input failedQuery = runningInput();
        failedQuery.metricsOk = false;
        failedQuery.playersOnline = 0L;
        failedQuery.activeBots = 0L;
        DashboardState failedQueryState = new DashboardState(failedQuery);
        check(!failedQueryState.players.available &&
                "\u2014".equals(failedQueryState.players.value),
                "failed query unavailable");
        check(!failedQueryState.activeBots.available,
                "failed bots query unavailable");

        DashboardState.Input oneFailed = runningInput();
        oneFailed.memoryKb = null;
        oneFailed.playersOnline = 3L;
        oneFailed.activeBots = 4L;
        DashboardState oneFailedState = new DashboardState(oneFailed);
        check(!oneFailedState.memory.available, "memory failed");
        check(oneFailedState.players.available &&
                "3".equals(oneFailedState.players.value),
                "players survive memory failure");
        check(oneFailedState.activeBots.available &&
                "4".equals(oneFailedState.activeBots.value),
                "bots survive memory failure");

        DashboardState.Input startingMem = runningInput();
        startingMem.runtimeState = "starting";
        startingMem.databaseState = "stopped";
        startingMem.authState = "stopped";
        startingMem.worldState = "stopped";
        startingMem.authReady = false;
        startingMem.worldReady = false;
        startingMem.playersOnline = 0L;
        startingMem.activeBots = 0L;
        DashboardState startingMemState = new DashboardState(startingMem);
        check(startingMemState.memory.available &&
                "256".equals(startingMemState.memory.value),
                "starting process keeps measured memory");
        check(!startingMemState.players.available &&
                !startingMemState.activeBots.available,
                "starting hides player counts");

        DashboardState.Input crashed = runningInput();
        crashed.runtimeState = "failed";
        crashed.metricsOk = true;
        crashed.uptimeSeconds = 900L;
        crashed.memoryKb = 262144L;
        crashed.memorySource = "pss";
        crashed.playersOnline = 2L;
        crashed.activeBots = 5L;
        DashboardState crashedState = new DashboardState(crashed);
        check(DashboardState.PROCESS_FAILED.equals(crashedState.process),
                "crash failed state");
        check(!crashedState.uptimeAvailable &&
                "--:--:--".equals(crashedState.uptimeText),
                "crash clears uptime");
        check(!crashedState.memory.available, "crash clears memory");
        check(!crashedState.players.available, "crash clears players");
        check(!crashedState.activeBots.available, "crash clears bots");

        DashboardState.Input freshInput = runningInput();
        freshInput.temperatureSupported = true;
        freshInput.temperatureC = 30.0;
        DashboardState fresh = new DashboardState(freshInput);
        check("Online".equals(fresh.statusLabel) &&
                DashboardState.TONE_HEALTHY.equals(fresh.statusTone) &&
                !fresh.observedExpired,
                "fresh verified online green");
        DashboardState atThreshold = fresh.atElapsedRealtime(80000L);
        check(!atThreshold.stale && !atThreshold.observedExpired &&
                "Online".equals(atThreshold.statusLabel),
                "threshold keeps fresh state");
        DashboardState expired = fresh.atElapsedRealtime(80001L);
        check(expired.stale && expired.statusStale &&
                expired.readingsStale && expired.observedExpired,
                "elapsed time expires freshness");
        check("Online, data stale".equals(expired.statusLabel) &&
                DashboardState.TONE_GOLD.equals(expired.statusTone),
                "expired online state must not stay green");
        check(expired.memory.stale && expired.temperature.stale &&
                expired.players.stale && expired.activeBots.stale,
                "expired time marks every reading stale");
        check("00:01:40".equals(expired.uptimeTextAt(90000L)),
                "uptime freezes at last known value once status expires");
        check(fresh.ageMillisAtElapsedRealtime(79999L) == 29999L &&
                fresh.ageMillisAtElapsedRealtime(49999L) == -1L,
                "monotonic age calculation");
        check(expired.ageMillisAtElapsedRealtime(80001L) == 30001L,
                "monotonic elapsed delta");

        DashboardState.Input metricsFail = runningInput();
        metricsFail.metricsOk = false;
        DashboardState metricsFailState = new DashboardState(metricsFail);
        check(metricsFailState.stale && !metricsFailState.statusStale &&
                metricsFailState.readingsStale &&
                metricsFailState.observedExpired == false,
                "metrics failure does not mark process status stale");
        check("Online, data stale".equals(metricsFailState.statusLabel) &&
                DashboardState.TONE_GOLD.equals(metricsFailState.statusTone),
                "metrics failure suppresses green online");
        check("--:--:--".equals(metricsFailState.uptimeTextAt(55000L)),
                "metrics failure hides unavailable uptime");
        DashboardState metricsExpired =
                metricsFailState.atElapsedRealtime(80001L);
        check(metricsExpired.statusStale && metricsExpired.observedExpired,
                "metrics-only failure still expires on elapsed clock");
        check("Online, data stale".equals(metricsExpired.statusLabel) &&
                DashboardState.TONE_GOLD.equals(metricsExpired.statusTone),
                "metrics failure expiry stays gold");

        DashboardState.Input missingElapsed = runningInput();
        missingElapsed.observedElapsedRealtime = 0L;
        DashboardState missingElapsedState = new DashboardState(missingElapsed);
        check(missingElapsedState.stale && missingElapsedState.observedExpired &&
                missingElapsedState.statusStale,
                "missing monotonic stamp fails closed");
        check("Online, data stale".equals(missingElapsedState.statusLabel) &&
                DashboardState.TONE_GOLD.equals(missingElapsedState.statusTone),
                "missing monotonic stamp is never green");
        check("00:01:40".equals(
                missingElapsedState.uptimeTextAt(55000L)),
                "missing monotonic stamp does not tick uptime");

        DashboardState.Input staleStopped = runningInput();
        staleStopped.runtimeState = "stopped";
        staleStopped.databaseState = "stopped";
        staleStopped.authState = "stopped";
        staleStopped.worldState = "stopped";
        DashboardState staleStoppedState =
                new DashboardState(staleStopped).atElapsedRealtime(80001L);
        check(DashboardState.PROCESS_STOPPED.equals(
                staleStoppedState.process),
                "stale stopped process remains stopped");
        check(DashboardState.ACTION_RECHECK.equals(
                staleStoppedState.actionKind) &&
                "Recheck status".equals(staleStoppedState.actionLabel) &&
                staleStoppedState.actionEnabled,
                "stale stopped state requires recheck before start");

        DashboardState.Input staleFailed = runningInput();
        staleFailed.runtimeState = "failed";
        DashboardState staleFailedState =
                new DashboardState(staleFailed).atElapsedRealtime(80001L);
        check(DashboardState.ACTION_RECHECK.equals(
                staleFailedState.actionKind),
                "stale failed state requires recheck before retry");

        DashboardState staleRunning = fresh.atElapsedRealtime(80001L);
        check(DashboardState.ACTION_STOP.equals(
                staleRunning.actionKind) && staleRunning.actionEnabled,
                "stale running state still allows safe stop");

        assertions++;
    }

    private static void testExtractionFinalization(Path tmp) throws Exception {
        Path source = tmp.resolve("finalization-source");
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            Files.createDirectories(source.resolve(root));
        }
        Files.write(source.resolve("dbc/Test.dbc"), dbcFixture());
        Files.write(source.resolve("maps/0001_01_02.map"),
                new byte[]{1, 2, 3});
        GameDataManifest.Result manifest = GameDataManifest.generate(source,
                "enUS", "finalization-selftest");
        Path work = tmp.resolve("finalization-work");
        Files.createDirectories(work);
        String sourceFp = "a".repeat(64);
        String tilesSha = "b".repeat(64);
        String producerSha = "d".repeat(64);
        ExtractionFinalization.write(work, manifest, producerSha, sourceFp,
                2, 5, 3,
                GameDataManifest.BUILD, Integer.valueOf(18273), 5, 5, 2, 2,
                tilesSha, true);
        ExtractionFinalization.Stored stored =
                ExtractionFinalization.read(work);
        check(stored != null &&
                manifest.sha256.equals(stored.manifestSha256) &&
                producerSha.equals(stored.producerSha256) &&
                sourceFp.equals(stored.sourceFingerprint) &&
                "enUS".equals(stored.locale) &&
                stored.maps == 2 && stored.tiles == 5 &&
                stored.mmapTiles == 3 &&
                stored.targetBuild == GameDataManifest.BUILD &&
                stored.headerBuild != null &&
                stored.headerBuild.intValue() == 18273 &&
                stored.expectedTiles == 5 && stored.presentTiles == 5 &&
                stored.mapsExpected == 2 && stored.mapsPresent == 2 &&
                tilesSha.equals(stored.expectedTilesSha256) &&
                stored.buildOverride,
                "finalization checkpoint round trip");
        GameDataManifest.Result loaded =
                ExtractionFinalization.loadManifest(work, stored);
        check(loaded.canonicalJson.equals(manifest.canonicalJson) &&
                loaded.sha256.equals(manifest.sha256) &&
                loaded.locale.equals("enUS") &&
                loaded.coverage("maps") == manifest.coverage("maps"),
                "finalization checkpoint manifest reuse");
        Path summary = ExtractionFinalization.summaryPath(work);
        String validSummary = Files.readString(summary);
        String notNewline = validSummary.substring(0,
                validSummary.length() - 1);
        Files.writeString(summary, notNewline + ",\"extra\":true}\n");
        expectFail(() -> ExtractionFinalization.read(work),
                "FINALIZATION_CHECKPOINT_INVALID");
        Files.writeString(summary, validSummary.replace(
                "\"schema\":\"loa-extraction-finalization/v2\"",
                "\"schema\":\"loa-extraction-finalization/v1\""));
        expectFail(() -> ExtractionFinalization.read(work),
                "FINALIZATION_CHECKPOINT_INVALID");
        Files.writeString(summary, validSummary.replace(
                "\"producer_sha256\":\"" + producerSha + "\",", ""));
        expectFail(() -> ExtractionFinalization.read(work),
                "FINALIZATION_CHECKPOINT_INVALID");
        Files.writeString(summary, validSummary.replace(
                producerSha, "not-a-digest"));
        expectFail(() -> ExtractionFinalization.read(work),
                "FINALIZATION_CHECKPOINT_INVALID");
        Files.writeString(summary, validSummary.replace(
                "\"target_build\":18414", "\"target_build\":99999"));
        expectFail(() -> ExtractionFinalization.read(work),
                "FINALIZATION_CHECKPOINT_INVALID");
        Files.writeString(summary, validSummary.replace(
                "\"source_fingerprint\":\"" + sourceFp + "\"",
                "\"source_fingerprint\":\"not-a-fingerprint\""));
        expectFail(() -> ExtractionFinalization.read(work),
                "FINALIZATION_CHECKPOINT_INVALID");
        Files.writeString(summary, validSummary.replace(
                manifest.sha256, "c".repeat(64)));
        expectFail(() -> ExtractionFinalization.read(work),
                "FINALIZATION_CHECKPOINT_INVALID");
        Files.writeString(summary, validSummary.substring(0, 20));
        expectFail(() -> ExtractionFinalization.read(work),
                "FINALIZATION_CHECKPOINT_INVALID");
        Files.writeString(summary, validSummary);
        Path manifestPath = ExtractionFinalization.manifestPath(work);
        Files.delete(manifestPath);
        expectFail(() -> ExtractionFinalization.read(work),
                "FINALIZATION_CHECKPOINT_INVALID");
        Files.write(manifestPath, "{}".getBytes(StandardCharsets.UTF_8));
        expectFail(() -> ExtractionFinalization.read(work),
                "FINALIZATION_CHECKPOINT_INVALID");
        Files.delete(manifestPath);
        manifest.write(manifestPath);
        Path saved = tmp.resolve("finalization-manifest-saved.json");
        Files.move(manifestPath, saved);
        Files.createSymbolicLink(manifestPath, saved);
        expectFail(() -> ExtractionFinalization.read(work),
                "SYMLINK_REJECTED");
        ExtractionFinalization.clear(work);
        check(!Files.exists(summary, LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(manifestPath, LinkOption.NOFOLLOW_LINKS),
                "finalization clear removes checkpoint and symlink");
        check(ExtractionFinalization.read(work) == null,
                "finalization checkpoint absent after clear");
        ExtractionFinalization.clear(work);
        check(ExtractionFinalization.isRetainedFailure(
                "DATA_STAGE_FAILED FINALIZATION_RETAINED: retained") &&
                ExtractionFinalization.isRetainedFailure(
                        "DATA_VERIFY_FAILED FINALIZATION_RETAINED") &&
                !ExtractionFinalization.isRetainedFailure(
                        "EXTRACTION_SOURCE_CHANGED"),
                "retained finalization reason classification");
        assertions++;
    }

    private static ExtractionEngine.Config retainedConfig(
            CompanionLayout layout, String locale, boolean override,
            int threads, Path[] tools) {
        return new ExtractionEngine.Config(layout.gameImportDir(),
                layout.extractionOutputDir(), layout.extractionWorkDir(),
                locale, ExtractionEngine.TARGET_BUILD, override, threads,
                tools[0], tools[1], tools[2], tools[3]);
    }

    /** Which failures may cost the owner a finished extraction. */
    private static void testRetainedFinalization(Path tmp) throws Exception {
        CompanionLayout layout = new CompanionLayout(tmp.resolve("retained"));
        layout.ensureLayout();
        Path output = layout.extractionOutputDir();
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            Files.createDirectories(output.resolve(root));
        }
        Files.write(output.resolve("dbc/Test.dbc"), dbcFixture());
        Files.write(output.resolve("maps/0001_01_02.map"),
                new byte[]{1, 2, 3});
        Path archive = layout.gameImportDir().resolve("Data/common.MPQ");
        Files.createDirectories(archive.getParent());
        Files.writeString(archive, "synthetic archive");
        Path work = layout.extractionWorkDir();
        Files.createDirectories(work);
        GameDataManifest.Result manifest = GameDataManifest.generate(output,
                "enUS", "retained-selftest");
        String sourceFp = ExtractionEngine.sourceFingerprint(
                layout.gameImportDir());
        Path[] tools = makeExtractionTools(tmp.resolve("retained-tools"));
        ExtractionEngine.Config config = retainedConfig(layout, "enUS", true,
                2, tools);
        Path mode = tmp.resolve("retained-mode");
        Path helper = tmp.resolve("retained-helper.sh");
        writeExecutable(helper, "#!/bin/sh\nmode=$(cat '" + mode + "')\n" +
                "case \"$mode\" in\n" +
                " ok) echo COMPANION_DATA_VERIFY_OK ;;\n" +
                " silent) exit 0 ;;\n" +
                " killed) kill -9 $$ ;;\n" +
                " *) echo \"CODE=$mode\" >&2; exit 2 ;;\nesac\n");
        Path summary = ExtractionFinalization.summaryPath(work);
        interface Checkpoint {
            void save() throws Exception;
        }
        Checkpoint checkpoint = () -> ExtractionFinalization.write(work,
                manifest, ExtractionEngine.producerIdentity(config), sourceFp,
                1, 1, 1, GameDataManifest.BUILD, Integer.valueOf(18273), 1, 1,
                1, 1, "b".repeat(64), true);

        Files.writeString(mode, "ok");
        check(ExtractionFinalization.openRetained(helper, layout, config,
                null) == null, "no checkpoint means extraction runs");
        checkpoint.save();
        ExtractionFinalization.Retained retained =
                ExtractionFinalization.openRetained(helper, layout, config,
                        null);
        check(retained != null &&
                retained.manifest.sha256.equals(manifest.sha256) &&
                retained.stored.sourceFingerprint.equals(sourceFp),
                "matching checkpoint is reused");
        check(ExtractionFinalization.openRetained(helper, layout,
                retainedConfig(layout, "enUS", true, 1, tools), null) != null,
                "thermal worker count keeps the checkpoint");

        // Says nothing about the files: keep the checkpoint, then succeed.
        for (String transientMode : new String[]{"killed", "silent",
                "READ_FAILED", "STAGE_LOCKED", "UNKNOWN_FUTURE_CODE"}) {
            Files.writeString(mode, transientMode);
            expectFail(() -> ExtractionFinalization.openRetained(helper,
                    layout, config, null), "DATA_VERIFY_FAILED");
            check(Files.exists(summary),
                    "inconclusive check keeps checkpoint: " + transientMode);
            Files.writeString(mode, "ok");
            check(ExtractionFinalization.openRetained(helper, layout, config,
                    null) != null, "retry succeeds after " + transientMode);
        }
        // Proven damage: extraction has to look at the output again.
        for (String damage : new String[]{"GAME_DATA_HASH_MISMATCH",
                "GAME_DATA_MISSING", "GAME_DATA_EXTRA_FILE",
                "TERRAIN_SOURCE_MISSING"}) {
            checkpoint.save();
            Files.writeString(mode, damage);
            check(ExtractionFinalization.openRetained(helper, layout, config,
                    null) == null && !Files.exists(summary),
                    "proven damage clears checkpoint: " + damage);
        }
        Files.writeString(mode, "ok");

        for (int i = 0; i < tools.length; i++) {
            checkpoint.save();
            String original = Files.readString(tools[i]);
            writeExecutable(tools[i], original + "# other build\n");
            check(ExtractionFinalization.openRetained(helper, layout, config,
                    null) == null && !Files.exists(summary),
                    "output of another tool is not reused: " +
                            tools[i].getFileName());
            writeExecutable(tools[i], original);
        }
        checkpoint.save();
        check(ExtractionFinalization.openRetained(helper, layout,
                retainedConfig(layout, "enGB", true, 2, tools), null) == null,
                "output of another locale is not reused");
        checkpoint.save();
        check(ExtractionFinalization.openRetained(helper, layout,
                retainedConfig(layout, "enUS", false, 2, tools), null) == null,
                "output of another build policy is not reused");
        checkpoint.save();
        Files.writeString(summary, "{}\n");
        check(ExtractionFinalization.openRetained(helper, layout, config,
                null) == null && !Files.exists(summary),
                "corrupt checkpoint is dropped, not trusted");

        checkpoint.save();
        Files.writeString(archive, "different archive");
        expectFail(() -> ExtractionFinalization.openRetained(helper, layout,
                config, null), "EXTRACTION_SOURCE_CHANGED");
        check(!Files.exists(summary), "changed source clears checkpoint");
        Files.writeString(archive, "synthetic archive");
        checkpoint.save();
        if (archive.toFile().setReadable(false) &&
                !Files.isReadable(archive)) {
            expectFail(() -> ExtractionFinalization.openRetained(helper,
                    layout, config, null), "EXTRACTION_SOURCE_UNREADABLE");
            check(Files.exists(summary),
                    "unreadable source keeps checkpoint");
        }
        check(archive.toFile().setReadable(true));
        check(ExtractionFinalization.openRetained(helper, layout, config,
                null) != null, "checkpoint usable once source is readable");

        // An undeletable checkpoint must stop extraction, not outlive it.
        Files.delete(summary);
        Files.createDirectories(summary.resolve("blocked"));
        expectFail(() -> ExtractionFinalization.clear(work),
                "FINALIZATION_CLEAR_FAILED");
        assertions++;
    }

    private static void testHelperMonitor(Path tmp) throws Exception {
        Path pidFile = tmp.resolve("monitor-pid");
        Path script = tmp.resolve("monitor-helper.sh");
        writeExecutable(script, "#!/bin/sh\necho $$ > '" + pidFile +
                "'\nexec sleep \"$1\"\n");
        java.util.Map<String, String> env = new java.util.HashMap<>(
                System.getenv());
        int[] polls = new int[1];
        HelperRunner.Result slow = HelperRunner.runProcess(
                Arrays.asList(script.toString(), "3"), env,
                java.time.Duration.ofSeconds(20), null, () -> polls[0]++);
        check(slow.ok() && polls[0] >= 2, "monitor polled while helper runs");
        long begin = System.nanoTime();
        expectFail(() -> HelperRunner.runProcess(
                Arrays.asList(script.toString(), "60"), env,
                java.time.Duration.ofSeconds(60), null, () -> {
                    throw new IOException("EXTRACTION_CANCELLED");
                }), "EXTRACTION_CANCELLED");
        check(System.nanoTime() - begin < 20_000_000_000L,
                "monitor stops helper promptly");
        long pid = Long.parseLong(Files.readString(pidFile).trim());
        check(!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false),
                "stopped helper is gone before the call returns");
        HelperRunner.Result late = HelperRunner.runProcess(
                Arrays.asList(script.toString(), "60"), env,
                java.time.Duration.ofSeconds(2), null, () -> { });
        check(late.timedOut && !late.ok(), "monitored helper still times out");

        String line = "COMPANION_DATA_PROGRESS pass=copy files=1/2 bytes=3/4";
        for (String bad : new String[]{"", line + " ", " " + line,
                line.replace("copy", "other"), line.replace("1/2", "-1/2"),
                line.replace("3/4", "3"), line + "9999999999999999999"}) {
            check(StagingProgress.parse(bad) == null, bad);
        }
        String world = "COMPANION_DB_PROGRESS pass=world files=1/2 " +
                "bytes=3/4";
        check("world".equals(StagingProgress.parse(world).pass) &&
                StagingProgress.parse(world).totalBytes == 4L);
        for (String bad : new String[]{world.replace("DB", "DATA"),
                line.replace("DATA", "DB"), world.replace("world", "worlds"),
                line.replace("copy", "copyx")}) {
            check(StagingProgress.parse(bad) == null, bad);
        }
        Path talker = tmp.resolve("monitor-talker.sh");
        // More progress than the output limit, so keeping it would lose the end.
        writeExecutable(talker, "#!/bin/sh\necho first\ni=0\n" +
                "while [ $i -lt 40000 ]; do echo '" + line + "'; " +
                "i=$((i+1)); done\necho '" + line + " x'\n" +
                "printf 'COMPANION_DATA_STAGE_OK'\n");
        long[] seen = new long[1];
        for (boolean broken : new boolean[]{false, true}) {
            seen[0] = 0L;
            HelperRunner.Result talk = HelperRunner.runProcess(
                    Arrays.asList(talker.toString()), env,
                    java.time.Duration.ofSeconds(60), null,
                    new HelperRunner.Monitor() {
                        @Override
                        public void check() {
                        }

                        @Override
                        public void progress(StagingProgress part) {
                            seen[0] += part.files;
                            if (broken) {
                                throw new IllegalStateException("display");
                            }
                        }
                    });
            check(talk.ok() && seen[0] == 40000L && talk.stdout.equals(
                    "first\n" + line + " x\nCOMPANION_DATA_STAGE_OK"),
                    "progress kept out of the output");
        }
        assertions++;
    }

    private static void testExtractionAvailability() {
        ExtractionAvailability queued = ExtractionAvailability.of(
                ExtractionAvailability.QUEUED, true, "", 0);
        check(!queued.actionEnabled, "queued extraction disabled");
        check(queued.notYetAvailable, "queued extraction flagged");
        check(queued.statusText.contains("not yet available"),
                "queued extraction text");

        ExtractionAvailability blocked = ExtractionAvailability.of(
                ExtractionAvailability.AVAILABLE, false, "", 0);
        check(!blocked.actionEnabled, "available extraction needs prerequisites");
        ExtractionAvailability available = ExtractionAvailability.of(
                ExtractionAvailability.AVAILABLE, true, "", 0);
        check(available.actionEnabled && !available.notYetAvailable,
                "available extraction enabled");

        ExtractionAvailability running = ExtractionAvailability.of(
                ExtractionAvailability.RUNNING, true, "", 42);
        check(!running.actionEnabled && running.showProgress &&
                running.showCancel && running.duplicateStartRejected &&
                running.progressPercent == 42 && !running.indeterminate,
                "running extraction state");
        check(ExtractionAvailability.of(ExtractionAvailability.RUNNING,
                true, "", 250).progressPercent == 100,
                "running extraction progress clamp");
        ExtractionAvailability indeterminate = ExtractionAvailability.of(
                ExtractionAvailability.RUNNING, true, "", -1);
        check(indeterminate.showProgress && indeterminate.indeterminate &&
                indeterminate.progressPercent == -1 &&
                indeterminate.statusText.equals(running.statusText) &&
                !running.statusText.contains("%"),
                "unknown total progress indeterminate");
        check(ExtractionAvailability.progress(running, 30) == running,
                "extraction progress must not regress");
        check(ExtractionAvailability.progress(running, 60)
                .progressPercent == 60, "extraction progress advances");
        ExtractionAvailability recovered = ExtractionAvailability.recover(
                ExtractionAvailability.RUNNING, true, 35);
        check(ExtractionAvailability.FAILED.equals(recovered.state) &&
                !recovered.outputReady && recovered.showRetry &&
                recovered.actionEnabled &&
                "Resume extraction".equals(recovered.actionLabel) &&
                ExtractionAvailability.ACTION_RETRY.equals(
                        recovered.action) &&
                recovered.progressPercent == 35 &&
                recovered.showProgress,
                "interrupted running restored with actionable resume");
        ExtractionAvailability paused = ExtractionAvailability.of(
                ExtractionAvailability.PAUSED, true, "", 42);
        check(paused.paused && paused.actionEnabled && paused.showProgress &&
                !paused.indeterminate && paused.progressPercent == 42 &&
                paused.showCancel &&
                paused.actionLabel.contains("Resume") &&
                paused.statusText.contains("valid partial tiles") &&
                paused.statusText.contains("finished maps"),
                "paused extraction state");
        ExtractionAvailability recoveredPaused =
                ExtractionAvailability.recover(
                        ExtractionAvailability.PAUSED, true);
        check(ExtractionAvailability.PAUSED.equals(recoveredPaused.state) &&
                recoveredPaused.paused,
                "paused extraction preserved across reopen");

        ExtractionAvailability failed = ExtractionAvailability.of(
                ExtractionAvailability.FAILED, true, "corrupt source file", 100);
        check(failed.showRetry && !failed.outputReady &&
                failed.actionEnabled && failed.failureReason.contains("corrupt"),
                "failed extraction state");
        check(failed.statusText.contains("corrupt source file"),
                "failed extraction reason shown");
        check(ExtractionAvailability.ACTION_REPAIR.equals(failed.action) &&
                "Repair the game files".equals(failed.actionLabel) &&
                failed.actionEnabled,
                "failed corrupt source offers repair action");
        ExtractionAvailability lowStorage = ExtractionAvailability.of(
                ExtractionAvailability.FAILED, true,
                "EXTRACTION_STORAGE_LOW stage=maps", 40);
        check(ExtractionAvailability.ACTION_RETRY.equals(
                lowStorage.action) &&
                "Free space, then resume".equals(lowStorage.actionLabel) &&
                lowStorage.actionEnabled,
                "failed low storage offers free-space resume action");
        ExtractionAvailability changedSource = ExtractionAvailability.of(
                ExtractionAvailability.FAILED, false,
                "EXTRACTION_SOURCE_CHANGED", 40);
        check(ExtractionAvailability.ACTION_CHOOSE_SOURCE.equals(
                changedSource.action) &&
                "Choose folder again".equals(changedSource.actionLabel) &&
                changedSource.actionEnabled,
                "failed changed source offers folder chooser");
        ExtractionAvailability cancelled = ExtractionAvailability.of(
                ExtractionAvailability.FAILED, false, "Cancelled", 40);
        check(ExtractionAvailability.FAILED.equals(cancelled.state) &&
                ExtractionAvailability.ACTION_CHOOSE_SOURCE.equals(
                        cancelled.action) &&
                "Choose folder again".equals(cancelled.actionLabel) &&
                cancelled.actionEnabled && !cancelled.showRetry &&
                cancelled.statusText.contains("cancelled") &&
                cancelled.statusText.contains("private source copy"),
                "cancelled extraction explains discarded private staging");
        ExtractionAvailability hotFailure = ExtractionAvailability.of(
                ExtractionAvailability.FAILED, true,
                "EXTRACTION_THERMAL_HOT battery=425 C limit=42.0 C", 0);
        check(ExtractionAvailability.FAILED.equals(hotFailure.state) &&
                hotFailure.actionEnabled &&
                ExtractionAvailability.ACTION_RETRY.equals(
                        hotFailure.action) &&
                "Cool phone, then retry".equals(hotFailure.actionLabel) &&
                hotFailure.statusText.contains("too warm") &&
                hotFailure.statusText.contains("completed maps") &&
                hotFailure.failureReason.startsWith(
                        "EXTRACTION_THERMAL_HOT"),
                "hot extraction failure blocks resume with actionable retry");
        check(!FailureHints.hintFromMessage(
                        "EXTRACTION_THERMAL_HOT battery=425 C limit=42.0 C")
                .isEmpty(),
                "hot extraction failure has a hint");
        ExtractionAvailability retained = ExtractionAvailability.of(
                ExtractionAvailability.FAILED, true,
                "DATA_STAGE_FAILED FINALIZATION_RETAINED: verified extracted " +
                        "files retained", 97);
        check(ExtractionAvailability.FAILED.equals(retained.state) &&
                ExtractionAvailability.ACTION_RETRY.equals(retained.action) &&
                "Retry final staging".equals(retained.actionLabel) &&
                retained.showProgress && !retained.indeterminate &&
                retained.progressPercent == 97 && retained.actionEnabled &&
                retained.statusText.contains("Verified extracted files") &&
                FailureHints.hint("DATA_STAGE_FAILED").contains(
                        "Retry final staging") &&
                FailureHints.hint("DATA_VERIFY_FAILED").contains(
                        "retained") &&
                FailureHints.userMessage(
                        "DATA_VERIFY_FAILED FINALIZATION_RETAINED").contains(
                        "Retry final staging"),
                "retained finalization failure offers final staging retry");
        check(ExtractionAvailability.complete(failed, true).outputReady == false,
                "late completion from failed rejected");
        check(ExtractionAvailability.complete(running, false).outputReady == false,
                "unverified completion rejected");
        ExtractionAvailability completed =
                ExtractionAvailability.complete(running, true);
        check(ExtractionAvailability.COMPLETED.equals(completed.state) &&
                completed.outputReady && !completed.actionEnabled,
                "verified completion publishes output");
        assertions++;
    }

    private static void testExtractionStatusStore(Path tmp) throws Exception {
        Path dir = tmp.resolve("extraction-status");
        Files.createDirectories(dir);
        Path path = dir.resolve("extraction-status.txt");
        ExtractionStatusStore.write(path, ExtractionAvailability.AVAILABLE,
                "");
        ExtractionStatusStore.Stored stored = ExtractionStatusStore.read(path);
        check(stored != null &&
                ExtractionAvailability.AVAILABLE.equals(stored.state) &&
                stored.reason.isEmpty() &&
                ExtractionStatusStore.validRunId(stored.runId) &&
                stored.runSeq >= 1L &&
                ExtractionStatusStore.CONTROL_NONE.equals(stored.control),
                "extraction status available");
        ExtractionStatusStore.write(path, ExtractionAvailability.FAILED,
                "bad\nreason\u0001");
        stored = ExtractionStatusStore.read(path);
        check(stored != null &&
                ExtractionAvailability.FAILED.equals(stored.state) &&
                "badreason".equals(stored.reason),
                "extraction status sanitized reason");
        check(readText(path).split("\n", -1).length <= 8,
                "extraction status bounded lines");
        expectFail(() -> ExtractionStatusStore.write(path, "bogus", ""),
                "EXTRACTION_STATUS_INVALID");
        ExtractionStatusStore.clear(path);
        check(ExtractionStatusStore.read(path) == null,
                "extraction status cleared");
        Files.write(path, ("A".repeat(5000)).getBytes(StandardCharsets.UTF_8));
        expectFail(() -> ExtractionStatusStore.read(path),
                "EXTRACTION_STATUS_UNSAFE");
        Files.write(path, "available\nextra\nmore\n"
                .getBytes(StandardCharsets.UTF_8));
        expectFail(() -> ExtractionStatusStore.read(path),
                "EXTRACTION_STATUS_INVALID");
        Path link = dir.resolve("status-link");
        Files.createSymbolicLink(link, path);
        expectFail(() -> ExtractionStatusStore.read(link),
                "EXTRACTION_STATUS_UNSAFE");
        expectFail(() -> ExtractionStatusStore.write(link,
                ExtractionAvailability.AVAILABLE, ""), "SYMLINK_REJECTED");
        expectFail(() -> ExtractionStatusStore.clear(link),
                "EXTRACTION_STATUS_UNSAFE");
        assertions++;
    }

    private static void testExtractionStop() throws Exception {
        for (int i = 0; i < 1000; i++) {
            ExtractionStop stop = new ExtractionStop();
            check(!stop.stopRequested() && !stop.pauseRequested() &&
                    !stop.cancelRequested(), "stop initial");
            check(stop.pause() && stop.pauseRequested() &&
                    stop.stopRequested() && !stop.cancelRequested(),
                    "stop pause once");
            check(!stop.pause(), "stop pause idempotent");
            stop.cancel();
            check(stop.cancelRequested() && !stop.pauseRequested() &&
                    stop.stopRequested(), "stop cancel overrides pause");
            ExtractionStop reverse = new ExtractionStop();
            reverse.cancel();
            check(!reverse.pause() && reverse.cancelRequested() &&
                    !reverse.pauseRequested(), "stop pause cannot override cancel");
            reverse.reset();
            check(!reverse.stopRequested() && reverse.reason() ==
                    ExtractionStop.NONE, "stop reset");
        }
        assertions++;
    }

    private static void testOfflineSetup(Path tmp) throws Exception {
        RuntimeAssets.Source unusedSource = new RuntimeAssets.Source() {
            @Override
            public List<String> listFiles() throws IOException {
                throw new IOException("SOURCE_USED");
            }

            @Override
            public InputStream open(String path) throws IOException {
                throw new IOException("SOURCE_USED");
            }
        };
        CompanionLayout existing = new CompanionLayout(
                tmp.resolve("offline-existing"));
        existing.ensureLayout();
        byte[] sentinel = "keep".getBytes(StandardCharsets.UTF_8);
        Path damagedDbFile = existing.dbDataDir().resolve("ibdata1");
        Files.write(damagedDbFile, sentinel);
        OfflineSetup.Result kept = OfflineSetup.ensureDatabase(existing,
                tmp.resolve("missing-native-libs"), unusedSource, null, null);
        check(kept.existing && !kept.initialized &&
                kept.summary.contains("left untouched"),
                "offline setup preserves existing database evidence");
        check(Arrays.equals(sentinel, Files.readAllBytes(damagedDbFile)),
                "offline setup leaves damaged database bytes unchanged");
        CompanionLayout fresh = new CompanionLayout(
                tmp.resolve("offline-fresh"));
        expectFail(() -> OfflineSetup.ensureDatabase(fresh,
                tmp.resolve("missing-native-libs"), unusedSource, null,
                () -> {
                    throw new IOException("OFFLINE_CANCELLED");
                }), "OFFLINE_CANCELLED");
        expectFail(() -> OfflineSetup.ensureDatabase(fresh, null,
                unusedSource, null, null), "OFFLINE_SETUP_ARGUMENT_NULL");
        assertions++;
    }

    /** Tiles from+1..to of one map, all generated, one report each. */
    private static ExtractionProgress mmapTiles(ExtractionProgress p, int map,
            int from, int to, int mapTiles, int before, int all, long millis) {
        for (int tile = from + 1; tile <= to; tile++) {
            p = p.mmapProgress(map, tile, mapTiles, tile, 0, 0, 0, 2,
                    before + tile, all, 0, false, millis,
                    p.updatedAtMillis + millis, 2L * 1024L * 1024L * 1024L,
                    ExtractionProgress.UNKNOWN_TEMPERATURE);
        }
        return p;
    }

    /**
     * One extraction as the engine and the service report it. Every new tile
     * takes one second, so the time that is left is known exactly.
     */
    private static final class EvenPace {
        private static final int[] MAPS = {400, 300, 500, 800};
        private final Path file;
        private ExtractionProgress p;
        private long wall = 1_000_000L;
        private int saved;
        private int runs;
        private int workers = 2;
        private int shown;

        EvenPace(Path file) {
            this.file = file;
            p = ExtractionProgress.initial("0123456789abcdef", 1L, wall,
                    1L << 33).withWorkers(workers, false);
        }

        /** The process ends without notice and is started hours later. */
        EvenPace restart(int nextWorkers) throws Exception {
            ExtractionProgress.write(file, p);
            wall += 3L * 3600_000L;
            runs++;
            workers = nextWorkers;
            p = ExtractionProgress.read(file).resumedRun(
                    "fedcba987654321" + runs, runs + 1L, wall, 1L << 33, 300,
                    "Resuming", nextWorkers);
            check(p.etaSeconds == -1 &&
                    p.etaText().startsWith("Recalculating"),
                    "no estimate right after a restart");
            return this;
        }

        /** Until that many tiles are finished; millis for each new one. */
        void run(int stop, long millis) {
            for (String stage : new String[]{"validation", "tables", "maps",
                    "coverage", "vmaps"}) {
                p = p.advanceDelta(stage, 1, 1, 2000L, wall += 2000L,
                        runs > 0);
            }
            p = p.advanceDelta("mmaps", 0, MAPS.length, 0L, wall, false);
            shown = 0;
            int all = 0;
            for (int tiles : MAPS) {
                all += tiles;
            }
            int before = 0;
            int reusedBefore = 0;
            for (int map = 0; map < MAPS.length; map++) {
                int tiles = MAPS[map];
                if (before + tiles <= saved) {
                    // Checking a finished map; a quarter of it is empty.
                    p = p.activityDelta(5000L, wall += 5000L, 1L << 33, 300);
                    reusedBefore += tiles - tiles / 4;
                    p = p.mmapProgress(map, tiles, tiles, 0, tiles / 4,
                            tiles - tiles / 4, map, MAPS.length,
                            before + tiles, all, reusedBefore, true, 500L,
                            wall += 500L, 1L << 33, 300);
                    check(p.etaSeconds == -1,
                            "no estimate while saved maps are checked");
                    before += tiles;
                    p = p.advanceDelta("mmaps", map + 1, MAPS.length, 0L,
                            wall, true);
                    continue;
                }
                p = p.mmapProgress(map, 0, tiles, 0, 0, 0, map, MAPS.length,
                        before, all, reusedBefore, false, 100L, wall += 100L,
                        1L << 33, 300);
                int generated = 0;
                int empty = 0;
                int reused = 0;
                for (int tile = 1; tile <= tiles; tile++) {
                    boolean old = before + tile <= saved;
                    long delta = old ? 10L : millis;
                    if (old) {
                        reused++;
                    } else if (tile % 4 == 0) {
                        empty++;
                    } else {
                        generated++;
                    }
                    p = p.mmapProgress(map, tile, tiles, generated, empty,
                            reused, map, MAPS.length, before + tile, all,
                            reusedBefore + reused, false, delta,
                            wall += delta, 1L << 33, 300);
                    int left = all - Math.max(saved, before + tile);
                    if (p.etaSeconds >= 0) {
                        shown++;
                        long seconds = left * millis / 1000L;
                        check(Math.abs(p.etaSeconds - seconds) <=
                                2 + seconds / 100, "run " + (runs + 1) +
                                " tile " + (before + tile) + ": " +
                                p.etaSeconds + " instead of " + seconds);
                    }
                    if (before + tile == stop) {
                        saved = stop;
                        return;
                    }
                }
                before += tiles;
                reusedBefore += reused;
                p = p.advanceDelta("mmaps", map + 1, MAPS.length, 0L, wall,
                        false);
            }
        }
    }

    /** The line below the button over a whole run, as the app calls it. */
    private static void testExtractionNote() {
        String running = ExtractionAvailability.RUNNING;
        // Start or Resume: the tap, the wait for the service, the run.
        check(ExtractionNote.next("", running, false) == null);
        check(ExtractionNote.next(ExtractionNote.STARTING, running,
                false) == null);
        check(ExtractionNote.RUNNING.equals(ExtractionNote.next(
                ExtractionNote.STARTING, running, true)));
        check(ExtractionNote.next(ExtractionNote.RUNNING, running,
                true) == null);
        check(ExtractionNote.RUNNING.contains("continues in the background"));
        // Opened again while it runs: there is no note yet.
        check(ExtractionNote.RUNNING.equals(ExtractionNote.next("", running,
                true)));
        check(ExtractionNote.RUNNING.equals(ExtractionNote.next(null,
                running, true)));
        // Paused, interrupted, failed, completed or cancelled. The service
        // still counts as running while it reports its last state.
        for (String state : new String[] {ExtractionAvailability.PAUSED,
                ExtractionAvailability.FAILED,
                ExtractionAvailability.COMPLETED,
                ExtractionAvailability.AVAILABLE,
                ExtractionAvailability.QUEUED}) {
            for (boolean service : new boolean[] {true, false}) {
                check("".equals(ExtractionNote.next(ExtractionNote.STARTING,
                        state, service)));
                check("".equals(ExtractionNote.next(ExtractionNote.RUNNING,
                        state, service)));
                check(ExtractionNote.next("", state, service) == null);
            }
        }
        // Errors and other answers are never replaced or removed.
        for (String state : new String[] {running,
                ExtractionAvailability.FAILED,
                ExtractionAvailability.PAUSED}) {
            check(ExtractionNote.next("Extraction failed: disk full", state,
                    true) == null);
        }

        long seen = 1_766_620_000_000L;
        AppEnd before = new AppEnd(seen - 60_000L, 4, 0, 100, 1L, "");
        AppEnd memory = new AppEnd(seen + 2_000L, 3, 0, 125, 1L, "");
        AppEnd later = new AppEnd(seen + 900_000L, 10, 0, 100, 1L, "");
        String cause = ExtractionNote.interruption(
                Arrays.asList(later, memory, before), seen);
        check(cause.startsWith(
                "Android ended the app because memory ran low ("));
        check(cause.endsWith(")."));
        // The last report may be a few seconds younger than the end.
        check(ExtractionNote.interruption(Arrays.asList(new AppEnd(
                seen - 4_000L, 2, 9, 125, 1L, "")), seen).startsWith(
                "The app was killed by signal 9 ("));
        check(ExtractionNote.interruption(Arrays.asList(before), seen)
                .startsWith("Android has no record of the reason"));
        check(ExtractionNote.interruption(Arrays.asList(memory), 0L)
                .equals("The reason is not known."));
        for (int reason = 0; reason < 20; reason++) {
            String text = new AppEnd(seen, reason, 0, 0, 0L, "").sentence();
            check(text.length() > 10 && !text.endsWith("."));
        }

        ExtractionAvailability shown = ExtractionAvailability.of(
                ExtractionAvailability.FAILED, true,
                ExtractionAvailability.INTERRUPTED + ": " + cause, 41);
        check(shown.statusText.contains(cause + " Completed stages and " +
                "finished maps are saved"));
        check("Resume extraction".equals(shown.actionLabel));
        check(shown.actionEnabled && shown.progressPercent == 41);
        check(shown.interrupted() && !ExtractionAvailability.of(running, true,
                "", 1).interrupted());
        // Only the extractor was ended; its own failures stay failures.
        for (int code : new int[] {137, 143}) {
            ExtractionAvailability ended = ExtractionAvailability.of(
                    ExtractionAvailability.FAILED, true,
                    "EXTRACTION_TOOL_FAILED stage=mmap_1 rc=" + code, 41);
            check(ended.interrupted() && ended.progressPercent == 41 &&
                    "Resume extraction".equals(ended.actionLabel) &&
                    ended.statusText.startsWith("Extraction interrupted " +
                            "before completion. The program that builds") &&
                    ended.statusText.contains("finished maps are saved") &&
                    !ended.statusText.contains("EXTRACTION_TOOL_FAILED") &&
                    ended.failureReason.endsWith("rc=" + code));
        }
        for (String own : new String[] {
                "EXTRACTION_TOOL_FAILED stage=mmap_1 rc=1",
                "EXTRACTION_TOOL_FAILED stage=mmap_1 rc=139",
                "EXTRACTION_TOOL_FAILED stage=mmap_1 rc=1370"}) {
            ExtractionAvailability failed = ExtractionAvailability.of(
                    ExtractionAvailability.FAILED, true, own, 41);
            check(!failed.interrupted() && failed.statusText.equals(
                    "Extraction failed: " + own));
        }
        check(ExtractionAvailability.recover(running, true).statusText
                .startsWith("Extraction interrupted before completion. " +
                        "Completed stages"));
    }

    private static void testExtractionGate() {
        ExtractionGate gate = new ExtractionGate();
        check(!gate.busy(false, 0L) && gate.busy(true, 0L));
        check(!gate.busy(false, 5L), "nothing is remembered");
        // From the tap to the first word of the service, but not for ever.
        gate.asked(1_000L);
        check(gate.busy(false, 1_000L) && gate.busy(false, 15_999L) &&
                !gate.busy(false, 16_000L) && !gate.busy(false, 999L));
        gate.answered();
        check(!gate.busy(false, 1_001L) && gate.busy(true, 1_001L));
    }

    /** The wish that the server runs outlives the app, within limits. */
    private static void testDesiredRun(Path tmp) throws Exception {
        Path files = Files.createDirectories(tmp.resolve("wish"));
        CompanionLayout layout = new CompanionLayout(files);
        layout.ensureLayout();
        long hour = DesiredRun.WINDOW_MS;
        check(DesiredRun.read(layout) == null);
        check(!DesiredRun.allowRestart(layout, 1L), "no wish, no restart");
        check(DesiredRun.countFailure(layout) == 0);
        check("server_wanted=no\n".equals(DesiredRun.report(layout, 1L)));
        DesiredRun.stable(layout);
        check(DesiredRun.read(layout) == null, "counting makes no wish");

        DesiredRun.begin(layout, 1000L);
        DesiredRun wish = DesiredRun.read(layout);
        check(wish.sinceMillis == 1000L && wish.failures == 0 &&
                wish.restarts.isEmpty() && wish.lastStartMillis() == 1000L);
        for (long now : new long[]{2000L, 3000L, 4000L}) {
            check(DesiredRun.allowRestart(layout, now), "restart " + now);
        }
        check(!DesiredRun.allowRestart(layout, 5000L), "three in an hour");
        check(!DesiredRun.allowRestart(layout, 100L),
                "a clock set back grants none");
        check(DesiredRun.countFailure(layout) == 1 &&
                DesiredRun.countFailure(layout) == 2);
        wish = DesiredRun.read(layout);
        check(wish.restarts.equals(Arrays.asList(2000L, 3000L, 4000L)) &&
                wish.failures == 2 && wish.lastStartMillis() == 4000L &&
                wish.sinceMillis == 1000L);
        DesiredRun.stable(layout);
        wish = DesiredRun.read(layout);
        check(wish.failures == 0 && wish.restarts.size() == 3,
                "running for a while forgives failures, not restarts");
        DesiredRun.keep(layout, 9000L);
        check(DesiredRun.read(layout).sinceMillis == 1000L,
                "an attach is no new wish");
        check(DesiredRun.report(layout, 5000L).equals("server_wanted=yes " +
                "since=1970-01-01T00:00:01Z\nautomatic_restarts_last_hour=" +
                "3/3 failed_starts=0\nautomatic_restart=1970-01-01T00:00:02Z" +
                "\nautomatic_restart=1970-01-01T00:00:03Z\n" +
                "automatic_restart=1970-01-01T00:00:04Z\n"));
        check(DesiredRun.allowRestart(layout, 2000L + hour),
                "the first one is an hour ago");
        check(!DesiredRun.allowRestart(layout, 2001L + hour));
        check(DesiredRun.read(layout).restarts.equals(Arrays.asList(3000L,
                4000L, 2000L + hour)));

        ServerLifecycle.markManualStop(layout);
        check(DesiredRun.read(layout) == null && !DesiredRun.allowRestart(
                layout, 9L * hour), "a manual stop wins");
        DesiredRun.keep(layout, 9L * hour);
        ServerLifecycle.clearManualStop(layout);
        check(DesiredRun.read(layout).sinceMillis == 1000L);
        DesiredRun.begin(layout, 9L * hour);
        check(DesiredRun.read(layout).restarts.isEmpty(), "a tap is new");
        DesiredRun.clear(layout);
        DesiredRun.clear(layout);
        check(DesiredRun.read(layout) == null);
        DesiredRun.keep(layout, 7L);
        check(DesiredRun.read(layout).sinceMillis == 7L);
        Path file = layout.stateDir().resolve("desired-run.txt");
        check(Files.getPosixFilePermissions(file).size() == 2, "private");
        Path other = files.resolve("other");
        Files.move(file, other);
        Files.createSymbolicLink(file, other);
        check(DesiredRun.read(layout) == null, "a link is no wish");
        expectFail(() -> DesiredRun.begin(layout, 1L), "SYMLINK");
        check(Files.readAllLines(other).contains("since=7"));

        // What Home says.
        long now = 9L * hour;
        check(BatteryGuide.keepRunning(BatteryGuide.Mode.UNRESTRICTED, null,
                false, now).isEmpty(), "nothing to do, nothing said");
        check(BatteryGuide.keepRunning(BatteryGuide.Mode.OPTIMIZED, null,
                false, now).startsWith("Now: optimized."));
        String lost = BatteryGuide.keepRunning(BatteryGuide.Mode.UNRESTRICTED,
                null, true, now);
        check(lost.startsWith("Now: unrestricted.") &&
                lost.contains("No app can rule that out."), lost);
        Files.delete(file);
        DesiredRun.begin(layout, now);
        DesiredRun.allowRestart(layout, now);
        check(BatteryGuide.keepRunning(BatteryGuide.Mode.UNRESTRICTED,
                DesiredRun.read(layout), false, now).startsWith("The phone " +
                "ended this app once within the last hour."));
        DesiredRun.allowRestart(layout, now + 1L);
        check(BatteryGuide.keepRunning(BatteryGuide.Mode.UNRESTRICTED,
                DesiredRun.read(layout), false, now + 2L).startsWith("The " +
                "phone ended this app 2 times within the last hour."));
    }

    private static void testAfterAppEnd() {
        String[][] cases = {
                // state, class, identity, verified, safe, persisted, answer
                {"running", "none", "verified", "1", "0", "running", "ATTACH"},
                {"running", "none", "verified", "0", "0", "running",
                        "UNCLEAR"},
                {"running", "telemetry_stale", "verified", "1", "0", "running",
                        "UNCLEAR"},
                {"stopped", "none", "none", "0", "0", "", "ENDED"},
                {"starting", "none", "verified", "1", "0", "starting",
                        "UNCLEAR"},
                {"unknown", "", "", "0", "0", "", "UNCLEAR"},
                {"", "", "", "0", "0", "", "UNCLEAR"},
                {"degraded", "identity_lost", "dead", "0", "1", "running",
                        "RESTART"},
                {"degraded", "identity_lost", "mismatch", "0", "1",
                        "degraded", "RESTART"},
                {"degraded", "identity_lost", "zombie", "0", "1", "running",
                        "RESTART"},
                {"degraded", "identity_lost", "dead", "0", "0", "running",
                        "UNCLEAR"},
                {"degraded", "identity_lost", "unreadable", "0", "1",
                        "running", "UNCLEAR"},
                {"degraded", "identity_lost", "dead", "1", "1", "running",
                        "UNCLEAR"},
                {"degraded", "identity_lost", "dead", "0", "1", "starting",
                        "OWNER"},
                {"degraded", "identity_lost", "dead", "0", "1", "stopping",
                        "OWNER"},
                {"degraded", "identity_lost", "dead", "0", "1", "stopped",
                        "UNCLEAR"},
                {"degraded", "service", "verified", "1", "1", "degraded",
                        "RESTART"},
                {"degraded", "service", "verified", "1", "0", "degraded",
                        "UNCLEAR"},
                {"degraded", "service", "verified", "0", "1", "degraded",
                        "UNCLEAR"},
                {"degraded", "telemetry_stale", "verified", "1", "1",
                        "running", "UNCLEAR"}};
        for (String[] one : cases) {
            check(one[6].equals(ServerLifecycle.afterAppEnd(one[0], one[1],
                    one[2], "1".equals(one[3]), "1".equals(one[4]), one[5])
                    .name()), String.join(" ", one));
        }
        for (int reason = 0; reason <= 16; reason++) {
            check(new AppEnd(1L, reason, 0, 0, 0L, "").byOwner() ==
                    (reason == 10 || reason == 11), "reason " + reason);
        }
        for (String code : new String[]{"RESTART_LIMIT", "RESTART_UNCLEAR",
                "RESTART_CUT_OFF", "RESTART_REFUSED", "RESTART_STOPPED",
                "RESTART_BY_OWNER"}) {
            String text = FailureHints.userMessage(code);
            check(text.length() > 40 && !text.contains(code), code);
        }
    }

    private static void testPressureLog(Path tmp) throws Exception {
        CompanionLayout layout = new CompanionLayout(
                Files.createDirectories(tmp.resolve("pressure")));
        layout.ensureLayout();
        check(PressureLog.report(layout).isEmpty());
        PressureLog log = new PressureLog(layout);
        for (int i = 1; i <= 70; i++) {
            log.add(layout, i * 1000L, "importance=125 n=" + i);
        }
        Path file = layout.stateDir().resolve("pressure-log.txt");
        check(Files.readAllLines(file).size() == 60);
        String[] shown = PressureLog.report(layout).split("\n");
        check(shown.length == 12 && ("pressure=1970-01-01T00:01:10Z " +
                "importance=125 n=70").equals(shown[11]), shown[11]);
        // The next app adds to what the last one left.
        new PressureLog(layout).add(layout, 71000L, "a/b\nc \u00e9");
        check(Files.readAllLines(file).size() == 60);
        check(PressureLog.report(layout).endsWith(
                "pressure=1970-01-01T00:01:11Z a_b_c _\n"));
        Path other = layout.stateDir().resolve("other");
        Files.move(file, other);
        Files.createSymbolicLink(file, other);
        check(PressureLog.report(layout).isEmpty(), "no link is read");
        expectFail(() -> log.add(layout, 1L, "x"), "SYMLINK");
        check(Files.readAllLines(other).size() == 60);

        Path proc = Files.createDirectories(tmp.resolve("proc"));
        Files.createDirectories(proc.resolve("self"));
        for (String[] one : new String[][]{{"12", "org.loa.app", "0", "51200"},
                {"40", "lib world", "-800", "2097152"}}) {
            Path process = Files.createDirectories(proc.resolve(one[0]));
            Files.write(process.resolve("status"), ("Name:\t" + one[1] +
                    "\nVmRSS:\t  " + one[3] + " kB\n").getBytes(
                    StandardCharsets.UTF_8));
            Files.write(process.resolve("oom_score_adj"),
                    (one[2] + "\n").getBytes(StandardCharsets.UTF_8));
        }
        Files.createDirectories(proc.resolve("77"));
        check("lib_world:-800:2048,org.loa.app:0:50".equals(
                PressureLog.processes(proc)), PressureLog.processes(proc));
        check("unreadable".equals(PressureLog.processes(
                tmp.resolve("no-proc"))));
        check(PressureLog.processes(Paths.get("/proc")).contains(":"),
                "the real one works");
    }

    /** The part of the helper that holds the locks, played by a script. */
    private static Path holdHelper(Path dir, String answer) throws Exception {
        Path script = Files.createTempFile(dir, "hold", ".sh");
        Files.write(script, ("#!/bin/sh\n[ \"$1\" = hold ] || exit 9\n" +
                "[ -f \"$COMPANION_BACKEND_CONFIG\" ] || exit 8\n" + answer +
                "\n").getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(script,
                PosixFilePermissions.fromString("rwx------"));
        return script;
    }

    private static void refusedLine(CompanionLayout layout,
                                    ConfigFiles.Opened opened, String text,
                                    StoppedHold hold, int line, String part)
            throws Exception {
        Path file = layout.configDir().resolve(opened.kind.fileName);
        byte[] before = Files.readAllBytes(file);
        try {
            ConfigFiles.save(layout, opened, text, hold);
            check(false, "saved: " + part);
        } catch (ConfigFiles.Problem exc) {
            check(exc.line == line && exc.getMessage().contains(part),
                    exc.line + " " + exc.getMessage());
            check(!exc.getMessage().contains("s3cret"));
        }
        check(Arrays.equals(before, Files.readAllBytes(file)));
    }

    private static void testConfigFiles(Path tmp) throws Exception {
        CompanionLayout layout = new CompanionLayout(
                Files.createTempDirectory(tmp, "config-files"));
        layout.ensureLayout();
        for (ConfigFiles.Kind kind : ConfigFiles.Kind.values()) {
            check(!ConfigFiles.available(layout, kind));
            expectFail(() -> ConfigFiles.open(layout, kind),
                    "CONFIG_MISSING");
        }
        FileModes.writeAtomic(layout.backendConfig(), "x\n");
        Path helper = holdHelper(tmp, "echo COMPANION_STOPPED_HELD; " +
                "cat > /dev/null");
        for (String[] refusal : new String[][]{
                {"echo CODE=RUNTIME_NOT_STOPPED >&2; exit 1",
                        "RUNTIME_NOT_STOPPED"},
                {"echo CODE=RECOVERY_BUSY >&2; echo DETAIL=x >&2; exit 1",
                        "RECOVERY_BUSY"},
                {"exit 0", "RUNTIME_STATE_UNKNOWN"},
                {"echo hello; cat", "RUNTIME_STATE_UNKNOWN"}}) {
            Path other = holdHelper(tmp, refusal[0]);
            expectFail(() -> StoppedHold.acquire(other,
                    layout.backendConfig()), refusal[1]);
        }

        // Comments, blank lines, odd spacing and the missing last line end.
        String login = "LoginDatabaseInfo = \".;/s;loa_1;s3cret;auth\"";
        String text = "# Kept as it is \u00e9\n\n[worldserver]\n" +
                "BindIP = \"127.0.0.1\"\n  Rate.XP.Kill=1   \n\n\n" +
                "; other comment\n\tWorldServerPort = 8085\n" + login +
                "\nMySQLExecutable = \"/old/libmariadb_cli.so\"\n" +
                "Motd = \"a = b\"";
        ConfigFiles.Kind world = ConfigFiles.Kind.WORLD;
        Path file = layout.configDir().resolve(world.fileName);
        Path history = layout.stateDir().resolve("config-history");
        for (String ends : new String[]{"\n", "\r\n"}) {
            byte[] bytes = text.replace("\n", ends).getBytes(
                    StandardCharsets.UTF_8);
            FileModes.writeAtomic(file, bytes);
            Files.setPosixFilePermissions(file,
                    PosixFilePermissions.fromString("rw-------"));
            ConfigFiles.Opened opened = ConfigFiles.open(layout, world);
            check(!opened.text.contains("s3cret") &&
                    !opened.text.contains("loa_1") &&
                    !opened.text.contains("\r") &&
                    opened.text.contains(ConfigFiles.HIDDEN) &&
                    opened.text.split("\n", -1).length == 12, opened.text);
            int kept = ConfigFiles.versions(layout, world).size();
            StoppedHold hold = StoppedHold.acquire(helper,
                    layout.backendConfig());
            check(!ConfigFiles.save(layout, opened, opened.text, hold),
                    "nothing changed");
            check(ConfigFiles.versions(layout, world).size() == kept);
            check(ConfigFiles.save(layout, opened, opened.text.replace(
                    "Kill=1 ", "Kill=3 "), hold));
            check(Arrays.equals(Files.readAllBytes(file), text.replace(
                    "Kill=1 ", "Kill=3 ").replace("\n", ends).getBytes(
                    StandardCharsets.UTF_8)), "only that changed");
            List<ConfigFiles.Version> versions = ConfigFiles.versions(layout,
                    world);
            check(versions.size() == kept + 1 && Arrays.equals(bytes,
                    Files.readAllBytes(history.resolve(
                            versions.get(0).name))), "the former is kept");
            check("rw-------".equals(PosixFilePermissions.toString(
                    Files.getPosixFilePermissions(history.resolve(
                            versions.get(0).name)))) &&
                    "rwx------".equals(PosixFilePermissions.toString(
                            Files.getPosixFilePermissions(history))));
            // The text on the screen is of the file before that change.
            expectFail(() -> ConfigFiles.save(layout, opened, opened.text +
                    "\nx=1", hold), "CONFIG_CHANGED_MEANWHILE");
            expectFail(() -> ConfigFiles.restore(layout, opened,
                    versions.get(0), hold), "CONFIG_CHANGED_MEANWHILE");
            hold.close();
            // The server may run again: nothing is written any more.
            ConfigFiles.Opened now = ConfigFiles.open(layout, world);
            byte[] last = Files.readAllBytes(file);
            expectFail(() -> ConfigFiles.save(layout, now, now.text +
                    "\nx=1", hold), "RUNTIME_HOLD_LOST");
            check(Arrays.equals(last, Files.readAllBytes(file)));
        }

        FileModes.writeAtomic(file, text);
        ConfigFiles.Opened opened = ConfigFiles.open(layout, world);
        String shown = opened.text;
        StoppedHold hold = StoppedHold.acquire(helper,
                layout.backendConfig());
        refusedLine(layout, opened, shown.replace("127.0.0.1", "0.0.0.0"),
                hold, 4, "BindIP is kept by the app");
        refusedLine(layout, opened, shown.replace("8085", "8086"), hold, 9,
                "the ports are in Settings");
        refusedLine(layout, opened, shown.replace(ConfigFiles.HIDDEN,
                "\"x\""), hold, 10, "LoginDatabaseInfo is kept");
        refusedLine(layout, opened, shown.replace("\tWorldServerPort = 8085\n",
                ""), hold, 0, "WorldServerPort is missing");
        refusedLine(layout, opened, shown + "\nbindip = \"0.0.0.0\"", hold,
                13, "bindip is there twice");
        refusedLine(layout, opened, shown + "\nSOAP.Enabled = 1", hold, 13,
                "SOAP.Enabled is kept by the app");
        refusedLine(layout, opened, shown + "\nWorldDatabaseInfo = \"\"",
                hold, 13, "WorldDatabaseInfo is kept by the app");
        refusedLine(layout, opened, shown + "\n[more]\nRa.Enable = 1", hold,
                13, "exactly one section");
        refusedLine(layout, opened, shown.replace("[worldserver]", "[x]"),
                hold, 3, "[worldserver]");
        refusedLine(layout, opened, shown.replace("[worldserver]", "#"),
                hold, 4, "before the section");
        refusedLine(layout, opened, shown + "\nRate.XP.Kill = 2", hold, 13,
                "Rate.XP.Kill is there twice");
        refusedLine(layout, opened, shown + "\nhello", hold, 13,
                "is no setting");
        refusedLine(layout, opened, shown + "\nx = \u0001", hold, 13,
                "not text");
        refusedLine(layout, opened, "", hold, 0, "[worldserver] is missing");
        expectFail(() -> ConfigFiles.save(layout, opened, shown + "\n#" +
                new String(new char[ConfigFiles.MAX_BYTES]).replace('\0',
                        'x'), hold), "CONFIG_TOO_LARGE");

        // An earlier version comes back with the lines of the app of today.
        check(ConfigFiles.save(layout, opened, shown.replace("Kill=1 ",
                "Kill=9 "), hold));
        CompanionOperations.rebaseClient(layout, fakeClientFor(layout, tmp));
        String today = new String(Files.readAllBytes(file),
                StandardCharsets.UTF_8);
        check(today.contains("Kill=9 ") && !today.contains("/old/") &&
                today.contains("s3cret"), "an update keeps what was edited");
        ConfigFiles.Opened again = ConfigFiles.open(layout, world);
        check(ConfigFiles.restore(layout, again, ConfigFiles.versions(layout,
                world).get(0), hold));
        check(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)
                .equals(today.replace("Kill=9 ", "Kill=1 ")));

        // Not more than ten, and only files with such a name. Halves of
        // writes that were cut off do not stay.
        Path half = layout.configDir().resolve(".tmp-1.tmp");
        Path fresh = history.resolve(".tmp-2.tmp");
        Files.write(half, new byte[1]);
        Files.write(fresh, new byte[1]);
        Files.setLastModifiedTime(half, java.nio.file.attribute.FileTime
                .fromMillis(1L));
        for (int i = 0; i < 14; i++) {
            ConfigFiles.Opened next = ConfigFiles.open(layout, world);
            check(ConfigFiles.save(layout, next, next.text + "\n# " + i,
                    hold));
        }
        List<ConfigFiles.Version> versions = ConfigFiles.versions(layout,
                world);
        check(!Files.exists(half) && Files.exists(fresh));
        check(versions.size() == ConfigFiles.KEPT_VERSIONS &&
                versions.get(0).millis > versions.get(9).millis);
        Path link = history.resolve(world.fileName + ".20200101-000000-000");
        Files.createSymbolicLink(link, file);
        Files.write(history.resolve(world.fileName + ".old"), new byte[1]);
        check(ConfigFiles.versions(layout, world).size() == 10);
        ConfigFiles.Opened last = ConfigFiles.open(layout, world);
        expectFail(() -> ConfigFiles.restore(layout, last,
                new ConfigFiles.Version(world, world.fileName + ".old", 1L),
                hold), "CONFIG_VERSION_INVALID");
        expectFail(() -> ConfigFiles.restore(layout, last,
                new ConfigFiles.Version(world, link.getFileName().toString(),
                        1L), hold), "SYMLINK_REJECTED");

        // The change of the ports that was interrupted comes first.
        Path journal = layout.stateDir().resolve("port-sync.journal");
        Files.write(journal, new byte[1]);
        expectFail(() -> ConfigFiles.save(layout, last, last.text + "\n#",
                hold), "PORT_SYNC_PENDING");
        Files.delete(journal);
        // Bytes that are no UTF-8 survive, and what cannot be stored is told.
        FileModes.writeAtomic(file, (text + "\n# \u00fc").getBytes(
                StandardCharsets.ISO_8859_1));
        ConfigFiles.Opened latin = ConfigFiles.open(layout, world);
        refusedLine(layout, latin, latin.text + "\u4e00", hold, 0,
                "cannot hold");
        check(ConfigFiles.save(layout, latin, latin.text + "\n#", hold));
        check(new String(Files.readAllBytes(file),
                StandardCharsets.ISO_8859_1).equals(text + "\n# \u00fc\n#"));
        hold.close();
        // No link and nothing beside the two files.
        Files.move(file, layout.configDir().resolve("elsewhere"));
        Files.createSymbolicLink(file, layout.configDir().resolve(
                "elsewhere"));
        check(!ConfigFiles.available(layout, world));
        expectFail(() -> ConfigFiles.open(layout, world), "SYMLINK_REJECTED");
    }

    /** The client of a newer installation, and the other file it needs. */
    private static Path fakeClientFor(CompanionLayout layout, Path tmp)
            throws Exception {
        FileModes.writeAtomic(layout.configDir().resolve("authserver.conf"),
                "[authserver]\nMySQLExecutable = " +
                        "\"/old/libmariadb_cli.so\"\n");
        Path client = Files.createTempDirectory(tmp, "new-libs").resolve(
                "libmariadb_cli.so");
        Files.write(client, "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(client,
                PosixFilePermissions.fromString("rwx------"));
        return client;
    }

    private static void testBatteryGuide(Path tmp) throws Exception {
        BatteryGuide.Mode free = BatteryGuide.mode(true, false);
        BatteryGuide.Mode usual = BatteryGuide.mode(false, false);
        BatteryGuide.Mode blocked = BatteryGuide.mode(false, true);
        check(free == BatteryGuide.Mode.UNRESTRICTED);
        check(usual == BatteryGuide.Mode.OPTIMIZED);
        check(blocked == BatteryGuide.Mode.RESTRICTED);
        check(BatteryGuide.mode(true, true) == BatteryGuide.Mode.RESTRICTED);
        for (boolean seen : new boolean[] {true, false}) {
            for (boolean interrupted : new boolean[] {true, false}) {
                check(!BatteryGuide.offer(free, seen, interrupted));
                check(BatteryGuide.offer(blocked, seen, interrupted));
                check(BatteryGuide.offer(usual, seen, interrupted) ==
                        (!seen || interrupted));
            }
        }
        String text = BatteryGuide.beforeSetup();
        for (String part : new String[]{"Unrestricted",
                "Allow background activity", "for this app only",
                "interrupts the setup", "disconnects you",
                "switch to the game", "more battery", "too hot"}) {
            check(text.contains(part), part);
        }
        check(BatteryGuide.manualSteps().contains(AppIdentity.title()) &&
                BatteryGuide.manualSteps().contains("manufacturers"));
        CompanionLayout layout = new CompanionLayout(
                Files.createTempDirectory(tmp, "battery-guide"));
        check(!BatteryGuide.seen(layout));
        BatteryGuide.saveSeen(layout);
        check(BatteryGuide.seen(layout));
        BatteryGuide.saveSeen(layout);
        Path file = layout.stateDir().resolve("battery-guide.txt");
        Path outside = Files.createTempFile(tmp, "battery", ".txt");
        Files.delete(file);
        Files.createSymbolicLink(file, outside);
        check(!BatteryGuide.seen(layout));
        expectFail(() -> BatteryGuide.saveSeen(layout), "SYMLINK");
        check(Files.size(outside) == 0L);
    }

    private static void testTimeRemaining(Path tmp) throws Exception {
        Path dir = tmp.resolve("time-remaining");
        Files.createDirectories(dir);
        EvenPace even = new EvenPace(dir.resolve("even"));
        even.run(550, 1000L);
        check(even.shown > 450, "an even pace is shown soon");
        EvenPace slow = new EvenPace(dir.resolve("slow"));
        slow.run(60, 10_000L);
        // The first tile starts the clock, the next 20 are the sample.
        check(slow.shown == 40, "a few slow tiles are no estimate");
        even.restart(2).run(1100, 1000L);
        // The earlier measurement counts again with the first new tile.
        check(even.shown == 550, "estimate after the first restart");
        even.restart(2).run(1110, 1000L);
        even.restart(2).run(1700, 1000L);
        check(even.shown == 590, "estimate after repeated restarts");
        // Too hot: one worker takes twice as long, the old pace is void.
        even.restart(1).run(1900, 2000L);
        check(even.shown > 150 && even.shown < 180,
                "a new pace with fewer workers");
        even.restart(2).run(1990, 1000L);
        check(even.shown > 10 && even.shown < 60, "and with more again");

        // Asleep or frozen for an hour in the middle of a map.
        ExtractionProgress p = ExtractionProgress.initial("0123456789abcdef",
                1L, 0L, 1L << 33).withWorkers(2, false)
                .advanceDelta("mmaps", 0, 2, 0L, 0L);
        p = mmapTiles(p, 1, 0, 100, 1000, 0, 1000, 1000L);
        check(p.etaSeconds == 900, "before the long pause");
        ExtractionProgress beat = p.activityDelta(3_600_000L, 3_700_000L,
                1L << 33, 300);
        check(beat.etaSeconds == -1 && beat.mmapWorkElapsedMillis ==
                p.mmapWorkElapsedMillis, "a long pause is not work");
        beat = mmapTiles(beat, 1, 100, 110, 1000, 0, 1000, 1000L);
        check(beat.etaSeconds == 890, "after a pause seen by the heartbeat");
        p = mmapTiles(p, 1, 100, 101, 1000, 0, 1000, 3_600_000L);
        p = mmapTiles(p, 1, 101, 110, 1000, 0, 1000, 1000L);
        check(p.etaSeconds == 890, "after a pause seen by a tile");

        // An estimate for one step only; it has no total and says so.
        Path step = dir.resolve("step");
        ExtractionProgress maps = ExtractionProgress.initial(
                "0123456789abcdef", 1L, 0L, 1L << 33)
                .advanceDelta("maps", 1, 1174, 1000L, 1000L)
                .advanceDelta("maps", 200, 1174, 60_000L, 61_000L);
        check(maps.etaSeconds > 0 && maps.etaTotalSeconds == -1 &&
                maps.etaText().contains(" remaining in this step (range ") &&
                maps.screenText("").contains("\nEstimated remaining for " +
                        "this step ") && !maps.screenText("").contains(
                        "total"), maps.etaText());
        ExtractionProgress.write(step, maps);
        ExtractionProgress again = ExtractionProgress.read(step);
        check(again.overallPercent == maps.overallPercent &&
                again.elapsedMillis == 61_000L &&
                again.etaSeconds == maps.etaSeconds,
                "an interruption in the maps step keeps the progress");

        // The record of an older app does not say how many tiles its time was
        // for: progress stays, the pace is measured anew.
        Path old = dir.resolve("v4");
        ExtractionProgress.write(old, p);
        String text = new String(Files.readAllBytes(old),
                StandardCharsets.UTF_8);
        int end = text.indexOf("mmap_work_tiles=");
        check(end > 0 && text.contains("mmap_workers=2\nresumed=0\n"), text);
        Files.write(old, text.substring(0, end).replace(
                ExtractionProgress.FORMAT, ExtractionProgress.LEGACY_V4_FORMAT)
                .getBytes(StandardCharsets.UTF_8));
        ExtractionProgress legacy = ExtractionProgress.read(old);
        check(legacy.mmapTilesDone == 110 && legacy.etaSeconds == 890 &&
                legacy.mmapWorkElapsedMillis == 0L, "record of an older app");
        legacy = legacy.resumedRun("fedcba9876543210", 2L, 9_000_000L,
                1L << 33, 300, "", 2);
        legacy = mmapTiles(legacy, 1, 110, 130, 1000, 0, 1000, 1000L);
        check(legacy.mmapTilesDone == 130 && legacy.etaSeconds == -1,
                "pace of an older record measured anew");
        legacy = mmapTiles(legacy, 1, 130, 175, 1000, 0, 1000, 1000L);
        check(legacy.etaSeconds == 825, "estimate for an older record");
    }

    private static void testExtractionProgress(Path tmp) throws Exception {
        Path dir = tmp.resolve("extraction-progress");
        Files.createDirectories(dir);
        Path path = dir.resolve(ExtractionProgress.FILE_NAME);
        check(ExtractionProgress.read(path) == null,
                "extraction progress absent");
        long t0 = 1_000_000L;
        ExtractionProgress p = ExtractionProgress.initial(
                "0123456789abcdef", 1L, t0,
                2L * 1024L * 1024L * 1024L).withWorkers(2, false);
        check(p.running() && !p.paused() && p.overallPercent == -1 &&
                p.stagePercent() == -1,
                "extraction progress initial indeterminate");
        check(p.etaText().contains("Calculating time remaining"),
                "extraction progress eta not guessed");
        check(!p.hasTemperature() &&
                p.temperatureText().contains("unavailable"),
                "extraction progress temperature unknown");
        check(p.freeSpaceText().contains("GB"),
                "extraction progress free space");
        p = p.advance("preflight", 0, -1, t0 + 1000L);
        check(p.overallPercent == -1 && p.elapsedMillis == 1000L,
                "preflight indeterminate elapsed");
        ExtractionProgress monotonic = ExtractionProgress.initial(
                "0123456789abcdef", 1L, t0, 2L * 1024L * 1024L * 1024L);
        monotonic = monotonic.advanceDelta("maps", 1, 10, 5000L,
                t0 + 100_000_000L);
        check(monotonic.elapsedMillis == 5000L,
                "monotonic delta elapses despite wall clock jump");
        monotonic = monotonic.advanceDelta("maps", 2, 10, -2000L,
                t0 + 100_000_001L);
        check(monotonic.elapsedMillis == 5000L,
                "monotonic delta ignores negative clock movement");
        monotonic = monotonic.activityDelta(2000L, t0 + 100_000_002L,
                1024L * 1024L, 340);
        check(monotonic.elapsedMillis == 7000L &&
                monotonic.temperatureDeciC == 340,
                "monotonic activity delta accumulates");
        monotonic = monotonic.pausedDelta(1000L, t0 + 100_000_003L);
        check(monotonic.paused() && monotonic.elapsedMillis == 8000L,
                "monotonic pause delta accumulates");
        p = p.advance("tables", 1, 1, t0 + 2000L);
        check(ExtractionProgress.STAGE_DBC.equals(p.stage) &&
                p.overallPercent == 1 && p.stagePercent() == 100 &&
                p.etaText().contains("Calculating time remaining"),
                "tables weighted progress");
        p = p.advance("maps", 2, 10, t0 + 3000L);
        check(p.overallPercent == 1 && p.stageRemaining() == 8 &&
                p.stageDetailText().contains("2 / 10"),
                "maps stage units");
        p = p.advance("coverage", 1, 1, t0 + 4500L);
        check(p.overallPercent == 2, "coverage progress");
        p = p.advance("vmaps", 0, 1, t0 + 4500L);
        check(p.overallPercent == 2 && p.stagePercent() == 0,
                "vmaps start progress");
        p = p.advance("vmaps", 1, 1, t0 + 9000L);
        check(p.overallPercent == 3 && p.elapsedMillis == 9000L &&
                p.etaSeconds == -1 &&
                p.etaText().contains("Calculating time remaining"),
                "vmaps withholds premature eta");
        p = p.advance("mmaps", 0, 2, t0 + 15000L);
        check(p.etaSeconds == -1 && p.etaTotalSeconds == -1 &&
                p.mmapMapsTotal == 2 && p.mmapMapId == -1,
                "mmaps start withholds premature eta");
        p = p.mmapProgress(860, 0, 128, 0, 0, 0, 0, 2, 0, 256, 0,
                false, 1000L, t0 + 16000L, 2L * 1024L * 1024L * 1024L,
                ExtractionProgress.UNKNOWN_TEMPERATURE);
        check(p.etaSeconds == -1 && p.mmapMapId == 860 &&
                p.mmapMapTotal == 128 && p.mmapWorkElapsedMillis == 0L &&
                p.etaText().equals("Calculating time remaining... " +
                        "waiting for the first MMaps tiles") &&
                p.mmapDetailText().contains("map 0860 tile 0 / 128") &&
                p.mmapDetailText().contains("tiles 0 / 256"),
                "mmaps per-tile start reports units without guessing eta");
        p = mmapTiles(p, 860, 0, 3, 128, 0, 256, 15_000L);
        check(p.etaSeconds == -1 && p.etaText().contains("measuring MMaps " +
                "throughput (30s of 1m 00s, 2 of 20 tiles)"),
                "mmaps pace says how much of it is measured");
        p = mmapTiles(p, 860, 3, 64, 128, 0, 256, 15_000L);
        // A quarter of the tiles, though none of the two maps is finished.
        check(p.overallPercent == 26 &&
                p.etaSeconds > 0 &&
                p.etaTotalSeconds >= p.etaSeconds &&
                p.etaMinSeconds > 0 &&
                p.etaMinSeconds <= p.etaSeconds &&
                p.etaSeconds <= p.etaMaxSeconds &&
                p.etaText().contains("remaining") &&
                p.etaText().contains("total about") &&
                p.mmapDetailText().contains(
                        "map 0860 tile 64 / 128 (generated 64, " +
                        "skipped 0, reused 0)") &&
                p.stageDetailText().contains(
                        "0 / 2 maps complete - tiles 64 / 256 (25%)") &&
                p.summaryText().equals("Overall 26% - Generating MMaps: " +
                        "0 / 2 maps complete - 64 / 256 tiles") &&
                p.screenText("").equals("Overall 26%\nGenerating MMaps: " +
                        "0 / 2 maps complete\nAll maps: 64 / 256 tiles\n" +
                        "Current map 0860: 64 / 128 tiles\nElapsed " +
                        p.elapsedText() + "\nEstimated remaining " +
                        ExtractionProgress.formatDuration(p.etaSeconds) +
                        ", total " + ExtractionProgress.formatDuration(
                        p.etaTotalSeconds) + " (without the final checks)") &&
                p.detailText().contains(" (range "),
                "mmaps first large map eta range and per-tile detail");
        ExtractionProgress mapCheckpoint = p;
        int firstMapEta = p.etaSeconds;
        p = mmapTiles(p, 860, 64, 96, 128, 0, 256, 30_000L);
        check(p.etaSeconds > firstMapEta &&
                p.overallPercent == 38,
                "mmaps eta follows measured throughput on uneven maps");
        p = p.mmapProgress(860, 128, 128, 112, 8, 8, 0, 2, 128, 256, 8,
                false, 1000L, t0 + 1_937_000L,
                2L * 1024L * 1024L * 1024L,
                ExtractionProgress.UNKNOWN_TEMPERATURE);
        p = p.advance("mmaps", 1, 2, t0 + 1_938_000L);
        check(p.overallPercent == 50 && p.stagePercent() == 50 &&
                p.stageRemaining() == 1 && p.etaSeconds > 0 &&
                p.mmapMapGenerated == 112 && p.mmapMapSkipped == 8 &&
                p.mmapMapReused == 8,
                "mmaps weighted map progress keeps generated/skipped/reused");
        p = p.mmapProgress(861, 128, 128, 0, 0, 128, 1, 2, 256, 256, 136,
                true, 0L, t0 + 1_939_000L,
                2L * 1024L * 1024L * 1024L,
                ExtractionProgress.UNKNOWN_TEMPERATURE);
        check(p.mmapReusedTiles == 136 &&
                p.mmapTilesDone == 256 &&
                p.etaSeconds == -1 &&
                p.mmapDetailText().contains("map 0861 tile 128 / 128") &&
                p.mmapDetailText().contains("reused 128"),
                "mmaps whole reused map advances tiles without fake eta");
        p = p.advanceDelta("mmaps", 2, 2, 1000L,
                t0 + 1_940_000L, true);
        check(p.overallPercent == 97, "mmaps complete progress");
        p = p.advance("maps", 1, 10, t0 + 1_941_000L);
        check(p.overallPercent == 97,
                "extraction progress must not regress across stages");
        p = p.advance("database", 0, 1, t0 + 1_942_000L);
        check(ExtractionProgress.STAGE_DATABASE.equals(p.stage) &&
                p.overallPercent == 97, "database start progress");
        p = p.advance("database", 1, 1, t0 + 1_943_000L);
        check(p.overallPercent == 98, "database complete progress");
        p = p.advance("verify", 1, 1, t0 + 1_944_000L);
        check(p.overallPercent == 99 && p.etaSeconds == -1,
                "verify complete progress is capped below 100");
        String last = p.advance("verify", 5, 10, t0 + 1_960_000L)
                .screenText("");
        check(last.contains("\nEstimated remaining ") &&
                last.contains(", total ") && !last.contains("final checks"),
                "the last stage has nothing after it: " + last);
        p = p.activity(t0 + 34000L, 1024L * 1024L * 1024L, 345);
        check(p.hasTemperature() &&
                p.temperatureText().contains("34.5") &&
                p.freeSpaceText().contains("1.00 GB"),
                "progress temperature and free space");
        ExtractionProgress stored = ExtractionProgress.read(path);
        check(stored == null, "progress not written yet");
        ExtractionProgress.write(path, p);
        stored = ExtractionProgress.read(path);
        check(stored != null &&
                ExtractionProgress.STATE_RUNNING.equals(stored.state) &&
                ExtractionProgress.STAGE_VERIFY.equals(stored.stage) &&
                stored.overallPercent == 99 &&
                stored.elapsedMillis == p.elapsedMillis &&
                stored.temperatureDeciC == 345 &&
                stored.freeBytes == p.freeBytes &&
                "0123456789abcdef".equals(stored.runId) &&
                stored.runSeq == 1L,
                "progress durable round trip");
        percentOfAnOlderApp(path, mapCheckpoint);
        Path mmapPath = dir.resolve("mmap-progress");
        ExtractionProgress.write(mmapPath, mapCheckpoint);
        ExtractionProgress mapStored = ExtractionProgress.read(mmapPath);
        ExtractionProgress resumeMomentary = mapCheckpoint.mmapProgress(
                860, 0, 128, 0, 0, 0, 0, 2, 0, 256, 0, false,
                1000L, mapCheckpoint.updatedAtMillis + 1000L,
                2L * 1024L * 1024L * 1024L,
                ExtractionProgress.UNKNOWN_TEMPERATURE);
        check(resumeMomentary.mmapTilesDone == 64 &&
                resumeMomentary.mmapTilesTotal == 256 &&
                resumeMomentary.mmapMapDone == 64 &&
                resumeMomentary.mmapMapGenerated == 64 &&
                resumeMomentary.overallPercent ==
                        mapCheckpoint.overallPercent &&
                resumeMomentary.etaSeconds > 0 &&
                resumeMomentary.mmapDetailText().contains(
                        "map 0860 tile 64 / 128 (generated 64, " +
                        "skipped 0, reused 0)"),
                "resume map start does not roll back tile progress");
        check(mapStored != null &&
                ExtractionProgress.STAGE_MMAPS.equals(mapStored.stage) &&
                mapStored.mmapMapId == 860 &&
                mapStored.mmapMapDone == 64 &&
                mapStored.mmapMapTotal == 128 &&
                mapStored.mmapMapGenerated == 64 &&
                mapStored.mmapMapSkipped == 0 &&
                mapStored.mmapMapReused == 0 &&
                mapStored.mmapMapsDone == 0 &&
                mapStored.mmapMapsTotal == 2 &&
                mapStored.mmapTilesDone == 64 &&
                mapStored.mmapTilesTotal == 256 &&
                mapStored.mmapWorkElapsedMillis == 945_000L &&
                mapStored.stageElapsedMillis == 961_000L &&
                mapStored.etaSeconds > 0 &&
                mapStored.etaTotalSeconds >= mapStored.etaSeconds &&
                mapStored.etaMinSeconds <= mapStored.etaSeconds &&
                mapStored.etaSeconds <= mapStored.etaMaxSeconds,
                "mmaps per-tile progress durable round trip");
        ExtractionProgress mmapRebound = mapStored.resumedRun(
                "fedcba9876543210", 7L, mapStored.updatedAtMillis + 5000L,
                1024L * 1024L * 1024L, 333,
                "Resuming: rechecking saved stages and receipts", 2);
        check(mmapRebound.running() &&
                "fedcba9876543210".equals(mmapRebound.runId) &&
                mmapRebound.runSeq == 7L &&
                ExtractionProgress.STAGE_MMAPS.equals(mmapRebound.stage) &&
                mmapRebound.overallPercent == mapStored.overallPercent &&
                mmapRebound.elapsedMillis == mapStored.elapsedMillis &&
                mmapRebound.stageElapsedMillis ==
                        mapStored.stageElapsedMillis &&
                mmapRebound.mmapMapId == 860 &&
                mmapRebound.mmapMapDone == 64 &&
                mmapRebound.mmapTilesDone == 64 &&
                mmapRebound.mmapTilesTotal == 256 &&
                mmapRebound.mmapWorkElapsedMillis ==
                        mapStored.mmapWorkElapsedMillis &&
                mmapRebound.freeBytes == 1024L * 1024L * 1024L &&
                mmapRebound.temperatureDeciC == 333 &&
                mmapRebound.message.startsWith("Resuming") &&
                mmapRebound.etaSeconds == -1 &&
                mmapRebound.etaText().equals("Recalculating time " +
                        "remaining... checking the saved MMaps"),
                "resumed run binds checkpoint without resetting progress");
        ExtractionProgress mmapPaused = mmapRebound.pausedDelta(2000L,
                mmapRebound.updatedAtMillis + 2000L, "Paused");
        check(mmapPaused.paused() &&
                mmapPaused.elapsedMillis ==
                        mmapRebound.elapsedMillis + 2000L &&
                mmapPaused.mmapWorkElapsedMillis ==
                        mmapRebound.mmapWorkElapsedMillis &&
                mmapPaused.mmapMapId == 860 &&
                mmapPaused.mmapTilesDone == 64 &&
                mmapPaused.etaText().contains("Paused"),
                "pause preserves per-tile checkpoint and measured time");
        ExtractionProgress mmapResumed = mmapPaused.resumed(
                mmapPaused.updatedAtMillis + 3000L);
        check(mmapResumed.running() &&
                mmapResumed.elapsedMillis == mmapPaused.elapsedMillis &&
                mmapResumed.mmapMapId == 860 &&
                mmapResumed.mmapMapDone == 64 &&
                mmapResumed.mmapTilesDone == 64 &&
                mmapResumed.mmapTilesTotal == 256 &&
                mmapResumed.etaSeconds == -1 &&
                mmapResumed.etaText().startsWith("Recalculating"),
                "resume after pause keeps per-tile progress");
        ExtractionProgress mapBoundary = mmapResumed.mmapProgress(
                860, 128, 128, 112, 8, 8, 0, 2, 128, 256, 8, true, 0L,
                mmapResumed.updatedAtMillis + 1000L,
                1024L * 1024L * 1024L, 333);
        mapBoundary = mapBoundary.advanceDelta("mmaps", 1, 2, 1000L,
                mapBoundary.updatedAtMillis + 1000L, false);
        ExtractionProgress nextMapStart = mapBoundary.mmapProgress(
                861, 0, 128, 0, 0, 0, 0, 2, 128, 256, 8, false, 1000L,
                mapBoundary.updatedAtMillis + 1000L,
                1024L * 1024L * 1024L, 333);
        check(mapBoundary.stageDone == 1 &&
                nextMapStart.stageDone == 1 &&
                nextMapStart.mmapMapsDone == 1 &&
                nextMapStart.mmapTilesDone == 128 &&
                nextMapStart.stageDetailText().contains(
                        "1 / 2 maps complete - tiles 128 / 256") &&
                nextMapStart.mmapDetailText().contains(
                        "map 0861 tile 0 / 128"),
                "resumed mmaps keeps completed-map count across next map");
        ExtractionProgress paused = p.paused(t0 + 40000L);
        check(paused.paused() && paused.etaText().contains("Paused"),
                "progress pause state");
        ExtractionProgress thermalPaused = p.pausedDelta(0L, t0 + 40000L,
                ExtractionThermal.pauseMessage(452));
        check(thermalPaused.paused() &&
                thermalPaused.message.startsWith(
                        ExtractionThermal.PAUSE_PREFIX) &&
                thermalPaused.detailText().contains("45.2") &&
                thermalPaused.etaText().contains("Paused"),
                "progress preserves thermal pause explanation");
        ExtractionProgress resumed = paused.resumed(t0 + 50000L);
        check(resumed.running() &&
                resumed.elapsedMillis == paused.elapsedMillis &&
                resumed.overallPercent == 99,
                "progress resume preserves elapsed and stage");
        ExtractionProgress failed = resumed.failed(t0 + 51000L,
                "bad\nreason\u0001");
        check(ExtractionProgress.STATE_FAILED.equals(failed.state) &&
                "badreason".equals(failed.message),
                "progress failure sanitized");
        ExtractionProgress completed = resumed.completed(t0 + 52000L);
        check(ExtractionProgress.STATE_COMPLETED.equals(completed.state) &&
                completed.overallPercent == 100 &&
                completed.stagePercent() == 100 &&
                completed.screenText("").equals("Overall 100%\nElapsed " +
                        completed.elapsedText() + "\nBattery 34.5 \u00b0C"),
                "progress completion");
        check(ExtractionProgress.STAGE_VALIDATION.equals(
                ExtractionProgress.engineEventStage("preflight")) &&
                ExtractionProgress.STAGE_DBC.equals(
                        ExtractionProgress.engineEventStage("tables")) &&
                ExtractionProgress.STAGE_MAPS.equals(
                        ExtractionProgress.engineEventStage("maps")) &&
                ExtractionProgress.STAGE_COVERAGE.equals(
                        ExtractionProgress.engineEventStage("coverage")) &&
                ExtractionProgress.STAGE_VMAPS.equals(
                        ExtractionProgress.engineEventStage("vmaps")) &&
                ExtractionProgress.STAGE_MMAPS.equals(
                        ExtractionProgress.engineEventStage("mmaps")) &&
                ExtractionProgress.STAGE_DATABASE.equals(
                        ExtractionProgress.engineEventStage("database")) &&
                ExtractionProgress.STAGE_VERIFY.equals(
                        ExtractionProgress.engineEventStage("verify")) &&
                ExtractionProgress.engineEventStage("complete") == null &&
                ExtractionProgress.STAGE_VALIDATION.equals(
                        ExtractionProgress.engineEventStage("unknown")),
                "engine completion does not publish terminal stage before " +
                        "database and verification");
        String recheckMaps = ExtractionProgress.recheckMessage(
                ExtractionProgress.STAGE_MAPS, 2, 5, 62);
        check(recheckMaps.contains("Rechecking map files") &&
                recheckMaps.contains("2/5 verified") &&
                recheckMaps.contains("62%"),
                "resume recheck explains lower percent and reused units");
        check(ExtractionProgress.recheckMessage(
                ExtractionProgress.STAGE_MMAPS, 0, -1, -1)
                .equals("Rechecking MMap files"),
                "resume recheck omits unknown units and legacy percent");
        ExtractionProgress premature = p.advance("complete", 1, 1,
                t0 + 53000L);
        Path prematurePath = dir.resolve("premature-complete");
        expectFail(() -> ExtractionProgress.write(prematurePath, premature),
                "EXTRACTION_PROGRESS_INVALID");
        Path runningComplete = dir.resolve("running-complete");
        Files.write(runningComplete, ("format=" +
                ExtractionProgress.FORMAT + "\nrun_id=0123456789abcdef\n" +
                "run_seq=1\nstate=running\nstage=complete\n" +
                "stage_done=1\nstage_total=1\noverall_percent=100\n" +
                "elapsed_ms=0\nupdated_at_ms=0\nfree_bytes=-1\n" +
                "temp_deci_c=" + ExtractionProgress.UNKNOWN_TEMPERATURE +
                "\neta_seconds=-1\nmessage=\n")
                .getBytes(StandardCharsets.UTF_8));
        expectFail(() -> ExtractionProgress.read(runningComplete),
                "EXTRACTION_PROGRESS_INVALID");
        Path legacyRunningComplete = dir.resolve("legacy-running-complete");
        Files.write(legacyRunningComplete, ("format=" +
                ExtractionProgress.LEGACY_V2_FORMAT +
                "\nrun_id=0123456789abcdef\nrun_seq=1\nstate=running\n" +
                "stage=complete\nstage_done=1\nstage_total=1\n" +
                "overall_percent=100\nelapsed_ms=1000\n" +
                "updated_at_ms=2000\nfree_bytes=-1\ntemp_deci_c=" +
                ExtractionProgress.UNKNOWN_TEMPERATURE +
                "\neta_seconds=-1\nmessage=\n")
                .getBytes(StandardCharsets.UTF_8));
        ExtractionProgress normalized =
                ExtractionProgress.read(legacyRunningComplete);
        check(normalized != null &&
                ExtractionProgress.STATE_FAILED.equals(normalized.state) &&
                ExtractionProgress.STAGE_VERIFY.equals(normalized.stage) &&
                normalized.overallPercent == 99 &&
                normalized.stageTotal == -1 &&
                normalized.elapsedMillis == 1000L &&
                normalized.message.contains("Recheck required"),
                "legacy running complete normalized to 99 percent recheck");
        Path legacyFullCounts = dir.resolve("legacy-full-counts");
        Files.write(legacyFullCounts, ("format=" +
                ExtractionProgress.LEGACY_FORMAT +
                "\nstate=running\nstage=verify\nstage_done=1\n" +
                "stage_total=1\noverall_percent=100\nelapsed_ms=10\n" +
                "updated_at_ms=20\nfree_bytes=-1\ntemp_deci_c=" +
                ExtractionProgress.UNKNOWN_TEMPERATURE +
                "\neta_seconds=-1\nmessage=\n")
                .getBytes(StandardCharsets.UTF_8));
        ExtractionProgress fullNormalized =
                ExtractionProgress.read(legacyFullCounts);
        check(fullNormalized != null &&
                ExtractionProgress.STATE_FAILED.equals(
                        fullNormalized.state) &&
                ExtractionProgress.STAGE_VERIFY.equals(
                        fullNormalized.stage) &&
                fullNormalized.overallPercent == 99 &&
                fullNormalized.message.contains("Recheck required"),
                "legacy full counts without completion become recheck");
        Path completedInconsistent = dir.resolve(
                "completed-inconsistent");
        Files.write(completedInconsistent, ("format=" +
                ExtractionProgress.LEGACY_V3_FORMAT +
                "\nrun_id=0123456789abcdef\nrun_seq=1\nstate=completed\n" +
                "stage=complete\nstage_done=1\nstage_total=2\n" +
                "overall_percent=100\nelapsed_ms=0\n" +
                "updated_at_ms=0\nfree_bytes=-1\ntemp_deci_c=" +
                ExtractionProgress.UNKNOWN_TEMPERATURE +
                "\neta_seconds=-1\nmessage=\n")
                .getBytes(StandardCharsets.UTF_8));
        ExtractionProgress inconsistent =
                ExtractionProgress.read(completedInconsistent);
        check(inconsistent != null &&
                ExtractionProgress.STATE_FAILED.equals(inconsistent.state) &&
                ExtractionProgress.STAGE_VERIFY.equals(
                        inconsistent.stage) &&
                inconsistent.overallPercent == 99 &&
                inconsistent.message.contains("Recheck required"),
                "completed record with inconsistent counts triggers verify");
        String badCounts = "format=" + ExtractionProgress.LEGACY_V3_FORMAT +
                "\nrun_id=0123456789abcdef\nrun_seq=1\nstate=running\n" +
                "stage=maps\nstage_done=%s\nstage_total=%s\n" +
                "overall_percent=-1\nelapsed_ms=0\nupdated_at_ms=0\n" +
                "free_bytes=-1\ntemp_deci_c=" +
                ExtractionProgress.UNKNOWN_TEMPERATURE +
                "\neta_seconds=-1\nmessage=\n";
        for (String[] pair : new String[][]{
                {"0", "0"}, {"-1", "1"}, {"2", "1"}, {"10000001", "1"}}) {
            Path badCountPath = dir.resolve("bad-count-" + pair[0] + "-" +
                    pair[1]);
            Files.write(badCountPath, String.format(badCounts, pair[0],
                    pair[1]).getBytes(StandardCharsets.UTF_8));
            expectFail(() -> ExtractionProgress.read(badCountPath),
                    "EXTRACTION_PROGRESS_INVALID");
        }
        ExtractionProgress huge = p.advance("mmaps", 9999999, 10000000,
                t0 + 54000L);
        check(huge.stagePercent() >= 0 && huge.stagePercent() <= 100 &&
                huge.overallPercent < 100,
                "large stage counters do not overflow progress");
        Path futureProgress = dir.resolve("future-progress");
        byte[] futureProgressBytes = ("format=" +
                ExtractionProgress.FORMAT_PREFIX +
                "99\nrun_id=0123456789abcdef\n")
                .getBytes(StandardCharsets.UTF_8);
        Files.write(futureProgress, futureProgressBytes);
        expectFail(() -> ExtractionProgress.read(futureProgress),
                "EXTRACTION_PROGRESS_UNSUPPORTED");
        check(Arrays.equals(futureProgressBytes,
                Files.readAllBytes(futureProgress)),
                "future progress version preserved as unsupported");
        CompanionLayout futureLayout = new CompanionLayout(
                dir.resolve("future-progress-layout"));
        futureLayout.ensureLayout();
        Files.write(futureLayout.extractionProgressFile(),
                futureProgressBytes);
        ExtractionRunStore.Snapshot futureSnapshot =
                ExtractionRunStore.reconcileIfIdle(futureLayout,
                        t0 + 55000L);
        check(futureSnapshot.corrupt &&
                futureSnapshot.error.contains(
                        "EXTRACTION_PROGRESS_UNSUPPORTED") &&
                Arrays.equals(futureProgressBytes, Files.readAllBytes(
                        futureLayout.extractionProgressFile())) &&
                !Files.exists(futureLayout.stateDir().resolve(
                        "extraction-progress.quarantine")),
                "run store reports future progress unsupported without " +
                        "resetting it");
        CompanionLayout corruptLayout = new CompanionLayout(
                dir.resolve("corrupt-progress-layout"));
        corruptLayout.ensureLayout();
        byte[] corruptProgress = "format=loa-extraction-progress/v3\n"
                .getBytes(StandardCharsets.UTF_8);
        Files.write(corruptLayout.extractionProgressFile(),
                corruptProgress);
        ExtractionRunStore.reconcileIfIdle(corruptLayout, t0 + 56000L);
        Path corruptQuarantine = corruptLayout.stateDir().resolve(
                "extraction-progress.quarantine");
        check(Arrays.equals(corruptProgress,
                Files.readAllBytes(corruptQuarantine)),
                "corrupt extraction progress quarantined once");
        byte[] secondCorruptProgress = "second\n".getBytes(
                StandardCharsets.UTF_8);
        Files.write(corruptLayout.extractionProgressFile(),
                secondCorruptProgress);
        ExtractionRunStore.reconcileIfIdle(corruptLayout, t0 + 57000L);
        check(Arrays.equals(corruptProgress,
                Files.readAllBytes(corruptQuarantine)),
                "extraction quarantine keeps one bounded copy");
        Path completedPath = dir.resolve("completed-progress");
        ExtractionProgress.write(completedPath, completed);
        ExtractionProgress completedStored =
                ExtractionProgress.read(completedPath);
        check(completedStored != null &&
                ExtractionProgress.STATE_COMPLETED.equals(
                        completedStored.state) &&
                ExtractionProgress.STAGE_COMPLETE.equals(
                        completedStored.stage) &&
                completedStored.overallPercent == 100,
                "completed progress round trip");
        Path link = dir.resolve("progress-link");
        Files.createSymbolicLink(link, path);
        final ExtractionProgress written = p;
        expectFail(() -> ExtractionProgress.read(link),
                "EXTRACTION_PROGRESS_UNSAFE");
        expectFail(() -> ExtractionProgress.write(link, written),
                "SYMLINK_REJECTED");
        expectFail(() -> ExtractionProgress.clear(link),
                "EXTRACTION_PROGRESS_UNSAFE");
        Files.write(path, ("A".repeat(5000))
                .getBytes(StandardCharsets.UTF_8));
        expectFail(() -> ExtractionProgress.read(path),
                "EXTRACTION_PROGRESS_UNSAFE");
        Files.write(path, ("format=" + ExtractionProgress.FORMAT +
                "\nstate=running\nstage=bogus\nstage_done=0\n" +
                "stage_total=1\noverall_percent=0\nelapsed_ms=0\n" +
                "updated_at_ms=0\nfree_bytes=-1\ntemp_deci_c=" +
                ExtractionProgress.UNKNOWN_TEMPERATURE +
                "\neta_seconds=-1\nmessage=\n")
                .getBytes(StandardCharsets.UTF_8));
        expectFail(() -> ExtractionProgress.read(path),
                "EXTRACTION_PROGRESS_INVALID");
        ExtractionProgress.clear(path);
        check(ExtractionProgress.read(path) == null,
                "progress cleared");
        assertions++;
    }

    private static void testExtractionThermal() {
        ExtractionThermal policy = new ExtractionThermal();
        long t0 = 100_000L;
        check(!policy.observe(ExtractionProgress.UNKNOWN_TEMPERATURE, t0) &&
                !policy.observe(-900, t0) && !policy.observe(1600, t0),
                "thermal policy ignores unknown and invalid readings");
        check(!policy.observe(449, t0) && !policy.observe(450, t0) &&
                !policy.observe(450, t0 + 5_000L) &&
                !policy.observe(450, t0 + 10_000L) &&
                !policy.observe(450, t0 + 14_999L),
                "thermal policy waits for sustained threshold");
        check(!policy.latched(), "thermal policy not latched early");
        check(policy.observe(450, t0 + 15_000L) && policy.latched(),
                "thermal policy latches after sustained heat");
        check(policy.observe(350, t0 + 20_000L) && policy.latched(),
                "thermal latch stays until service reset");
        policy.reset();
        check(!policy.latched() && !policy.observe(451, t0 + 30_000L) &&
                !policy.observe(451, t0 + 40_000L) &&
                policy.observe(451, t0 + 45_000L) && policy.latched(),
                "thermal reset restarts sustained window");
        policy.reset();
        check(!policy.observe(440, t0 + 46_000L) &&
                !policy.observe(451, t0 + 47_000L) &&
                !policy.observe(451, t0 + 60_000L) &&
                !policy.observe(451, t0 + 61_999L) &&
                policy.observe(451, t0 + 62_000L),
                "thermal drop resets sustained timer");
        policy.reset();
        check(!policy.observe(460, t0 + 200_000L) &&
                !policy.observe(460, t0 + 199_000L) &&
                policy.observe(460, t0 + 214_000L),
                "thermal backward monotonic clock does not trigger early");
        String message = ExtractionThermal.pauseMessage(452);
        check(message.startsWith(ExtractionThermal.PAUSE_PREFIX) &&
                message.contains("45.2") &&
                message.contains("Resume extraction"),
                "thermal message is actionable and bounded");
        check(ExtractionThermal.pauseMessage(
                ExtractionProgress.UNKNOWN_TEMPERATURE).contains("45"),
                "thermal fallback message uses threshold");
        String encoded = ExtractionThermal.encodedReason(452);
        check(encoded.equals("thermal:452") &&
                ExtractionThermal.parseReason(encoded) == 452 &&
                ExtractionThermal.pauseMessageForReason(encoded).equals(
                        message) &&
                ExtractionThermal.parseReason("Paused") ==
                        ExtractionProgress.UNKNOWN_TEMPERATURE &&
                ExtractionThermal.pauseMessageForReason("Paused").isEmpty(),
                "thermal typed reason round-trips and defaults to user");
        check(ExtractionThermal.pauseFailureMessage(452).startsWith(
                        ExtractionThermal.PAUSE_PREFIX) &&
                ExtractionThermal.pauseFailureMessage(452).length() <= 160 &&
                ExtractionThermal.pauseFailureMessage(452).contains(
                        "could not be saved"),
                "thermal persistence failure message is bounded");
        check(!ExtractionThermal.tooHotToStart(419) &&
                ExtractionThermal.tooHotToStart(420) &&
                ExtractionThermal.tooHotToStart(450) &&
                !ExtractionThermal.tooHotToStart(
                        ExtractionProgress.UNKNOWN_TEMPERATURE) &&
                !ExtractionThermal.tooHotToStart(-900) &&
                !ExtractionThermal.tooHotToStart(1600),
                "hot start guard blocks valid high readings and allows " +
                        "unknown readings");
        String hotReason = ExtractionThermal.hotStartReason(425);
        check(hotReason.startsWith("EXTRACTION_THERMAL_HOT") &&
                hotReason.contains("42.5") && hotReason.contains("42.0"),
                "hot start reason carries temperature and limit");
        assertions++;
    }

    private static void testExtractionState(Path tmp) throws Exception {
        Path dir = tmp.resolve("extraction-state");
        Files.createDirectories(dir);
        Path path = dir.resolve("state.txt");
        String sourceA = "a".repeat(64);
        String sourceB = "b".repeat(64);
        ExtractionState fresh = ExtractionState.open(path, false, sourceA);
        check(fresh.receipt("tables") == null, "extraction state fresh empty");
        check(!Files.exists(path), "extraction state created on mark only");
        Map<String, ExtractionState.FileRecord> records = new TreeMap<>();
        records.put("dbc/Map.dbc", new ExtractionState.FileRecord(
                "dbc/Map.dbc", 3, "c".repeat(64)));
        fresh.mark("tables", "sig1", records);
        check(Files.isRegularFile(path), "extraction state persisted");
        ExtractionState resumed = ExtractionState.open(path, true, sourceA);
        check(resumed.matches("tables", "sig1"),
                "extraction state resumed receipt");
        check(resumed.receipt("tables").files.get("dbc/Map.dbc").size == 3,
                "extraction state resumed record");
        expectFail(() -> ExtractionState.open(path, true, sourceB),
                "EXTRACTION_STATE_STALE");
        ExtractionState reopened = ExtractionState.open(path, false, sourceB);
        check(!Files.exists(path) && reopened.receipt("tables") == null,
                "fresh extraction state clears old receipts");
        expectFail(() -> ExtractionState.open(path, true, sourceB),
                "EXTRACTION_STATE_MISSING");
        Files.write(path, "bad-schema\n".getBytes(StandardCharsets.UTF_8));
        expectFail(() -> ExtractionState.open(path, true, sourceB),
                "EXTRACTION_STATE_SCHEMA_INVALID");
        Path link = dir.resolve("state-link");
        Files.createSymbolicLink(link, path);
        expectFail(() -> ExtractionState.open(link, false, sourceA),
                "EXTRACTION_STATE_UNSAFE");
        assertions++;
    }

    private static void testTerrainCoverage(Path tmp) throws Exception {
        Path root = tmp.resolve("terrain-coverage");
        Path maps = root.resolve("maps");
        Files.createDirectories(maps);
        Path map = maps.resolve("0860_29_25.map");
        Files.write(map, mapFileFixture(18273));
        check(TerrainCoverage.validateMapFile(map) == 18273,
                "terrain map header accepted");
        Files.write(map, mapFileFixture(18414));
        check(TerrainCoverage.validateMapFile(map) == 18414,
                "terrain target header accepted");
        byte[] badMagic = mapFileFixture(18414);
        badMagic[0] = 'X';
        Files.write(map, badMagic);
        expectFail(() -> TerrainCoverage.validateMapFile(map),
                "TERRAIN_HEADER_INVALID");
        Files.write(map, mapFileFixture(0));
        expectFail(() -> TerrainCoverage.validateMapFile(map),
                "TERRAIN_HEADER_INVALID");
        Files.write(map, mapFileFixture(18273));
        Set<String> expected = new TreeSet<>(Arrays.asList(
                "maps/0860_29_25.map"));
        Path sidecarPath = root.resolve(TerrainCoverage.SIDECAR_REL);
        expectFail(() -> TerrainCoverage.writeSidecar(root, expected,
                18414, false, sidecarPath), "TERRAIN_BUILD_MISMATCH");
        Files.write(map, mapFileFixture(16016));
        expectFail(() -> TerrainCoverage.writeSidecar(root, expected,
                18414, true, sidecarPath), "TERRAIN_BUILD_MISMATCH");
        Files.write(map, mapFileFixture(18273));
        TerrainCoverage.Sidecar sidecar = TerrainCoverage.writeSidecar(
                root, expected, 18414, true, sidecarPath);
        check(sidecar.headerBuild == 18273 && sidecar.buildOverride &&
                sidecar.targetBuild == 18414 &&
                sidecar.expectedTiles == 1 && sidecar.presentTiles == 1,
                "terrain build override sidecar");
        String json = readText(sidecarPath);
        check(json.contains("\"schema\": \"loa-terrain-coverage/v1\"") &&
                json.contains("\"build_override\": true") &&
                json.contains("\"result\": \"pass\""),
                "terrain sidecar content");
        Set<String> missing = new TreeSet<>(Arrays.asList(
                "maps/0860_29_25.map", "maps/0860_29_26.map"));
        expectFail(() -> TerrainCoverage.writeSidecar(root, missing,
                18414, true, sidecarPath), "TERRAIN_TILES_MISSING");
        Path dbc = root.resolve("Map.dbc");
        Files.write(dbc, mapDbcFixture());
        Map<Integer, String> names = TerrainCoverage.parseMapDbc(dbc);
        check(names.size() == 1 && "TestMap".equals(names.get(860)),
                "terrain map dbc parsed");
        assertions++;
    }

    private static void testExtractionStorage(Path tmp) throws Exception {
        ExtractionStorage.requireFree(ExtractionStorage.MIN_FREE_BYTES,
                "tables");
        expectFail(() -> ExtractionStorage.requireFree(
                ExtractionStorage.MIN_FREE_BYTES - 1L, "tables"),
                "EXTRACTION_STORAGE_LOW stage=tables");
        expectFail(() -> ExtractionStorage.requireFree(0L, null),
                "EXTRACTION_STORAGE_LOW");
        expectFail(() -> ExtractionStorage.usableSpace(null),
                "EXTRACTION_STORAGE_UNKNOWN");
        Path missingStorage = tmp.resolve("missing-storage-path/deeper");
        check(ExtractionStorage.usableSpace(missingStorage) ==
                ExtractionStorage.usableSpace(tmp));
        ExtractionStorage.check(missingStorage, "preflight");
        // A full disk is not the same as one that does not answer.
        check(ExtractionStorage.measuredSpace(disk(9L, 0L)) == 0L &&
                ExtractionStorage.measuredSpace(disk(9L, 7L)) == 7L &&
                ExtractionStorage.measuredSpace(tmp.toFile()) > 0L);
        for (java.io.File none : new java.io.File[]{disk(0L, 0L),
                disk(9L, -1L), missingStorage.toFile(), null}) {
            expectFail(() -> ExtractionStorage.measuredSpace(none),
                    "EXTRACTION_STORAGE_UNKNOWN");
        }
        withoutFileStores(tmp, () -> {
            ExtractionStorage.check(tmp, "preflight");
            check(ExtractionStorage.measuredSpace(tmp.toFile()) > 0L);
        });
        Path staging = tmp.resolve("storage-tree");
        writeFixtureFile(staging.resolve("a/zero"), new byte[0]);
        writeFixtureFile(staging.resolve("a/one"), new byte[]{1});
        writeFixtureFile(staging.resolve("b/block"), new byte[4096]);
        writeFixtureFile(staging.resolve("b/large"), new byte[4097]);
        check(ExtractionStorage.treeBytes(staging) == 16384L);
        check(ExtractionStorage.treeBytes(tmp.resolve("absent-tree")) == 0L);
        ExtractionStorage.requireSpace(16384L +
                ExtractionStorage.MIN_FREE_BYTES, 16384L, "stage");
        expectFail(() -> ExtractionStorage.requireSpace(16384L +
                ExtractionStorage.MIN_FREE_BYTES - 1L, 16384L, "stage"),
                "EXTRACTION_STORAGE_LOW stage=stage");
        expectFail(() -> ExtractionStorage.requireSpace(0L,
                Long.MAX_VALUE, "stage"), "EXTRACTION_STORAGE_LOW");
        long set = 6_252_452_645L;
        long both = 2L * set + ExtractionStorage.MIN_FREE_BYTES;
        ExtractionStorage.requireImport(both, set, 0L);
        expectFail(() -> ExtractionStorage.requireImport(both - 1L, set, 0L),
                "IMPORT_LOW_SPACE 11.90 GB needed, 11.90 GB free");
        // What an earlier try copied is there already, the second copy not.
        ExtractionStorage.requireImport(both - 1000L, set, 1000L);
        ExtractionStorage.requireImport(both - set, set, 2L * set);
        expectFail(() -> ExtractionStorage.requireImport(both - set - 1L, set,
                2L * set), "IMPORT_LOW_SPACE");
        ExtractionStorage.requireImport(-1L, set, 0L);
        ExtractionStorage.requireImport(0L, -1L, 0L);
        IOException tooFull = new IOException(
                "IMPORT_LOW_SPACE 2.00 GB needed, 5.0 MB free");
        check(ImportRunStore.OUTCOME_NO_SPACE.equals(
                ImportRunStore.classify(tooFull)));
        String refused = ImportFeedback.report(tooFull.getMessage(), 1L);
        check(refused.contains(
                "again.\n2.00 GB needed, 5.0 MB free\nCode: ") &&
                refused.contains("the size of the game data twice"), refused);
        Path unsafeTree = tmp.resolve("storage-tree-link");
        Files.createDirectories(unsafeTree);
        Files.createSymbolicLink(unsafeTree.resolve("escape"),
                staging.resolve("a/one"));
        expectFail(() -> ExtractionStorage.treeBytes(unsafeTree),
                "EXTRACTION_STORAGE_UNSAFE");
        assertions++;
    }

    private static void testExtractionLock(Path tmp) throws Exception {
        Path root = tmp.resolve("extraction-lock");
        Path parent = root.resolve("state");
        Files.createDirectories(parent);
        Path work = parent.resolve("extraction-work");
        expectFail(() -> ExtractionLock.acquire(null),
                "EXTRACTION_LOCK_ARGUMENT");
        expectFail(() -> ExtractionLock.acquire(
                root.resolve("missing/extraction-work")),
                "EXTRACTION_LOCK_UNSAFE");
        try (ExtractionLock first = ExtractionLock.acquire(work)) {
            Path lockFile = parent.resolve("extraction-work.lock");
            check(first.covers(work), "extraction lock covers work dir");
            check(!first.covers(parent.resolve("other-work")),
                    "extraction lock excludes other work dirs");
            check(Files.isRegularFile(lockFile, LinkOption.NOFOLLOW_LINKS),
                    "extraction lock file created");
            expectPerms(lockFile, "rw-------");
            expectFail(() -> ExtractionLock.acquire(work),
                    "EXTRACTION_ALREADY_RUNNING");
        }
        try (ExtractionLock reacquired = ExtractionLock.acquire(work)) {
            check(reacquired != null, "extraction lock reacquired after close");
        }
        Path linkParent = root.resolve("linked-parent");
        Files.createDirectories(linkParent);
        Path linkedState = root.resolve("linked-state");
        Files.createSymbolicLink(linkedState, linkParent);
        expectFail(() -> ExtractionLock.acquire(
                linkedState.resolve("extraction-work")),
                "EXTRACTION_LOCK_UNSAFE");
        Path symlinkState = root.resolve("symlink-state");
        Files.createDirectories(symlinkState);
        Path outside = root.resolve("outside.lock");
        Files.writeString(outside, "outside\n");
        Files.createSymbolicLink(symlinkState.resolve("extraction-work.lock"),
                outside);
        expectFail(() -> ExtractionLock.acquire(
                symlinkState.resolve("extraction-work")),
                "SYMLINK_REJECTED");
        final boolean[] childAlive = new boolean[]{true};
        final int[] forcedCalls = new int[]{0};
        ExtractionLock.Child stuckChild = new ExtractionLock.Child() {
            @Override
            public boolean isAlive() {
                return childAlive[0];
            }

            @Override
            public boolean waitFor(long timeout, TimeUnit unit)
                    throws InterruptedException {
                long millis = unit.toMillis(timeout);
                if (millis > 0L) {
                    Thread.sleep(Math.min(millis, 10L));
                }
                return !childAlive[0];
            }

            @Override
            public void destroy() {
            }

            @Override
            public void destroyForcibly() {
                forcedCalls[0]++;
                throw new RuntimeException("forced kill failed");
            }
        };
        ExtractionLock retainedLease = ExtractionLock.acquire(work);
        retainedLease.retainUntilExited(stuckChild);
        retainedLease.close();
        expectFail(() -> ExtractionLock.acquire(work),
                "EXTRACTION_CHILD_NOT_REAPED");
        long forcedWait = System.nanoTime() +
                TimeUnit.SECONDS.toNanos(2);
        while (forcedCalls[0] == 0 && System.nanoTime() < forcedWait) {
            Thread.sleep(10L);
        }
        check(forcedCalls[0] > 0,
                "reaper tolerated forced-kill exception");
        childAlive[0] = false;
        boolean leaseReopened = false;
        for (int i = 0; i < 200 && !leaseReopened; i++) {
            try (ExtractionLock again = ExtractionLock.acquire(work)) {
                leaseReopened = again != null;
            } catch (IOException exc) {
                if (exc.getMessage() == null ||
                        !exc.getMessage().contains(
                                "EXTRACTION_CHILD_NOT_REAPED")) {
                    throw exc;
                }
                Thread.sleep(10L);
            }
        }
        check(leaseReopened,
                "retained extraction lease released after child exit");

        Path probeState = root.resolve("probe-state");
        Files.createDirectories(probeState);
        Path probeWork = probeState.resolve("extraction-work");
        String javaBin = Paths.get(System.getProperty("java.home"),
                "bin", "java").toString();
        String classpath = System.getProperty("java.class.path", "");
        List<String> probeCommand = Arrays.asList(javaBin, "-cp", classpath,
                "org.loa.companion.core.CoreSelfTest", "lockprobe",
                probeWork.toString());
        Path busyLog = probeState.resolve("busy.log");
        try (ExtractionLock held = ExtractionLock.acquire(probeWork)) {
            expectFail(() -> ExtractionLock.acquire(probeWork),
                    "EXTRACTION_ALREADY_RUNNING");
            int code = runLockProbe(probeCommand, busyLog);
            check(code == 2 && Files.readString(busyLog).contains(
                    "EXTRACTION_ALREADY_RUNNING"),
                    "rejected acquire preserves cross-process lock");
        }
        Path freedLog = probeState.resolve("freed.log");
        int freedCode = runLockProbe(probeCommand, freedLog);
        check(freedCode == 0 && Files.readString(freedLog).contains(
                "LOCK_PROBE_ACQUIRED"),
                "cross-process lock available after release");
        assertions++;
    }

    private static int runLockProbe(List<String> command, Path log)
            throws Exception {
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("LOCK_PROBE_TIMEOUT");
        }
        return process.exitValue();
    }

    private static void testExtractionEngine(Path tmp) throws Exception {
        Path root = tmp.resolve("extraction-engine");
        Path source = root.resolve("source");
        writeFile(source.resolve("Data/enUS/patch.MPQ"),
                "mpq-data".getBytes(StandardCharsets.UTF_8));
        Path tools = root.resolve("tools");
        Path[] toolPaths = makeExtractionTools(tools);
        Path data = root.resolve("output");
        Path work = root.resolve("work");
        FakeExtractionExecutor executor = new FakeExtractionExecutor(18273);
        FakeExtractionListener listener = new FakeExtractionListener();
        ExtractionEngine.Config config = new ExtractionEngine.Config(
                source, data, work, "enUS", ExtractionEngine.TARGET_BUILD,
                true, 2, toolPaths[0], toolPaths[1], toolPaths[2],
                toolPaths[3]);
        ExtractionEngine engine = new ExtractionEngine(config, executor,
                listener);
        // An extractor that names a bad game file is quoted, and nothing of
        // its stage counts as finished. Any other end stays a plain failure.
        String named = "SOURCE_PROBLEM v1 kind=file_damaged error=109 " +
                "archives=Data/enUS/patch.MPQ file=World/x.adt";
        for (String stage : new String[]{"tables", "map_860",
                "vmaps_extract"}) {
            executor.failStage = stage.replace("map_860", "map_0860");
            executor.failLine = named;
            executor.failCode = 1;
            // Nothing to go on from before the tables are done.
            boolean again = !"tables".equals(stage);
            expectFail(() -> engine.run(stage.startsWith("vmaps")),
                    "EXTRACTION_SOURCE_DAMAGED " +
                    "stage=" + stage + " kind=file_damaged error=109 " +
                    "archives=Data/enUS/patch.MPQ file=\"World/x.adt\"");
            executor.failCode = 137;
            expectFail(() -> engine.run(again),
                    "EXTRACTION_TOOL_FAILED stage=" + stage + " rc=137");
            executor.failCode = 1;
            executor.failLine = "No such file";
            expectFail(() -> engine.run(again),
                    "EXTRACTION_TOOL_FAILED stage=" + stage + " rc=1");
        }
        check(executor.tablesRuns == 3 + 1 && executor.mapRuns == 3 + 1 &&
                executor.vmapExtractRuns == 3 &&
                executor.vmapAssembleRuns == 0 && executor.mmapRuns == 0,
                "a failed stage is done again, the one before it is not");
        executor.failCode = 2;
        executor.failLine = "";
        expectFail(() -> new ExtractionEngine(config, executor, listener)
                .run(false), "EXTRACTION_TOOL_FAILED");
        executor.tablesRuns = 0;
        executor.mapRuns = 0;
        executor.vmapExtractRuns = 0;
        executor.failStage = "mmap_0860";
        expectFail(() -> engine.run(false), "EXTRACTION_TOOL_FAILED");
        check(executor.tablesRuns == 1 && executor.mapRuns == 1 &&
                executor.vmapExtractRuns == 1 &&
                executor.vmapAssembleRuns == 1 && executor.mmapRuns == 1,
                "extraction failed run counts");
        executor.failStage = null;
        ExtractionEngine.Result resumed = engine.run(true);
        check(resumed.maps == 1 && resumed.tiles == 1 &&
                resumed.mmapTiles == 1, "extraction resumed result");
        check(resumed.sidecar.headerBuild == 18273 &&
                resumed.sidecar.buildOverride,
                "extraction sidecar build override");
        check(executor.tablesRuns == 1 && executor.mapRuns == 1 &&
                executor.vmapExtractRuns == 1 &&
                executor.vmapAssembleRuns == 1 && executor.mmapRuns == 2,
                "extraction resume skipped completed stages");
        check(listener.heartbeats > 0,
                "extraction engine heartbeat invoked");
        ExtractionEngine.Result fresh = engine.run(false);
        check(fresh.tiles == 1 && executor.tablesRuns == 2 &&
                executor.mapRuns == 2 && executor.vmapExtractRuns == 2 &&
                executor.vmapAssembleRuns == 2 && executor.mmapRuns == 3,
                "fresh extraction does not reuse receipts");
        try (ExtractionLock lease = ExtractionLock.acquire(work)) {
            expectFail(() -> engine.runLeased(true, null),
                    "EXTRACTION_LOCK_MISMATCH");
            Path otherWork = root.resolve("other-work");
            Files.createDirectories(otherWork.getParent());
            try (ExtractionLock otherLease =
                         ExtractionLock.acquire(otherWork)) {
                expectFail(() -> engine.runLeased(true, otherLease),
                        "EXTRACTION_LOCK_MISMATCH");
            }
            ExtractionEngine.Result leased =
                    engine.runLeased(true, lease);
            check(leased.tiles == 1, "leased extraction result");
        }
        // A thermal resume drops to one worker; finished navmeshes stay valid.
        ExtractionEngine.Result cooled = new ExtractionEngine(
                new ExtractionEngine.Config(source, data, work, "enUS",
                        ExtractionEngine.TARGET_BUILD, true, 1, toolPaths[0],
                        toolPaths[1], toolPaths[2], toolPaths[3]), executor,
                listener).run(true);
        check(cooled.mmapTiles == 1 && executor.mmapRuns == 3,
                "worker count does not invalidate finished mmaps");
        writeExecutable(toolPaths[0], "#!/bin/sh\nexit 0 # changed\n");
        ExtractionEngine.Result toolChanged = engine.run(true);
        check(toolChanged.tiles == 1 && executor.tablesRuns == 3 &&
                executor.mapRuns == 3 && executor.vmapExtractRuns == 2 &&
                executor.vmapAssembleRuns == 2 && executor.mmapRuns == 4,
                "map tool change invalidates maps and dependent mmaps");
        writeFile(source.resolve("Data/enUS/patch.MPQ"),
                "changed-mpq".getBytes(StandardCharsets.UTF_8));
        expectFail(() -> engine.run(true), "EXTRACTION_STATE_STALE");

        Path cancelRoot = tmp.resolve("extraction-cancel");
        Path cancelSource = cancelRoot.resolve("source");
        writeFile(cancelSource.resolve("Data/enUS/patch.MPQ"),
                "mpq-data".getBytes(StandardCharsets.UTF_8));
        Path[] cancelTools = makeExtractionTools(cancelRoot.resolve("tools"));
        FakeExtractionExecutor cancelExecutor =
                new FakeExtractionExecutor(18414);
        FakeExtractionListener cancelListener =
                new FakeExtractionListener();
        cancelListener.cancelOnPreflight = true;
        ExtractionEngine cancelEngine = new ExtractionEngine(
                new ExtractionEngine.Config(cancelSource,
                        cancelRoot.resolve("output"),
                        cancelRoot.resolve("work"), "enUS",
                        ExtractionEngine.TARGET_BUILD, true, 2,
                        cancelTools[0], cancelTools[1], cancelTools[2],
                        cancelTools[3]), cancelExecutor, cancelListener);
        expectFail(() -> cancelEngine.run(false), "EXTRACTION_CANCELLED");
        check(cancelExecutor.tablesRuns == 0,
                "cancelled extraction skips tools");
        cancelListener.cancelOnPreflight = false;
        cancelExecutor.cancelStage = "tables";
        FakeExtractionListener cleanListener = new FakeExtractionListener();
        ExtractionEngine cancelledToolEngine = new ExtractionEngine(
                new ExtractionEngine.Config(cancelSource,
                        cancelRoot.resolve("output2"),
                        cancelRoot.resolve("work2"), "enUS",
                        ExtractionEngine.TARGET_BUILD, true, 2,
                        cancelTools[0], cancelTools[1], cancelTools[2],
                        cancelTools[3]), cancelExecutor, cleanListener);
        expectFail(() -> cancelledToolEngine.run(false),
                "EXTRACTION_CANCELLED");
        cancelExecutor.cancelStage = null;

        Path invalidRoot = tmp.resolve("extraction-invalid");
        Path invalidSource = invalidRoot.resolve("source");
        writeFile(invalidSource.resolve("Data/enUS/patch.MPQ"),
                "mpq-data".getBytes(StandardCharsets.UTF_8));
        Path[] invalidTools = makeExtractionTools(invalidRoot.resolve("tools"));
        FakeExtractionExecutor invalidExecutor =
                new FakeExtractionExecutor(18414);
        invalidExecutor.invalidMap = true;
        ExtractionEngine invalidEngine = new ExtractionEngine(
                new ExtractionEngine.Config(invalidSource,
                        invalidRoot.resolve("output"),
                        invalidRoot.resolve("work"), "enUS",
                        ExtractionEngine.TARGET_BUILD, true, 2,
                        invalidTools[0], invalidTools[1], invalidTools[2],
                        invalidTools[3]), invalidExecutor,
                new FakeExtractionListener());
        expectFail(() -> invalidEngine.run(false), "TERRAIN_HEADER_INVALID");

        final boolean[] engineChildAlive = new boolean[]{true};
        ExtractionLock.Child engineChild = new ExtractionLock.Child() {
            @Override
            public boolean isAlive() {
                return engineChildAlive[0];
            }

            @Override
            public boolean waitFor(long timeout, TimeUnit unit)
                    throws InterruptedException {
                long millis = unit.toMillis(timeout);
                if (millis > 0L) {
                    Thread.sleep(Math.min(millis, 10L));
                }
                return !engineChildAlive[0];
            }

            @Override
            public void destroy() {
            }

            @Override
            public void destroyForcibly() {
            }
        };
        executor.notReapedChild = engineChild;
        expectFail(() -> engine.run(false), "EXTRACTION_CHILD_NOT_REAPED");
        expectFail(() -> ExtractionLock.acquire(work),
                "EXTRACTION_CHILD_NOT_REAPED");
        engineChildAlive[0] = false;
        boolean engineLeaseReopened = false;
        for (int i = 0; i < 200 && !engineLeaseReopened; i++) {
            try (ExtractionLock again = ExtractionLock.acquire(work)) {
                engineLeaseReopened = again != null;
            } catch (IOException exc) {
                if (exc.getMessage() == null ||
                        !exc.getMessage().contains(
                                "EXTRACTION_CHILD_NOT_REAPED")) {
                    throw exc;
                }
                Thread.sleep(10L);
            }
        }
        check(engineLeaseReopened,
                "engine retains lease after unreaped child exits");
        executor.notReapedChild = null;

        Path strictRoot = tmp.resolve("extraction-strict");
        Path strictSource = strictRoot.resolve("source");
        writeFile(strictSource.resolve("Data/enUS/patch.MPQ"),
                "mpq-data".getBytes(StandardCharsets.UTF_8));
        Path[] strictTools = makeExtractionTools(strictRoot.resolve("tools"));
        ExtractionEngine strictEngine = new ExtractionEngine(
                new ExtractionEngine.Config(strictSource,
                        strictRoot.resolve("output"),
                        strictRoot.resolve("work"), "enUS",
                        ExtractionEngine.TARGET_BUILD, false, 2,
                        strictTools[0], strictTools[1], strictTools[2],
                        strictTools[3]), new FakeExtractionExecutor(18273),
                new FakeExtractionListener());
        expectFail(() -> strictEngine.run(false), "TERRAIN_BUILD_MISMATCH");

        for (String mode : new String[]{"missing", "short", "origin_nan",
                "origin_posinf", "origin_neginf", "zero_tiles",
                "negative_tiles", "large_tiles", "zero_polys",
                "size27", "size29", "symlink"}) {
            Path baseRoot = tmp.resolve("extraction-mmap-base-" + mode);
            Path baseSource = baseRoot.resolve("source");
            writeFile(baseSource.resolve("Data/enUS/patch.MPQ"),
                    "mpq-data".getBytes(StandardCharsets.UTF_8));
            Path[] baseTools =
                    makeExtractionTools(baseRoot.resolve("tools"));
            FakeExtractionExecutor baseExecutor =
                    new FakeExtractionExecutor(18414);
            baseExecutor.mmapBaseMode = mode;
            ExtractionEngine baseEngine = new ExtractionEngine(
                    new ExtractionEngine.Config(baseSource,
                            baseRoot.resolve("output"),
                            baseRoot.resolve("work"), "enUS",
                            ExtractionEngine.TARGET_BUILD, true, 2,
                            baseTools[0], baseTools[1], baseTools[2],
                            baseTools[3]), baseExecutor,
                    new FakeExtractionListener());
            String expected = "missing".equals(mode) ||
                    "symlink".equals(mode) ?
                    "EXTRACTION_MMAP_BASE_MISSING" :
                    "EXTRACTION_MMAP_BASE_INVALID";
            expectFail(() -> baseEngine.run(false), expected);
            check(!Files.exists(baseRoot.resolve("output/mmaps/0860.mmap")),
                    "invalid mmap base not promoted " + mode);
        }

        for (String mode : new String[]{"missing_trailer",
                "bad_count", "trailing", "blank_line", "crlf",
                "no_final_lf", "plus_count", "leading_zero",
                "duplicate_tile", "wrong_map", "bad_coord"}) {
            Path badRoot = tmp.resolve("extraction-inventory-" + mode);
            Path badSource = badRoot.resolve("source");
            writeFile(badSource.resolve("Data/enUS/patch.MPQ"),
                    "mpq-data".getBytes(StandardCharsets.UTF_8));
            Path[] badTools =
                    makeExtractionTools(badRoot.resolve("tools"));
            FakeExtractionExecutor badExecutor =
                    new FakeExtractionExecutor(18414);
            badExecutor.mapInventoryMode = mode;
            ExtractionEngine badEngine = new ExtractionEngine(
                    new ExtractionEngine.Config(badSource,
                            badRoot.resolve("output"),
                            badRoot.resolve("work"), "enUS",
                            ExtractionEngine.TARGET_BUILD, true, 2,
                            badTools[0], badTools[1], badTools[2],
                            badTools[3]), badExecutor,
                    new FakeExtractionListener());
            expectFail(() -> badEngine.run(false),
                    "EXTRACTION_INVENTORY_INVALID");
            check(!Files.exists(
                    badRoot.resolve("output/maps/0860_29_25.map")),
                    "malformed map inventory not promoted " + mode);
        }

        Path skipRoot = tmp.resolve("extraction-mmap-io-skip");
        Path skipSource = skipRoot.resolve("source");
        writeFile(skipSource.resolve("Data/enUS/patch.MPQ"),
                "mpq-data".getBytes(StandardCharsets.UTF_8));
        Path[] skipTools = makeExtractionTools(skipRoot.resolve("tools"));
        FakeExtractionExecutor skipExecutor =
                new FakeExtractionExecutor(18414);
        skipExecutor.mmapIoSkip = true;
        ExtractionEngine skipEngine = new ExtractionEngine(
                new ExtractionEngine.Config(skipSource,
                        skipRoot.resolve("output"),
                        skipRoot.resolve("work"), "enUS",
                        ExtractionEngine.TARGET_BUILD, true, 2,
                        skipTools[0], skipTools[1], skipTools[2],
                        skipTools[3]), skipExecutor,
                new FakeExtractionListener());
        expectFail(() -> skipEngine.run(false),
                "EXTRACTION_SKIP_REPORT_INVALID");
        check(!Files.exists(skipRoot.resolve("output/mmaps/0860.mmap")),
                "I/O skip map not promoted");
        assertions++;
    }

    /** The reasons for tiles without a movement map stay with the data. */
    private static void testMmapSkips(Path tmp) throws Exception {
        Path root = tmp.resolve("mmap-skips");
        Path source = root.resolve("source");
        writeFile(source.resolve("Data/enUS/patch.MPQ"),
                "mpq-data".getBytes(StandardCharsets.UTF_8));
        Path[] tools = makeExtractionTools(root.resolve("tools"));
        Path data = root.resolve("output");
        Path work = root.resolve("work");
        Path sidecar = data.resolve(MmapSkips.SIDECAR_REL);
        byte[] evidence = "0860_29_25 no_polygons\n"
                .getBytes(StandardCharsets.UTF_8);
        FakeExtractionExecutor executor = new FakeExtractionExecutor(18414);
        executor.mmapSkip = "no_polygons";
        ExtractionEngine engine = new ExtractionEngine(
                new ExtractionEngine.Config(source, data, work, "enUS",
                        ExtractionEngine.TARGET_BUILD, true, 2, tools[0],
                        tools[1], tools[2], tools[3]), executor,
                new FakeExtractionListener());
        ExtractionEngine.Result result = engine.run(false);
        check(result.tiles == 1 && result.mmapTiles == 0 &&
                Arrays.equals(Files.readAllBytes(sidecar), evidence),
                "the reason of a skipped tile is published");
        // Finished maps are not built again and still count.
        Files.delete(sidecar);
        engine.run(true);
        check(executor.mmapRuns == 1 && executor.tablesRuns == 1 &&
                Arrays.equals(Files.readAllBytes(sidecar), evidence),
                "a resume publishes the reasons of finished maps");
        engine.run(true);
        check(executor.mmapRuns == 1 && executor.tablesRuns == 1,
                "the evidence does not make the tables look changed");
        // A lost report is no evidence: the map is built again.
        Files.delete(work.resolve("reports/0860.txt"));
        engine.run(true);
        check(executor.mmapRuns == 2 &&
                Arrays.equals(Files.readAllBytes(sidecar), evidence),
                "without its report a map is built again");
        writeFile(work.resolve("reports/0860.txt"), new byte[0]);
        executor.mmapSkip = "";
        engine.run(true);
        check(executor.mmapRuns == 3 && !Files.exists(sidecar) &&
                Files.exists(data.resolve("mmaps/0860_29_25.mmtile")),
                "without a skipped tile no old evidence stays");

        Set<String> expected = new TreeSet<>(Arrays.asList(
                "0860_29_25.map", "0860_29_26.map"));
        Path report = root.resolve("report.txt");
        writeFile(report, ("0860_29_26 no_data\n0860_29_25 no_vertices\n")
                .getBytes(StandardCharsets.UTF_8));
        check(new String(MmapSkips.render(MmapSkips.read(report, 860,
                expected)), StandardCharsets.UTF_8).equals(
                "0860_29_25 no_vertices\n0860_29_26 no_data\n"),
                "the published reasons are sorted");
        for (String bad : new String[]{"0860_29_25 error_params",
                "0860_29_27 no_data", "0861_29_25 no_data",
                "00860_29_25 no_data", "0860_29_25  no_data",
                "0860_29_25", "0860_29_25 no_data\n0860_29_25 no_data"}) {
            writeFile(report, (bad + "\n").getBytes(StandardCharsets.UTF_8));
            expectFail(() -> MmapSkips.read(report, 860, expected),
                    "EXTRACTION_SKIP_REPORT_INVALID");
        }
        Files.delete(report);
        expectFail(() -> MmapSkips.read(report, 860, expected),
                "EXTRACTION_SKIP_REPORT_MISSING");
        assertions++;
    }

    /** Stands for the generator: it knows some tiles as unwalkable. */
    private static final class FakeReplay implements ExtractionEngine.Executor,
            MmapReplay.Listener {
        final List<Integer> maps = new ArrayList<>();
        Set<String> unwalkable = new TreeSet<>();
        String fault = "";
        int cancelAfter = Integer.MAX_VALUE;
        String last = "";

        @Override
        public ExtractionEngine.ToolResult run(String stage,
                                               List<String> argv, Path cwd,
                                               Path logFile,
                                               ExtractionEngine.Listener listener)
                throws IOException {
            int map = Integer.parseInt(argv.get(6));
            maps.add(map);
            check(argv.subList(1, 6).equals(Arrays.asList("--threads", "2",
                    "--output", argv.get(4), "--silent")), argv.toString());
            Path out = Paths.get(argv.get(4));
            check(!out.startsWith(cwd), "the installed set is no output");
            byte[] base = mmapBaseFixture();
            if ("other base".equals(fault)) {
                base[1]++;
            }
            Files.write(out.resolve(String.format("%04d.mmap", map)), base);
            StringBuilder report = new StringBuilder();
            int generated = 0;
            List<Path> terrain = new ArrayList<>();
            try (java.util.stream.Stream<Path> all = Files.list(
                    cwd.resolve("maps"))) {
                all.sorted().forEach(terrain::add);
            }
            for (Path file : terrain) {
                String tile = file.getFileName().toString().replace(".map",
                        "");
                Path target = out.resolve(tile + ".mmtile");
                if (!tile.startsWith(String.format("%04d_", map)) ||
                        Files.exists(target)) {
                    continue;
                }
                if ("silence".equals(fault)) {
                    continue;
                }
                if (unwalkable.contains(tile) || "error".equals(fault)) {
                    report.append(tile).append("error".equals(fault) ?
                            " error_params\n" : " no_polygons\n");
                } else {
                    Files.write(target, mmapTileFixture(
                            Integer.parseInt(tile.substring(8, 10)),
                            Integer.parseInt(tile.substring(5, 7))));
                    generated++;
                }
            }
            if ("both".equals(fault)) {
                report.append("0001_10_11 no_data\n");
                Files.write(out.resolve("0001_10_11.mmtile"),
                        mmapTileFixture(11, 10));
            } else if ("known tile".equals(fault)) {
                Files.delete(out.resolve("0001_10_10.mmtile"));
                Files.write(out.resolve("0001_10_10.mmtile"),
                        mmapTileFixture(10, 10));
            } else if ("extra".equals(fault)) {
                Files.write(out.resolve("0001_63_63.mmtile"),
                        mmapTileFixture(63, 63));
            }
            Files.write(Paths.get(argv.get(8)), report.toString().getBytes(
                    StandardCharsets.UTF_8));
            listener.mmapTileProgress(map, 1, 1, generated, 0, 0);
            return new ExtractionEngine.ToolResult("rc".equals(fault) ?
                    -7 : 0, listener.isCancelled());
        }

        @Override
        public boolean cancelled() {
            return maps.size() >= cancelAfter;
        }

        @Override
        public void alive() {
        }

        @Override
        public void progress(int done, int total) {
            last = done + "/" + total;
        }
    }

    /** An installed set of two maps as an older app published it. */
    private static CompanionLayout installedTiles(Path root)
            throws Exception {
        CompanionLayout layout = new CompanionLayout(root);
        layout.ensureLayout();
        Path data = layout.gameDataDir();
        writeFile(data.resolve("dbc/Test.dbc"), dbcFixture());
        writeFile(data.resolve("cameras/0001.cam"), new byte[]{6});
        for (String tile : new String[]{"0001_10_10", "0001_10_11",
                "0001_10_12", "0002_20_20"}) {
            writeFile(data.resolve("maps/" + tile + ".map"),
                    tile.getBytes(StandardCharsets.UTF_8));
        }
        writeFile(data.resolve("vmaps/0001_10_10.vmtile"), new byte[]{4});
        writeFile(data.resolve("mmaps/0001.mmap"), mmapBaseFixture());
        writeFile(data.resolve("mmaps/0002.mmap"), mmapBaseFixture());
        writeFile(data.resolve("mmaps/0001_10_10.mmtile"),
                mmapTileFixture(10, 10));
        GameDataManifest.generate(data, "enGB", "selftest").write(
                layout.gameManifest());
        Files.write(data.resolve(".loa-game-data-staged.json"),
                GameDataManifest.read(layout.gameManifest()).markerJson()
                        .getBytes(StandardCharsets.UTF_8));
        return layout;
    }

    private static Map<String, String> contents(CompanionLayout layout)
            throws Exception {
        Map<String, String> all = new TreeMap<>();
        all.put("manifest", sha256Bytes(Files.readAllBytes(
                layout.gameManifest())));
        try (java.util.stream.Stream<Path> files = Files.walk(
                layout.gameDataDir())) {
            for (Path file : (Iterable<Path>) files.filter(path ->
                    !Files.isDirectory(path))::iterator) {
                all.put(layout.gameDataDir().relativize(file).toString(),
                        Files.isSymbolicLink(file) + sha256Bytes(
                                Files.readAllBytes(file)));
            }
        }
        return all;
    }

    /** A set can be intact and still lack whole groups of files. */
    private static void testGameDataGaps(Path tmp) throws Exception {
        Path data = tmp.resolve("gaps/data");
        Path list = tmp.resolve("gaps/list.json");
        writeFile(data.resolve("dbc/Map.dbc"), mapDbcFixture());
        writeFile(data.resolve("cameras/0001.cam"), new byte[]{6});
        writeFile(data.resolve("maps/0860_29_25.map"), new byte[]{1});
        writeFile(data.resolve("vmaps/0860.vmtree"), new byte[]{1});
        writeFile(data.resolve("mmaps/0860.mmap"), new byte[]{1});
        Set<Integer> client = new TreeSet<>(Arrays.asList(0, 13, 33, 34, 389,
                409, 860));
        GameDataGaps gaps = gapsOf(data, list, client);
        check(gaps.any() && gaps.doors && gaps.dungeons.equals(
                new TreeSet<>(Arrays.asList(34, 389, 409))),
                gaps.diagnostics());
        check(gaps.text().contains("3 dungeons and raids") &&
                gaps.text().contains("34, 389, 409") &&
                gaps.text().contains("Doors, lifts") &&
                gaps.diagnostics().equals("missing_dungeons=34,389,409 " +
                        "doors_and_lifts=missing"), gaps.text());

        // Walls without movement maps are not enough, nor the other way.
        writeFile(data.resolve("vmaps/0034.vmtree"), new byte[]{1});
        writeFile(data.resolve("mmaps/0389.mmap"), new byte[]{1});
        check(gapsOf(data, list, client).dungeons.size() == 3);
        writeFile(data.resolve("mmaps/0034.mmap"), new byte[]{1});
        writeFile(data.resolve("vmaps/0389.vmtree"), new byte[]{1});
        gaps = gapsOf(data, list, client);
        check(gaps.dungeons.equals(Collections.singleton(409)) &&
                gaps.text().contains("1 dungeon or raid."), gaps.text());
        writeFile(data.resolve("vmaps/" + SolidObjects.DOORS),
                new byte[]{1});
        writeFile(data.resolve("vmaps/0409.vmtree"), new byte[]{1});
        writeFile(data.resolve("mmaps/0409.mmap"), new byte[]{1});
        gaps = gapsOf(data, list, client);
        check(!gaps.any() && gaps.text().isEmpty() &&
                gaps.diagnostics().equals("missing_dungeons=none " +
                        "doors_and_lifts=present"), gaps.diagnostics());
        Files.delete(data.resolve("vmaps/" + SolidObjects.DOORS));
        check(gapsOf(data, list, client).doors, "only the doors");
        // This version has looked at the client's own maps.
        Files.delete(data.resolve("vmaps/0409.vmtree"));
        writeFile(data.resolve(MmapSkips.OBJECT_MAPS_REL), "34\n389\n"
                .getBytes(StandardCharsets.UTF_8));
        check(gapsOf(data, list, client).dungeons.isEmpty());

        CompanionLayout layout = installedTiles(tmp.resolve("gaps/app"));
        writeFile(layout.gameDataDir().resolve("dbc/Map.dbc"),
                mapDbcFixture());
        check(GameDataGaps.find(layout).doors, "found in the installed set");
        check(!GameDataGaps.find(new CompanionLayout(
                tmp.resolve("gaps/none"))).any(), "nothing installed yet");
        assertions++;
    }

    private static GameDataGaps gapsOf(Path data, Path list,
                                       Set<Integer> client)
            throws Exception {
        GameDataManifest.generate(data, "enGB", "selftest").write(list);
        return GameDataGaps.of(GameDataManifest.read(list), client);
    }

    /** The check is offered after an import, without opening the app again. */
    private static void testTilesAfterImport() {
        ImportFeedback.Copy copied = new ImportFeedback.Copy(37325L, 0L,
                1024L, 37325L, 1024L, 1000L);
        ImportSession session = new ImportSession();
        session.begin(1L);
        session.reopenTiles(2868);
        check(session.view(2L).tone == ImportFeedback.Tone.RUNNING,
                "a running import keeps its card");
        session.end(ImportFeedback.completed(null, copied,
                ImportFeedback.Action.WORLD_BUNDLED));
        session.reopenTiles(2868);
        check(session.view(2L).action ==
                ImportFeedback.Action.WORLD_BUNDLED,
                "the database comes first");

        session = new ImportSession();
        session.begin(1L);
        session.end(ImportFeedback.completed(null, copied,
                ImportFeedback.Action.NONE));
        session.reopenTiles(0);
        check(session.view(2L).tone == ImportFeedback.Tone.DONE,
                "complete data keeps the result");
        session.reopenTiles(2868);
        ImportFeedback offer = session.view(2L);
        check(offer.action == ImportFeedback.Action.CHECK_TILES &&
                offer.tone == ImportFeedback.Tone.ATTENTION &&
                offer.detail.startsWith("Game data imported and checked.") &&
                offer.detail.contains("37,325 files") &&
                offer.detail.contains("2,868 places"), offer.detail);
        check(!offer.next.contains("start the server"), offer.next);
        session.reopenTiles(2868);
        check(session.view(3L) == offer, "each refresh offers it once");
        check(!session.transfer(), "it stays on Game data");

        // The database in the same run, and a check that found everything.
        session.begin(1L);
        check(session.continueWithDatabase(2L), "database follows");
        session.end(ImportFeedback.completed(null, copied,
                ImportFeedback.Action.NONE));
        session.reopenTiles(5);
        check(session.view(4L).action == ImportFeedback.Action.CHECK_TILES,
                "offered after the database");
        session.beginTiles(5L);
        session.end(ImportFeedback.tilesDone(
                new MmapReplay.Result(5, 0)));
        session.reopenTiles(0);
        check(session.view(6L).tone == ImportFeedback.Tone.DONE,
                "the result of the check stays");

        session.beginExport(7L);
        session.end(ImportFeedback.exported(new GameDataExport.Result(
                "Copy", 3, 9L)));
        session.reopenTiles(5);
        check(session.view(8L).action == ImportFeedback.Action.CHECK_TILES &&
                session.view(8L).next.contains("In the other app"),
                session.view(8L).next);
        session.beginTransfer(9L);
        session.end(ImportFeedback.transferDone("b", true));
        session.reopenTiles(5);
        check(session.transfer() && session.view(9L).tone ==
                ImportFeedback.Tone.DONE, "accounts are another matter");
    }

    private static void settled(CompanionLayout layout,
                                Map<String, String> before) throws Exception {
        Path data = layout.gameDataDir();
        check(new String(Files.readAllBytes(data.resolve(
                MmapSkips.SIDECAR_REL)), StandardCharsets.UTF_8).equals(
                "0001_10_11 no_polygons\n0002_20_20 no_polygons\n"),
                "reasons of both maps");
        GameDataManifest.Stored stored = GameDataManifest.read(
                layout.gameManifest());
        check(stored.sha256.equals(GameDataManifest.generate(data, "enGB",
                "selftest").sha256), "the manifest describes the new set");
        check(CompanionOperations.stagedMarkerDigest(layout).equals(
                stored.sha256), "the mark names the new manifest");
        Map<String, String> after = contents(layout);
        check(after.size() == before.size() + 2 &&
                after.containsKey("mmaps/0001_10_12.mmtile"),
                "one file of reasons and one tile more " + after.keySet());
        for (Map.Entry<String, String> file : before.entrySet()) {
            check(file.getKey().equals("manifest") || file.getKey().equals(
                    ".loa-game-data-staged.json") || file.getValue().equals(
                    after.get(file.getKey())), "unchanged " + file.getKey());
        }
        check(!Files.exists(layout.mmapReplayDir()), "nothing is left over");
        check(MmapReplay.unsettled(layout) == 0, "all tiles are settled");
    }

    private static void testMmapReplay(Path tmp) throws Exception {
        Path root = tmp.resolve("mmap-replay");
        Path tool = root.resolve("generator");
        writeExecutable(tool, "#!/bin/sh\nexit 0\n");
        MmapReplay.Verifier intact = () -> { };
        int number = 0;

        CompanionLayout layout = installedTiles(root.resolve("plain"));
        Map<String, String> before = contents(layout);
        check(MmapReplay.unsettled(layout) == 3, "three unsettled tiles");
        FakeReplay generator = new FakeReplay();
        generator.unwalkable.addAll(Arrays.asList("0001_10_11",
                "0002_20_20"));
        MmapReplay.Result result = MmapReplay.run(layout, tool, generator,
                intact, generator);
        check(result.explained == 2 && result.built == 1 &&
                generator.last.equals("3/3"), "found " + result.explained +
                " " + result.built + " " + generator.last);
        settled(layout, before);
        generator.maps.clear();
        result = MmapReplay.run(layout, tool, generator, intact, generator);
        check(result.explained + result.built == 0 &&
                generator.maps.isEmpty(), "a settled set needs no generator");

        // One tile is lost in a map whose other reasons are known: the
        // generator names those again, and they have to be the same.
        Path data = layout.gameDataDir();
        Files.delete(data.resolve("mmaps/0001_10_12.mmtile"));
        GameDataManifest.generate(data, "enGB", "selftest").write(
                layout.gameManifest());
        Map<String, String> lost = contents(layout);
        FakeReplay other = new FakeReplay();
        CompanionLayout again = layout;
        expectFail(() -> MmapReplay.run(again, tool, other, intact, other),
                "MMAP_REPLAY_DIFFERS map=1");
        check(contents(layout).equals(lost), "unchanged, other reasons");
        result = MmapReplay.run(layout, tool, generator, intact, generator);
        check(result.explained == 0 && result.built == 1 &&
                generator.maps.equals(Arrays.asList(1)),
                "one tile " + result.explained + " " + result.built);
        check(ImportFeedback.tilesDone(result).detail.equals(
                "1 missing movement map was built again."),
                ImportFeedback.tilesDone(result).detail);
        settled(layout, before);

        // Whatever goes wrong, the installed set stays as it is.
        for (String fault : new String[]{"other base", "silence", "error",
                "both", "known tile", "extra", "rc", "damaged data"}) {
            layout = installedTiles(root.resolve("fault" + number++));
            before = contents(layout);
            FakeReplay broken = new FakeReplay();
            broken.fault = fault;
            broken.unwalkable.addAll(generator.unwalkable);
            CompanionLayout target = layout;
            expectFail(() -> MmapReplay.run(target, tool, broken, () -> {
                if ("damaged data".equals(fault)) {
                    throw new IOException("DATA_VERIFY_FAILED");
                }
            }, broken), "damaged data".equals(fault) ? "DATA_VERIFY_FAILED" :
                    "error".equals(fault) ? "SKIP_REPORT_INVALID" :
                    "rc".equals(fault) ? "EXTRACTION_TOOL_FAILED" :
                    "silence".equals(fault) ? "EXTRACTION_MMTILE_INVALID" :
                    "both".equals(fault) ? "EXTRACTION_SKIP_REPORT_INVALID" :
                    "MMAP_REPLAY_DIFFERS");
            check(contents(layout).equals(before), "unchanged after " +
                    fault);
            check(!MmapReplay.recover(layout) &&
                    contents(layout).equals(before),
                    "nothing to complete after " + fault);
        }

        // Cancelled after the first map; the next try goes on from there.
        layout = installedTiles(root.resolve("cancelled"));
        before = contents(layout);
        FakeReplay stopped = new FakeReplay();
        stopped.unwalkable.addAll(generator.unwalkable);
        stopped.cancelAfter = 2;
        CompanionLayout cancelled = layout;
        expectFail(() -> MmapReplay.run(cancelled, tool, stopped, intact,
                stopped), "IMPORT_CANCELLED");
        check(contents(layout).equals(before), "unchanged after cancelling");
        stopped.cancelAfter = Integer.MAX_VALUE;
        stopped.maps.clear();
        result = MmapReplay.run(layout, tool, stopped, intact, stopped);
        check(stopped.maps.equals(Arrays.asList(2)) &&
                result.explained == 2 && result.built == 1,
                "only the second map again " + stopped.maps);
        settled(layout, before);

        // The app ended at some point while the result was added.
        for (int point = 0; point < 4; point++) {
            layout = installedTiles(root.resolve("ended" + point));
            before = contents(layout);
            MmapReplay.find(layout, tool, generator, intact, generator);
            check(contents(layout).equals(before), "finding only reads");
            Path patch = layout.mmapReplayDir().resolve("patch");
            if (point >= 1) {
                Files.move(patch.resolve("mmaps/0001_10_12.mmtile"),
                        layout.gameDataDir().resolve(
                                "mmaps/0001_10_12.mmtile"));
            }
            if (point >= 2) {
                Files.move(patch.resolve(MmapSkips.SIDECAR_REL),
                        layout.gameDataDir().resolve(MmapSkips.SIDECAR_REL));
            }
            if (point >= 3) {
                Files.copy(layout.mmapReplayDir().resolve("manifest.json"),
                        layout.gameManifest(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            check(MmapReplay.recover(layout), "completed at " + point);
            settled(layout, before);
            check(!MmapReplay.recover(layout), "completed once");
        }

        // New game data arrived before the rest was completed.
        layout = installedTiles(root.resolve("replaced"));
        MmapReplay.find(layout, tool, generator, intact, generator);
        writeFile(layout.gameDataDir().resolve("cameras/0002.cam"),
                new byte[]{7});
        GameDataManifest.generate(layout.gameDataDir(), "enGB", "selftest")
                .write(layout.gameManifest());
        before = contents(layout);
        check(!MmapReplay.recover(layout) &&
                contents(layout).equals(before) &&
                !Files.exists(layout.mmapReplayDir()),
                "an outdated result is dropped");

        // What was found is not trusted blindly either.
        layout = installedTiles(root.resolve("tampered"));
        MmapReplay.find(layout, tool, generator, intact, generator);
        before = contents(layout);
        writeFile(layout.mmapReplayDir().resolve(
                "patch/mmaps/0001_10_12.mmtile"), new byte[]{1});
        CompanionLayout tampered = layout;
        expectFail(() -> MmapReplay.recover(tampered),
                "MMAP_REPLAY_JOURNAL_INVALID");
        check(contents(layout).equals(before), "nothing damaged is added");

        ImportFeedback card = ImportFeedback.tilesWaiting(1, null);
        check(card.action == ImportFeedback.Action.CHECK_TILES &&
                card.detail.startsWith("1 place of the game world has no "),
                card.detail);
        ImportSession session = new ImportSession();
        session.reopenTiles(0);
        check(session.view(0L) == null, "nothing to settle, no card");
        session.reopenTiles(1200);
        check(session.view(0L).detail.startsWith(
                "1,200 places of the game world have no movement map"),
                session.view(0L).detail);
        session.reopenTiles(0);
        check(session.view(0L) == null, "an offer that is settled goes");
        session.reopenTiles(1200);
        check(session.beginTiles(1000L) && session.tilesRunning() &&
                !session.databaseRunning() && !session.transfer(),
                "the check is its own kind of work");
        check(session.view(2000L).step.startsWith("Step 1 of 2") &&
                session.view(2000L).action == ImportFeedback.Action.CANCEL,
                "reading first");
        new TileProgress(session, () -> 300).progress(300, 1200);
        check(session.view(2000L).percent == 25 &&
                session.view(2000L).detail.equals("300 of 1,200 places"),
                session.view(2000L).detail);
        expectFail(() -> new TileProgress(session, () -> 600),
                "EXTRACTION_THERMAL_HOT");
        session.cancel();
        expectFail(() -> new TileProgress(session, () -> 300).alive(),
                "IMPORT_CANCELLED");
        session.end(ImportFeedback.tilesDone(
                new MmapReplay.Result(1199, 1)));
        check(session.view(0L).detail.equals("1,199 places of the game " +
                "world have nothing to walk on. 1 missing movement map was " +
                "built again."), session.view(0L).detail);
        assertions++;
    }

    /** The chosen folder of an export, with a storage that can fail. */
    private static final class FakeFolder implements GameDataExport.Target,
            GameDataExport.Listener {
        final Path root;
        String fault = "";
        int written;
        int stopAfter = Integer.MAX_VALUE;
        long free = -1L;
        long done;
        long total;

        FakeFolder(Path root) throws IOException {
            this.root = root;
            Files.createDirectories(root);
        }

        @Override
        public String root() {
            return "";
        }

        @Override
        public List<SafImport.Doc> children(String parent)
                throws IOException {
            List<SafImport.Doc> docs = new ArrayList<>();
            try (java.util.stream.Stream<Path> all = Files.list(
                    root.resolve(parent))) {
                for (Path path : (Iterable<Path>) all::iterator) {
                    boolean folder = Files.isDirectory(path);
                    docs.add(new SafImport.Doc(root.relativize(path)
                            .toString(), path.getFileName().toString(),
                            folder ? SafImport.MIME_TYPE_DIRECTORY :
                                    "application/octet-stream",
                            folder ? 0L : Files.size(path)));
                }
            }
            return docs;
        }

        @Override
        public InputStream open(String id) throws IOException {
            return Files.newInputStream(root.resolve(id));
        }

        @Override
        public String create(String parent, String name, boolean folder)
                throws IOException {
            Path path = root.resolve(parent).resolve(name);
            if (folder) {
                Files.createDirectory(path);
            } else {
                Files.createFile(path);
            }
            return root.relativize(path).toString();
        }

        @Override
        public java.io.OutputStream write(String file) throws IOException {
            if (++written > stopAfter) {
                throw new IOException("ENOSPC");
            }
            Path path = root.resolve(file);
            if ("bit".equals(fault) && file.endsWith(".mmtile")) {
                return new java.io.ByteArrayOutputStream() {
                    @Override
                    public void close() throws IOException {
                        byte[] data = toByteArray();
                        data[data.length / 2] ^= 1;
                        Files.write(path, data);
                    }
                };
            }
            return Files.newOutputStream(path);
        }

        @Override
        public void delete(String file) throws IOException {
            Files.delete(root.resolve(file));
        }

        @Override
        public long freeBytes(String file) {
            return free;
        }

        @Override
        public boolean cancelled() {
            return "cancel".equals(fault) && done > total / 2;
        }

        @Override
        public void progress(long now, long all) {
            check(now >= done && now <= all, "progress " + now + "/" + all);
            done = now;
            total = all;
        }
    }

    private static void testGameDataExport(Path tmp) throws Exception {
        Path root = tmp.resolve("data-export");
        CompanionLayout layout = installedTiles(root.resolve("app"));
        writeFile(layout.configDir().resolve("db-credentials"),
                "secret".getBytes(StandardCharsets.UTF_8));
        writeFile(layout.dbDataDir().resolve("ibdata1"), new byte[]{1});
        writeFile(layout.settingsFile(), new byte[]{1});
        Path data = layout.gameDataDir();
        writeFile(data.resolve("dbc/enGB/Item.dbc"), dbcFixture());
        // Zero bytes are allowed for a table.
        writeFile(data.resolve("dbc/Empty.dbc"), new byte[0]);
        GameDataManifest.generate(data, "enGB", "selftest").write(
                layout.gameManifest());
        Files.write(data.resolve(".loa-game-data-staged.json"),
                GameDataManifest.read(layout.gameManifest()).markerJson()
                        .getBytes(StandardCharsets.UTF_8));
        Map<String, String> before = contents(layout);
        String sha = GameDataManifest.read(layout.gameManifest()).sha256;
        String name = "MoPDroid game data enGB " + sha.substring(0, 8);

        // A full storage, then the same folder again.
        FakeFolder folder = new FakeFolder(root.resolve("shared"));
        writeFile(folder.root.resolve("Holiday.jpg"), new byte[]{9});
        folder.stopAfter = 6;
        expectFail(() -> GameDataExport.run(layout, folder, folder),
                "ENOSPC");
        Path copy = folder.root.resolve(name);
        check(Files.exists(copy.resolve("COPY-NOT-FINISHED.txt")) &&
                !Files.exists(copy.resolve("game-data-manifest.json")),
                "an unfinished copy says so");
        expectFail(() -> GameDataExport.requireFinished(folder, name),
                "IMPORT_COPY_NOT_FINISHED");
        folder.stopAfter = Integer.MAX_VALUE;
        folder.written = 0;
        folder.done = 0L;
        // The last one was cut off, an earlier one has rotted.
        try (java.util.stream.Stream<Path> all = Files.walk(copy)) {
            for (Path path : (Iterable<Path>) all.filter(
                    Files::isRegularFile)::iterator) {
                if (path.endsWith("0001.cam")) {
                    Files.write(path, new byte[]{7});
                }
            }
        }
        GameDataExport.Result result = GameDataExport.run(layout, folder,
                folder);
        GameDataManifest.Stored manifest = GameDataManifest.read(
                layout.gameManifest());
        check(result.files == manifest.fileCount &&
                result.folder.equals(name) && folder.done == folder.total &&
                folder.written < manifest.fileCount + 2,
                "the rest is copied " + folder.written);
        Set<String> names = new TreeSet<>();
        try (java.util.stream.Stream<Path> all = Files.walk(copy)) {
            all.filter(Files::isRegularFile).forEach(path -> names.add(
                    copy.relativize(path).toString()));
        }
        Set<String> wanted = new TreeSet<>();
        for (GameDataManifest.FileEntry entry : manifest.files()) {
            wanted.add(entry.path);
            check(Arrays.equals(Files.readAllBytes(copy.resolve(entry.path)),
                    Files.readAllBytes(data.resolve(entry.path))),
                    entry.path);
        }
        wanted.add("game-data-manifest.json");
        check(names.equals(wanted), "game data and its list only " + names);
        check(contents(layout).equals(before), "the installed set is the " +
                "same");
        check(Files.exists(folder.root.resolve("Holiday.jpg")),
                "other files stay");

        // The importing side compares with the list that came along.
        Path list = root.resolve("list.json");
        GameDataExport.requireFinished(folder, name);
        GameDataExport.keepList(folder, name, list);
        check(GameDataManifest.localeOf(copy, "enUS").equals("enGB") &&
                GameDataManifest.localeOf(root, "enUS").equals("enUS"),
                "the language comes from the tables");
        GameDataExport.requireSame(list, GameDataManifest.generate(copy,
                "enUS", "import"));
        Path tile = copy.resolve("mmaps/0001_10_10.mmtile");
        byte[] saved = Files.readAllBytes(tile);
        Files.delete(tile);
        expectFail(() -> GameDataExport.requireSame(list,
                GameDataManifest.generate(copy, "enUS", "import")),
                "IMPORT_SOURCE_CHANGED files=");
        saved[3]++;
        Files.write(tile, saved);
        expectFail(() -> GameDataExport.requireSame(list,
                GameDataManifest.generate(copy, "enUS", "import")),
                "IMPORT_SOURCE_CHANGED differs");
        // Another folder without a list leaves none behind.
        GameDataExport.keepList(folder, "", list);
        check(!Files.exists(list), "no list from another copy");
        GameDataExport.requireSame(list, GameDataManifest.generate(copy,
                "enUS", "import"));

        // Finished before: compared again, the changed tile is replaced.
        folder.done = 0L;
        GameDataExport.run(layout, folder, folder);
        check(Arrays.equals(Files.readAllBytes(tile), Files.readAllBytes(
                data.resolve("mmaps/0001_10_10.mmtile"))), "copied again");

        for (String fault : new String[]{"bit", "cancel", "space", "foreign",
                "damaged"}) {
            FakeFolder bad = new FakeFolder(root.resolve("to-" + fault));
            bad.fault = fault;
            if ("space".equals(fault)) {
                bad.free = 100L * 1024L * 1024L;
            } else if ("foreign".equals(fault)) {
                writeFile(bad.root.resolve(name + "/maps/0009_01_01.map"),
                        new byte[]{1});
            } else if ("damaged".equals(fault)) {
                writeFile(data.resolve("cameras/0001.cam"), new byte[]{8});
            }
            expectFail(() -> GameDataExport.run(layout, bad, bad),
                    "bit".equals(fault) ? "EXPORT_VERIFY_FAILED" :
                    "cancel".equals(fault) ? "IMPORT_CANCELLED" :
                    "space".equals(fault) ? "EXPORT_STORAGE_LOW" :
                    "foreign".equals(fault) ? "EXPORT_UNEXPECTED_FILE" :
                            "GAME_DATA_HASH_MISMATCH");
            check(Files.exists(bad.root.resolve(name).resolve(
                    "COPY-NOT-FINISHED.txt")), "unfinished after " + fault);
        }
        writeFile(data.resolve("cameras/0001.cam"), new byte[]{6});
        check(contents(layout).equals(before), "only read");

        ImportSession session = new ImportSession();
        check(session.beginExport(0L) && session.exportRunning() &&
                session.view(0L).heading.equals("Copying the game data"),
                "a copy has its own card");
        session.copy(ImportFeedback.Copy.export(512L, 2048L, 1000L));
        check(session.view(1000L).percent == 25, "written and read back");
        session.end(ImportFeedback.exportStopped(true, ""));
        check(session.view(0L).action == ImportFeedback.Action.EXPORT_CHOOSE,
                "a cancelled copy can go on");
        assertions++;
    }

    private static void testExtractionAttempt(Path tmp) throws Exception {
        String fp = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String sig = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
        Path root = tmp.resolve("extraction-attempt");
        Path attempts = root.resolve("attempts");
        ExtractionAttempt attempt = ExtractionAttempt.create(attempts, "tables");
        Path out = attempt.out();
        writeFile(out.resolve("dbc/Map.dbc"), mapDbcFixture());
        writeFile(out.resolve("dbc/LiquidType.dbc"), new byte[]{1, 2});
        writeFile(out.resolve("cameras/list"), new byte[]{3});
        Map<String, ExtractionState.FileRecord> records =
                attempt.collectOutputRecords();
        check(records.containsKey("dbc/Map.dbc") && records.size() == 3,
                "attempt records include target paths");
        ExtractionState state = ExtractionState.open(
                root.resolve("state1.txt"), false, fp);
        attempt.writeReady("tables", sig, -1, records);
        expectFail(() -> ExtractionAttempt.readReady(attempt.root(),
                "tables", "other", -1),
                "EXTRACTION_ATTEMPT_SIGNATURE_MISMATCH");
        ExtractionAttempt.Ready ready = ExtractionAttempt.readReady(
                attempt.root(), "tables", sig, -1);
        Path data1 = root.resolve("data1");
        attempt.promoteDirectories(state, ready, data1,
                new String[]{"dbc", "cameras"});
        check(Files.isRegularFile(data1.resolve("dbc/Map.dbc")) &&
                Files.isRegularFile(data1.resolve("cameras/list")),
                "attempt directories promoted");
        check(state.matches("tables", sig) &&
                state.receipt("tables").files.size() == 3,
                "attempt promotion committed receipt");
        attempt.cleanupQuietly();
        check(!Files.exists(attempt.root()),
                "successful attempt cleaned");

        Path sentinel = root.resolve("outside-sentinel");
        writeFile(sentinel, "keep".getBytes(StandardCharsets.UTF_8));
        Path symAttempts = root.resolve("attempts-symlink");
        ExtractionAttempt bad = ExtractionAttempt.create(symAttempts, "vmaps");
        Files.createSymbolicLink(bad.out().resolve("escape"), sentinel);
        expectFail(bad::collectOutputRecords,
                "EXTRACTION_ATTEMPT_UNSAFE");
        bad.cleanupQuietly();
        check(Files.exists(sentinel),
                "attempt cleanup preserves symlink target");

        Path beforeAttempts = root.resolve("attempts-before");
        ExtractionAttempt before = ExtractionAttempt.create(beforeAttempts,
                "vmaps");
        writeFile(before.out().resolve("vmaps/0860.vmtree"),
                "vmaps".getBytes(StandardCharsets.UTF_8));
        Map<String, ExtractionState.FileRecord> beforeRecords =
                before.collectOutputRecords();
        ExtractionAttempt.testFault = point -> {
            if ("before_ready:vmaps".equals(point)) {
                throw new IOException("FAULT_TEST");
            }
        };
        try {
            expectFail(() -> before.writeReady("vmaps", sig, -1,
                    beforeRecords), "FAULT_TEST");
        } finally {
            ExtractionAttempt.testFault = null;
        }
        check(!Files.exists(before.readyPath()),
                "ready absent after pre-ready fault");
        check(ExtractionAttempt.findReady(beforeAttempts, "vmaps", "vmaps",
                sig, -1) == null,
                "unready attempt not promoted");
        check(!Files.exists(before.root()),
                "unready attempt discarded");

        Path partialAttempts = root.resolve("attempts-partial");
        ExtractionAttempt partial = ExtractionAttempt.create(
                partialAttempts, "mmap_0860");
        writeFile(partial.out().resolve("mmaps/0860_00_00.mmtile"),
                new byte[]{7, 8, 9});
        partial.writePartial("mmap:860", sig, 860);
        check(ExtractionAttempt.findReady(partialAttempts, "mmap_0860",
                "mmap:860", sig, 860) == null &&
                Files.isDirectory(partial.root(),
                        LinkOption.NOFOLLOW_LINKS),
                "partial mmap attempt survives ready lookup");
        ExtractionAttempt resumedPartial = ExtractionAttempt.findPartial(
                partialAttempts, "mmap_0860", "mmap:860", sig, 860);
        check(resumedPartial != null &&
                resumedPartial.root().equals(partial.root()) &&
                Files.isRegularFile(partial.out().resolve(
                        "mmaps/0860_00_00.mmtile")),
                "matching partial attempt is reusable");
        check(ExtractionAttempt.findPartial(partialAttempts, "mmap_0860",
                "mmap:860", "different", 860) == null &&
                !Files.exists(partial.root()),
                "mismatched partial attempt is rejected and removed");
        partial.cleanupQuietly();

        Path recAttempts = root.resolve("attempts-recovery");
        ExtractionAttempt rec = ExtractionAttempt.create(recAttempts, "tables");
        writeFile(rec.out().resolve("dbc/new.txt"),
                "new".getBytes(StandardCharsets.UTF_8));
        writeFile(rec.out().resolve("cameras/newcam.txt"),
                "cam".getBytes(StandardCharsets.UTF_8));
        Map<String, ExtractionState.FileRecord> recRecords =
                rec.collectOutputRecords();
        rec.writeReady("tables", sig, -1, recRecords);
        Path data2 = root.resolve("data2");
        writeFile(data2.resolve("dbc/old.txt"),
                "old".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(rec.old());
        Files.move(data2.resolve("dbc"), rec.old().resolve("dbc"),
                StandardCopyOption.ATOMIC_MOVE);
        Files.move(rec.out().resolve("dbc"), data2.resolve("dbc"),
                StandardCopyOption.ATOMIC_MOVE);
        ExtractionState state2 = ExtractionState.open(
                root.resolve("state2.txt"), false, fp);
        ExtractionAttempt.Ready recovered = ExtractionAttempt.findReady(
                recAttempts, "tables", "tables", sig, -1);
        check(recovered != null &&
                recovered.attempt.root().equals(rec.root()),
                "ready attempt found after partial promotion");
        recovered.attempt.promoteDirectories(state2, recovered, data2,
                new String[]{"dbc", "cameras"});
        check(Files.isRegularFile(data2.resolve("dbc/new.txt")) &&
                Files.isRegularFile(data2.resolve("cameras/newcam.txt")) &&
                !Files.exists(data2.resolve("dbc/old.txt")),
                "partial two-target promotion completed");
        check(Files.isRegularFile(rec.old().resolve("dbc/old.txt")),
                "displaced target retained in attempt");
        check(state2.matches("tables", sig),
                "recovered promotion committed receipt");
        rec.cleanupQuietly();

        Path corruptAttempts = root.resolve("attempts-corrupt");
        ExtractionAttempt corrupt = ExtractionAttempt.create(corruptAttempts,
                "tables");
        writeFile(corrupt.out().resolve("dbc/new.txt"),
                "new".getBytes(StandardCharsets.UTF_8));
        Map<String, ExtractionState.FileRecord> corruptRecords =
                corrupt.collectOutputRecords();
        corrupt.writeReady("tables", sig, -1, corruptRecords);
        ExtractionAttempt.Ready corruptReady = ExtractionAttempt.readReady(
                corrupt.root(), "tables", sig, -1);
        writeFile(corrupt.out().resolve("dbc/new.txt"),
                "tampered".getBytes(StandardCharsets.UTF_8));
        Path data4 = root.resolve("data4");
        writeFile(data4.resolve("dbc/old.txt"),
                "old".getBytes(StandardCharsets.UTF_8));
        ExtractionState state4 = ExtractionState.open(
                root.resolve("state4.txt"), false, fp);
        expectFail(() -> corrupt.promoteDirectories(state4, corruptReady,
                data4, new String[]{"dbc"}), "EXTRACTION_ATTEMPT_TARGET_MISMATCH");
        check(Files.isRegularFile(data4.resolve("dbc/old.txt")) &&
                !Files.exists(data4.resolve("dbc/new.txt")),
                "corrupt ready output does not displace target");
        check(!state4.matches("tables", sig),
                "corrupt ready output commits no receipt");
        corrupt.cleanupQuietly();

        Path invAttempts = root.resolve("attempts-inventoried");
        ExtractionAttempt inv = ExtractionAttempt.create(invAttempts, "vmaps");
        writeFile(inv.out().resolve("vmaps/0860.vmtree"),
                "vmaps".getBytes(StandardCharsets.UTF_8));
        Map<String, ExtractionState.FileRecord> invRecords =
                inv.collectOutputRecords();
        inv.writeReady("vmaps", sig, -1, invRecords);
        ExtractionAttempt.Ready invReady = ExtractionAttempt.readReady(
                inv.root(), "vmaps", sig, -1);
        Path data3 = root.resolve("data3");
        ExtractionState state3 = ExtractionState.open(
                root.resolve("state3.txt"), false, fp);
        ExtractionAttempt.testFault = point -> {
            if ("inventoried:vmaps".equals(point)) {
                throw new IOException("FAULT_TEST");
            }
        };
        try {
            expectFail(() -> inv.promoteDirectories(state3, invReady, data3,
                    new String[]{"vmaps"}), "FAULT_TEST");
        } finally {
            ExtractionAttempt.testFault = null;
        }
        check(!state3.matches("vmaps", sig),
                "receipt absent after commit-point fault");
        check(Files.isRegularFile(data3.resolve("vmaps/0860.vmtree")),
                "target promoted before commit fault");
        ExtractionAttempt.Ready recoveredInv = ExtractionAttempt.findReady(
                invAttempts, "vmaps", "vmaps", sig, -1);
        check(recoveredInv != null,
                "ready attempt preserved after commit fault");
        recoveredInv.attempt.promoteDirectories(state3, recoveredInv, data3,
                new String[]{"vmaps"});
        check(state3.matches("vmaps", sig),
                "partial promotion recovered to committed receipt");
        recoveredInv.attempt.cleanupQuietly();

        String[] crashPoints = {"before_ready:vmaps", "after_ready:vmaps",
                "promoted:vmaps:vmaps", "inventoried:vmaps",
                "committed:vmaps"};
        for (int i = 0; i < crashPoints.length; i++) {
            String point = crashPoints[i];
            Path crashRoot = root.resolve("crash-" + i);
            Path crashSource = crashRoot.resolve("source");
            writeFile(crashSource.resolve("Data/enUS/patch.MPQ"),
                    "mpq-data".getBytes(StandardCharsets.UTF_8));
            Path[] crashTools = makeExtractionTools(
                    crashRoot.resolve("tools"));
            Path crashData = crashRoot.resolve("data");
            Path crashWork = crashRoot.resolve("work");
            String javaBin = Paths.get(System.getProperty("java.home"),
                    "bin", "java").toString();
            String classpath = System.getProperty("java.class.path", "");
            List<String> command = new ArrayList<>(Arrays.asList(javaBin,
                    "-Djava.home=" + System.getProperty("java.home", ""),
                    "-cp", classpath,
                    "org.loa.companion.core.CoreSelfTest", "attemptcrash",
                    crashSource.toString(), crashData.toString(),
                    crashWork.toString(), crashTools[0].toString(),
                    crashTools[1].toString(), crashTools[2].toString(),
                    crashTools[3].toString(), point));
            Path crashLog = crashRoot.resolve("child.log");
            int childCode = runLockProbe(command, crashLog);
            check(childCode == 77,
                    "child halted at " + point + " code=" + childCode +
                            " log=" + (Files.exists(crashLog) ?
                            new String(Files.readAllBytes(crashLog),
                                    StandardCharsets.UTF_8) : ""));
            FakeExtractionExecutor resumeExecutor =
                    new FakeExtractionExecutor(18273);
            ExtractionEngine resumeEngine = new ExtractionEngine(
                    new ExtractionEngine.Config(crashSource, crashData,
                            crashWork, "enUS", ExtractionEngine.TARGET_BUILD,
                            true, 2, crashTools[0], crashTools[1],
                            crashTools[2], crashTools[3]), resumeExecutor,
                    new FakeExtractionListener());
            try (ExtractionLock lease = ExtractionLock.acquire(crashWork)) {
                ExtractionEngine.Result resumed = resumeEngine.runLeased(true,
                        lease);
                check(resumed.maps == 1 && resumed.tiles == 1 &&
                        resumed.mmapTiles == 1,
                        "halted extraction resumed result " + point);
            }
            int expectedVmapRuns = point.startsWith("before_ready:")
                    ? 1 : 0;
            check(resumeExecutor.tablesRuns == 0 &&
                    resumeExecutor.mapRuns == 0 &&
                    resumeExecutor.vmapExtractRuns == expectedVmapRuns &&
                    resumeExecutor.vmapAssembleRuns == expectedVmapRuns &&
                    resumeExecutor.mmapRuns == 1,
                    "resume stage run counts " + point);
            check(Files.isRegularFile(crashData.resolve("vmaps/0860.vmtree")),
                    "recovered vmaps published " + point);
        }
        assertions++;
    }

    private static void testExtractionFlatAttempt(Path tmp) throws Exception {
        String fp = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String sig = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
        Path root = tmp.resolve("extraction-flat");
        Path attempts = root.resolve("attempts");
        Path data = root.resolve("data");
        writeFile(data.resolve("maps/0860_29_24.map"), "stale".getBytes());
        writeFile(data.resolve("maps/0860_notes.txt"), "keep".getBytes());
        writeFile(data.resolve("maps/0861_01_01.map"), "other".getBytes());
        Path inventory = root.resolve("inventories/0860.txt");
        ExtractionAttempt mapAttempt = ExtractionAttempt.create(attempts,
                "map_0860");
        writeFile(mapAttempt.out().resolve("maps/0860_29_25.map"),
                "new-map".getBytes());
        Map<String, ExtractionState.FileRecord> mapRecords =
                mapAttempt.collectOutputRecords();
        mapAttempt.writeReady("map:860", sig, 860, mapRecords);
        ExtractionAttempt.Ready mapReady = ExtractionAttempt.readReady(
                mapAttempt.root(), "map:860", 860);
        ExtractionState state = ExtractionState.open(
                root.resolve("state-map.txt"), false, fp);
        byte[] mapInventory = "map 860 present\nmaps/0860_29_25.map\nend 1\n"
                .getBytes(StandardCharsets.UTF_8);
        mapAttempt.promoteFlat(state, mapReady, data, "maps", false,
                inventory, mapInventory);
        check(Files.isRegularFile(data.resolve("maps/0860_29_25.map")) &&
                !Files.exists(data.resolve("maps/0860_29_24.map")) &&
                Files.readString(data.resolve("maps/0860_notes.txt"))
                        .equals("keep") &&
                Files.isRegularFile(data.resolve("maps/0861_01_01.map")),
                "flat map promotion replaced owned files only");
        check(Files.readString(inventory).equals(
                "map 860 present\nmaps/0860_29_25.map\nend 1\n"),
                "flat map promotion published inventory sidecar");
        check(state.matches("map:860", sig) &&
                state.receipt("map:860").files.size() == 1 &&
                state.receipt("map:860").files.containsKey(
                        "maps/0860_29_25.map"),
                "flat map promotion committed manifest receipt");
        mapAttempt.cleanupQuietly();

        Path dataAbsent = root.resolve("data-absent");
        writeFile(dataAbsent.resolve("maps/0862_01_01.map"),
                "stale".getBytes());
        writeFile(dataAbsent.resolve("maps/0863_01_01.map"),
                "other".getBytes());
        Path absentInventory = root.resolve("inventories/0862.txt");
        ExtractionAttempt absent = ExtractionAttempt.create(attempts,
                "map_0862");
        Map<String, ExtractionState.FileRecord> emptyRecords =
                absent.collectOutputRecords();
        absent.writeReady("map:862", sig, 862, emptyRecords);
        ExtractionAttempt.Ready absentReady = ExtractionAttempt.readReady(
                absent.root(), "map:862", 862);
        ExtractionState stateAbsent = ExtractionState.open(
                root.resolve("state-absent.txt"), false, fp);
        byte[] absentInventoryBytes = "map 862 absent\nend 0\n"
                .getBytes(StandardCharsets.UTF_8);
        absent.promoteFlat(stateAbsent, absentReady, dataAbsent, "maps",
                false, absentInventory, absentInventoryBytes);
        check(!Files.exists(dataAbsent.resolve("maps/0862_01_01.map")) &&
                Files.isRegularFile(dataAbsent.resolve("maps/0863_01_01.map")),
                "absent flat map removes only owned stale files");
        check(Files.readString(absentInventory).equals(
                "map 862 absent\nend 0\n") &&
                stateAbsent.matches("map:862", sig) &&
                stateAbsent.receipt("map:862").files.isEmpty(),
                "absent flat map commits empty receipt and sidecar");
        absent.cleanupQuietly();

        Path dataPartial = root.resolve("data-partial");
        writeFile(dataPartial.resolve("mmaps/0860_29_24.mmtile"),
                "stale".getBytes());
        writeFile(dataPartial.resolve("mmaps/0860_notes.txt"),
                "keep".getBytes());
        writeFile(dataPartial.resolve("mmaps/0861_01_01.mmtile"),
                "other".getBytes());
        Path reportPartial = root.resolve("reports/0860.txt");
        ExtractionAttempt partial = ExtractionAttempt.create(attempts,
                "mmap_0860");
        writeFile(partial.out().resolve("mmaps/0860.mmap"),
                mmapBaseFixture());
        writeFile(partial.out().resolve("mmaps/0860_29_25.mmtile"),
                mmapTileFixture(25, 29));
        Map<String, ExtractionState.FileRecord> partialRecords =
                partial.collectOutputRecords();
        partial.writeReady("mmap:860", sig, 860, partialRecords);
        ExtractionAttempt.Ready partialReady = ExtractionAttempt.readReady(
                partial.root(), "mmap:860", 860);
        ExtractionState statePartial = ExtractionState.open(
                root.resolve("state-partial.txt"), false, fp);
        ExtractionAttempt.testFault = point -> {
            if ("flat_file:mmap:860:mmaps/0860_29_25.mmtile".equals(point)) {
                throw new IOException("FAULT_TEST");
            }
        };
        try {
            expectFail(() -> partial.promoteFlat(statePartial, partialReady,
                    dataPartial, "mmaps", true, reportPartial, new byte[0]),
                    "FAULT_TEST");
        } finally {
            ExtractionAttempt.testFault = null;
        }
        check(Files.isRegularFile(
                dataPartial.resolve("mmaps/0860_29_25.mmtile")) &&
                !Files.exists(dataPartial.resolve("mmaps/0860.mmap")) &&
                !Files.exists(dataPartial.resolve("mmaps/0860_29_24.mmtile")) &&
                Files.readString(dataPartial.resolve("mmaps/0860_notes.txt"))
                        .equals("keep") &&
                Files.isRegularFile(
                        dataPartial.resolve("mmaps/0861_01_01.mmtile")) &&
                !statePartial.matches("mmap:860", sig),
                "partial flat promotion moved tiles before header");
        ExtractionAttempt.Ready partialRecovered =
                ExtractionAttempt.readReady(partial.root(), "mmap:860", 860);
        partial.promoteFlat(statePartial, partialRecovered, dataPartial,
                "mmaps", true, reportPartial, new byte[0]);
        check(Files.isRegularFile(dataPartial.resolve("mmaps/0860.mmap")) &&
                Files.isRegularFile(
                        dataPartial.resolve("mmaps/0860_29_25.mmtile")) &&
                Files.readString(reportPartial).isEmpty() &&
                statePartial.matches("mmap:860", sig) &&
                statePartial.receipt("mmap:860").files.size() == 2,
                "flat promotion recovered missing source from manifest");
        partial.cleanupQuietly();

        String[] betweenDirs = {"maps", "mmaps"};
        String[] betweenExts = {".map", ".mmtile"};
        for (int j = 0; j < betweenDirs.length; j++) {
            final boolean mmap = j == 1;
            final String dir = betweenDirs[j];
            Path dataBetween = root.resolve("data-between-" + j);
            String name = "0867_01_01" + betweenExts[j];
            writeFile(dataBetween.resolve(dir).resolve(name),
                    "old".getBytes());
            ExtractionAttempt between = ExtractionAttempt.create(attempts,
                    (mmap ? "mmap" : "map") + "_0867");
            writeFile(between.out().resolve(dir).resolve(name),
                    "new".getBytes());
            Map<String, ExtractionState.FileRecord> betweenRecords =
                    between.collectOutputRecords();
            String key = (mmap ? "mmap" : "map") + ":867";
            between.writeReady(key, sig, 867, betweenRecords);
            ExtractionAttempt.Ready betweenReady = ExtractionAttempt.readReady(
                    between.root(), key, 867);
            ExtractionState betweenState = ExtractionState.open(
                    root.resolve("state-between-" + j + ".txt"), false, fp);
            String point = "flat_between:" + key + ":" + dir + "/" + name;
            ExtractionAttempt.testFault = hook -> {
                if (point.equals(hook)) {
                    throw new IOException("FAULT_TEST");
                }
            };
            try {
                expectFail(() -> between.promoteFlat(betweenState,
                        betweenReady, dataBetween, dir, mmap,
                        null, null), "FAULT_TEST");
            } finally {
                ExtractionAttempt.testFault = null;
            }
            check(Files.isRegularFile(between.out().resolve(
                            dir).resolve(name)) &&
                    !Files.exists(dataBetween.resolve(dir).resolve(name)) &&
                    !betweenState.matches(key, sig),
                    "flat target delete before move is recoverable " + dir);
            between.promoteFlat(betweenState, betweenReady, dataBetween,
                    dir, mmap, null, null);
            check(Files.readString(dataBetween.resolve(dir).resolve(name))
                            .equals("new") &&
                    betweenState.matches(key, sig),
                    "flat between recovery completed " + dir);
            between.cleanupQuietly();
        }

        Path dataCorrupt = root.resolve("data-corrupt");
        writeFile(dataCorrupt.resolve("maps/0865_01_02.map"),
                "wrong".getBytes());
        ExtractionAttempt corrupt = ExtractionAttempt.create(attempts,
                "map_0865");
        writeFile(corrupt.out().resolve("maps/0865_01_01.map"),
                "right".getBytes());
        Map<String, ExtractionState.FileRecord> corruptRecords =
                corrupt.collectOutputRecords();
        corrupt.writeReady("map:865", sig, 865, corruptRecords);
        ExtractionAttempt.Ready corruptReady = ExtractionAttempt.readReady(
                corrupt.root(), "map:865", 865);
        Files.delete(corrupt.out().resolve("maps/0865_01_01.map"));
        ExtractionState stateCorrupt = ExtractionState.open(
                root.resolve("state-corrupt.txt"), false, fp);
        expectFail(() -> corrupt.promoteFlat(stateCorrupt, corruptReady,
                dataCorrupt, "maps", false, null, null),
                "EXTRACTION_ATTEMPT_CORRUPT_STATE");
        check(Files.readString(dataCorrupt.resolve(
                "maps/0865_01_02.map")).equals("wrong") &&
                !stateCorrupt.matches("map:865", sig),
                "missing flat source requires matching target");
        corrupt.cleanupQuietly();

        Path sentinel = root.resolve("flat-sentinel");
        writeFile(sentinel, "keep".getBytes());
        Path dataUnsafe = root.resolve("data-unsafe");
        Files.createDirectories(dataUnsafe.resolve("maps"));
        Files.createSymbolicLink(dataUnsafe.resolve("maps/0866_01_01.map"),
                sentinel);
        ExtractionAttempt unsafe = ExtractionAttempt.create(attempts,
                "map_0866");
        writeFile(unsafe.out().resolve("maps/0866_01_02.map"),
                "new".getBytes());
        Map<String, ExtractionState.FileRecord> unsafeRecords =
                unsafe.collectOutputRecords();
        unsafe.writeReady("map:866", sig, 866, unsafeRecords);
        ExtractionAttempt.Ready unsafeReady = ExtractionAttempt.readReady(
                unsafe.root(), "map:866", 866);
        ExtractionState stateUnsafe = ExtractionState.open(
                root.resolve("state-unsafe.txt"), false, fp);
        expectFail(() -> unsafe.promoteFlat(stateUnsafe, unsafeReady,
                dataUnsafe, "maps", false, null, null),
                "EXTRACTION_ATTEMPT_UNSAFE");
        check(Files.isRegularFile(sentinel) &&
                Files.readString(sentinel).equals("keep") &&
                Files.exists(unsafe.root().resolve("ready")) &&
                !Files.exists(dataUnsafe.resolve("maps/0866_01_02.map")) &&
                !stateUnsafe.matches("map:866", sig),
                "flat promotion rejects symlinked owned target");
        unsafe.cleanupQuietly();
        assertions++;
    }

    private static void testExtractionFlatRecoveryRerun(Path tmp)
            throws Exception {
        String[] points = {
                "flat_file:map:860:maps/0860_29_25.map",
                "flat_file:mmap:860:mmaps/0860_29_25.mmtile"};
        for (int i = 0; i < points.length; i++) {
            String point = points[i];
            Path root = tmp.resolve("flat-recovery-" + i);
            Path source = root.resolve("source");
            writeFile(source.resolve("Data/enUS/patch.MPQ"),
                    "mpq-data".getBytes());
            Path[] tools = makeExtractionTools(root.resolve("tools"));
            Path data = root.resolve("data");
            Path work = root.resolve("work");
            String javaBin = Paths.get(System.getProperty("java.home"),
                    "bin", "java").toString();
            String classpath = System.getProperty("java.class.path", "");
            List<String> command = new ArrayList<>(Arrays.asList(javaBin,
                    "-Djava.home=" + System.getProperty("java.home", ""),
                    "-cp", classpath,
                    "org.loa.companion.core.CoreSelfTest", "attemptcrash",
                    source.toString(), data.toString(), work.toString(),
                    tools[0].toString(), tools[1].toString(),
                    tools[2].toString(), tools[3].toString(), point));
            Path childLog = root.resolve("child.log");
            check(runLockProbe(command, childLog) == 77,
                    "recovery child halted at " + point);
            Path damaged;
            if (i == 0) {
                damaged = data.resolve("maps/0860_29_25.map");
                writeFile(damaged, "corrupt".getBytes());
            } else {
                damaged = data.resolve("mmaps/0860_29_25.mmtile");
                Files.delete(damaged);
            }
            FakeExtractionExecutor executor = new FakeExtractionExecutor(18273);
            ExtractionEngine engine = new ExtractionEngine(
                    new ExtractionEngine.Config(source, data, work, "enUS",
                            ExtractionEngine.TARGET_BUILD, true, 2,
                            tools[0], tools[1], tools[2], tools[3]),
                    executor, new FakeExtractionListener());
            try (ExtractionLock lease = ExtractionLock.acquire(work)) {
                ExtractionEngine.Result result = engine.runLeased(true, lease);
                check(result.maps == 1 && result.tiles == 1 &&
                        result.mmapTiles == 1,
                        "damaged recovery reran cleanly " + point);
            }
            int expectedMapRuns = i == 0 ? 1 : 0;
            int expectedMmapRuns = 1;
            check(executor.mapRuns == expectedMapRuns &&
                    executor.vmapExtractRuns == expectedMapRuns &&
                    executor.vmapAssembleRuns == expectedMapRuns &&
                    executor.mmapRuns == expectedMmapRuns,
                    "damaged recovery reran only affected stages " + point);
            check(Arrays.equals(Files.readAllBytes(
                            data.resolve("maps/0860_29_25.map")),
                    mapFileFixture(18273)) &&
                    Arrays.equals(Files.readAllBytes(
                            data.resolve("mmaps/0860.mmap")),
                    mmapBaseFixture()) &&
                    Arrays.equals(Files.readAllBytes(
                            data.resolve("mmaps/0860_29_25.mmtile")),
                    mmapTileFixture(25, 29)),
                    "damaged recovery final data " + point);
        }
        assertions++;
    }

    private static void testExtractionFlatCrash(Path tmp) throws Exception {
        String[] points = {
                "before_ready:map:860",
                "after_ready:map:860",
                "receipt_removed:map:860",
                "flat_stale:map:860",
                "flat_file:map:860:maps/0860_29_25.map",
                "promoted:map:860:maps",
                "inventoried:map:860",
                "committed:map:860",
                "before_ready:mmap:860",
                "after_ready:mmap:860",
                "receipt_removed:mmap:860",
                "flat_stale:mmap:860",
                "flat_file:mmap:860:mmaps/0860_29_25.mmtile",
                "flat_file:mmap:860:mmaps/0860.mmap",
                "promoted:mmap:860:mmaps",
                "committed:mmap:860"};
        for (int i = 0; i < points.length; i++) {
            String point = points[i];
            Path crashRoot = tmp.resolve("flat-crash-" + i);
            Path crashSource = crashRoot.resolve("source");
            writeFile(crashSource.resolve("Data/enUS/patch.MPQ"),
                    "mpq-data".getBytes());
            Path[] crashTools = makeExtractionTools(
                    crashRoot.resolve("tools"));
            Path crashData = crashRoot.resolve("data");
            Path crashWork = crashRoot.resolve("work");
            String javaBin = Paths.get(System.getProperty("java.home"),
                    "bin", "java").toString();
            String classpath = System.getProperty("java.class.path", "");
            List<String> command = new ArrayList<>(Arrays.asList(javaBin,
                    "-Djava.home=" + System.getProperty("java.home", ""),
                    "-cp", classpath,
                    "org.loa.companion.core.CoreSelfTest", "attemptcrash",
                    crashSource.toString(), crashData.toString(),
                    crashWork.toString(), crashTools[0].toString(),
                    crashTools[1].toString(), crashTools[2].toString(),
                    crashTools[3].toString(), point));
            Path crashLog = crashRoot.resolve("child.log");
            int childCode = runLockProbe(command, crashLog);
            check(childCode == 77,
                    "flat child halted at " + point + " code=" + childCode +
                            " log=" + (Files.exists(crashLog) ?
                            new String(Files.readAllBytes(crashLog),
                                    StandardCharsets.UTF_8) : ""));
            if (point.contains(":map:") &&
                    !point.startsWith("committed:")) {
                writeFile(crashData.resolve("maps/0860_29_24.map"),
                        "stale".getBytes());
            }
            if (!point.startsWith("committed:")) {
                writeFile(crashData.resolve("mmaps/0860_29_24.mmtile"),
                        "stale".getBytes());
            }
            if (!Files.exists(crashData.resolve("maps/0860_29_25.map"))) {
                writeFile(crashData.resolve("maps/0860_29_25.map"),
                        "old".getBytes());
            }
            if (!Files.exists(crashData.resolve(
                    "mmaps/0860_29_25.mmtile"))) {
                writeFile(crashData.resolve("mmaps/0860_29_25.mmtile"),
                        "old-tile".getBytes());
            }
            if (!Files.exists(crashData.resolve("mmaps/0860.mmap"))) {
                writeFile(crashData.resolve("mmaps/0860.mmap"),
                        "old-base".getBytes());
            }
            writeFile(crashData.resolve("mmaps/0860_notes.txt"),
                    "keep".getBytes());
            writeFile(crashData.resolve("mmaps/0861_01_01.mmtile"),
                    mmapTileFixture(1, 1));
            FakeExtractionExecutor resumeExecutor =
                    new FakeExtractionExecutor(18273);
            ExtractionEngine resumeEngine = new ExtractionEngine(
                    new ExtractionEngine.Config(crashSource, crashData,
                            crashWork, "enUS", ExtractionEngine.TARGET_BUILD,
                            true, 2, crashTools[0], crashTools[1],
                            crashTools[2], crashTools[3]), resumeExecutor,
                    new FakeExtractionListener());
            try (ExtractionLock lease = ExtractionLock.acquire(crashWork)) {
                ExtractionEngine.Result resumed = resumeEngine.runLeased(true,
                        lease);
                check(resumed.maps == 1 && resumed.tiles == 1 &&
                        resumed.mmapTiles == 1,
                        "flat halted extraction resumed " + point);
            }
            boolean mapHalt = point.contains(":map:");
            int expectedMapRuns = mapHalt &&
                    point.startsWith("before_ready:") ? 1 : 0;
            int expectedMmapRuns = (mapHalt ||
                    point.startsWith("before_ready:")) ? 1 : 0;
            int expectedVmapRuns = mapHalt ? 1 : 0;
            check(resumeExecutor.tablesRuns == 0 &&
                    resumeExecutor.mapRuns == expectedMapRuns &&
                    resumeExecutor.vmapExtractRuns == expectedVmapRuns &&
                    resumeExecutor.vmapAssembleRuns == expectedVmapRuns &&
                    resumeExecutor.mmapRuns == expectedMmapRuns,
                    "flat resume stage run counts " + point +
                            " tables=" + resumeExecutor.tablesRuns +
                            " map=" + resumeExecutor.mapRuns +
                            " vmapE=" + resumeExecutor.vmapExtractRuns +
                            " vmapA=" + resumeExecutor.vmapAssembleRuns +
                            " mmap=" + resumeExecutor.mmapRuns);
            Files.delete(crashWork.resolve("inventories/0860.txt"));
            try (ExtractionLock lease = ExtractionLock.acquire(crashWork)) {
                ExtractionEngine.Result again = resumeEngine.runLeased(true,
                        lease);
                check(again.maps == 1 && again.tiles == 1 &&
                        again.mmapTiles == 1,
                        "flat second resume completed " + point);
            }
            int mapRuns = resumeExecutor.mapRuns;
            int vmapExtractRuns = resumeExecutor.vmapExtractRuns;
            int mmapRuns = resumeExecutor.mmapRuns;
            check(mapRuns == expectedMapRuns &&
                    vmapExtractRuns == expectedVmapRuns &&
                    resumeExecutor.vmapAssembleRuns == expectedVmapRuns &&
                    mmapRuns == expectedMmapRuns,
                    "flat second resume launched no tool " + point);
            boolean noAttempts;
            try (java.util.stream.Stream<Path> stream = Files.list(
                    crashWork.resolve("attempts"))) {
                noAttempts = !stream.findAny().isPresent();
            }
            check(noAttempts &&
                    Files.readString(crashWork.resolve(
                            "inventories/0860.txt")).equals(
                            "map 860 present\nmaps/0860_29_25.map\nend 1\n") &&
                    Arrays.equals(Files.readAllBytes(
                            crashData.resolve("maps/0860_29_25.map")),
                    mapFileFixture(18273)) &&
                    Arrays.equals(Files.readAllBytes(crashData.resolve(
                            "mmaps/0860.mmap")), mmapBaseFixture()) &&
                    Arrays.equals(Files.readAllBytes(
                            crashData.resolve("mmaps/0860_29_25.mmtile")),
                    mmapTileFixture(25, 29)) &&
                    !Files.exists(crashData.resolve(
                            "maps/0860_29_24.map")) &&
                    !Files.exists(crashData.resolve(
                            "mmaps/0860_29_24.mmtile")) &&
                    Files.readString(crashData.resolve(
                            "mmaps/0860_notes.txt")).equals("keep") &&
                    Arrays.equals(Files.readAllBytes(crashData.resolve(
                            "mmaps/0861_01_01.mmtile")),
                            mmapTileFixture(1, 1)) &&
                    Files.readString(crashWork.resolve(
                            "reports/0860.txt")).isEmpty(),
                    "flat resume final tree " + point);
        }
        assertions++;
    }

    private static void testSourceFingerprint(Path tmp) throws Exception {
        Path root = tmp.resolve("extraction-fingerprint");
        Path source = root.resolve("large");
        Path data = source.resolve("Data");
        Files.createDirectories(data);
        Path large = data.resolve("patch.MPQ");
        long size = 64L * 1024L * 1024L + 1L;
        try (RandomAccessFile file = new RandomAccessFile(large.toFile(),
                "rw")) {
            file.setLength(size);
            file.seek(0L);
            file.write(new byte[]{1, 2, 3});
            file.seek(size / 2L);
            file.write(new byte[]{4, 5, 6});
            file.seek(size - 3L);
            file.write(new byte[]{7, 8, 9});
        }
        FileTime fixed = FileTime.fromMillis(1700000000000L);
        Files.setLastModifiedTime(large, fixed);
        String before = ExtractionEngine.sourceFingerprint(source);
        try (RandomAccessFile file = new RandomAccessFile(large.toFile(),
                "rw")) {
            file.seek(16L);
            file.write(new byte[]{11, 12, 13});
        }
        Files.setLastModifiedTime(large, fixed);
        String after = ExtractionEngine.sourceFingerprint(source);
        check(!before.equals(after),
                "large source sample fingerprint detects change");
        // A replaced archive of the same size has a new time, wherever it
        // differs; the same file read again is still the same.
        check(after.equals(ExtractionEngine.sourceFingerprint(source)));
        try (RandomAccessFile file = new RandomAccessFile(large.toFile(),
                "rw")) {
            file.seek(size / 3L);
            file.write(new byte[]{21, 22, 23});
        }
        Files.setLastModifiedTime(large, FileTime.fromMillis(1700000060000L));
        check(!after.equals(ExtractionEngine.sourceFingerprint(source)),
                "a replaced large archive is another source");
        expectFail(() -> ExtractionEngine.requireUnchangedSource(source,
                after), "EXTRACTION_SOURCE_CHANGED");
        Path small = root.resolve("small");
        writeFile(small.resolve("Data/patch.MPQ"),
                "sample-a".getBytes(StandardCharsets.UTF_8));
        String smallBefore = ExtractionEngine.sourceFingerprint(small);
        writeFile(small.resolve("Data/patch.MPQ"),
                "sample-b".getBytes(StandardCharsets.UTF_8));
        String smallAfter = ExtractionEngine.sourceFingerprint(small);
        check(!smallBefore.equals(smallAfter),
                "small source content fingerprint detects change");
        ExtractionEngine.requireUnchangedSource(small, smallAfter);
        writeFile(small.resolve("Data/patch.MPQ"),
                "sample-c".getBytes(StandardCharsets.UTF_8));
        expectFail(() -> ExtractionEngine.requireUnchangedSource(
                small, smallAfter), "EXTRACTION_SOURCE_CHANGED");
        expectFail(() -> ExtractionEngine.requireUnchangedSource(
                small, "invalid"), "EXTRACTION_SOURCE_CHANGED");
        assertions++;
    }

    private static void testExtractionProcessExecutor(Path tmp)
            throws Exception {
        Path dir = tmp.resolve("extraction-process");
        Path logDir = dir.resolve("logs");
        Files.createDirectories(logDir);
        Path script = dir.resolve("tool.sh");
        writeExecutable(script, "#!/bin/sh\nprintf 'hello\\n'\nexit 3\n");
        ExtractionProcessExecutor executor = new ExtractionProcessExecutor();
        FakeExtractionListener listener = new FakeExtractionListener();
        ExtractionEngine.ToolResult result = executor.run("nonzero",
                Arrays.asList(script.toString()), dir,
                logDir.resolve("nonzero.log"), listener);
        check(result.exitCode == 3 && !result.cancelled,
                "process executor exit code");
        check(readText(logDir.resolve("nonzero.log")).contains("hello"),
                "process executor log capture");
        Path ended = dir.resolve("ended.sh");
        writeExecutable(ended, "#!/bin/sh\nkill -9 $$\n");
        result = executor.run("ended", Arrays.asList(ended.toString()), dir,
                logDir.resolve("ended.log"), listener);
        check(result.exitCode == 137 && !result.cancelled,
                "a tool ended from outside is told apart");

        Path flood = dir.resolve("flood.sh");
        writeExecutable(flood,
                "#!/bin/sh\nhead -c 5000000 /dev/zero\nexit 0\n");
        ExtractionEngine.ToolResult flooded = executor.run("flood",
                Arrays.asList(flood.toString()), dir,
                logDir.resolve("flood.log"), listener);
        check(flooded.exitCode == 0 && !flooded.cancelled,
                "process executor flood exit");
        Path floodLog = logDir.resolve("flood.log");
        byte[] logBytes = Files.readAllBytes(floodLog);
        check(logBytes.length <= ExtractionProcessExecutor.MAX_LOG_BYTES &&
                new String(logBytes, StandardCharsets.UTF_8)
                        .contains("[log truncated]"),
                "process executor log truncated marker");

        Path markerScript = dir.resolve("marker.sh");
        writeExecutable(markerScript,
                "#!/bin/sh\n" +
                "printf 'COMPANION_MMAP_PROGRESS v1 map=860 " +
                "done=64 total=128 generated=60 skipped=2 reused=2\\n'\n" +
                "printf 'COMPANION_MMAP_PROGRESS v1 map=860 " +
                "done=3 total=2 generated=1 skipped=1 reused=1\\n'\n" +
                "printf 'COMPANION_MMAP_PROGRESS v1 map=860 " +
                "done=4 total=4 generated=3 skipped=0 reused=0\\n'\n" +
                "printf 'COMPANION_MMAP_PROGRESS v1 map=860 " +
                "done=5 total=4 generated=5 skipped=0 reused=0\\n'\n" +
                "printf 'COMPANION_MMAP_PROGRESS v1 '; " +
                "head -c 2000 /dev/zero | tr '\\0' 'A'; printf '\\n'\n" +
                "printf 'COMPANION_MMAP_PROGRESS v1 map=860 " +
                "done=128 total=128 generated=110 skipped=10 reused=8\\n'\n");
        final java.util.List<int[]> tileProgress = new java.util.ArrayList<>();
        ExtractionEngine.Listener markerListener =
                new ExtractionEngine.Listener() {
                    @Override
                    public boolean isCancelled() {
                        return false;
                    }

                    @Override
                    public void heartbeat() {
                    }

                    @Override
                    public void progress(String stage, int completed,
                                         int total) {
                    }

                    @Override
                    public void mmapTileProgress(int mapId, int done,
                                                 int total, int generated,
                                                 int skipped, int reused) {
                        tileProgress.add(new int[]{mapId, done, total,
                                generated, skipped, reused});
                    }
                };
        ExtractionEngine.ToolResult marked = executor.run("marker",
                Arrays.asList(markerScript.toString()), dir,
                logDir.resolve("marker.log"), markerListener);
        check(marked.exitCode == 0 && tileProgress.size() == 2,
                "executor parses valid mmap markers and ignores malformed");
        check(Arrays.equals(tileProgress.get(0),
                new int[]{860, 64, 128, 60, 2, 2}) &&
                Arrays.equals(tileProgress.get(1),
                        new int[]{860, 128, 128, 110, 10, 8}),
                "executor forwards exact mmap marker counters");

        Path sleeper = dir.resolve("sleep.sh");
        writeExecutable(sleeper, "#!/bin/sh\nsleep 10\n");
        final int[] checks = new int[]{0};
        ExtractionEngine.Listener cancelListener =
                new ExtractionEngine.Listener() {
                    @Override
                    public boolean isCancelled() {
                        checks[0]++;
                        return checks[0] > 1;
                    }

                    @Override
                    public void heartbeat() {
                    }

                    @Override
                    public void progress(String stage, int completed,
                                         int total) {
                    }
                };
        ExtractionEngine.ToolResult cancelled = executor.run("cancel",
                Arrays.asList(sleeper.toString()), dir,
                logDir.resolve("cancel.log"), cancelListener);
        check(cancelled.cancelled, "process executor cancellation");

        final int[] terminateCalls = new int[]{0};
        final int[] killCalls = new int[]{0};
        ExtractionLock.Child survivingChild = new ExtractionLock.Child() {
            @Override
            public boolean isAlive() {
                return true;
            }

            @Override
            public boolean waitFor(long timeout, TimeUnit unit) {
                return false;
            }

            @Override
            public void destroy() {
                terminateCalls[0]++;
            }

            @Override
            public void destroyForcibly() {
                killCalls[0]++;
            }
        };
        check(!ExtractionProcessExecutor.stopChild(survivingChild, 20L),
                "surviving child reports not reaped");
        check(terminateCalls[0] == 1 && killCalls[0] == 1,
                "surviving child received polite and forced kill");

        final boolean[] killTargetAlive = new boolean[]{true};
        final int[] forceKills = new int[]{0};
        ExtractionLock.Child forcedChild = new ExtractionLock.Child() {
            @Override
            public boolean isAlive() {
                return killTargetAlive[0];
            }

            @Override
            public boolean waitFor(long timeout, TimeUnit unit)
                    throws InterruptedException {
                if (Thread.interrupted()) {
                    throw new InterruptedException();
                }
                Thread.sleep(5L);
                return !killTargetAlive[0];
            }

            @Override
            public void destroy() {
            }

            @Override
            public void destroyForcibly() {
                forceKills[0]++;
                killTargetAlive[0] = false;
            }
        };
        Thread.currentThread().interrupt();
        boolean forcedReaped =
                ExtractionProcessExecutor.stopChild(forcedChild, 20L);
        boolean interruptRestored = Thread.interrupted();
        check(forcedReaped && forceKills[0] == 1,
                "interrupted stop still forces kill");
        check(interruptRestored,
                "interrupted stop restores interrupt status");

        Path stubborn = dir.resolve("stubborn.sh");
        writeExecutable(stubborn,
                "#!/bin/sh\ntrap '' TERM\nexec sleep 30\n");
        final int[] stubbornChecks = new int[]{0};
        ExtractionEngine.Listener stubbornListener =
                new ExtractionEngine.Listener() {
                    @Override
                    public boolean isCancelled() {
                        stubbornChecks[0]++;
                        return stubbornChecks[0] > 1;
                    }

                    @Override
                    public void heartbeat() {
                    }

                    @Override
                    public void progress(String stage, int completed,
                                         int total) {
                    }
                };
        ExtractionProcessExecutor shortWait =
                new ExtractionProcessExecutor(150L);
        ExtractionEngine.ToolResult stubbornResult = shortWait.run(
                "stubborn", Arrays.asList(stubborn.toString()), dir,
                logDir.resolve("stubborn.log"), stubbornListener);
        check(stubbornResult.cancelled,
                "process executor forces kill after polite timeout");

        Path listenerFail = dir.resolve("listener-fail.sh");
        writeExecutable(listenerFail, "#!/bin/sh\nexec sleep 5\n");
        ExtractionEngine.Listener throwingListener =
                new ExtractionEngine.Listener() {
                    @Override
                    public boolean isCancelled() {
                        throw new RuntimeException("listener boom");
                    }

                    @Override
                    public void heartbeat() {
                    }

                    @Override
                    public void progress(String stage, int completed,
                                         int total) {
                    }
                };
        ExtractionProcessExecutor shortWaitListener =
                new ExtractionProcessExecutor(150L);
        boolean listenerFailed = false;
        try {
            shortWaitListener.run("listener",
                    Arrays.asList(listenerFail.toString()), dir,
                    logDir.resolve("listener.log"), throwingListener);
        } catch (RuntimeException exc) {
            listenerFailed = String.valueOf(exc.getMessage())
                    .contains("listener boom");
        }
        check(listenerFailed, "listener failure stops child and rethrows");

        Path pipeHolder = dir.resolve("pipe-holder.sh");
        writeExecutable(pipeHolder,
                "#!/bin/sh\nsleep 5 &\nexit 0\n");
        ExtractionEngine.Listener normalListener =
                new ExtractionEngine.Listener() {
                    @Override
                    public boolean isCancelled() {
                        return false;
                    }

                    @Override
                    public void heartbeat() {
                    }

                    @Override
                    public void progress(String stage, int completed,
                                         int total) {
                    }
                };
        long pipeStart = System.nanoTime();
        ExtractionEngine.ToolResult pipeResult = shortWaitListener.run(
                "pipe", Arrays.asList(pipeHolder.toString()), dir,
                logDir.resolve("pipe.log"), normalListener);
        long pipeElapsedMs = TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - pipeStart);
        check(pipeResult.exitCode == 0 && pipeElapsedMs < 2000L,
                "bounded drain join for descendant pipe holder");
        assertions++;
    }

    private static final class FakeExtractionExecutor
            implements ExtractionEngine.Executor {
        final int mapBuild;
        String failStage;
        String cancelStage;
        /** What the failing stage ends with and says about the game files. */
        int failCode = 2;
        String failLine = "";
        ExtractionLock.Child notReapedChild;
        boolean invalidMap;
        String mapInventoryMode;
        String mmapBaseMode;
        boolean mmapIoSkip;
        String mmapSkip = "";
        /** Adds a map without terrain, 0389, with one tile and one reason. */
        boolean objectMap;
        String vmapMaps = "";
        /** A finished file of the solid objects that is not there. */
        String lostObjects = "";
        int tablesRuns;
        int mapRuns;
        int vmapExtractRuns;
        int vmapAssembleRuns;
        int mmapRuns;

        FakeExtractionExecutor(int mapBuild) {
            this.mapBuild = mapBuild;
        }

        @Override
        public ExtractionEngine.ToolResult run(String stage,
                                               List<String> argv, Path cwd,
                                               Path logFile,
                                               ExtractionEngine.Listener listener)
                throws IOException {
            Files.write(logFile, (stage + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            if ("tables".equals(stage)) {
                tablesRuns++;
            } else if (stage.startsWith("map_")) {
                mapRuns++;
            } else if ("vmaps_extract".equals(stage)) {
                vmapExtractRuns++;
            } else if ("vmaps_assemble".equals(stage)) {
                vmapAssembleRuns++;
            } else if (stage.startsWith("mmap_")) {
                mmapRuns++;
            }
            if (notReapedChild != null) {
                throw new ExtractionProcessExecutor.ChildNotReapedException(
                        stage, notReapedChild, null);
            }
            if (stage.equals(failStage)) {
                Files.write(logFile, (stage + "\n" + failLine + "\n")
                        .getBytes(StandardCharsets.UTF_8));
                return new ExtractionEngine.ToolResult(failCode, false);
            }
            if (stage.equals(cancelStage)) {
                return new ExtractionEngine.ToolResult(-1, true);
            }
            if ("tables".equals(stage)) {
                Path out = Paths.get(extractionArg(argv, "-o"));
                writeFile(out.resolve("dbc/Map.dbc"), mapDbcFixture());
                writeFile(out.resolve("dbc/LiquidType.dbc"),
                        new byte[]{1, 2, 3});
                writeFile(out.resolve(SolidObjects.DOOR_TABLE),
                        doorTableFixture());
            } else if (stage.startsWith("map_")) {
                Path out = Paths.get(extractionArg(argv, "-o"));
                Path inventory = Paths.get(extractionArg(argv, "-n"));
                int mapId = Integer.parseInt(extractionArg(argv, "-m"));
                Path mapFile = out.resolve("maps/0860_29_25.map");
                writeFile(mapFile, invalidMap ? new byte[0] :
                        mapFileFixture(mapBuild));
                StringBuilder inventoryText = new StringBuilder();
                String header = "map " + mapId + " present\n";
                if ("wrong_map".equals(mapInventoryMode)) {
                    header = "map " + (mapId + 1) + " present\n";
                }
                String tile = "maps/0860_29_25.map\n";
                if ("bad_coord".equals(mapInventoryMode)) {
                    tile = "maps/0860_29_64.map\n";
                }
                if ("crlf".equals(mapInventoryMode)) {
                    header = header.replace("\n", "\r\n");
                    tile = tile.replace("\n", "\r\n");
                }
                inventoryText.append(header).append(tile);
                if ("missing_trailer".equals(mapInventoryMode)) {
                } else if ("bad_count".equals(mapInventoryMode)) {
                    inventoryText.append("end 2\n");
                } else if ("trailing".equals(mapInventoryMode)) {
                    inventoryText.append("end 1\n");
                    inventoryText.append("maps/0860_29_26.map\n");
                } else if ("blank_line".equals(mapInventoryMode)) {
                    inventoryText.append("end 1\n\n");
                } else if ("crlf".equals(mapInventoryMode)) {
                    inventoryText.append("end 1\r\n");
                } else if ("no_final_lf".equals(mapInventoryMode)) {
                    inventoryText.append("end 1");
                } else if ("plus_count".equals(mapInventoryMode)) {
                    inventoryText.append("end +1\n");
                } else if ("leading_zero".equals(mapInventoryMode)) {
                    inventoryText.append("end 01\n");
                } else if ("duplicate_tile".equals(mapInventoryMode)) {
                    inventoryText.append(tile).append("end 2\n");
                } else {
                    inventoryText.append("end 1\n");
                }
                writeFile(inventory, inventoryText.toString()
                        .getBytes(StandardCharsets.UTF_8));
            } else if ("vmaps_extract".equals(stage)) {
                vmapMaps = extractionArg(argv, "-m");
                check(extractionArg(argv, "--gameobjects").endsWith(
                        SolidObjects.DOOR_TABLE), "the finished table");
                rawObjectsFixture(cwd.resolve("Buildings"), objectMap);
            } else if ("vmaps_assemble".equals(stage)) {
                Path out = Paths.get(argv.get(2));
                solidObjectsFixture(out, objectMap);
                if (!lostObjects.isEmpty()) {
                    Files.delete(out.resolve(lostObjects));
                }
            } else if ("mmap_0389".equals(stage)) {
                Path mmapsDir = Paths.get(extractionArg(argv, "--output"));
                writeFile(mmapsDir.resolve("0389.mmap"), mmapBaseFixture());
                writeFile(mmapsDir.resolve("0389_31_31.mmtile"),
                        mmapTileFixture(31, 31));
                writeFile(Paths.get(extractionArg(argv, "--skipReport")),
                        "0389_31_32 no_vertices\n".getBytes(
                                StandardCharsets.UTF_8));
            } else if (stage.startsWith("mmap_")) {
                Path report = Paths.get(extractionArg(argv, "--skipReport"));
                Path mmapsDir = Paths.get(
                        extractionArg(argv, "--output"));
                Path baseFile = mmapsDir.resolve("0860.mmap");
                if ("missing".equals(mmapBaseMode)) {
                    // native header open failure publishes no base file
                } else if ("short".equals(mmapBaseMode)) {
                    writeFile(baseFile, new byte[]{1, 2, 3, 4});
                } else if ("symlink".equals(mmapBaseMode)) {
                    Files.createSymbolicLink(baseFile,
                            Paths.get("missing-target"));
                } else {
                    byte[] base = mmapBaseFixture();
                    ByteBuffer baseValues = ByteBuffer.wrap(base)
                            .order(ByteOrder.LITTLE_ENDIAN);
                    if ("origin_nan".equals(mmapBaseMode)) {
                        baseValues.putFloat(0, Float.NaN);
                    } else if ("origin_posinf".equals(mmapBaseMode)) {
                        baseValues.putFloat(4, Float.POSITIVE_INFINITY);
                    } else if ("origin_neginf".equals(mmapBaseMode)) {
                        baseValues.putFloat(8, Float.NEGATIVE_INFINITY);
                    } else if ("zero_tiles".equals(mmapBaseMode)) {
                        baseValues.putInt(20, 0);
                    } else if ("negative_tiles".equals(mmapBaseMode)) {
                        baseValues.putInt(20, -1);
                    } else if ("large_tiles".equals(mmapBaseMode)) {
                        baseValues.putInt(20, 4097);
                    } else if ("zero_polys".equals(mmapBaseMode)) {
                        baseValues.putInt(24, 0);
                    } else if ("size27".equals(mmapBaseMode)) {
                        base = Arrays.copyOf(base, 27);
                    } else if ("size29".equals(mmapBaseMode)) {
                        base = Arrays.copyOf(base, 29);
                    }
                    writeFile(baseFile, base);
                }
                if (mmapIoSkip) {
                    writeFile(report, ("0860_29_25 error_open_tile\n")
                            .getBytes(StandardCharsets.UTF_8));
                } else if (!mmapSkip.isEmpty()) {
                    writeFile(report, ("0860_29_25 " + mmapSkip + "\n")
                            .getBytes(StandardCharsets.UTF_8));
                } else {
                    writeFile(report, new byte[0]);
                    writeFile(mmapsDir.resolve("0860_29_25.mmtile"),
                            mmapTileFixture(25, 29));
                }
            }
            return new ExtractionEngine.ToolResult(0, false);
        }
    }

    private static final class FakeExtractionListener
            implements ExtractionEngine.Listener {
        boolean cancelOnPreflight;
        int heartbeats;
        final List<String> stages = new ArrayList<>();

        @Override
        public boolean isCancelled() {
            return cancelOnPreflight;
        }

        @Override
        public void heartbeat() {
            heartbeats++;
        }

        @Override
        public void progress(String stage, int completed, int total) {
            stages.add(stage);
        }
    }

    private static String extractionArg(List<String> argv, String flag) {
        int index = argv.indexOf(flag);
        if (index < 0 || index + 1 >= argv.size()) {
            throw new AssertionError("missing flag " + flag);
        }
        return argv.get(index + 1);
    }

    private static Path[] makeExtractionTools(Path dir) throws Exception {
        Files.createDirectories(dir);
        String[] names = {"mapextractor", "vmap4extractor",
                "vmap4assembler", "mmaps_generator"};
        Path[] tools = new Path[names.length];
        for (int i = 0; i < names.length; i++) {
            tools[i] = dir.resolve(names[i]);
            writeExecutable(tools[i], "#!/bin/sh\nexit 0\n");
        }
        return tools;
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

    private static void writeFile(Path path, byte[] data) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, data);
    }

    /** Three rows: a crate, a hall and one that names no model. */
    private static byte[] doorTableFixture() {
        byte[] names = ("\0World\\Crate.MDX\0World\\Hall.wmo\0x.mdl\0" +
                "World\\Odd.abc\0World.x\\Tree\0")
                .getBytes(StandardCharsets.US_ASCII);
        ByteBuffer table = ByteBuffer.allocate(20 + 5 * 8 + names.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        table.put("WDBC".getBytes(StandardCharsets.US_ASCII));
        for (int value : new int[]{5, 2, 8, names.length,
                7, 1, 8, 17, 9, 32, 11, 38, 12, 52}) {
            table.putInt(value);
        }
        return table.put(names).array();
    }

    private static ByteBuffer objects(int bytes) {
        return ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static byte[] door(int id, String name, int boundBytes) {
        return objects(9 + name.length() + boundBytes).putInt(id)
                .put((byte) 0).putInt(name.length())
                .put(name.getBytes(StandardCharsets.US_ASCII)).array();
    }

    private static byte[] placed(int map, int x, int y, int flags,
                                 int object, String name) {
        return objects(54 + ((flags & 4) == 0 ? 0 : 24) + name.length())
                .putInt(map).putInt(x).putInt(y).putInt(flags)
                .putShort((short) 0).putInt(object)
                .put(new byte[(flags & 4) == 0 ? 28 : 52])
                .putInt(name.length())
                .put(name.getBytes(StandardCharsets.ISO_8859_1)).array();
    }

    private static byte[] joined(byte[]... parts) throws IOException {
        java.io.ByteArrayOutputStream all =
                new java.io.ByteArrayOutputStream();
        for (byte[] part : parts) {
            all.write(part);
        }
        return all.toByteArray();
    }

    /** What the extractor lists: two crates on one tile, maybe a hall. */
    private static void rawObjectsFixture(Path raw, boolean hall)
            throws IOException {
        writeFile(raw.resolve(SolidObjects.LIST), joined(
                placed(860, 29, 25, 1, 1, "Crate.m2"),
                placed(860, 29, 25, 1, 2, "Crate.m2"), hall ?
                        placed(389, 65, 65, 6, 3, "Hall.wmo") :
                        new byte[0]));
        writeFile(raw.resolve(SolidObjects.DOOR_LIST), joined(
                "VMAP043\0".getBytes(StandardCharsets.US_ASCII),
                door(7, "Crate.m2", 0), door(8, "Hall.wmo", 0)));
    }

    /** What the assembler makes of it; the hall has no solid part here. */
    private static void solidObjectsFixture(Path out, boolean hall)
            throws IOException {
        byte[] magic = "VMAP_4.3".getBytes(StandardCharsets.US_ASCII);
        writeFile(out.resolve("0860.vmtree"), magic);
        writeFile(out.resolve("0860_29_25.vmtile"), joined(magic,
                objects(4).putInt(2).array()));
        writeFile(out.resolve("Crate.m2.vmo"), magic);
        writeFile(out.resolve(SolidObjects.DOORS), joined(magic,
                door(7, "Crate.m2", 24)));
        if (hall) {
            writeFile(out.resolve("Hall.wmo.vmo"), magic);
            writeFile(out.resolve("0389.vmtree"), treeFixture(17006f,
                    17006f, 17126f, 17126f));
        }
    }

    /** Every whole group and every single file that can get lost. */
    private static void testSolidObjects(Path tmp) throws Exception {
        Path root = tmp.resolve("solid-objects");
        Path raw = root.resolve("raw");
        Path out = root.resolve("vmaps");
        Path table = root.resolve("table.dbc");
        byte[] magic = "VMAP_4.3".getBytes(StandardCharsets.US_ASCII);
        List<Integer> hall = Collections.singletonList(389);
        String[][] faults = {{"0860.vmtree", "0860.vmtree"},
                {"0389.vmtree", "0389.vmtree"},
                {"0860_29_25.vmtile", "0860_29_25.vmtile"},
                {"Crate.m2.vmo", "Crate.m2.vmo"},
                {"Hall.wmo.vmo", "Hall.wmo.vmo"},
                {SolidObjects.DOORS, SolidObjects.DOORS}};
        writeFile(table, doorTableFixture());
        rawObjectsFixture(raw, true);
        solidObjectsFixture(out, true);
        check(SolidObjects.verify(raw, out, table, hall).summary().equals(
                "maps=2 tiles=1 models=2 doors_named=3 doors_solid=1"),
                SolidObjects.verify(raw, out, table, hall).summary());
        for (String[] fault : faults) {
            Files.delete(out.resolve(fault[0]));
            expectFail(() -> SolidObjects.verify(raw, out, table, hall),
                    "EXTRACTION_VMAPS_INCOMPLETE " + fault[1]);
            writeFile(out.resolve(fault[0]), new byte[8]);
            expectFail(() -> SolidObjects.verify(raw, out, table, hall),
                    "EXTRACTION_VMAPS_INCOMPLETE " + fault[1]);
            solidObjectsFixture(out, true);
        }
        writeFile(out.resolve("0860_29_25.vmtile"), joined(magic,
                objects(4).putInt(1).array()));
        expectFail(() -> SolidObjects.verify(raw, out, table, hall),
                "EXTRACTION_VMAPS_INCOMPLETE objects_in=0860_29_25.vmtile");
        solidObjectsFixture(out, true);
        writeFile(out.resolve(SolidObjects.DOORS), magic);
        expectFail(() -> SolidObjects.verify(raw, out, table, hall),
                "EXTRACTION_VMAPS_INCOMPLETE doors=0 named=3");
        writeFile(out.resolve(SolidObjects.DOORS), joined(magic,
                door(8, "Crate.m2", 24)));
        expectFail(() -> SolidObjects.verify(raw, out, table, hall),
                "EXTRACTION_VMAPS_INCOMPLETE door=8");
        writeFile(out.resolve(SolidObjects.DOORS), joined(magic,
                Arrays.copyOf(door(7, "Crate.m2", 24), 30)));
        expectFail(() -> SolidObjects.verify(raw, out, table, hall),
                "EXTRACTION_VMAPS_INCOMPLETE " + SolidObjects.DOORS);
        solidObjectsFixture(out, true);
        // The extractor has to have listed each map the client knows.
        expectFail(() -> SolidObjects.verify(raw, out, table,
                Arrays.asList(389, 409)),
                "EXTRACTION_VMAPS_INCOMPLETE maps_without_object=[409]");
        expectFail(() -> SolidObjects.verify(raw, out, table,
                Collections.singletonList(860)),
                "EXTRACTION_VMAPS_INCOMPLETE maps_without_object=[860]");
        Files.delete(raw.resolve(SolidObjects.DOOR_LIST));
        expectFail(() -> SolidObjects.verify(raw, out, table, hall),
                "EXTRACTION_VMAPS_INCOMPLETE " + SolidObjects.DOOR_LIST);
        rawObjectsFixture(raw, true);
        byte[] list = Files.readAllBytes(raw.resolve(SolidObjects.LIST));
        writeFile(raw.resolve(SolidObjects.LIST),
                Arrays.copyOf(list, list.length - 1));
        expectFail(() -> SolidObjects.verify(raw, out, table, hall),
                "EXTRACTION_VMAPS_INCOMPLETE placed_list");
        writeFile(raw.resolve(SolidObjects.LIST), list);
        rawObjectsFixture(raw, true);
        writeFile(table, Arrays.copyOf(doorTableFixture(),
                doorTableFixture().length + 5));
        SolidObjects.verify(raw, out, table, hall);
        writeFile(raw.resolve(SolidObjects.LIST), joined(list,
                placed(860, 29, 26, 1, 4, "Kr\u00e4n.m2")));
        writeFile(out.resolve("0860_29_26.vmtile"), joined(magic,
                objects(4).putInt(1).array()));
        SolidObjects.verify(raw, out, table, hall);
        solidObjectReports(raw, out, table, hall, list);
        // The assembler converts only the first model with a number on a
        // map; another one with that number cannot be asked for.
        byte[] crate = placed(860, 29, 25, 1, 1, "Crate.m2");
        byte[] ends = placed(389, 65, 65, 6, 3, "Hall.wmo");
        writeFile(raw.resolve(SolidObjects.LIST), joined(crate, crate,
                placed(860, 29, 26, 1, 1, "Other.m2"), ends));
        SolidObjects.verify(raw, out, table, hall);
        for (byte[][] other : new byte[][][]{
                {placed(860, 29, 26, 1, 5, "Other.m2"), ends},
                {ends, placed(389, 65, 65, 3, 1, "Other.m2"),
                        placed(860, 29, 26, 1, 4, "Crate.m2")}}) {
            writeFile(raw.resolve(SolidObjects.LIST), joined(crate, crate,
                    joined(other)));
            expectFail(() -> SolidObjects.verify(raw, out, table, hall),
                    "EXTRACTION_VMAPS_INCOMPLETE Other.m2.vmo");
        }
        writeFile(raw.resolve(SolidObjects.LIST), list);
        writeFile(table, Arrays.copyOf(doorTableFixture(), 60));
        expectFail(() -> SolidObjects.verify(raw, out, table, hall),
                "EXTRACTION_VMAPS_INCOMPLETE door_table");

        // In a run nothing incomplete is taken over, and it can go on.
        Path source = root.resolve("source");
        writeFile(source.resolve("Data/enUS/patch.MPQ"), new byte[]{1});
        Path[] tools = makeExtractionTools(root.resolve("tools"));
        Path data = root.resolve("output");
        FakeExtractionExecutor executor = new FakeExtractionExecutor(18414);
        executor.lostObjects = SolidObjects.DOORS;
        ExtractionEngine engine = new ExtractionEngine(
                new ExtractionEngine.Config(source, data,
                        root.resolve("work"), "enUS",
                        ExtractionEngine.TARGET_BUILD, true, 2, tools[0],
                        tools[1], tools[2], tools[3]), executor,
                new FakeExtractionListener());
        expectFail(() -> engine.run(false),
                "EXTRACTION_VMAPS_INCOMPLETE " + SolidObjects.DOORS);
        check(!Files.exists(data.resolve("vmaps/0860.vmtree")) &&
                executor.mmapRuns == 0, "nothing incomplete is used");
        executor.lostObjects = "";
        engine.run(true);
        check(Files.exists(data.resolve("vmaps/" + SolidObjects.DOORS)) &&
                executor.mapRuns == 1 && executor.vmapExtractRuns == 2,
                "only the solid objects are made again");
        assertions++;
    }

    /** A refusal says what is wrong with which entry, and where it is. */
    private static void solidObjectReports(Path raw, Path out, Path table,
                                           List<Integer> hall, byte[] list)
            throws Exception {
        Path placed = raw.resolve(SolidObjects.LIST);
        int all = list.length;
        // Two crates of 62 bytes and the hall of 86.
        check(all == 210, "bytes=" + all);
        String second = " entry=2 entry_at=62 bytes=";
        String crate = " map=860 tile=29_25 object=2";
        byte[] zero = list.clone();
        zero[all - 1] = 0;
        byte[] longName = list.clone();
        longName[62 + 51] = 2;
        byte[] noName = list.clone();
        noName[62 + 50] = 0;
        byte[] tile = list.clone();
        tile[62 + 4] = 64;
        byte[] number = list.clone();
        number[62 + 21] = 4;
        byte[] map = list.clone();
        map[62 + 3] = (byte) 0x80;
        Object[][] cases = {
                {Arrays.copyOf(list, all - 1), "cut_off needs=1 entry=3 " +
                        "entry_at=124 bytes=209 map=389 tile=65_65 object=3"},
                {Arrays.copyOf(list, 62 + 7), "cut_off needs=43" + second +
                        "69"},
                {Arrays.copyOf(list, 62 + 52), "cut_off needs=2" + second +
                        "114" + crate},
                {zero, "rejected rule=name_zero_byte value=7 of=8 entry=3 " +
                        "entry_at=124 bytes=210 map=389 tile=65_65 object=3 " +
                        "name=Hall.wm"},
                {longName, "rejected rule=name_length value=520" + second +
                        all + crate},
                {noName, "rejected rule=name_length value=0" + second + all +
                        crate},
                {tile, "rejected rule=tile value=1" + second + all +
                        " map=860 tile=64_25 object=2"},
                {number, "rejected rule=object_number value=67108866" +
                        second + all + " map=860 tile=29_25 object=67108866"},
                {map, "rejected rule=map_number value=-2147482788" + second +
                        all + " map=-2147482788 tile=29_25 object=2"}};
        for (Object[] one : cases) {
            writeFile(placed, (byte[]) one[0]);
            expectExactly(() -> SolidObjects.verify(raw, out, table, hall),
                    "EXTRACTION_VMAPS_INCOMPLETE placed_list=" + one[1]);
        }
        Files.delete(placed);
        expectExactly(() -> SolidObjects.verify(raw, out, table, hall),
                "EXTRACTION_VMAPS_INCOMPLETE placed_list=missing");
        writeFile(raw.resolve("elsewhere"), list);
        Files.createSymbolicLink(placed, raw.resolve("elsewhere"));
        expectExactly(() -> SolidObjects.verify(raw, out, table, hall),
                "EXTRACTION_VMAPS_INCOMPLETE placed_list=not_a_file");
        Files.delete(placed);
        writeFile(placed, list);
        writeFile(out.resolve("Crate.m2.vmo"), new byte[8]);
        expectExactly(() -> SolidObjects.verify(raw, out, table, hall),
                "EXTRACTION_VMAPS_INCOMPLETE Crate.m2.vmo=wrong_start " +
                        "bytes=8");
        writeFile(out.resolve("Crate.m2.vmo"), new byte[3]);
        expectExactly(() -> SolidObjects.verify(raw, out, table, hall),
                "EXTRACTION_VMAPS_INCOMPLETE Crate.m2.vmo=cut_off needs=5 " +
                        "bytes=3");
        solidObjectsFixture(out, true);
        byte[] doors = Files.readAllBytes(out.resolve(SolidObjects.DOORS));
        writeFile(out.resolve(SolidObjects.DOORS),
                Arrays.copyOf(doors, doors.length - 4));
        expectExactly(() -> SolidObjects.verify(raw, out, table, hall),
                "EXTRACTION_VMAPS_INCOMPLETE GameObjectModels.dtree=" +
                        "cut_off needs=4 entry=1 entry_at=8 bytes=45 door=7");
        writeFile(out.resolve(SolidObjects.DOORS), doors);
        SolidObjects.verify(raw, out, table, hall);
        check(FailureHints.hintFromMessage("EXTRACTION_VMAPS_INCOMPLETE " +
                "placed_list=missing").contains(
                        "report it with all its details"),
                "the report is asked for");
    }

    private static void expectExactly(Action action, String expected)
            throws Exception {
        try {
            action.run();
        } catch (IOException exc) {
            check(expected.equals(exc.getMessage()), "expected " + expected +
                    " but got " + exc.getMessage());
            assertions++;
            return;
        }
        throw new AssertionError("expected " + expected);
    }

    /**
     * The older app said 35 as soon as the MMaps began. A run that goes on
     * must not stand there until 35 of 100 are really done.
     */
    private static void percentOfAnOlderApp(Path path,
                                            ExtractionProgress quarter)
            throws Exception {
        String[][] cases = {
                // stage, done, total, on record, maps, tiles, after resuming
                {"mmaps", "0", "220", "35", "0", "0", "3"},
                {"mmaps", "2", "220", "35", "2", "4600", "47"},
                {"mmaps", "110", "220", "65", "110", "4600", "47"},
                {"maps", "9", "220", "50", "2", "4600", "47"},
                {"vmaps", "0", "1", "17", "-1", "-1", "2"},
                {"validation", "0", "-1", "17", "-1", "-1", "17"},
                {"verify", "0", "-1", "97", "220", "9800", "98"}};
        ExtractionProgress.write(path, quarter);
        String text = new String(Files.readAllBytes(path),
                StandardCharsets.UTF_8);
        for (String[] one : cases) {
            boolean tiles = !"-1".equals(one[5]);
            String[][] fields = {{"stage", one[0]}, {"stage_done", one[1]},
                    {"stage_total", one[2]}, {"overall_percent", one[3]},
                    {"mmap_maps_done", one[4]},
                    {"mmap_maps_total", tiles ? "220" : "-1"},
                    {"mmap_tiles_done", one[5]},
                    {"mmap_tiles_total", tiles ? "9800" : "-1"}};
            String changed = text;
            for (String[] field : fields) {
                check(changed.contains("\n" + field[0] + "="), field[0]);
                changed = changed.replaceAll("(?m)^" + field[0] + "=.*$",
                        field[0] + "=" + field[1]);
            }
            writeFile(path, changed.getBytes(StandardCharsets.UTF_8));
            ExtractionProgress old = ExtractionProgress.read(path);
            check(old != null && old.overallPercent ==
                    Integer.parseInt(one[3]), "on record " + changed);
            ExtractionProgress next = old.resumed(old.updatedAtMillis + 1L);
            check(next.overallPercent == Integer.parseInt(one[6]),
                    "goes on at " + next.overallPercent + " not " + one[6]);
            check(next.resumed(next.updatedAtMillis + 1L).overallPercent ==
                    next.overallPercent, "a second time the same");
        }
        Files.delete(path);
    }

    /** The start of an assembled tree of solid objects. */
    private static byte[] treeFixture(float lowX, float lowY, float highX,
                                      float highY) {
        ByteBuffer tree = ByteBuffer.allocate(64)
                .order(ByteOrder.LITTLE_ENDIAN);
        tree.put("VMAP_4.3".getBytes(StandardCharsets.US_ASCII))
                .put((byte) 0)
                .put("NODE".getBytes(StandardCharsets.US_ASCII));
        for (float value : new float[]{lowX, lowY, 0f, highX, highY, 9f}) {
            tree.putFloat(value);
        }
        return tree.array();
    }

    private static void testObjectMaps(Path tmp) throws Exception {
        Path root = tmp.resolve("object-maps");
        Path tree = root.resolve("0389.vmtree");
        // Expected tiles for bounds: one, two by two, three by one; what is
        // no tree, or one outside the world, still counts as one.
        for (float[] bounds : new float[][]{{17100, 17100, 17200, 17200, 1},
                {17006, 17006, 17126, 17126, 4},
                {16600, 17100, 17700, 17101, 3},
                {-9, 0, 9, 9, 1}, {9, 9, 40000, 9, 1},
                {Float.NaN, 0, 9, 9, 1}}) {
            writeFile(tree, treeFixture(bounds[0], bounds[1], bounds[2],
                    bounds[3]));
            check(ExtractionEngine.objectTiles(tree) == (int) bounds[4],
                    Arrays.toString(bounds));
        }
        writeFile(tree, new byte[20]);
        check(ExtractionEngine.objectTiles(tree) == 1);

        Path source = root.resolve("source");
        writeFile(source.resolve("Data/enUS/patch.MPQ"), new byte[]{1});
        Path[] tools = makeExtractionTools(root.resolve("tools"));
        Path data = root.resolve("output");
        Path work = root.resolve("work");
        Path names = data.resolve(MmapSkips.OBJECT_MAPS_REL);
        Path reasons = data.resolve(MmapSkips.SIDECAR_REL);
        Path tile = data.resolve("mmaps/0389_31_31.mmtile");
        FakeExtractionExecutor executor = new FakeExtractionExecutor(18414);
        executor.objectMap = true;
        ExtractionEngine engine = new ExtractionEngine(
                new ExtractionEngine.Config(source, data, work, "enUS",
                        ExtractionEngine.TARGET_BUILD, true, 2, tools[0],
                        tools[1], tools[2], tools[3]), executor,
                new FakeExtractionListener());
        ExtractionEngine.Result result = engine.run(false);
        check(result.maps == 2 && result.tiles == 1 &&
                result.mmapTiles == 2 && executor.mmapRuns == 2,
                "a map without terrain gets movement maps");
        check("860".equals(executor.vmapMaps),
                "solid objects for every map of the client");
        check("0389\n".equals(new String(Files.readAllBytes(names),
                StandardCharsets.UTF_8)) && "0389_31_32 no_vertices\n"
                .equals(new String(Files.readAllBytes(reasons),
                        StandardCharsets.UTF_8)), "its name and reasons");
        result = engine.run(true);
        check(result.mmapTiles == 2 && executor.mmapRuns == 2 &&
                executor.vmapExtractRuns == 1 && executor.tablesRuns == 1,
                "a resume keeps all of it");
        // A lost tile shows in the receipt, although no terrain asks for it.
        Files.delete(tile);
        result = engine.run(true);
        check(result.mmapTiles == 2 && executor.mmapRuns == 3 &&
                Files.exists(tile), "a lost tile is built again");
        TreeMap<String, String> read = MmapSkips.readPublished(reasons,
                Collections.singleton("0860_29_25.map"),
                Collections.singleton(389));
        check(read.size() == 1 && read.containsKey("0389_31_32.map"));
        expectFail(() -> MmapSkips.readPublished(reasons,
                Collections.singleton("0860_29_25.map"),
                Collections.emptySet()), "EXTRACTION_SKIP_REPORT_INVALID");
        expectFail(() -> MmapSkips.read(reasons, 390, null),
                "EXTRACTION_SKIP_REPORT_INVALID");
        executor.objectMap = false;
        result = engine.run(false);
        check(result.maps == 1 && !Files.exists(names) &&
                !Files.exists(reasons), "without such a map no file");
        assertions++;
    }

    private static byte[] mapDbcFixture() {
        byte[] name = "TestMap\0".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer buffer = ByteBuffer.allocate(20 + 8 + name.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(0x43424457);
        buffer.putInt(1);
        buffer.putInt(2);
        buffer.putInt(8);
        buffer.putInt(name.length);
        buffer.putInt(860);
        buffer.putInt(0);
        buffer.put(name);
        return buffer.array();
    }

    private static byte[] mapFileFixture(int build) {
        ByteBuffer buffer = ByteBuffer.allocate(44)
                .order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(0x5350414d);
        buffer.putInt(10);
        buffer.putInt(build);
        return buffer.array();
    }

    private static byte[] mmapBaseFixture() {
        ByteBuffer buffer = ByteBuffer.allocate(28)
                .order(ByteOrder.LITTLE_ENDIAN);
        buffer.putFloat(12, 533.333f);
        buffer.putFloat(16, 533.333f);
        buffer.putInt(20, 1);
        buffer.putInt(24, 1);
        return buffer.array();
    }

    private static byte[] mmapTileFixture(int x, int y) {
        ByteBuffer buffer = ByteBuffer.allocate(120)
                .order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(0, 0x4d4d4150);
        buffer.putInt(4, 7);
        buffer.putInt(8, 7);
        buffer.putInt(12, 100);
        buffer.putInt(20, 0x444e4156);
        buffer.putInt(24, 7);
        buffer.putInt(28, x);
        buffer.putInt(32, y);
        buffer.putInt(36, 0);
        buffer.putInt(44, 1);
        buffer.putInt(48, 1);
        return buffer.array();
    }

    private static void testRefreshSession() {
        RefreshSession session = new RefreshSession();
        long first = session.begin();
        check(session.isCurrent(first), "first refresh current");
        long second = session.begin();
        check(!session.isCurrent(first), "old session refresh ignored");
        check(session.isCurrent(second), "new session refresh current");
        long invalidated = session.invalidate();
        check(!session.isCurrent(second), "invalidated session ignored");
        check(session.isCurrent(invalidated), "new token after invalidation");
        assertions++;
    }

    private static void testReadinessCache() {
        ReadinessCache cache = new ReadinessCache();
        ReadinessCache.Decision first = cache.decide("fp1", "s1", "g1",
                "running", false, true, 1000L);
        check(first.token > 0L, "readiness token allocated");
        check(!first.snapshot.available && first.pending,
                "fresh readiness is pending");
        ReadinessCache.Decision duplicate = cache.decide("fp1", "s1", "g1",
                "running", false, true, 1000L);
        check(duplicate.token == 0L && duplicate.pending,
                "duplicate pending readiness skipped");
        check(!cache.commit(first.token + 1L, "fp1", "s1", "g1", "running",
                true, "[]", "ok", 2000L),
                "stale readiness token rejected");
        check(cache.commit(first.token, "fp1", "s1", "g1", "running", true,
                "{\"items\":[]}", "ok", 2000L),
                "current readiness cached");
        check(!cache.isCurrent(first.token),
                "committed readiness no longer pending");
        ReadinessCache.Decision cached = cache.decide("fp1", "s1", "g1",
                "running", false, true, 3000L);
        check(cached.token == 0L && cached.snapshot.available &&
                cached.snapshot.ok && !cached.snapshot.historical &&
                cached.snapshot.stdout.contains("items"),
                "cached readiness visible");
        ReadinessCache.Decision ineligible = cache.decide("fp1", "s1", "g1",
                "running", false, false, 3001L);
        check(ineligible.token == 0L &&
                !ineligible.snapshot.available &&
                ineligible.snapshot.historical &&
                ineligible.snapshot.stdout.isEmpty(),
                "cached readiness not current while ineligible");
        ReadinessCache.Decision sameKeyPending = cache.decide("fp1", "s1",
                "g1", "running", true, true, 3002L);
        check(sameKeyPending.token > 0L && sameKeyPending.pending &&
                !sameKeyPending.snapshot.available &&
                sameKeyPending.snapshot.historical &&
                sameKeyPending.snapshot.stdout.isEmpty(),
                "pending same-key refresh marks old success historical");
        cache.abandon(sameKeyPending.token);
        check(!cache.isCurrent(sameKeyPending.token), "abandon clears token");
        ReadinessCache.Decision idleAfterAbandon = cache.decide("fp1", "s1",
                "g1", "running", false, false, 3003L);
        check(idleAfterAbandon.token == 0L &&
                !idleAfterAbandon.pending &&
                !idleAfterAbandon.snapshot.available,
                "abandoned pending does not stick");
        ReadinessCache.Decision afterAbandon = cache.decide("fp1", "s1",
                "g1", "running", false, true, 3004L);
        check(afterAbandon.token > 0L && afterAbandon.pending &&
                !afterAbandon.snapshot.available,
                "abandoned probe can retry");
        check(cache.commit(afterAbandon.token, "fp1", "s1", "g1", "running",
                true, "{\"items\":[]}", "ok", 4000L),
                "retried readiness commits");
        ReadinessCache.Decision expired = cache.decide("fp1", "s1", "g1",
                "running", false, true, 4000L +
                        ReadinessCache.SUCCESS_TTL_MILLIS + 1L);
        check(expired.token > 0L && expired.pending &&
                !expired.snapshot.available && expired.snapshot.historical &&
                expired.snapshot.stdout.isEmpty(),
                "successful readiness expires and hides old verdict");
        long expiredToken = expired.token;
        ReadinessCache.Decision generationChanged = cache.decide("fp1", "s1",
                "g2", "running", false, true, 4000L +
                        ReadinessCache.SUCCESS_TTL_MILLIS + 2L);
        check(generationChanged.token > 0L && generationChanged.pending &&
                !generationChanged.snapshot.available,
                "runtime generation change invalidates cached readiness");
        check(!cache.commit(first.token, "fp1", "s1", "g1", "running", true,
                "[]", "ok", 5000L),
                "old token cannot commit after generation change");
        check(!cache.commit(expiredToken, "fp1", "s1", "g1", "running", true,
                "[]", "ok", 5000L),
                "superseded token cannot commit after change");
        check(cache.commit(generationChanged.token, "fp1", "s1", "g2",
                "running", false, "", "timed out", 5000L),
                "inconclusive readiness result commits");
        ReadinessCache.Decision failed = cache.decide("fp1", "s1", "g2",
                "running", false, true, 5000L +
                        ReadinessCache.FAILURE_BASE_MILLIS - 1L);
        check(!failed.snapshot.available &&
                !failed.snapshot.historical &&
                "timed out".equals(failed.snapshot.summary) &&
                failed.token == 0L,
                "inconclusive result retained during backoff");
        ReadinessCache.Decision retry = cache.decide("fp1", "s1", "g2",
                "running", false, true, 5000L +
                        ReadinessCache.FAILURE_BASE_MILLIS);
        check(retry.token > 0L && retry.pending,
                "inconclusive readiness retries after backoff");
        check(cache.decide("fp1", "s1", "g2", "running", false, true,
                5000L + ReadinessCache.FAILURE_BASE_MILLIS).token == 0L,
                "pending retry not duplicated");
        check(cache.commit(retry.token, "fp1", "s1", "g2", "running", true,
                "[]", "ok", 20000L), "retry result commits");
        ReadinessCache.Decision ok = cache.decide("fp1", "s1", "g2",
                "running", false, true, 21000L);
        check(ok.token == 0L && ok.snapshot.available && ok.snapshot.ok,
                "successful retry cached");
        ReadinessCache.Decision forcedIneligible = cache.decide("fp1", "s1",
                "g2", "running", true, false, 21000L);
        check(forcedIneligible.token == 0L &&
                !forcedIneligible.snapshot.available &&
                forcedIneligible.snapshot.historical,
                "force refresh does not bypass liveness eligibility");
        ReadinessCache.Decision forced = cache.decide("fp1", "s1", "g2",
                "running", true, true, 21000L);
        check(forced.token > 0L && forced.pending &&
                !forced.snapshot.available &&
                forced.snapshot.historical &&
                forced.snapshot.lastSuccess &&
                forced.snapshot.lastSuccessSummary.equals("ok"),
                "force refresh hides old verdict while pending");
        cache.abandon(forced.token);
        check(!cache.isCurrent(forced.token), "abandon clears token");
        ReadinessCache.Decision afterForceAbandon = cache.decide("fp1", "s1",
                "g2", "running", false, true, 22000L);
        check(afterForceAbandon.token > 0L && afterForceAbandon.pending,
                "abandoned probe can retry");
        cache.invalidate();
        check(!cache.isCurrent(afterForceAbandon.token),
                "invalidation supersedes token");
        check(!cache.commit(afterForceAbandon.token, "fp1", "s1", "g2",
                "running", true, "[]", "ok", 23000L),
                "late invalidated readiness completion rejected");
        ReadinessCache.Decision cleared = cache.decide("fp1", "s1", "g2",
                "running", false, false, 23000L);
        check(!cleared.snapshot.available && cleared.token == 0L &&
                !cleared.pending, "invalidation clears readiness");

        ReadinessCache cache2 = new ReadinessCache();
        ReadinessCache.Decision seed = cache2.decide("fp3", "s1", "g1",
                "running", false, true, 1000L);
        check(cache2.commit(seed.token, "fp3", "s1", "g1", "running", true,
                "[]", "ok", 2000L), "seed readiness cached");
        ReadinessCache.Decision refresh = cache2.decide("fp3", "s1", "g1",
                "running", true, true, 3000L);
        check(cache2.commit(refresh.token, "fp3", "s1", "g1", "running",
                false, "", "listener failed", 4000L),
                "failed refresh commits");
        ReadinessCache.Decision failedAfterSuccess = cache2.decide("fp3",
                "s1", "g1", "running", false, true, 4001L);
        check(!failedAfterSuccess.snapshot.available &&
                !failedAfterSuccess.snapshot.historical &&
                "listener failed".equals(
                        failedAfterSuccess.snapshot.summary) &&
                failedAfterSuccess.token == 0L,
                "failed refresh clears prior success until bounded retry");

        DashboardState.Input input = new DashboardState.Input();
        input.statusOk = true;
        input.identityVerified = true;
        input.readinessOk = false;
        input.readinessKnown = false;
        input.readinessPending = true;
        input.metricsOk = true;
        input.runtimeState = "running";
        input.observedWallMillis = 1000L;
        input.nowWallMillis = 1000L;
        input.observedElapsedRealtime = 1000L;
        DashboardState pending = new DashboardState(input);
        check(DashboardState.PROCESS_RUNNING.equals(pending.process),
                "pending status keeps running process");
        check(DashboardState.READINESS_UNKNOWN.equals(pending.readiness),
                "pending readiness remains unknown");
        check("Running, verifying readiness".equals(pending.statusLabel),
                "pending status avoids false not-ready label");
        check("Checking".equals(pending.readinessText),
                "pending readiness text says checking");
        input.readinessPending = false;
        DashboardState unknown = new DashboardState(input);
        check("Running, readiness unknown".equals(unknown.statusLabel),
                "unknown readiness avoids false not-ready label");
        check("Unknown".equals(unknown.readinessText),
                "unknown readiness text says unknown");
        assertions++;
    }

    private static void testBackendActionGate() throws Exception {
        BackendActionGate gate = new BackendActionGate();
        long startToken = gate.requestStart();
        check(startToken > 0L, "initial start admitted with token");
        check(gate.requestStart() == 0L, "duplicate start rejected");
        check(!gate.markRunning(0L), "zero token rejected");
        check(gate.markRunning(startToken), "start token marks running");
        check(gate.requestStart() == 0L, "start while running rejected");

        final BackendActionGate race = new BackendActionGate();
        final long raceStart = race.requestStart();
        check(race.markRunning(raceStart), "race running");
        final java.util.concurrent.CountDownLatch ready =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch done =
                new java.util.concurrent.CountDownLatch(2);
        final java.util.concurrent.atomic.AtomicInteger wins =
                new java.util.concurrent.atomic.AtomicInteger();
        for (int i = 0; i < 2; i++) {
            Thread thread = new Thread(() -> {
                try {
                    ready.await();
                    if (race.requestStop() != 0L) {
                        wins.incrementAndGet();
                    }
                } catch (InterruptedException exc) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
            thread.setDaemon(true);
            thread.start();
        }
        ready.countDown();
        done.await(10, java.util.concurrent.TimeUnit.SECONDS);
        check(wins.get() == 1 && race.isStopping(),
                "one concurrent stop only");
        check(race.requestStop() == 0L, "duplicate stop rejected");

        long stopToken = gate.requestStop();
        check(stopToken > 0L, "stop while running admitted");
        check(!gate.stopped(startToken), "late stop completion ignored");
        check(gate.timeout(stopToken), "stop timeout expires guard");
        check(!gate.isStopping() && gate.isStopUnconfirmed(),
                "timeout releases stopping state");
        check(!gate.error().isEmpty(), "timeout reports error");
        check(!gate.timeout(stopToken), "second timeout ignored");
        check(gate.requestStart() == 0L,
                "start blocked until exit confirmed");
        long retry = gate.requestStop();
        check(retry > 0L, "stop retry admitted");
        check(!gate.stopped(stopToken), "late old stop result ignored");
        check(gate.isStopping(), "retry remains stopping");
        check(gate.stopped(retry) && !gate.isActive(),
                "confirmed stop returns idle");
        check(gate.requestStart() > 0L, "start after confirmed stop");

        BackendActionGate failGate = new BackendActionGate();
        long failStart = failGate.requestStart();
        check(failGate.startFailed(failStart) && failGate.isStartFailed(),
                "start failure recorded");
        check(!failGate.error().isEmpty(), "start failure reports error");
        long retryStart = failGate.requestStart();
        check(retryStart > 0L, "start retry after failure");
        check(failGate.markRunning(retryStart), "retry marks running");
        check(failGate.requestStop() > 0L, "stop for failure test");
        long stop2 = failGate.requestStop();
        check(stop2 == 0L, "duplicate stop during stopping rejected");
        // stopFailed requires the current stop token; retrieve via a fresh path.
        BackendActionGate stopFail = new BackendActionGate();
        long sfStart = stopFail.requestStart();
        stopFail.markRunning(sfStart);
        long sfStop = stopFail.requestStop();
        check(stopFail.stopFailed(sfStop) && stopFail.isStopUnconfirmed(),
                "stop error leaves unconfirmed state");
        check(!stopFail.error().isEmpty(), "stop error reported");
        check(stopFail.requestStart() == 0L,
                "stop error blocks premature start");
        long sfRetry = stopFail.requestStop();
        check(sfRetry > 0L && stopFail.stopped(sfRetry) &&
                !stopFail.isActive(), "stop error releases after retry");

        BackendActionGate crash = new BackendActionGate();
        long crashStart = crash.requestStart();
        check(crash.markRunning(crashStart), "crash running");
        check(crash.runtimeFailed(crashStart) && crash.isFailed(),
                "crash marks failed");
        check(crash.requestStart() > 0L, "restart after crash admitted");

        BackendActionGate recovery = new BackendActionGate();
        check(!recovery.beginRecovery(1L), "recovery rejected while idle");
        long recStart = recovery.requestStart();
        check(recovery.markRunning(recStart), "recovery base running");
        check(recovery.beginRecovery(recStart),
                "recovery transitions running to starting");
        check(recovery.requestStart() == 0L,
                "duplicate manual start rejected during recovery");
        long stopDuring = recovery.requestStop();
        check(stopDuring > 0L && recovery.isStopping(),
                "stop admitted while recovery starts");
        check(!recovery.isCurrent(recStart),
                "stop supersedes recovery token");
        check(!recovery.markRunning(recStart),
                "late recovery completion rejected after stop");
        check(!recovery.beginRecovery(recStart),
                "superseded recovery cannot restart");
        check(recovery.stopped(stopDuring) && !recovery.isActive(),
                "racing stop confirms cleanly");

        BackendActionGate failedRecovery = new BackendActionGate();
        long frStart = failedRecovery.requestStart();
        check(failedRecovery.markRunning(frStart), "failed recovery running");
        check(failedRecovery.beginRecovery(frStart),
                "failed recovery begins");
        long frStop = failedRecovery.requestStop();
        check(frStop > 0L && failedRecovery.stopFailed(frStop) &&
                failedRecovery.isStopUnconfirmed(),
                "failed recovery stop leaves unconfirmed guard");
        check(failedRecovery.requestStart() == 0L,
                "start blocked after failed recovery stop");
        long frRetryStop = failedRecovery.requestStop();
        check(frRetryStop > 0L && failedRecovery.stopped(frRetryStop) &&
                !failedRecovery.isActive(),
                "failed stop retry releases to idle");
        assertions++;
    }

    private static void testTimedWakeLease() throws Exception {
        final int[] acquires = new int[]{0};
        final int[] releases = new int[]{0};
        final long[] timeout = new long[]{0L};
        final boolean[] held = new boolean[]{false};
        TimedWakeLease.Lock fake = new TimedWakeLease.Lock() {
            @Override
            public boolean isHeld() {
                return held[0];
            }

            @Override
            public void acquire(long timeoutMs) {
                acquires[0]++;
                timeout[0] = timeoutMs;
                held[0] = true;
            }

            @Override
            public void release() {
                releases[0]++;
                held[0] = false;
            }
        };
        TimedWakeLease lease = new TimedWakeLease(fake, 12345L);
        lease.renew();
        check(held[0] && acquires[0] == 1 && releases[0] == 0 &&
                timeout[0] == 12345L, "wake lease acquire");
        lease.renew();
        check(held[0] && acquires[0] == 2 && releases[0] == 1 &&
                timeout[0] == 12345L, "wake lease renew");
        lease.release();
        check(!held[0] && releases[0] == 2, "wake lease release");
        lease.release();
        check(!held[0] && releases[0] == 2, "wake lease idempotent release");

        TimedWakeLease.Lock failing = new TimedWakeLease.Lock() {
            @Override
            public boolean isHeld() {
                throw new RuntimeException("held failed");
            }

            @Override
            public void acquire(long timeoutMs) {
                throw new RuntimeException("acquire failed");
            }

            @Override
            public void release() {
                throw new RuntimeException("release failed");
            }
        };
        TimedWakeLease failedLease = new TimedWakeLease(failing, 1000L);
        failedLease.renew();
        failedLease.release();

        TimedWakeLease disabled = new TimedWakeLease(null, 1000L);
        disabled.renew();
        disabled.release();
        boolean rejected = false;
        try {
            new TimedWakeLease(fake, 0L);
        } catch (IllegalArgumentException exc) {
            rejected = exc.getMessage().contains("WAKE_LOCK_TIMEOUT_INVALID");
        }
        check(rejected, "wake lease timeout validation");
        assertions++;
    }

    private static void testSafImport(Path tmp) throws Exception {
        Path root = tmp.resolve("saf-root");
        Path state = tmp.resolve("saf-state");
        check(SafImport.prepareRoot(root, state, "content://tree/a").equals(root));
        expectPerms(root, "rwx------");
        Path marker = state.resolve("game-import-source");
        check(readText(marker).equals("content://tree/a\n"));
        expectPerms(marker, "rw-------");
        Files.write(root.resolve("keep.txt"),
                "keep".getBytes(StandardCharsets.UTF_8));
        SafImport.prepareRoot(root, state, "content://tree/a");
        check(readText(root.resolve("keep.txt")).equals("keep"));
        check("content://tree/a".equals(SafImport.pendingSource(state)));
        Path pendingState = tmp.resolve("saf-pending-state");
        Files.createDirectories(pendingState);
        check(SafImport.pendingSource(pendingState) == null);
        Files.write(pendingState.resolve("game-import-source"),
                "content://tree/pending\n".getBytes(StandardCharsets.UTF_8));
        check("content://tree/pending".equals(
                SafImport.pendingSource(pendingState)));
        Files.write(pendingState.resolve("game-import-source"),
                "bad\nsource\n".getBytes(StandardCharsets.UTF_8));
        expectFail(() -> SafImport.pendingSource(pendingState),
                "IMPORT_STATE_UNSAFE");
        Path pendingRoot = tmp.resolve("saf-pending-root");
        Files.createDirectories(pendingRoot);
        SafImport.cleanup(pendingRoot, pendingState);
        check(SafImport.pendingSource(pendingState) == null);

        TestSource source = importSource();
        TestListener listener = new TestListener();
        SafImport.Result first = SafImport.copyTree(source, "tree-root", root,
                SafImport.Limits.DEFAULT, listener);
        check(first.files == 5 && first.skipped == 0 && first.bytes == 14);
        check(!first.cancelled);
        check(readText(root.resolve("root.txt")).equals("abc"));
        check(readText(root.resolve("dbc/Test.dbc")).equals("1234"));
        check(Files.size(root.resolve("dbc/Empty.dbc")) == 0);
        check(readText(root.resolve("dbc/sub/Nested.dbc")).equals("12345"));
        check(Files.readAllBytes(root.resolve("maps/0001_01_02.map")).length == 2);
        expectPerms(root.resolve("root.txt"), "rw-------");
        expectPerms(root.resolve("dbc/sub/Nested.dbc"), "rw-------");
        assertNoTemp(root);
        assertNoTemp(state);

        SafImport.Result resumed = SafImport.copyTree(source, "tree-root", root,
                SafImport.Limits.DEFAULT, new TestListener());
        check(resumed.files == 0 && resumed.skipped == 5 &&
                resumed.bytes == 14 && !resumed.cancelled);

        byte[] changed = "BBBB".getBytes(StandardCharsets.UTF_8);
        source.files.put("f-test", changed);
        source.files.put("f-root",
                "longer".getBytes(StandardCharsets.UTF_8));
        source.addFile("d-maps", "f-map2", "0001_01_03.map",
                new byte[]{4, 5, 6, 7});
        SafImport.Result updated = SafImport.copyTree(source, "tree-root",
                root, SafImport.Limits.DEFAULT, new TestListener());
        check(updated.files == 3 && updated.skipped == 3 &&
                updated.bytes == 21);
        check(readText(root.resolve("dbc/Test.dbc")).equals("BBBB"));
        check(readText(root.resolve("root.txt")).equals("longer"));
        check(readText(root.resolve("maps/0001_01_03.map")).length() == 4);
        assertNoTemp(root);

        SafImport.prepareRoot(root, state, "content://tree/b");
        check(!Files.exists(root.resolve("root.txt")));
        check(readText(marker).equals("content://tree/b\n"));
        check(Files.isDirectory(root));
        deleteTree(root);
        SafImport.prepareRoot(root, state, "content://tree/b");
        check(Files.isDirectory(root));
        expectPerms(root, "rwx------");

        Path unsafeState = tmp.resolve("saf-unsafe-state");
        Files.createDirectories(unsafeState);
        Path markerLink = unsafeState.resolve("game-import-source");
        Path outside = tmp.resolve("saf-outside");
        Files.write(outside, "outside".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(markerLink, outside);
        final Path unsafeRoot = tmp.resolve("saf-unsafe-root");
        expectFail(() -> SafImport.prepareRoot(unsafeRoot, unsafeState,
                "content://tree/x"), "IMPORT_STATE_UNSAFE");
        expectFail(() -> SafImport.pendingSource(unsafeState),
                "IMPORT_STATE_UNSAFE");
        Files.delete(markerLink);

        Path bigState = tmp.resolve("saf-big-state");
        Files.createDirectories(bigState);
        byte[] big = new byte[4097];
        Arrays.fill(big, (byte) 'a');
        Files.write(bigState.resolve("game-import-source"), big);
        expectFail(() -> SafImport.prepareRoot(unsafeRoot, bigState,
                "content://tree/x"), "IMPORT_STATE_UNSAFE");
        expectFail(() -> SafImport.pendingSource(bigState),
                "IMPORT_STATE_UNSAFE");

        Path dirMarkerState = tmp.resolve("saf-dir-state");
        Files.createDirectories(dirMarkerState.resolve("game-import-source"));
        expectFail(() -> SafImport.prepareRoot(unsafeRoot, dirMarkerState,
                "content://tree/x"), "IMPORT_STATE_UNSAFE");
        expectFail(() -> SafImport.pendingSource(dirMarkerState),
                "IMPORT_STATE_UNSAFE");

        Path fileRoot = tmp.resolve("saf-file-root");
        Files.write(fileRoot, "x".getBytes(StandardCharsets.UTF_8));
        expectFail(() -> SafImport.prepareRoot(fileRoot, state,
                "content://tree/c"), "IMPORT_DIR_UNSAFE");

        final Path linkRoot = tmp.resolve("saf-link-root");
        Files.createSymbolicLink(linkRoot, tmp);
        expectFail(() -> SafImport.prepareRoot(linkRoot, state,
                "content://tree/c"), "IMPORT_DIR_UNSAFE");
        expectFail(() -> SafImport.prepareRoot(root, state, ""),
                "IMPORT_SOURCE_INVALID");
        expectFail(() -> SafImport.prepareRoot(root, state, "a\nb"),
                "IMPORT_SOURCE_INVALID");
        expectFail(() -> SafImport.prepareRoot(root, state, " \t"),
                "IMPORT_SOURCE_INVALID");

        Path symlinkRoot = tmp.resolve("saf-symlink-root");
        Path symlinkState = tmp.resolve("saf-symlink-state");
        SafImport.prepareRoot(symlinkRoot, symlinkState, "content://tree/s");
        Files.createSymbolicLink(symlinkRoot.resolve("link.txt"), outside);
        TestSource linkSource = new TestSource();
        linkSource.addFile("tree-root", "f-link", "link.txt",
                "new".getBytes(StandardCharsets.UTF_8));
        expectFail(() -> SafImport.copyTree(linkSource, "tree-root",
                symlinkRoot, SafImport.Limits.DEFAULT, new TestListener()),
                "IMPORT_TARGET_SYMLINK");
        check(readText(outside).equals("outside"));

        Path conflictRoot = tmp.resolve("saf-conflict-root");
        Path conflictState = tmp.resolve("saf-conflict-state");
        SafImport.prepareRoot(conflictRoot, conflictState, "content://tree/c");
        Files.write(conflictRoot.resolve("dbc"),
                "not-a-dir".getBytes(StandardCharsets.UTF_8));
        expectFail(() -> SafImport.copyTree(importSource(), "tree-root",
                conflictRoot, SafImport.Limits.DEFAULT, new TestListener()),
                "IMPORT_TARGET_CONFLICT");

        Path fileConflictRoot = tmp.resolve("saf-file-conflict-root");
        Path fileConflictState = tmp.resolve("saf-file-conflict-state");
        SafImport.prepareRoot(fileConflictRoot, fileConflictState,
                "content://tree/fc");
        Files.createDirectories(fileConflictRoot.resolve("root.txt"));
        expectFail(() -> SafImport.copyTree(importSource(), "tree-root",
                fileConflictRoot, SafImport.Limits.DEFAULT,
                new TestListener()), "IMPORT_TARGET_CONFLICT");

        String[] badNames = {"../evil", "a/b", "bad\nname", "..",
                "x\u0001y"};
        for (int i = 0; i < badNames.length; i++) {
            TestSource bad = new TestSource();
            bad.addFile("tree-root", "f-bad", badNames[i],
                    new byte[]{1});
            Path badRoot = tmp.resolve("saf-bad-root-" + i);
            Path badState = tmp.resolve("saf-bad-state-" + i);
            SafImport.prepareRoot(badRoot, badState, "content://tree/bad");
            expectFail(() -> SafImport.copyTree(bad, "tree-root", badRoot,
                    SafImport.Limits.DEFAULT, new TestListener()),
                    "IMPORT_NAME_INVALID");
            SafImport.cleanup(badRoot, badState);
        }

        Path nullChildrenRoot = tmp.resolve("saf-null-children");
        Path nullChildrenState = tmp.resolve("saf-null-children-state");
        SafImport.prepareRoot(nullChildrenRoot, nullChildrenState,
                "content://tree/nc");
        TestSource nullChildren = new TestSource();
        expectFail(() -> SafImport.copyTree(nullChildren, "tree-root",
                nullChildrenRoot, SafImport.Limits.DEFAULT,
                new TestListener()), "IMPORT_QUERY_FAILED");

        Path nullOpenRoot = tmp.resolve("saf-null-open");
        Path nullOpenState = tmp.resolve("saf-null-open-state");
        SafImport.prepareRoot(nullOpenRoot, nullOpenState,
                "content://tree/no");
        TestSource nullOpen = new TestSource();
        nullOpen.addFile("tree-root", "f-null", "null.bin", new byte[]{1});
        nullOpen.files.remove("f-null");
        expectFail(() -> SafImport.copyTree(nullOpen, "tree-root",
                nullOpenRoot, SafImport.Limits.DEFAULT, new TestListener()),
                "IMPORT_OPEN_FAILED");
        check(!Files.exists(nullOpenRoot.resolve("null.bin")));
        assertNoTemp(nullOpenRoot);

        Path depthRoot = tmp.resolve("saf-depth-root");
        Path depthState = tmp.resolve("saf-depth-state");
        SafImport.prepareRoot(depthRoot, depthState, "content://tree/depth");
        TestSource deep = new TestSource();
        deep.addDir("tree-root", "d1", "d1");
        deep.addDir("d1", "d2", "d2");
        deep.addFile("d2", "f", "file.bin", new byte[]{1});
        expectFail(() -> SafImport.copyTree(deep, "tree-root", depthRoot,
                new SafImport.Limits(1, 100, 1024), new TestListener()),
                "IMPORT_DEPTH_LIMIT");

        Path filesRoot = tmp.resolve("saf-files-root");
        Path filesState = tmp.resolve("saf-files-state");
        SafImport.prepareRoot(filesRoot, filesState, "content://tree/files");
        TestSource many = new TestSource();
        many.addFile("tree-root", "f1", "a", new byte[]{1});
        many.addFile("tree-root", "f2", "b", new byte[]{1});
        many.addFile("tree-root", "f3", "c", new byte[]{1});
        expectFail(() -> SafImport.copyTree(many, "tree-root", filesRoot,
                new SafImport.Limits(32, 2, 1024), new TestListener()),
                "IMPORT_FILE_LIMIT");

        Path bytesRoot = tmp.resolve("saf-bytes-root");
        Path bytesState = tmp.resolve("saf-bytes-state");
        SafImport.prepareRoot(bytesRoot, bytesState, "content://tree/bytes");
        TestSource bigFile = new TestSource();
        bigFile.addFile("tree-root", "big", "big.bin",
                new byte[]{1, 2, 3, 4, 5, 6});
        expectFail(() -> SafImport.copyTree(bigFile, "tree-root", bytesRoot,
                new SafImport.Limits(32, 100, 5), new TestListener()),
                "IMPORT_SIZE_LIMIT");
        check(!Files.exists(bytesRoot.resolve("big.bin")));
        assertNoTemp(bytesRoot);

        TestSource exact = new TestSource();
        exact.addFile("tree-root", "ok", "ok.bin",
                new byte[]{1, 2, 3, 4, 5});
        Path exactRoot = tmp.resolve("saf-exact-root");
        Path exactState = tmp.resolve("saf-exact-state");
        SafImport.prepareRoot(exactRoot, exactState, "content://tree/exact");
        SafImport.Result exactResult = SafImport.copyTree(exact, "tree-root",
                exactRoot, new SafImport.Limits(32, 100, 5),
                new TestListener());
        check(exactResult.files == 1 && exactResult.bytes == 5);

        Path cancelBetweenRoot = tmp.resolve("saf-cancel-between");
        Path cancelBetweenState = tmp.resolve("saf-cancel-between-state");
        SafImport.prepareRoot(cancelBetweenRoot, cancelBetweenState,
                "content://tree/c1");
        TestSource cancelBetween = new TestSource();
        cancelBetween.addFile("tree-root", "f1", "a", new byte[]{1, 2});
        cancelBetween.addFile("tree-root", "f2", "b", new byte[]{3, 4});
        TestListener cancelFirst = new TestListener();
        cancelFirst.cancelAfterFirst = true;
        SafImport.Result cancelledResult = SafImport.copyTree(cancelBetween,
                "tree-root", cancelBetweenRoot, SafImport.Limits.DEFAULT,
                cancelFirst);
        check(cancelledResult.cancelled && cancelledResult.files == 1 &&
                cancelledResult.skipped == 0 && cancelledResult.bytes == 2);
        check(Files.exists(cancelBetweenRoot.resolve("a")));
        check(!Files.exists(cancelBetweenRoot.resolve("b")));
        assertNoTemp(cancelBetweenRoot);

        Path cancelReadRoot = tmp.resolve("saf-cancel-read");
        Path cancelReadState = tmp.resolve("saf-cancel-read-state");
        SafImport.prepareRoot(cancelReadRoot, cancelReadState,
                "content://tree/c2");
        TestSource cancelRead = new TestSource();
        cancelRead.addFile("tree-root", "f1", "mid.bin",
                "abcdef".getBytes(StandardCharsets.UTF_8));
        TestListener readListener = new TestListener();
        cancelRead.cancelOnReadId = "f1";
        cancelRead.cancelOnReadListener = readListener;
        expectFail(() -> SafImport.copyTree(cancelRead, "tree-root",
                cancelReadRoot, SafImport.Limits.DEFAULT, readListener),
                "IMPORT_CANCELLED");
        check(!Files.exists(cancelReadRoot.resolve("mid.bin")));
        assertNoTemp(cancelReadRoot);

        Path rootsTarget = tmp.resolve("saf-roots-target");
        Path rootsState = tmp.resolve("saf-roots-state");
        SafImport.prepareRoot(rootsTarget, rootsState, "content://tree/roots");
        TestSource rootsSource = new TestSource();
        rootsSource.addDir("tree-root", "r-game", "Game");
        rootsSource.addFile("tree-root", "r-note", "notes.txt",
                new byte[]{1});
        rootsSource.addDir("r-game", "r-extra", "Extra");
        rootsSource.addFile("r-game", "r-extra-file", "extra.txt",
                new byte[]{2});
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            String id = "r-" + rootName;
            rootsSource.addDir("r-game", id, rootName);
            rootsSource.addFile(id, id + "-file", rootName + ".bin",
                    new byte[]{3});
        }
        rootsSource.addDir("r-game", "r-data", "Data");
        rootsSource.addFile("r-data", "r-world", "world.MPQ",
                new byte[]{4});
        SafImport.Result rootsResult = SafImport.copyRoots(rootsSource,
                "r-game", GameDataManifest.REQUIRED_ROOTS, rootsTarget,
                SafImport.Limits.DEFAULT, new TestListener());
        check(rootsResult.files == GameDataManifest.REQUIRED_ROOTS.length &&
                !rootsResult.cancelled);
        check(!Files.exists(rootsTarget.resolve("notes.txt")));
        check(!Files.exists(rootsTarget.resolve("extra.txt")));
        check(!Files.exists(rootsTarget.resolve("Extra")));
        check(!Files.exists(rootsTarget.resolve("Data")));
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            check(Files.isRegularFile(rootsTarget.resolve(rootName)
                    .resolve(rootName + ".bin")));
        }
        TestSource partialCopy = new TestSource();
        partialCopy.addDir("tree-root", "pc-dbc", "dbc");
        partialCopy.children.put("pc-dbc", new ArrayList<SafImport.Doc>());
        Path partialTarget = tmp.resolve("saf-roots-partial");
        SafImport.prepareRoot(partialTarget, rootsState,
                "content://tree/roots");
        expectFail(() -> SafImport.copyRoots(partialCopy, "tree-root",
                GameDataManifest.REQUIRED_ROOTS, partialTarget,
                SafImport.Limits.DEFAULT, new TestListener()),
                "GAME_DATA_ROOT_MISSING");
        TestSource caseVariant = new TestSource();
        caseVariant.addDir("tree-root", "cv-game", "Game");
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            String actual = "dbc".equals(rootName) ? "DBC" : rootName;
            caseVariant.addDir("cv-game", "cv-" + rootName, actual);
        }
        Path caseTarget = tmp.resolve("saf-roots-case");
        Path caseState = tmp.resolve("saf-roots-case-state");
        SafImport.prepareRoot(caseTarget, caseState, "content://tree/case");
        expectFail(() -> SafImport.copyRoots(caseVariant, "cv-game",
                GameDataManifest.REQUIRED_ROOTS, caseTarget,
                SafImport.Limits.DEFAULT, new TestListener()),
                "GAME_DATA_ROOT_CASE");
        check(!Files.exists(caseTarget.resolve("dbc")));

        TestSource snapshotSource = new TestSource();
        snapshotSource.addDir("tree-root", "snap-game", "Game");
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            String id = "snap-" + rootName;
            snapshotSource.addDir("snap-game", id, rootName);
            snapshotSource.addFile(id, id + "-file", rootName + ".bin",
                    new byte[]{1, 2});
        }
        SafImport.Snapshot snapshot = SafImport.snapshotRoots(snapshotSource,
                "snap-game", GameDataManifest.REQUIRED_ROOTS,
                SafImport.Limits.DEFAULT, new TestListener());
        check(snapshot.files == GameDataManifest.REQUIRED_ROOTS.length &&
                snapshot.bytes == GameDataManifest.REQUIRED_ROOTS.length * 2L &&
                snapshot.matches(snapshot), "bounded metadata snapshot");
        Path snapshotTarget = tmp.resolve("saf-snapshot-target");
        Path snapshotState = tmp.resolve("saf-snapshot-state");
        SafImport.prepareRoot(snapshotTarget, snapshotState,
                "content://tree/snapshot");
        Files.createDirectories(snapshotTarget.resolve("dbc/old"));
        Files.write(snapshotTarget.resolve("dbc/stale.bin"),
                new byte[]{9});
        Files.write(snapshotTarget.resolve("stale-top.bin"),
                new byte[]{9});
        SafImport.Result snapshotCopy = SafImport.copyRoots(snapshotSource,
                "snap-game", GameDataManifest.REQUIRED_ROOTS, snapshotTarget,
                SafImport.Limits.DEFAULT, new TestListener());
        check(snapshotCopy.files == GameDataManifest.REQUIRED_ROOTS.length &&
                snapshotCopy.skipped == 0 && !snapshotCopy.cancelled);
        check(!Files.exists(snapshotTarget.resolve("dbc/stale.bin")) &&
                !Files.exists(snapshotTarget.resolve("stale-top.bin")) &&
                !Files.exists(snapshotTarget.resolve("dbc/old")),
                "stale same-root staging files pruned after verified copy");
        SafImport.Result snapshotResume = SafImport.copyRoots(snapshotSource,
                "snap-game", GameDataManifest.REQUIRED_ROOTS, snapshotTarget,
                SafImport.Limits.DEFAULT, new TestListener());
        check(snapshotResume.files == 0 &&
                snapshotResume.skipped == GameDataManifest.REQUIRED_ROOTS.length,
                "snapshot-sealed resume skips unchanged files");
        snapshotSource.files.put("snap-dbc-file", new byte[]{7, 8});
        SafImport.Result refreshedSource = SafImport.copyRoots(
                snapshotSource, "snap-game",
                GameDataManifest.REQUIRED_ROOTS, snapshotTarget,
                SafImport.Limits.DEFAULT, new TestListener());
        check(refreshedSource.files == 1 &&
                Arrays.equals(Files.readAllBytes(
                        snapshotTarget.resolve("dbc/dbc.bin")),
                        new byte[]{7, 8}),
                "resume compares staged bytes and replaces changed source");
        snapshotSource.files.put("snap-dbc-file", new byte[]{1, 2});

        TestSource emptyRoots = new TestSource();
        emptyRoots.addDir("tree-root", "empty-game", "Game");
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            String id = "empty-" + rootName;
            emptyRoots.addDir("empty-game", id, rootName);
            if ("dbc".equals(rootName)) {
                emptyRoots.addFile(id, id + "-file", rootName + ".bin",
                        new byte[]{5});
            }
        }
        Path emptyTarget = tmp.resolve("saf-empty-roots");
        Path emptyState = tmp.resolve("saf-empty-roots-state");
        SafImport.prepareRoot(emptyTarget, emptyState,
                "content://tree/empty-roots");
        Files.createDirectories(emptyTarget.resolve("dbc/stale-dir"));
        SafImport.copyRoots(emptyRoots, "empty-game",
                GameDataManifest.REQUIRED_ROOTS, emptyTarget,
                SafImport.Limits.DEFAULT, new TestListener());
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            check(Files.isDirectory(emptyTarget.resolve(rootName)),
                    "expected empty root preserved: " + rootName);
        }
        check(!Files.exists(emptyTarget.resolve("dbc/stale-dir")) &&
                Files.isRegularFile(emptyTarget.resolve("dbc/dbc.bin")),
                "stale directory pruned while expected roots remain");

        TestSource typeSource = new TestSource();
        typeSource.addDir("tree-root", "type-game", "Game");
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            String id = "type-" + rootName;
            typeSource.addDir("type-game", id, rootName);
            if ("dbc".equals(rootName)) {
                typeSource.addDir(id, "type-dir", "swap-dir");
                typeSource.addFile("type-dir", "type-dir-file",
                        "inside.bin", new byte[]{1});
                typeSource.addFile(id, "type-file", "swap-file.bin",
                        new byte[]{2, 3});
            }
        }
        Path typeTarget = tmp.resolve("saf-type-target");
        Path typeState = tmp.resolve("saf-type-state");
        SafImport.prepareRoot(typeTarget, typeState,
                "content://tree/type-target");
        writeFixtureFile(typeTarget.resolve("dbc/swap-dir"),
                new byte[]{9});
        writeFixtureFile(typeTarget.resolve(
                "dbc/swap-file.bin/stale-child.bin"), new byte[]{9});
        SafImport.Result typeCopy = SafImport.copyRoots(typeSource,
                "type-game", GameDataManifest.REQUIRED_ROOTS, typeTarget,
                SafImport.Limits.DEFAULT, new TestListener());
        check(typeCopy.files == 2 &&
                Files.isDirectory(typeTarget.resolve("dbc/swap-dir")) &&
                Files.isRegularFile(typeTarget.resolve(
                        "dbc/swap-dir/inside.bin")) &&
                Files.isRegularFile(typeTarget.resolve(
                        "dbc/swap-file.bin")) &&
                Arrays.equals(Files.readAllBytes(typeTarget.resolve(
                        "dbc/swap-file.bin")), new byte[]{2, 3}) &&
                !Files.exists(typeTarget.resolve(
                        "dbc/swap-file.bin/stale-child.bin")),
                "Route 1 reconciles stale file/directory type conflicts");

        TestListener preCancelled = new TestListener();
        preCancelled.cancelled = true;
        Path cancelledSnapshotTarget = tmp.resolve("saf-snapshot-cancel");
        Path cancelledSnapshotState = tmp.resolve("saf-snapshot-cancel-state");
        SafImport.prepareRoot(cancelledSnapshotTarget,
                cancelledSnapshotState, "content://tree/snapshot-cancel");
        SafImport.Result cancelledSnapshot = SafImport.copyRoots(
                snapshotSource, "snap-game",
                GameDataManifest.REQUIRED_ROOTS, cancelledSnapshotTarget,
                SafImport.Limits.DEFAULT, preCancelled);
        check(cancelledSnapshot.cancelled && cancelledSnapshot.files == 0 &&
                !Files.exists(cancelledSnapshotTarget.resolve("dbc")),
                "pre-snapshot cancellation leaves target untouched");

        final TestListener postSnapshotCancel = new TestListener();
        final int[] snapshotRootListings = new int[]{0};
        SafImport.TreeSource cancelDuringPostSnapshot =
                new SafImport.TreeSource() {
                    @Override
                    public List<SafImport.Doc> children(String parentDocId)
                            throws IOException {
                        if ("snap-game".equals(parentDocId)) {
                            snapshotRootListings[0]++;
                            if (snapshotRootListings[0] == 3) {
                                postSnapshotCancel.cancelled = true;
                            }
                        }
                        return snapshotSource.children(parentDocId);
                    }

                    @Override
                    public InputStream open(String docId) throws IOException {
                        return snapshotSource.open(docId);
                    }
                };
        Path postCancelTarget = tmp.resolve("saf-post-cancel-target");
        Path postCancelState = tmp.resolve("saf-post-cancel-state");
        SafImport.prepareRoot(postCancelTarget, postCancelState,
                "content://tree/post-cancel");
        writeFixtureFile(postCancelTarget.resolve("dbc/stale.bin"),
                new byte[]{9});
        SafImport.Result postCancelled = SafImport.copyRoots(
                cancelDuringPostSnapshot, "snap-game",
                GameDataManifest.REQUIRED_ROOTS, postCancelTarget,
                SafImport.Limits.DEFAULT, postSnapshotCancel);
        check(postCancelled.cancelled &&
                Files.isRegularFile(postCancelTarget.resolve("dbc/dbc.bin")) &&
                Files.isRegularFile(postCancelTarget.resolve(
                        "dbc/stale.bin")),
                "post-snapshot cancellation keeps staging without pruning");

        TestSource mutatedSource = new TestSource();
        mutatedSource.addDir("tree-root", "mut-game", "Game");
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            String id = "mut-" + rootName;
            mutatedSource.addDir("mut-game", id, rootName);
            if ("dbc".equals(rootName)) {
                mutatedSource.addFile(id, id + "-file", rootName + ".bin",
                        new byte[]{1, 2});
            }
        }
        Path mutatedTarget = tmp.resolve("saf-mutated-target");
        Path mutatedState = tmp.resolve("saf-mutated-state");
        SafImport.prepareRoot(mutatedTarget, mutatedState,
                "content://tree/mutated");
        final boolean[] mutationRejected = new boolean[]{false};
        final String[] mutationMessage = new String[]{""};
        try {
            SafImport.copyRoots(mutatedSource, "mut-game",
                    GameDataManifest.REQUIRED_ROOTS, mutatedTarget,
                    SafImport.Limits.DEFAULT, new SafImport.Listener() {
                        private boolean changed;

                        @Override
                        public boolean isCancelled() {
                            return false;
                        }

                        @Override
                        public void heartbeat() {
                        }

                        @Override
                        public void progress(SafImport.Progress progress) {
                            if (!changed) {
                                changed = true;
                                mutatedSource.addFile("mut-dbc", "mut-extra",
                                        "extra.bin", new byte[]{7});
                            }
                        }
                    });
        } catch (IOException exc) {
            mutationMessage[0] = String.valueOf(exc.getMessage());
            mutationRejected[0] = mutationMessage[0]
                    .contains("IMPORT_SOURCE_CHANGED");
        }
        check(mutationRejected[0] &&
                !Files.exists(mutatedTarget.resolve("dbc/extra.bin")),
                "mutated source rejected and never completed copy: " +
                        mutationMessage[0]);

        TestSource listingSource = new TestSource();
        listingSource.addDir("tree-root", "list-game", "Game");
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            String id = "list-" + rootName;
            listingSource.addDir("list-game", id, rootName);
            if ("dbc".equals(rootName)) {
                listingSource.addFile(id, id + "-file", rootName + ".bin",
                        new byte[]{1, 2});
            }
        }
        final int[] dbcListings = new int[]{0};
        SafImport.TreeSource listingMutant = new SafImport.TreeSource() {
            @Override
            public List<SafImport.Doc> children(String parentDocId)
                    throws IOException {
                if ("list-dbc".equals(parentDocId)) {
                    dbcListings[0]++;
                    if (dbcListings[0] == 2) {
                        return Arrays.asList(new SafImport.Doc(
                                "list-dbc-file", "dbc.bin",
                                "application/octet-stream", 3L));
                    }
                }
                return listingSource.children(parentDocId);
            }

            @Override
            public InputStream open(String docId) throws IOException {
                return listingSource.open(docId);
            }
        };
        Path listingTarget = tmp.resolve("saf-listing-target");
        Path listingState = tmp.resolve("saf-listing-state");
        SafImport.prepareRoot(listingTarget, listingState,
                "content://tree/listing");
        expectFail(() -> SafImport.copyRoots(listingMutant, "list-game",
                GameDataManifest.REQUIRED_ROOTS, listingTarget,
                SafImport.Limits.DEFAULT, new TestListener()),
                "IMPORT_SOURCE_CHANGED");
        check(!Files.exists(listingTarget.resolve("dbc/dbc.bin")),
                "listing metadata change rejected before file copy");
        assertNoTemp(listingTarget);

        TestSource sizeSource = new TestSource();
        sizeSource.addDir("tree-root", "size-game", "Game");
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            String id = "size-" + rootName;
            sizeSource.addDir("size-game", id, rootName);
            if ("dbc".equals(rootName)) {
                sizeSource.addFile(id, id + "-file", rootName + ".bin",
                        "abcd".getBytes(StandardCharsets.UTF_8));
            }
        }
        sizeSource.files.put("size-dbc-file", new byte[]{1});
        Path sizeTarget = tmp.resolve("saf-size-target");
        Path sizeState = tmp.resolve("saf-size-state");
        SafImport.prepareRoot(sizeTarget, sizeState, "content://tree/size");
        expectFail(() -> SafImport.copyRoots(sizeSource, "size-game",
                GameDataManifest.REQUIRED_ROOTS, sizeTarget,
                SafImport.Limits.DEFAULT, new TestListener()),
                "IMPORT_SOURCE_CHANGED");
        check(!Files.exists(sizeTarget.resolve("dbc/dbc.bin")));
        assertNoTemp(sizeTarget);

        TestSource cycleSource = new TestSource();
        cycleSource.addDir("tree-root", "cyc-game", "Game");
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            String id = "cyc-" + rootName;
            cycleSource.addDir("cyc-game", id, rootName);
        }
        cycleSource.addDir("cyc-dbc", "cyc-dbc", "loop");
        expectFail(() -> SafImport.snapshotRoots(cycleSource, "cyc-game",
                GameDataManifest.REQUIRED_ROOTS, SafImport.Limits.DEFAULT,
                new TestListener()), "IMPORT_QUERY_CYCLE");
        TestSource duplicateSource = new TestSource();
        duplicateSource.addDir("tree-root", "dup-game", "Game");
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            String id = "dup-" + rootName;
            duplicateSource.addDir("dup-game", id, rootName);
        }
        duplicateSource.addFile("dup-dbc", "dup-a", "same.bin",
                new byte[]{1});
        duplicateSource.addFile("dup-dbc", "dup-b", "SAME.bin",
                new byte[]{2});
        expectFail(() -> SafImport.snapshotRoots(duplicateSource, "dup-game",
                GameDataManifest.REQUIRED_ROOTS, SafImport.Limits.DEFAULT,
                new TestListener()), "IMPORT_DUPLICATE_NAME");
        TestSource deepSource = new TestSource();
        deepSource.addDir("tree-root", "deep-game", "Game");
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            String id = "deep-" + rootName;
            deepSource.addDir("deep-game", id, rootName);
        }
        deepSource.addDir("deep-dbc", "deep-sub", "sub");
        deepSource.addFile("deep-sub", "deep-file", "deep.bin",
                new byte[]{1});
        expectFail(() -> SafImport.snapshotRoots(deepSource, "deep-game",
                GameDataManifest.REQUIRED_ROOTS,
                new SafImport.Limits(1, 100, 1024), new TestListener()),
                "IMPORT_DEPTH_LIMIT");

        check(SafImport.pendingRoot(rootsState) == null);
        String previousSource = SafImport.pendingSource(rootsState);
        SafImport.savePendingRoot(rootsState, "Wrapper/Game");
        check("Wrapper/Game".equals(SafImport.pendingRoot(rootsState)));
        expectPerms(rootsState.resolve("game-import-root"), "rw-------");
        SafImport.savePendingRoot(rootsState, "");
        check("".equals(SafImport.pendingRoot(rootsState)));
        expectFail(() -> SafImport.savePendingRoot(rootsState, "bad\nroot"),
                "IMPORT_STATE_UNSAFE");
        Path badRootMarker = rootsState.resolve("game-import-root");
        Files.write(badRootMarker, "no-newline".getBytes(
                StandardCharsets.UTF_8));
        expectFail(() -> SafImport.pendingRoot(rootsState),
                "IMPORT_STATE_UNSAFE");
        SafImport.savePendingRoot(rootsState, "Game");
        SafImport.cleanup(rootsTarget, rootsState);
        check(SafImport.pendingRoot(rootsState) == null);
        check(SafImport.pendingSource(rootsState) == null);

        SafImport.cleanup(symlinkRoot, symlinkState);
        check(!Files.exists(symlinkRoot));
        check(readText(outside).equals("outside"));
        SafImport.cleanup(linkRoot, state);
        check(Files.isSymbolicLink(linkRoot));
        check(Files.exists(tmp));
        SafImport.cleanup(root, state);
        check(!Files.exists(root));
        check(!Files.exists(marker));
        SafImport.cleanup(root, state);
    }


    private static final String[] RUNTIME_FIXTURE_FILES = {
        "licenses/COMPONENTS.txt",
        "licenses/MariaDB-COPYING",
        "modules/mod_playerbots/data/sql/playerbots/base/a.sql",
        "share/mariadb/bootstrap.sql",
        "share/mariadb/english/errmsg.sys",
        "share/mariadb/mariadb_upgrade_info",
        "sql/base/auth.sql",
        "sql/base/characters.sql",
        "sql/updates/world/001.sql",
        "templates/authserver.conf.in",
        "templates/mariadb.cnf.in",
        "templates/playerbots.conf.in",
        "templates/post-init.sql.in",
        "templates/worldserver.conf.in",
    };

    private static final String[] RUNTIME_ARTIFACTS = {
        "authserver", "companion_backend", "companion_backup",
        "companion_control", "companion_data", "companion_db",
        "companion_runtime", "mapextractor", "mariadb", "mariadb-admin",
        "mariadbd", "mmaps_generator", "my_print_defaults",
        "vmap4assembler", "vmap4extractor", "worldserver",
    };

    private static final class MemoryAssetSource implements RuntimeAssets.Source {
        final Map<String, byte[]> files = new TreeMap<>();
        final List<String> extraList = new ArrayList<>();
        final Map<String, Integer> badContent = new HashMap<>();
        boolean failList;
        boolean nullList;
        boolean failOpen;
        boolean nullOpen;
        String flipPath;
        RuntimeAssets.Listener flipListener;
        long delayMs;
        int opens;

        void putTruncated(String path) {
            badContent.put(path, 1);
        }

        void putAppended(String path) {
            badContent.put(path, 2);
        }

        void putCorrupted(String path) {
            badContent.put(path, 3);
        }

        @Override
        public List<String> listFiles() throws IOException {
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException exc) {
                    Thread.currentThread().interrupt();
                    throw new IOException("SOURCE_INTERRUPTED");
                }
            }
            if (failList) {
                throw new IOException("SOURCE_LIST_FAILED_TEST");
            }
            if (nullList) {
                return null;
            }
            List<String> out = new ArrayList<>(files.keySet());
            out.addAll(extraList);
            return out;
        }

        @Override
        public InputStream open(String path) throws IOException {
            opens++;
            if (failOpen) {
                throw new IOException("SOURCE_OPEN_FAILED_TEST");
            }
            if (nullOpen) {
                return null;
            }
            byte[] data = files.get(path);
            if (data == null) {
                throw new IOException("SOURCE_MISSING_TEST " + path);
            }
            Integer mode = badContent.get(path);
            if (mode != null) {
                if (mode.intValue() == 1) {
                    data = Arrays.copyOf(data, Math.max(0, data.length - 1));
                } else if (mode.intValue() == 2) {
                    byte[] longer = Arrays.copyOf(data, data.length + 1);
                    longer[data.length] = 1;
                    data = longer;
                } else {
                    data = Arrays.copyOf(data, data.length);
                    if (data.length > 0) {
                        data[0] ^= 0x01;
                    }
                }
            }
            InputStream inner = new ByteArrayInputStream(data);
            if (path.equals(flipPath) && flipListener != null) {
                return new FlipInputStream(inner, flipListener);
            }
            return inner;
        }
    }

    private static final class FlipInputStream extends InputStream {
        private final InputStream inner;
        private final RuntimeAssets.Listener listener;
        private boolean fired;

        FlipInputStream(InputStream inner, RuntimeAssets.Listener listener) {
            this.inner = inner;
            this.listener = listener;
        }

        private void fire() {
            if (!fired) {
                fired = true;
                if (listener instanceof AssetListener) {
                    ((AssetListener) listener).cancelled = true;
                }
            }
        }

        @Override
        public int read() throws IOException {
            int value = inner.read();
            fire();
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length)
                throws IOException {
            int read = inner.read(buffer, offset, length);
            fire();
            return read;
        }

        @Override
        public void close() throws IOException {
            inner.close();
        }
    }

    private static final class AssetListener implements RuntimeAssets.Listener {
        boolean cancelled;
        int heartbeats;
        int progressCalls;
        int cancelAfterCompleted = -1;
        long lastCompleted;

        @Override
        public boolean isCancelled() {
            return cancelled || (cancelAfterCompleted >= 0 &&
                    lastCompleted >= cancelAfterCompleted);
        }

        @Override
        public void heartbeat() {
            heartbeats++;
        }

        @Override
        public void progress(RuntimeAssets.Progress progress) {
            progressCalls++;
            lastCompleted = progress.completed;
            if (cancelAfterCompleted >= 0 &&
                    lastCompleted >= cancelAfterCompleted) {
                cancelled = true;
            }
        }
    }

    private static final class RuntimeFixture {
        final Map<String, byte[]> all = new TreeMap<>();
        final Map<String, String> artifacts = new TreeMap<>();
        byte[] manifestBytes;
        long totalBytes;

        void refreshManifest() throws Exception {
            totalBytes = 0;
            for (byte[] data : all.values()) {
                totalBytes += data.length;
            }
            manifestBytes = buildManifest(this).getBytes(
                    StandardCharsets.UTF_8);
        }

        MemoryAssetSource source() {
            MemoryAssetSource source = new MemoryAssetSource();
            for (Map.Entry<String, byte[]> entry : all.entrySet()) {
                if (!entry.getKey().startsWith("lib/")) {
                    source.files.put(entry.getKey(), entry.getValue());
                }
            }
            source.files.put("manifest.json", manifestBytes);
            return source;
        }
    }

    private static RuntimeFixture runtimeFixture() throws Exception {
        RuntimeFixture fixture = new RuntimeFixture();
        for (String path : RUNTIME_FIXTURE_FILES) {
            fixture.all.put(path, ("fixture-content:" + path).getBytes(
                    StandardCharsets.UTF_8));
        }
        for (String name : RUNTIME_ARTIFACTS) {
            String file = "lib/arm64-v8a/lib" +
                    name.replace('-', '_') + ".so";
            fixture.artifacts.put(name, file);
            fixture.all.put(file, ("fixture-elf:" + name).getBytes(
                    StandardCharsets.UTF_8));
        }
        fixture.refreshManifest();
        return fixture;
    }

    private static String buildManifest(RuntimeFixture fixture)
            throws Exception {
        StringBuilder out = new StringBuilder();
        out.append("{\n");
        out.append("\"schema\":\"").append(RuntimeAssets.SCHEMA)
                .append("\",\n");
        out.append("\"abi\":\"").append(RuntimeAssets.ABI).append("\",\n");
        out.append("\"cross_build_only\":true,\n");
        out.append("\"apk_packaging\":{\"native_libs_dir\":\"lib/")
                .append(RuntimeAssets.ABI)
                .append("\",\"extract_native_libs\":true,\"executables\":{");
        boolean first = true;
        for (Map.Entry<String, String> entry : fixture.artifacts.entrySet()) {
            if (!first) {
                out.append(',');
            }
            first = false;
            out.append('"').append(jsonEscape(entry.getKey()))
                    .append("\":{\"apk_entry\":\"")
                    .append(jsonEscape(entry.getValue())).append("\"}");
        }
        out.append("}},\n");
        out.append("\"artifacts\":{");
        first = true;
        for (Map.Entry<String, String> entry : fixture.artifacts.entrySet()) {
            if (!first) {
                out.append(',');
            }
            first = false;
            byte[] data = fixture.all.get(entry.getValue());
            out.append('"').append(jsonEscape(entry.getKey()))
                    .append("\":{\"path\":\"")
                    .append(jsonEscape(entry.getValue()))
                    .append("\",\"size\":").append(data.length)
                    .append(",\"sha256\":\"").append(sha256Bytes(data))
                    .append("\"}");
        }
        out.append("},\n");
        out.append("\"files\":[");
        first = true;
        for (Map.Entry<String, byte[]> entry : fixture.all.entrySet()) {
            if (!first) {
                out.append(',');
            }
            first = false;
            out.append("{\"path\":\"").append(jsonEscape(entry.getKey()))
                    .append("\",\"size\":").append(entry.getValue().length)
                    .append(",\"sha256\":\"")
                    .append(sha256Bytes(entry.getValue())).append("\"}");
        }
        out.append("],\n");
        out.append("\"file_count\":").append(fixture.all.size()).append(",\n");
        long total = 0;
        for (byte[] data : fixture.all.values()) {
            total += data.length;
        }
        out.append("\"total_bytes\":").append(total).append("\n");
        out.append("}\n");
        return out.toString();
    }

    private static String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static byte[] fixtureBytes(RuntimeFixture fixture, String path) {
        return fixture.all.get(path);
    }

    private static void writeFixtureFile(Path path, byte[] data)
            throws Exception {
        Files.createDirectories(path.getParent());
        Files.write(path, data);
    }

    private static void setManifest(MemoryAssetSource source, String text) {
        source.files.put("manifest.json",
                text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] sourceMpqHead(int marker) {
        byte[] head = new byte[64];
        head[0] = (byte) 'M';
        head[1] = (byte) 'P';
        head[2] = (byte) 'Q';
        head[3] = 0x1A;
        head[4] = 32;
        head[14] = 3;
        head[16] = 32;
        head[20] = 48;
        head[24] = 1;
        head[28] = 1;
        head[40] = (byte) marker;
        return head;
    }

    private static byte[] mpqHead(int formatVersion, int headerSize,
                                  long archiveSize, long hashPos,
                                  long blockPos, long hashCount,
                                  long blockCount) {
        ByteBuffer b = ByteBuffer.allocate(4096)
                .order(ByteOrder.LITTLE_ENDIAN);
        b.put(0, (byte) 'M');
        b.put(1, (byte) 'P');
        b.put(2, (byte) 'Q');
        b.put(3, (byte) 0x1A);
        b.putInt(4, headerSize);
        b.putInt(8, (int) archiveSize);
        b.putShort(12, (short) formatVersion);
        b.putShort(14, (short) 3);
        b.putInt(16, (int) hashPos);
        b.putInt(20, (int) blockPos);
        b.putInt(24, (int) hashCount);
        b.putInt(28, (int) blockCount);
        return b.array();
    }

    private static byte[] mpqV4Head(long archiveSize, long hashPos,
                                    long blockPos, long hashCount,
                                    long blockCount, long hashStored,
                                    long blockStored) {
        byte[] head = mpqHead(3, 208, archiveSize, hashPos, blockPos,
                hashCount, blockCount);
        ByteBuffer b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort(40, (short) ((hashPos >>> 32) & 0xFFFFL));
        b.putShort(42, (short) ((blockPos >>> 32) & 0xFFFFL));
        b.putLong(44, archiveSize);
        b.putLong(68, hashStored);
        b.putLong(76, blockStored);
        return head;
    }

    /** Every update of the chain, as in both originals seen so far. */
    private static List<String> updateArchives(String locale) {
        List<String> names = new ArrayList<>();
        for (int build : SourceValidation.patchBuilds()) {
            names.add("Data/wow-update-base-" + build + ".MPQ");
            names.add("Data/" + locale + "/wow-update-" + locale + "-" +
                    build + ".MPQ");
        }
        return names;
    }

    /** The same for a scan: the folder Data and the one of the language. */
    private static void addUpdateDocs(List<SafImport.Doc> data,
                                      List<SafImport.Doc> language,
                                      Map<String, byte[]> contents) {
        for (String rel : updateArchives("enUS")) {
            String name = rel.substring(rel.lastIndexOf('/') + 1);
            (rel.startsWith("Data/enUS/") ? language : data).add(
                    new SafImport.Doc(name, name,
                            "application/octet-stream", 64L));
            contents.put(name, sourceMpqHead(2));
        }
    }

    private static List<SourceValidation.Entry> validSourceEntries(
            String locale) {
        List<SourceValidation.Entry> entries = new ArrayList<>();
        entries.add(SourceValidation.Entry.dir("Data"));
        for (String base : SourceValidation.baseArchives()) {
            entries.add(SourceValidation.Entry.file("Data/" + base, 64L,
                    sourceMpqHead(0)));
        }
        entries.add(SourceValidation.Entry.dir("Data/" + locale));
        entries.add(SourceValidation.Entry.file(
                "Data/" + locale + "/locale-" + locale + ".MPQ", 64L,
                sourceMpqHead(1)));
        for (String update : updateArchives(locale)) {
            entries.add(SourceValidation.Entry.file(update, 64L,
                    sourceMpqHead(2)));
        }
        return entries;
    }

    private static void writeSourceMpq(Path path, int marker)
            throws Exception {
        writeFixtureFile(path, sourceMpqHead(marker));
    }

    private static void writeValidPrivateSource(Path root) throws Exception {
        for (String base : SourceValidation.baseArchives()) {
            writeSourceMpq(root.resolve("Data").resolve(base), 0);
        }
        writeSourceMpq(root.resolve("Data").resolve("enUS")
                .resolve("locale-enUS.MPQ"), 1);
        for (String update : updateArchives("enUS")) {
            writeSourceMpq(root.resolve(update), 2);
        }
    }

    private static Path writeFakeProbe(Path tmp, String line)
            throws Exception {
        Path script = tmp.resolve("fake-mapextractor.sh");
        Files.writeString(script, "#!/bin/sh\nprintf '%s\\n' '" + line + "'\n");
        script.toFile().setExecutable(true);
        return script;
    }

    /** The app shows no more than 400 characters of a failure. */
    private static boolean shownInFull(SourceValidation.Result result) {
        return (result.reason() + " " + result.userMessage()).length() <= 400;
    }

    private static void testSourceProblem(Path tmp,
                                          SourceValidation.Result pre,
                                          String probeLine) throws Exception {
        String start = "SOURCE_PROBLEM v1 kind=";
        String update = "Data/enUS/wow-update-enUS-18273.MPQ";
        String[][] told = {
                {"archive_missing error=2 archives=Data/world.MPQ file=",
                        "The game file Data/world.MPQ is missing. Replace"},
                {"archive_damaged error=105 archives=" + update + " file=",
                        "The game file " + update + " is damaged or"},
                {"archive_unreadable error=13 archives=" + update + " file=",
                        " cannot be read (error 13). Try again."},
                {"file_damaged error=109 archives=Data/world.MPQ file=" +
                        "World/Maps/Some Map/Some Map_31_30.adt",
                        "The game file Data/world.MPQ is damaged (at World/" +
                                "Maps/Some Map/Some Map_31_30.adt)."},
                {"file_unreadable error=5 archives=Data/world.MPQ file=" +
                        "World/x.wmo", "World/x.wmo cannot be read from " +
                        "Data/world.MPQ (error 5)."},
                {"file_missing error=2 archives= file=World/Maps/A/A_1_2.adt",
                        "Which one should have it is not known."},
                {"file_missing error=2 archives=Data/misc.MPQ file=" +
                        "DBFilesClient/LiquidType.dbc", "The game file " +
                        "Data/misc.MPQ is incomplete, DBFilesClient/Liquid"},
                {"file_mismatch error=109 archives=Data/Cache/patch-base-" +
                        "17898.MPQ,Data/wow-update-base-18273.MPQ," +
                        "Data/world.MPQ file=World/x.adt",
                        "do not fit together: World/x.adt in Data/Cache/"},
                {"file_malformed error=0 archives=Data/world.MPQ file=" +
                        "World/x.adt", "World/x.adt in Data/world.MPQ is not"}};
        for (String[] one : told) {
            SourceProblem problem = SourceProblem.parse(start + one[0]);
            check(problem != null && problem.text().contains(one[1]),
                    one[0]);
            // As kept in the status file, with room for the longest stage.
            String reason = SourceProblem.DAMAGED + " stage=vmaps_extract " +
                    problem.detail();
            check(reason.length() <= 240 && SourceProblem.in(reason) != null &&
                    FailureHints.hintFromMessage(reason).equals(
                            SourceProblem.in(reason).text()) &&
                    SourceProblem.in(reason).text().contains(one[1]), reason);
            ExtractionAvailability failed = ExtractionAvailability.of(
                    ExtractionAvailability.FAILED, true, reason, 41);
            check(failed.statusText.equals("Extraction failed: " +
                    SourceProblem.in(reason).text()) &&
                    failed.actionLabel.equals("Choose folder again") &&
                    ExtractionAvailability.ACTION_CHOOSE_SOURCE.equals(
                            failed.action) && !failed.interrupted() &&
                    failed.failureReason.equals(reason), failed.statusText);
            // While the folder is checked.
            SourceValidation.Probe probe = SourceValidation.parseProbe(
                    probeLine.replace("status=ok", "status=bad_world") +
                            "\n" + start + one[0] + "\n" + start + told[0][0] +
                            "\n", 1, false);
            SourceValidation.Result refused =
                    SourceValidation.decide(pre, probe);
            check(SourceValidation.PROBE_FAIL.equals(refused.code) &&
                    refused.userMessage().equals(SourceProblem.in(
                            problem.detail()).text()) &&
                    refused.userMessage().contains(one[1]) &&
                    refused.reason().contains("detail=bad_world kind=") &&
                    shownInFull(refused), refused.reason());
            check(!SourceValidation.parseProbe(probeLine + "\n" + start +
                    one[0], 0, false).ok(), "a problem is never fine");
        }
        // Long names keep their end, where files differ.
        SourceProblem deep = SourceProblem.parse(start + "file_damaged " +
                "error=109 archives=" + update + "," + update + "," + update +
                " file=" + "World/Deep".repeat(18) + "/End.wmo");
        String shorter = SourceProblem.DAMAGED + " stage=vmaps_extract " +
                deep.detail();
        check(shorter.length() <= 240 && shorter.endsWith("/End.wmo\"") &&
                SourceProblem.in(shorter).text().contains(update + " and " +
                        update + " is damaged (at ..."), shorter);
        for (String bad : new String[]{"", "nonsense", start,
                start + "other error=1 archives=Data/world.MPQ file=",
                start + "file_damaged error=1 archives= file=",
                start + "archive_missing error=1 archives=/etc/passwd file=",
                start + "archive_missing error=1 archives=Data/../x.MPQ file=",
                start + "archive_missing error=1 archives=Data/a b.MPQ file=",
                start + "file_damaged error=1 archives=Data/world.MPQ " +
                        "file=a\u0007b",
                start + "file_damaged error=1 archives=Data/world.MPQ file=" +
                        "x".repeat(201),
                " " + start + "archive_missing error=2 archives=" +
                        "Data/world.MPQ file="}) {
            check(SourceProblem.parse(bad) == null, bad);
            check(!SourceValidation.parseProbe(probeLine + "\nx" + bad, 0,
                    false).ok());
        }
        check(SourceProblem.parse(null) == null &&
                SourceProblem.in(null) == null &&
                SourceProblem.inLog(null) == null &&
                SourceProblem.inLog(tmp.resolve("no-such-log")) == null);
        check(!FailureHints.hint(SourceProblem.DAMAGED).isEmpty());

        // Even when the log is full, the name of the file is not lost.
        Path log = tmp.resolve("source-problem.log");
        Path script = tmp.resolve("many-lines.sh");
        Files.writeString(script, "#!/bin/sh\n" +
                "head -c 5000000 /dev/zero | tr '\\0' 'x' | fold -w 99\n" +
                "echo\necho '" + start + told[3][0] + "'\n" +
                "echo '" + start + told[0][0] + "'\nexit 1\n");
        script.toFile().setExecutable(true);
        FakeExtractionListener listener = new FakeExtractionListener();
        ExtractionEngine.ToolResult ended = new ExtractionProcessExecutor()
                .run("vmaps_extract", Arrays.asList(script.toString()), tmp,
                        log, listener);
        check(ended.exitCode == 1 && Files.size(log) >
                ExtractionProcessExecutor.MAX_LOG_BYTES - 200L &&
                SourceProblem.inLog(log).detail().equals(
                        SourceProblem.parse(start + told[3][0]).detail()),
                "the first bad file is found behind a full log");
        Path link = tmp.resolve("source-problem-link.log");
        Files.createSymbolicLink(link, log);
        check(SourceProblem.inLog(link) == null);
    }

    private static void testSourceValidation(Path tmp) throws Exception {
        check(SourceValidation.CLIENT_BUILD == 18414);
        check(SourceValidation.CHAIN_HEAD == 18273);
        check(SourceValidation.CHAIN_HEAD ==
                TerrainCoverage.REQUIRED_DATA_CHAIN_BUILD);
        check(ExtractionEngine.TARGET_BUILD == SourceValidation.CLIENT_BUILD &&
                GameDataManifest.BUILD == SourceValidation.CLIENT_BUILD,
                "engine, manifest and validator client target agree");
        check(SourceValidation.supportedLocales().contains("enUS"));
        check(!SourceValidation.supportedLocales().contains("ptBR"));
        byte[] good = sourceMpqHead(0);
        check(SourceValidation.validMpqHeader(good, 64L));
        check(!SourceValidation.validMpqHeader(new byte[64], 64L));
        check(!SourceValidation.validMpqHeader(good, 16L));

        byte[] v4Compressed = mpqV4Head(11671L, 11478L, 11583L, 16L,
                7L, 105L, 88L);
        check(SourceValidation.validMpqHeader(v4Compressed, 11671L));
        byte[] v4Small = mpqV4Head(249L, 208L, 234L, 4L, 1L, 26L, 15L);
        check(SourceValidation.validMpqHeader(v4Small, 249L));
        check(!SourceValidation.validMpqHeader(v4Compressed, 11670L));
        check(!SourceValidation.validMpqHeader(v4Small, 248L));
        byte[] v4Uncompressed = mpqV4Head(272L, 208L, 240L, 2L, 2L,
                32L, 32L);
        check(SourceValidation.validMpqHeader(v4Uncompressed, 272L));
        check(!SourceValidation.validMpqHeader(
                mpqV4Head(288L, 208L, 273L, 4L, 1L, 65L, 15L), 288L));
        check(!SourceValidation.validMpqHeader(
                mpqV4Head(251L, 208L, 234L, 4L, 1L, 26L, 17L), 251L));
        check(!SourceValidation.validMpqHeader(
                mpqV4Head(249L, 208L, 234L, 4L, 1L, 0L, 15L), 249L));
        check(!SourceValidation.validMpqHeader(
                mpqV4Head(249L, 208L, 234L, 4L, 1L, 26L, 0L), 249L));
        check(!SourceValidation.validMpqHeader(
                mpqV4Head(250L, 208L, 234L, 4L, 1L, 26L, 15L), 249L));
        byte[] v4BadHeader = mpqV4Head(249L, 208L, 234L, 4L, 1L, 26L, 15L);
        ByteBuffer v4BadHeaderBuf = ByteBuffer.wrap(v4BadHeader)
                .order(ByteOrder.LITTLE_ENDIAN);
        v4BadHeaderBuf.putInt(4, 44);
        check(!SourceValidation.validMpqHeader(v4BadHeader, 249L));
        byte[] v4BadVersion = mpqV4Head(249L, 208L, 234L, 4L, 1L,
                26L, 15L);
        ByteBuffer.wrap(v4BadVersion).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(12, (short) 4);
        check(!SourceValidation.validMpqHeader(v4BadVersion, 249L));
        byte[] v4BadSector = mpqV4Head(249L, 208L, 234L, 4L, 1L,
                26L, 15L);
        ByteBuffer.wrap(v4BadSector).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(14, (short) 11);
        check(!SourceValidation.validMpqHeader(v4BadSector, 249L));
        check(!SourceValidation.validMpqHeader(
                mpqV4Head(249L, 208L, 234L, 3L, 1L, 26L, 15L), 249L));
        byte[] v4BadArchive = mpqV4Head(250L, 208L, 234L, 4L, 1L,
                26L, 15L);
        check(!SourceValidation.validMpqHeader(v4BadArchive, 249L));
        byte[] v4HighBit = mpqV4Head(249L, 208L, 234L, 4L, 1L,
                26L, 15L);
        ByteBuffer.wrap(v4HighBit).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(68, Long.MIN_VALUE);
        check(!SourceValidation.validMpqHeader(v4HighBit, 249L));
        byte[] v4BadHiBlock = mpqV4Head(249L, 208L, 234L, 4L, 1L,
                26L, 15L);
        ByteBuffer.wrap(v4BadHiBlock).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(84, 2L);
        check(!SourceValidation.validMpqHeader(v4BadHiBlock, 249L));

        byte[] v4Ext = mpqV4Head(275L, 240L, 260L, 2L, 1L, 20L, 15L);
        ByteBuffer v4ExtBuf = ByteBuffer.wrap(v4Ext)
                .order(ByteOrder.LITTLE_ENDIAN);
        v4ExtBuf.putLong(52, 224L);
        v4ExtBuf.putLong(60, 208L);
        v4ExtBuf.putLong(92, 16L);
        v4ExtBuf.putLong(100, 16L);
        check(SourceValidation.validMpqHeader(v4Ext, 275L));
        byte[] v4HalfExt = v4Ext.clone();
        ByteBuffer.wrap(v4HalfExt).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(52, 0L);
        check(!SourceValidation.validMpqHeader(v4HalfExt, 275L));

        byte[] v4Reordered = mpqV4Head(275L, 208L, 228L, 2L, 1L,
                20L, 15L);
        ByteBuffer v4ReorderedBuf = ByteBuffer.wrap(v4Reordered)
                .order(ByteOrder.LITTLE_ENDIAN);
        v4ReorderedBuf.putLong(52, 243L);
        v4ReorderedBuf.putLong(60, 259L);
        v4ReorderedBuf.putLong(92, 16L);
        v4ReorderedBuf.putLong(100, 16L);
        check(SourceValidation.validMpqHeader(v4Reordered, 275L));
        byte[] v4Overlap = v4Reordered.clone();
        ByteBuffer.wrap(v4Overlap).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(52, 220L);
        check(!SourceValidation.validMpqHeader(v4Overlap, 275L));
        byte[] v4ExtTooSmall = v4Ext.clone();
        ByteBuffer.wrap(v4ExtTooSmall).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(92, 12L);
        check(!SourceValidation.validMpqHeader(v4ExtTooSmall, 275L));
        byte[] v4HiBlock = mpqV4Head(246L, 208L, 228L, 2L, 1L,
                20L, 16L);
        ByteBuffer v4HiBlockBuf = ByteBuffer.wrap(v4HiBlock)
                .order(ByteOrder.LITTLE_ENDIAN);
        v4HiBlockBuf.putLong(32, 244L);
        v4HiBlockBuf.putLong(84, 2L);
        check(SourceValidation.validMpqHeader(v4HiBlock, 246L));
        byte[] v4HiBlockShort = v4HiBlock.clone();
        ByteBuffer.wrap(v4HiBlockShort).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(84, 1L);
        check(!SourceValidation.validMpqHeader(v4HiBlockShort, 246L));
        check(!SourceValidation.validMpqHeader(
                mpqV4Head(248L, 208L, 234L, 4L, 1L, 26L, 15L), 249L));
        long highBase = 1L << 32;
        byte[] v4HighOffset = mpqV4Head(highBase + 249L, highBase + 208L,
                highBase + 234L, 4L, 1L, 26L, 15L);
        check(SourceValidation.validMpqHeader(v4HighOffset,
                highBase + 249L));

        byte[] v1Head = mpqHead(1, 44, 78L, 44L, 60L, 1L, 1L);
        ByteBuffer v1Buf = ByteBuffer.wrap(v1Head)
                .order(ByteOrder.LITTLE_ENDIAN);
        v1Buf.putLong(32, 76L);
        check(SourceValidation.validMpqHeader(v1Head, 78L));
        byte[] v2Head = mpqHead(2, 68, 100L, 68L, 84L, 1L, 1L);
        ByteBuffer.wrap(v2Head).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(44, 100L);
        check(SourceValidation.validMpqHeader(v2Head, 100L));
        byte[] v2Compact = mpqHead(2, 44, 76L, 44L, 60L, 1L, 1L);
        check(SourceValidation.validMpqHeader(v2Compact, 78L));
        byte[] v2Wrapped = mpqHead(2, 44, 20L, 44L, 60L, 1L, 1L);
        check(SourceValidation.validMpqHeader(v2Wrapped,
                (1L << 32) + 76L));
        check(SourceValidation.validMpqHeader(v2Wrapped, 1L << 32));
        byte[] v1Truncated = mpqHead(1, 44, 76L, 44L, 60L, 1L, 1L);
        check(!SourceValidation.validMpqHeader(v1Truncated, 44L));

        byte[] userData = new byte[4096];
        userData[0] = (byte) 'M';
        userData[1] = (byte) 'P';
        userData[2] = (byte) 'Q';
        userData[3] = (byte) 0x1B;
        ByteBuffer.wrap(userData).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(8, 32);
        System.arraycopy(v4Small, 0, userData, 32, 249);
        check(SourceValidation.validMpqHeader(userData, 32L + 249L));
        byte[] zeroUserData = userData.clone();
        ByteBuffer.wrap(zeroUserData).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(8, 0);
        check(!SourceValidation.validMpqHeader(zeroUserData, 32L + 249L));
        byte[] badRedirect = new byte[4096];
        badRedirect[0] = (byte) 'M';
        badRedirect[1] = (byte) 'P';
        badRedirect[2] = (byte) 'Q';
        badRedirect[3] = (byte) 0x1B;
        ByteBuffer.wrap(badRedirect).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(8, 16);
        System.arraycopy(v4Small, 0, badRedirect, 528, 249);
        check(SourceValidation.validMpqHeader(badRedirect, 528L + 249L));
        byte[] secondUserData = new byte[4096];
        secondUserData[0] = (byte) 'M';
        secondUserData[1] = (byte) 'P';
        secondUserData[2] = (byte) 'Q';
        secondUserData[3] = (byte) 0x1B;
        secondUserData[512] = (byte) 'M';
        secondUserData[513] = (byte) 'P';
        secondUserData[514] = (byte) 'Q';
        secondUserData[515] = (byte) 0x1B;
        ByteBuffer.wrap(secondUserData).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(512 + 8, 16);
        System.arraycopy(v4Small, 0, secondUserData, 528, 249);
        check(!SourceValidation.validMpqHeader(secondUserData, 528L + 249L));
        byte[] misalignedRedirect = new byte[4096];
        misalignedRedirect[0] = (byte) 'M';
        misalignedRedirect[1] = (byte) 'P';
        misalignedRedirect[2] = (byte) 'Q';
        misalignedRedirect[3] = (byte) 0x1B;
        ByteBuffer.wrap(misalignedRedirect).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(8, 16);
        System.arraycopy(v4Small, 0, misalignedRedirect, 512, 249);
        check(!SourceValidation.validMpqHeader(misalignedRedirect,
                512L + 249L));
        byte[] shiftedHead = new byte[4096];
        System.arraycopy(v4Small, 0, shiftedHead, 512, 249);
        check(SourceValidation.validMpqHeader(shiftedHead, 512L + 249L));

        List<SourceValidation.Entry> complete =
                validSourceEntries("enUS");
        SourceValidation.Result pre = SourceValidation.preflight(
                complete, null);
        check(SourceValidation.OK.equals(pre.code));
        check(pre.plan != null && "enUS".equals(pre.plan.locale));
        check(pre.plan.archives.size() == 44);
        check(pre.plan.patchArchives.size() == 36);
        check(pre.plan.expectedOpened == 44);
        check(pre.plan.sourceBytes == 44L * 64L);
        check(pre.plan.requiredFreeBytes() ==
                44L * 64L + 13_000_000_000L + ExtractionStorage.MIN_FREE_BYTES);
        // One complete set has 6,252,452,645 bytes in 39,213 files.
        check(ExtractionStorage.GENERATED_SET_BYTES >
                6_252_452_645L + 39_213L * 4096L);
        check(pre.plan.summary(ExtractionStorage.MIN_FREE_BYTES, 0L)
                .contains("Client target: 18414"));
        check(pre.plan.summary(ExtractionStorage.MIN_FREE_BYTES, 0L)
                .contains("Locale: enUS"));
        check(pre.plan.summary(ExtractionStorage.MIN_FREE_BYTES, 0L)
                .contains("Minimum free to start: 12.36 GB (source copy, " +
                        "about 12.11 GB for the generated data"));
        check(pre.plan.summary(-1L, 13_000_000_000L).contains(
                "Minimum free to start: 256.0 MB (part of the work"));
        check(pre.plan.summary(ExtractionStorage.MIN_FREE_BYTES, 0L)
                .contains("About 6.05 GB stay in use afterwards"));
        check(!pre.ok());

        check(SourceValidation.OK.equals(SourceValidation.preflight(
                validSourceEntries("enUS"), "enUS").code));
        check(SourceValidation.NO_DATA.equals(SourceValidation.preflight(
                new ArrayList<>(), null).code));

        List<SourceValidation.Entry> noLocale =
                validSourceEntries("enUS");
        noLocale.removeIf(entry -> entry.rel.contains("/locale-"));
        check(SourceValidation.NO_LOCALE.equals(
                SourceValidation.preflight(noLocale, null).code));
        check(SourceValidation.MISSING_LOCALE.equals(
                SourceValidation.preflight(noLocale, "enUS").code));

        List<SourceValidation.Entry> unsupported =
                validSourceEntries("enUS");
        unsupported.removeIf(entry -> entry.rel.contains("/locale-"));
        unsupported.add(SourceValidation.Entry.dir("Data/ptBR"));
        unsupported.add(SourceValidation.Entry.file(
                "Data/ptBR/locale-ptBR.MPQ", 64L, sourceMpqHead(1)));
        check(SourceValidation.BAD_LOCALE.equals(
                SourceValidation.preflight(unsupported, null).code));

        List<SourceValidation.Entry> missingBase =
                validSourceEntries("enUS");
        missingBase.removeIf(entry -> entry.rel.equals("Data/world.MPQ"));
        SourceValidation.Result missing = SourceValidation.preflight(
                missingBase, null);
        check(SourceValidation.MISSING_BASE.equals(missing.code) &&
                "world.MPQ".equals(missing.detail));

        List<SourceValidation.Entry> both =
                validSourceEntries("enUS");
        both.add(SourceValidation.Entry.dir("Data/enGB"));
        both.add(SourceValidation.Entry.file(
                "Data/enGB/locale-enGB.MPQ", 64L, sourceMpqHead(1)));
        for (String update : updateArchives("enGB")) {
            if (update.startsWith("Data/enGB/")) {
                both.add(SourceValidation.Entry.file(update, 64L,
                        sourceMpqHead(2)));
            }
        }
        SourceValidation.Result pick = SourceValidation.preflight(
                both, null);
        check(SourceValidation.PICK_LOCALE.equals(pick.code));
        check(pick.localeOptions.size() == 2 &&
                pick.localeOptions.contains("enUS") &&
                pick.localeOptions.contains("enGB"));
        check(SourceValidation.OK.equals(SourceValidation.preflight(
                both, "enGB").code));

        List<SourceValidation.Entry> unknownPatch =
                validSourceEntries("enUS");
        unknownPatch.add(SourceValidation.Entry.file(
                "Data/wow-update-base-17999.MPQ", 64L, sourceMpqHead(2)));
        check(SourceValidation.PATCH_UNKNOWN.equals(
                SourceValidation.preflight(unknownPatch, null).code));

        List<SourceValidation.Entry> tooNew =
                validSourceEntries("enUS");
        tooNew.add(SourceValidation.Entry.file(
                "Data/wow-update-base-18414.MPQ", 64L, sourceMpqHead(2)));
        check(SourceValidation.TOO_NEW.equals(
                SourceValidation.preflight(tooNew, null).code));

        List<SourceValidation.Entry> badHeader =
                validSourceEntries("enUS");
        badHeader.removeIf(entry -> entry.rel.equals("Data/world.MPQ"));
        badHeader.add(SourceValidation.Entry.file("Data/world.MPQ", 64L,
                new byte[64]));
        check(SourceValidation.BAD_HEADER.equals(
                SourceValidation.preflight(badHeader, null).code));

        List<SourceValidation.Entry> badCase =
                validSourceEntries("enUS");
        badCase.removeIf(entry -> entry.rel.contains("/locale-"));
        badCase.add(SourceValidation.Entry.file(
                "Data/enUS/LOCALE-enUS.MPQ", 64L, sourceMpqHead(1)));
        check(SourceValidation.BAD_CASE.equals(
                SourceValidation.preflight(badCase, null).code));

        List<SourceValidation.Entry> clash =
                validSourceEntries("enUS");
        clash.add(SourceValidation.Entry.file("Data/WORLD.MPQ", 64L,
                sourceMpqHead(0)));
        check(SourceValidation.CASE_CLASH.equals(
                SourceValidation.preflight(clash, null).code));

        List<SourceValidation.Entry> unsafe =
                validSourceEntries("enUS");
        unsafe.add(new SourceValidation.Entry("Data/link.MPQ", 64L, false,
                false, true, sourceMpqHead(0)));
        check(SourceValidation.UNSAFE_ENTRY.equals(
                SourceValidation.preflight(unsafe, null).code));

        StringBuilder longName = new StringBuilder();
        for (int i = 0; i < 80; i++) {
            longName.append('x');
        }
        check(SourceValidation.PATH_LONG.equals(SourceValidation
                .validatePrivateRoot(tmp.resolve(longName.toString()),
                        "enUS").code));

        SourceValidation.Result needSpace =
                SourceValidation.requireSpace(pre, 100L, 0L);
        check(SourceValidation.LOW_SPACE.equals(needSpace.code));
        long enough = pre.plan.requiredFreeBytes();
        check(SourceValidation.OK.equals(
                SourceValidation.requireSpace(pre, enough, 0L).code));
        check(SourceValidation.LOW_SPACE.equals(SourceValidation.requireSpace(
                pre, enough - 1L, 0L).code));
        check(SourceValidation.requireSpace(pre, 8L << 30, 0L).userMessage()
                .contains(": 12.36 GB needed while it runs, 8.00 GB free."));
        check(FailureHints.hintFromMessage(needSpace.reason() + " " +
                needSpace.userMessage()).startsWith("Free internal storage"));
        check(FailureHints.hintFromMessage("EXTRACTION_SOURCE_VALIDATION_" +
                "FAILED status=BAD_HEADER").startsWith("Select the original"));
        // Going on after an interruption: what is there needs no new space.
        check(SourceValidation.OK.equals(SourceValidation.requireSpace(pre,
                enough - 5_000L, 5_000L).code));
        check(SourceValidation.LOW_SPACE.equals(SourceValidation.requireSpace(
                pre, enough - 5_001L, 5_000L).code));
        check(SourceValidation.LOW_SPACE.equals(SourceValidation.requireSpace(
                pre, ExtractionStorage.MIN_FREE_BYTES - 1L,
                Long.MAX_VALUE).code));
        CompanionLayout left = new CompanionLayout(
                Files.createDirectories(tmp.resolve("space-left")));
        check(SourceValidation.presentBytes(left) == 0L);
        for (Path dir : new Path[]{left.gameImportDir(),
                left.extractionOutputDir(), left.gameDataStagingDir(),
                left.gameDataDir()}) {
            Files.createDirectories(dir);
            Files.write(dir.resolve("part"), new byte[4097]);
        }
        // The published set stays until the new one is live: not counted.
        check(SourceValidation.presentBytes(left) == 3L * 8192L);

        String probeLine = "COMPANION_SOURCE_PROBE v1 status=ok " +
                "locale=enUS build=18273 opened=44 canary=ok";
        SourceValidation.Probe parsed = SourceValidation.parseProbe(
                probeLine + "\n", 0, false);
        check(parsed.ok() && parsed.build == 18273 &&
                parsed.opened == 44 && "enUS".equals(parsed.locale));
        check(SourceValidation.parseProbe("garbage", 0, false)
                .status.equals("invalid_output"));
        check(SourceValidation.parseProbe(probeLine, 0, true)
                .status.equals("timeout"));
        check(SourceValidation.parseProbe(probeLine, 2, false)
                .status.equals("probe_failed"));
        check(SourceValidation.parseProbe(probeLine + "\nextra", 0, false)
                .status.equals("invalid_output"));
        SourceValidation.Result decided =
                SourceValidation.decide(pre, parsed);
        check(SourceValidation.OK.equals(decided.code) &&
                decided.dataChainBuild == 18273);
        check(SourceValidation.PROBE_FAIL.equals(SourceValidation.decide(
                pre, new SourceValidation.Probe("ok", "enGB", 18273, 44,
                        true)).code));
        check(SourceValidation.PROBE_FAIL.equals(SourceValidation.decide(
                pre, new SourceValidation.Probe("ok", "enUS", 18273, 43,
                        true)).code));
        SourceValidation.Result wrongClient = SourceValidation.decide(
                pre, new SourceValidation.Probe("ok", "enUS", 18414, 44,
                        true));
        check(SourceValidation.BAD_BUILD.equals(wrongClient.code) &&
                "18414".equals(wrongClient.detail) &&
                wrongClient.userMessage().contains(
                        "The data files report build 18414") &&
                wrongClient.userMessage().contains("18273") &&
                wrongClient.userMessage().contains("18414"));
        check(SourceValidation.BAD_BUILD.equals(SourceValidation.decide(
                pre, new SourceValidation.Probe("ok", "enUS", 18274, 44,
                        true)).code));
        check(SourceValidation.BAD_BUILD.equals(SourceValidation.decide(
                pre, new SourceValidation.Probe("ok", "enUS", 16016, 44,
                        true)).code));
        check(SourceValidation.PROBE_FAIL.equals(SourceValidation.decide(
                pre, new SourceValidation.Probe("bad_canary", "enUS",
                        18273, 44, false)).code));
        check(SourceValidation.PROBE_FAIL.equals(SourceValidation.decide(
                pre, new SourceValidation.Probe("bad_component", "enUS",
                        0, 44, false)).code));

        List<SourceValidation.Entry> goldenEntries =
                validSourceEntries("enGB");
        goldenEntries.add(SourceValidation.Entry.dir("Data/Cache"));
        goldenEntries.add(SourceValidation.Entry.dir("Data/Cache/enGB"));
        for (int patchBuild : SourceValidation.patchBuilds()) {
            goldenEntries.add(SourceValidation.Entry.file(
                    "Data/Cache/patch-base-" + patchBuild + ".MPQ", 64L,
                    sourceMpqHead(3)));
            goldenEntries.add(SourceValidation.Entry.file(
                    "Data/Cache/enGB/patch-enGB-" + patchBuild + ".MPQ", 64L,
                    sourceMpqHead(3)));
        }
        SourceValidation.Result goldenPre =
                SourceValidation.preflight(goldenEntries, null);
        String goldenLine = "COMPANION_SOURCE_PROBE v1 status=ok " +
                "locale=enGB build=18273 opened=80 canary=ok";
        SourceValidation.Result goldenDecided = SourceValidation.decide(
                goldenPre, SourceValidation.parseProbe(goldenLine + "\n",
                        0, false));
        check(SourceValidation.OK.equals(goldenPre.code) &&
                goldenPre.plan.expectedOpened == 80 &&
                goldenPre.plan.patchArchives.size() == 72 &&
                SourceValidation.OK.equals(goldenDecided.code) &&
                goldenDecided.dataChainBuild == 18273 &&
                goldenPre.plan.summary(ExtractionStorage.MIN_FREE_BYTES, 0L)
                        .contains("Client target: 18414 " +
                                "(expected data chain 18273)"),
                "captured genuine enGB probe accepted as raw 18273");
        // The enUS original: other archives next to the 44 that count, and
        // no Data/Cache. They are neither copied nor looked at.
        List<SourceValidation.Entry> plain = validSourceEntries("enUS");
        for (String other : new String[]{"art.MPQ", "world2.MPQ",
                "alternate.MPQ", "sound.MPQ", "enUS/speech-enUS.MPQ",
                "enUS/backup-enUS.MPQ", "Interface/readme.txt"}) {
            plain.add(SourceValidation.Entry.file("Data/" + other, 7L,
                    new byte[7]));
        }
        SourceValidation.Result plainPre =
                SourceValidation.preflight(plain, null);
        check(SourceValidation.OK.equals(plainPre.code) &&
                plainPre.plan.expectedOpened == 44 &&
                plainPre.plan.archives.equals(SourceValidation.preflight(
                        validSourceEntries("enUS"), null).plan.archives),
                "archives without use for a server do not matter");
        // Part of the cache is as good as none, the client fills it itself.
        goldenEntries.removeIf(entry -> entry.rel.startsWith("Data/Cache/") &&
                entry.rel.contains("165"));
        check(SourceValidation.preflight(goldenEntries, null)
                .plan.expectedOpened == 78);
        for (String update : updateArchives("enGB")) {
            List<SourceValidation.Entry> gap = validSourceEntries("enGB");
            gap.removeIf(entry -> entry.rel.equals(update));
            SourceValidation.Result refused =
                    SourceValidation.preflight(gap, null);
            check(SourceValidation.MISSING_UPDATE.equals(refused.code) &&
                    refused.plan == null && refused.detail.equals(
                            "1 of 36, " + update) &&
                    refused.userMessage().contains("Missing update files: " +
                            "1 of 36, " + update + ". "),
                    "a gap in the update chain is refused: " + update);
        }
        List<SourceValidation.Entry> noUpdates = validSourceEntries("enUS");
        noUpdates.removeIf(entry -> entry.rel.contains("wow-update"));
        SourceValidation.Result bare =
                SourceValidation.preflight(noUpdates, null);
        check(bare.detail.equals("36 of 36, Data/wow-update-base-16016.MPQ, " +
                "Data/enUS/wow-update-enUS-16016.MPQ and others") &&
                shownInFull(bare));
        testSourceProblem(tmp, pre, probeLine);

        final Map<String, List<SafImport.Doc>> tree = new HashMap<>();
        final Map<String, byte[]> opened = new HashMap<>();
        List<SafImport.Doc> roots = new ArrayList<>();
        roots.add(new SafImport.Doc("d0", "Data",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        roots.add(new SafImport.Doc("x0", "Readme.txt",
                "text/plain", 10L));
        tree.put("root", roots);
        List<SafImport.Doc> dataDocs = new ArrayList<>();
        int index = 0;
        for (String base : SourceValidation.baseArchives()) {
            String id = "b" + index++;
            dataDocs.add(new SafImport.Doc(id, base,
                    "application/octet-stream", 64L));
            opened.put(id, sourceMpqHead(0));
        }
        dataDocs.add(new SafImport.Doc("l0", "enUS",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        tree.put("d0", dataDocs);
        List<SafImport.Doc> localeDocs = new ArrayList<>();
        localeDocs.add(new SafImport.Doc("loc", "locale-enUS.MPQ",
                "application/octet-stream", 64L));
        opened.put("loc", sourceMpqHead(1));
        tree.put("l0", localeDocs);
        addUpdateDocs(dataDocs, localeDocs, opened);
        SafImport.TreeSource memory = new SafImport.TreeSource() {
            @Override
            public List<SafImport.Doc> children(String parentDocId) {
                return tree.get(parentDocId);
            }

            @Override
            public InputStream open(String docId) {
                byte[] data = opened.get(docId);
                return data == null ? null : new ByteArrayInputStream(data);
            }
        };
        SourceValidation.TreeScan scan =
                SourceValidation.scanTree(memory, "root");
        check(SourceValidation.OK.equals(SourceValidation.preflight(
                scan.entries, "enUS").code));
        check("b0".equals(scan.docId("Data/world.MPQ")));
        check("loc".equals(scan.docId("Data/enUS/locale-enUS.MPQ")));
        SourceValidation.Result memoryPre =
                SourceValidation.preflight(scan.entries, "enUS");
        check(SourceValidation.selectionUnchanged(scan, scan,
                memoryPre.plan.archives), "unchanged selection detected");
        SafImport.Doc originalWorld = dataDocs.get(0);
        dataDocs.set(0, new SafImport.Doc(originalWorld.id,
                originalWorld.name, originalWorld.mime, 65L));
        SourceValidation.TreeScan resizedScan =
                SourceValidation.scanTree(memory, "root");
        check(!SourceValidation.selectionUnchanged(scan, resizedScan,
                memoryPre.plan.archives),
                "selected archive size change rejected");
        dataDocs.set(0, originalWorld);
        byte[] originalWorldHead = opened.get("b0");
        opened.put("b0", sourceMpqHead(9));
        SourceValidation.TreeScan reheadedScan =
                SourceValidation.scanTree(memory, "root");
        check(!SourceValidation.selectionUnchanged(scan, reheadedScan,
                memoryPre.plan.archives),
                "selected archive header change rejected");
        opened.put("b0", originalWorldHead);
        check(!SourceValidation.selectionUnchanged(scan, scan, null),
                "missing selection list rejected");
        dataDocs.set(0, new SafImport.Doc(originalWorld.id,
                originalWorld.name, originalWorld.mime, -1L, 100L));
        SourceValidation.TreeScan unknownSizeScan =
                SourceValidation.scanTree(memory, "root");
        dataDocs.set(0, new SafImport.Doc(originalWorld.id,
                originalWorld.name, originalWorld.mime, 64L, 100L));
        SourceValidation.TreeScan knownSizeScan =
                SourceValidation.scanTree(memory, "root");
        Map<String, Long> copiedSizes = new HashMap<>();
        copiedSizes.put("Data/world.MPQ", 64L);
        check(SourceValidation.selectionUnchanged(unknownSizeScan,
                knownSizeScan, memoryPre.plan.archives, copiedSizes),
                "unknown size resolved to copied bytes accepted");
        copiedSizes.put("Data/world.MPQ", 65L);
        check(!SourceValidation.selectionUnchanged(unknownSizeScan,
                knownSizeScan, memoryPre.plan.archives, copiedSizes),
                "unknown size resolved to wrong size rejected");
        check(!SourceValidation.selectionUnchanged(unknownSizeScan,
                knownSizeScan, memoryPre.plan.archives),
                "unknown size change requires copied-size proof");
        dataDocs.set(0, new SafImport.Doc(originalWorld.id,
                originalWorld.name, originalWorld.mime, 64L, 200L));
        SourceValidation.TreeScan modifiedScan =
                SourceValidation.scanTree(memory, "root");
        check(!SourceValidation.selectionUnchanged(knownSizeScan,
                modifiedScan, memoryPre.plan.archives),
                "selected archive modified time change rejected");
        dataDocs.set(0, originalWorld);

        final Map<String, List<SafImport.Doc>> nestedTree = new HashMap<>();
        final Map<String, byte[]> nestedOpened = new HashMap<>();
        List<SafImport.Doc> nestedRoot = new ArrayList<>();
        nestedRoot.add(new SafImport.Doc("ng", "Game Files",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedRoot.add(new SafImport.Doc("nr", "Readme.txt",
                "text/plain", 10L));
        nestedTree.put("nested-root", nestedRoot);
        List<SafImport.Doc> nestedDataDocs = new ArrayList<>();
        nestedDataDocs.add(new SafImport.Doc("nd", "Data",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("ng", nestedDataDocs);
        List<SafImport.Doc> nestedFiles = new ArrayList<>();
        int nestedIndex = 0;
        for (String base : SourceValidation.baseArchives()) {
            String id = "nb" + nestedIndex++;
            nestedFiles.add(new SafImport.Doc(id, base,
                    "application/octet-stream", 64L));
            nestedOpened.put(id, sourceMpqHead(0));
        }
        nestedFiles.add(new SafImport.Doc("nl", "enUS",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("nd", nestedFiles);
        List<SafImport.Doc> nestedLocale = new ArrayList<>();
        nestedLocale.add(new SafImport.Doc("nloc", "locale-enUS.MPQ",
                "application/octet-stream", 64L));
        nestedOpened.put("nloc", sourceMpqHead(1));
        nestedTree.put("nl", nestedLocale);
        addUpdateDocs(nestedFiles, nestedLocale, nestedOpened);
        SafImport.TreeSource nestedSource = new SafImport.TreeSource() {
            @Override
            public List<SafImport.Doc> children(String parentDocId) {
                return nestedTree.get(parentDocId);
            }

            @Override
            public InputStream open(String docId) {
                byte[] data = nestedOpened.get(docId);
                return data == null ? null : new ByteArrayInputStream(data);
            }
        };
        SourceValidation.TreeScan nestedScan =
                SourceValidation.scanTree(nestedSource, "nested-root");
        check("Game Files".equals(nestedScan.rootRel));
        check(SourceValidation.OK.equals(SourceValidation.preflight(
                nestedScan, "enUS").code));
        check("nb0".equals(nestedScan.docId("Data/world.MPQ")));
        check("nloc".equals(
                nestedScan.docId("Data/enUS/locale-enUS.MPQ")));

        final Map<String, List<SafImport.Doc>> ambiguousTree = new HashMap<>();
        List<SafImport.Doc> ambiguousRoot = new ArrayList<>();
        ambiguousRoot.add(new SafImport.Doc("ag1", "One",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        ambiguousRoot.add(new SafImport.Doc("ag2", "Two",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        ambiguousTree.put("ambiguous-root", ambiguousRoot);
        List<SafImport.Doc> ambiguousDataOne = new ArrayList<>();
        ambiguousDataOne.add(new SafImport.Doc("ad1", "Data",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        List<SafImport.Doc> ambiguousDataTwo = new ArrayList<>();
        ambiguousDataTwo.add(new SafImport.Doc("ad2", "Data",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        ambiguousTree.put("ag1", ambiguousDataOne);
        ambiguousTree.put("ag2", ambiguousDataTwo);
        ambiguousTree.put("ad1", nestedFiles);
        ambiguousTree.put("ad2", nestedFiles);
        ambiguousTree.put("nd", nestedFiles);
        ambiguousTree.put("nl", nestedLocale);
        SafImport.TreeSource ambiguousNested = new SafImport.TreeSource() {
            @Override
            public List<SafImport.Doc> children(String parentDocId) {
                return ambiguousTree.get(parentDocId);
            }

            @Override
            public InputStream open(String docId) {
                byte[] data = nestedOpened.get(docId);
                return data == null ? null : new ByteArrayInputStream(data);
            }
        };
        SourceValidation.TreeScan ambiguousScan =
                SourceValidation.scanTree(ambiguousNested, "ambiguous-root");
        check(SourceValidation.ROOT_AMBIGUOUS.equals(ambiguousScan.code));
        check(SourceValidation.ROOT_AMBIGUOUS.equals(
                SourceValidation.preflight(ambiguousScan, "enUS").code));

        List<SafImport.Doc> zeroTree = new ArrayList<>();
        zeroTree.add(new SafImport.Doc("zg", "Games",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("zero-root", zeroTree);
        List<SafImport.Doc> zeroDir = new ArrayList<>();
        zeroDir.add(new SafImport.Doc("zd", "Data",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("zg", zeroDir);
        List<SafImport.Doc> zeroData = new ArrayList<>();
        zeroData.add(new SafImport.Doc("zn", "readme.txt",
                "text/plain", 8L));
        nestedTree.put("zd", zeroData);
        SafImport.TreeSource zeroSource = new SafImport.TreeSource() {
            @Override
            public List<SafImport.Doc> children(String parentDocId) {
                return nestedTree.get(parentDocId);
            }

            @Override
            public InputStream open(String docId) {
                byte[] data = nestedOpened.get(docId);
                return data == null ? null : new ByteArrayInputStream(data);
            }
        };
        SourceValidation.TreeScan zeroScan =
                SourceValidation.scanTree(zeroSource, "zero-root");
        check(zeroScan.entries.isEmpty() && zeroScan.code.equals(
                SourceValidation.OK), "zero-score nested Data ignored");
        check(SourceValidation.NO_DATA.equals(
                SourceValidation.preflight(zeroScan, null).code));

        List<SafImport.Doc> partialCompleteRoot = new ArrayList<>();
        partialCompleteRoot.add(new SafImport.Doc("pc-complete", "Complete",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        partialCompleteRoot.add(new SafImport.Doc("pc-partial", "Partial",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("partial-complete-root", partialCompleteRoot);
        List<SafImport.Doc> pcComplete = new ArrayList<>();
        pcComplete.add(new SafImport.Doc("pcc-data", "Data",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("pc-complete", pcComplete);
        nestedTree.put("pcc-data", nestedFiles);
        List<SafImport.Doc> pcPartial = new ArrayList<>();
        pcPartial.add(new SafImport.Doc("pcp-data", "Data",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("pc-partial", pcPartial);
        List<SafImport.Doc> partialFiles = new ArrayList<>();
        partialFiles.add(new SafImport.Doc("pcf-world", "world.MPQ",
                "application/octet-stream", 64L));
        partialFiles.add(new SafImport.Doc("pcf-model", "model.MPQ",
                "application/octet-stream", 64L));
        nestedTree.put("pcp-data", partialFiles);
        SafImport.TreeSource partialSource = new SafImport.TreeSource() {
            @Override
            public List<SafImport.Doc> children(String parentDocId) {
                return nestedTree.get(parentDocId);
            }

            @Override
            public InputStream open(String docId) {
                byte[] data = nestedOpened.get(docId);
                return data == null ? null : new ByteArrayInputStream(data);
            }
        };
        SourceValidation.TreeScan completeWins =
                SourceValidation.scanTree(partialSource,
                        "partial-complete-root");
        check(SourceValidation.OK.equals(completeWins.code) &&
                "Complete".equals(completeWins.rootRel),
                "complete nested folder beats partial candidate");
        List<SafImport.Doc> duplicateNameRoot = new ArrayList<>();
        duplicateNameRoot.add(new SafImport.Doc("dn1", "Same",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        duplicateNameRoot.add(new SafImport.Doc("dn2", "same",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("duplicate-name-root", duplicateNameRoot);
        expectFail(() -> SourceValidation.scanTree(partialSource,
                "duplicate-name-root"), "IMPORT_DUPLICATE_NAME");
        List<SafImport.Doc> cycleRoot = new ArrayList<>();
        cycleRoot.add(new SafImport.Doc("cycle-self", "Loop",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("cycle-root", cycleRoot);
        nestedTree.put("cycle-self", cycleRoot);
        expectFail(() -> SourceValidation.scanTree(partialSource,
                "cycle-root"), "IMPORT_QUERY_CYCLE");
        List<SafImport.Doc> hugeSourceRoot = new ArrayList<>();
        for (int i = 0; i <= SourceValidation.MAX_TREE_ROOT_ROWS_PER_DIR;
             i++) {
            hugeSourceRoot.add(new SafImport.Doc("hsr-" + i,
                    "file-" + i + ".txt", "text/plain", 1L));
        }
        nestedTree.put("huge-source-root", hugeSourceRoot);
        expectFail(() -> SourceValidation.scanTree(partialSource,
                "huge-source-root"), "SOURCE_LIMIT");
        List<SafImport.Doc> s3Root = new ArrayList<>();
        s3Root.add(new SafImport.Doc("s3a", "a",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("s-depth3", s3Root);
        nestedTree.put("s3a", Arrays.asList(new SafImport.Doc("s3b", "b",
                SafImport.MIME_TYPE_DIRECTORY, 0L)));
        nestedTree.put("s3b", Arrays.asList(new SafImport.Doc("s3c", "c",
                SafImport.MIME_TYPE_DIRECTORY, 0L)));
        List<SafImport.Doc> s3Data = new ArrayList<>();
        s3Data.add(new SafImport.Doc("s3-data", "Data",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("s3c", s3Data);
        nestedTree.put("s3-data", nestedFiles);
        SourceValidation.TreeScan depth3Scan =
                SourceValidation.scanTree(partialSource, "s-depth3");
        check(SourceValidation.OK.equals(SourceValidation.preflight(
                depth3Scan, "enUS").code) &&
                "a/b/c".equals(depth3Scan.rootRel),
                "Route 2 depth 3 root found");
        List<SafImport.Doc> s4Root = new ArrayList<>();
        s4Root.add(new SafImport.Doc("s4a", "a",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("s-depth4", s4Root);
        nestedTree.put("s4a", Arrays.asList(new SafImport.Doc("s4b", "b",
                SafImport.MIME_TYPE_DIRECTORY, 0L)));
        nestedTree.put("s4b", Arrays.asList(new SafImport.Doc("s4c", "c",
                SafImport.MIME_TYPE_DIRECTORY, 0L)));
        nestedTree.put("s4c", Arrays.asList(new SafImport.Doc("s4d", "d",
                SafImport.MIME_TYPE_DIRECTORY, 0L)));
        List<SafImport.Doc> s4Data = new ArrayList<>();
        s4Data.add(new SafImport.Doc("s4-data", "Data",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("s4d", s4Data);
        nestedTree.put("s4-data", nestedFiles);
        SourceValidation.TreeScan depth4Scan =
                SourceValidation.scanTree(partialSource, "s-depth4");
        check(depth4Scan.entries.isEmpty() &&
                SourceValidation.NO_DATA.equals(
                        SourceValidation.preflight(depth4Scan, null).code),
                "Route 2 depth 4 root is not discovered");
        List<SafImport.Doc> lowerDataRoot = new ArrayList<>();
        lowerDataRoot.add(new SafImport.Doc("ld-data", "data",
                SafImport.MIME_TYPE_DIRECTORY, 0L));
        nestedTree.put("lower-data-root", lowerDataRoot);
        nestedTree.put("ld-data", nestedFiles);
        SourceValidation.TreeScan lowerDataScan =
                SourceValidation.scanTree(partialSource, "lower-data-root");
        check(SourceValidation.BAD_CASE.equals(
                SourceValidation.preflight(lowerDataScan, "enUS").code),
                "nested Data case variant reports case error");

        Path selectionTarget = tmp.resolve("selection-target");
        Files.createDirectories(selectionTarget);
        writeFixtureFile(selectionTarget.resolve("Data/enGB")
                .resolve("locale-enGB.MPQ"), sourceMpqHead(3));
        SafImport.Listener noCancel = new SafImport.Listener() {
            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public void heartbeat() {
            }

            @Override
            public void progress(SafImport.Progress progress) {
            }
        };
        SafImport.Result selected = SafImport.copySelection(memory,
                Arrays.asList(
                        new SafImport.Selection("Data/world.MPQ", "b0"),
                        new SafImport.Selection(
                                "Data/enUS/locale-enUS.MPQ", "loc")),
                selectionTarget, SafImport.Limits.DEFAULT, noCancel);
        check(selected.files == 2 && !selected.cancelled);
        check(Files.isRegularFile(selectionTarget.resolve("Data/world.MPQ")));
        check(SafImport.isSourceChanged(new SafImport.ChangedException(
                "IMPORT_SOURCE_CHANGED")) &&
                SafImport.isSourceChanged(new IOException("wrapped",
                        new IOException("EXTRACTION_SOURCE_CHANGED Data/world")))
                && !SafImport.isSourceChanged(new IOException(
                        "IMPORT_QUERY_FAILED")) &&
                !SafImport.isSourceChanged(new IOException(
                        "prefix IMPORT_SOURCE_CHANGED")),
                "source-change classification uses typed/cause code");
        TestSource selectionTypes = new TestSource();
        selectionTypes.addFile("unused", "swap-doc", "swap.MPQ",
                new byte[]{4, 5});
        selectionTypes.addFile("unused", "patch-doc", "patch.MPQ",
                new byte[]{6});
        Path selectionTypesTarget = tmp.resolve("selection-types-target");
        Files.createDirectories(selectionTypesTarget.resolve(
                "Data/swap.MPQ/old"));
        writeFixtureFile(selectionTypesTarget.resolve(
                "Data/swap.MPQ/old/stale.bin"), new byte[]{9});
        writeFixtureFile(selectionTypesTarget.resolve("Data/nested"),
                new byte[]{9});
        SafImport.Result conflictSelection = SafImport.copySelection(
                selectionTypes, Arrays.asList(
                        new SafImport.Selection("Data/swap.MPQ", "swap-doc",
                                -1L),
                        new SafImport.Selection("Data/nested/patch.MPQ",
                                "patch-doc", -1L)),
                selectionTypesTarget, SafImport.Limits.DEFAULT, noCancel);
        check(conflictSelection.files == 2 &&
                Files.isRegularFile(selectionTypesTarget.resolve(
                        "Data/swap.MPQ")) &&
                Arrays.equals(Files.readAllBytes(selectionTypesTarget.resolve(
                        "Data/swap.MPQ")), new byte[]{4, 5}) &&
                Files.isRegularFile(selectionTypesTarget.resolve(
                        "Data/nested/patch.MPQ")) &&
                !Files.exists(selectionTypesTarget.resolve(
                        "Data/swap.MPQ/old/stale.bin")),
                "Route 2 reconciles stale file/directory type conflicts");
        Set<String> keep = new TreeSet<>();
        keep.add("Data/world.MPQ");
        keep.add("Data/enUS/locale-enUS.MPQ");
        SafImport.pruneSelection(selectionTarget, keep);
        check(Files.isRegularFile(selectionTarget.resolve("Data/world.MPQ")));
        check(Files.isRegularFile(selectionTarget.resolve(
                "Data/enUS/locale-enUS.MPQ")));
        check(!Files.exists(selectionTarget.resolve("Data/enGB")
                .resolve("locale-enGB.MPQ")));
        expectFail(() -> SafImport.copySelection(memory,
                Arrays.asList(new SafImport.Selection("../outside.MPQ", "b0")),
                selectionTarget, SafImport.Limits.DEFAULT, noCancel),
                "IMPORT_NAME_INVALID");
        Path sizeSelectionTarget = tmp.resolve("selection-size-target");
        Files.createDirectories(sizeSelectionTarget);
        expectFail(() -> SafImport.copySelection(memory,
                Arrays.asList(new SafImport.Selection(
                        "Data/world.MPQ", "b0", 63L)),
                sizeSelectionTarget, SafImport.Limits.DEFAULT, noCancel),
                "IMPORT_SOURCE_CHANGED");
        check(!Files.exists(sizeSelectionTarget.resolve(
                "Data/world.MPQ")), "size mismatch file not promoted");

        Path sourceRoot = tmp.resolve("source-validation-root");
        writeValidPrivateSource(sourceRoot);
        SourceValidation.Result listed = SourceValidation.validatePrivateRoot(
                sourceRoot, "enUS");
        check(SourceValidation.OK.equals(listed.code));
        check(listed.plan.expectedOpened == 44);

        CompanionLayout layout = new CompanionLayout(
                tmp.resolve("source-validation-layout"));
        layout.ensureLayout();
        writeValidPrivateSource(layout.gameImportDir());
        String line = "COMPANION_SOURCE_PROBE v1 status=ok locale=enUS " +
                "build=18273 opened=44 canary=ok";
        final Path probe = writeFakeProbe(tmp, line);
        SourceValidation.Result verified =
                SourceValidation.verifyPrivateSource(
                        layout.gameImportDir(), probe, "enUS");
        check(verified.ok() && verified.dataChainBuild == 18273 &&
                "enUS".equals(verified.plan.locale));
        check(verified.describe().contains("Client target: 18414") &&
                verified.describe().contains("Verified data chain: 18273"));
        check(verified.fingerprint.matches("[0-9a-f]{64}"));
        SourceValidation.Result wrongProbe = SourceValidation.verifyPrivateSource(
                layout.gameImportDir(),
                writeFakeProbe(tmp, line.replace("build=18273",
                        "build=18414")), "enUS");
        check(SourceValidation.BAD_BUILD.equals(wrongProbe.code) &&
                "18414".equals(wrongProbe.detail));
        check(SourceValidation.PROBE_FAIL.equals(SourceValidation
                .verifyPrivateSource(layout.gameImportDir(),
                        writeFakeProbe(tmp, line.replace("locale=enUS",
                                "locale=enGB")), "enUS").code));
        check(SourceValidation.PROBE_FAIL.equals(SourceValidation
                .verifyPrivateSource(layout.gameImportDir(),
                        writeFakeProbe(tmp,
                                "COMPANION_SOURCE_PROBE v1 status=" +
                                        "bad_component locale=enUS " +
                                        "build=0 opened=0 canary=no"),
                        "enUS").code));
        check(SourceValidation.PROBE_FAIL.equals(SourceValidation
                .verifyPrivateSource(layout.gameImportDir(),
                        writeFakeProbe(tmp, "garbage"), "enUS").code));
        writeFakeProbe(tmp, line);
        SourceValidation.persist(layout.extractionSourceFile(), verified);
        check(SourceValidation.hasPersisted(
                layout.extractionSourceFile()));
        check(SourceValidation.matchesPersisted(
                layout.extractionSourceFile(), verified));
        String state = readText(layout.extractionSourceFile());
        check(state.contains("format=" + SourceValidation.FORMAT + "\n") &&
                state.contains("build=18273\n") &&
                state.contains("target=18414\n") &&
                state.contains("rules=" + SourceValidation.RULES_VERSION + "\n") &&
                SourceValidation.FORMAT.equals("loa-extraction-source/v2") &&
                SourceValidation.RULES_VERSION.equals(
                        "loa-source-rules/v2"),
                "source state pins raw data chain and client target");
        check(SourceValidation.persistedSummary(
                layout.extractionSourceFile()).contains("locale=enUS") &&
                SourceValidation.persistedSummary(
                        layout.extractionSourceFile())
                        .contains("data chain=18273") &&
                SourceValidation.persistedSummary(
                        layout.extractionSourceFile())
                        .contains("client target 18414"));
        SourceValidation.Verification restored =
                SourceValidation.verifyForExtraction(layout, probe);
        check(restored.dataChainBuild == 18273 &&
                "enUS".equals(restored.locale));
        check(restored.fingerprint.equals(verified.fingerprint));
        CompanionLayout coldLayout = new CompanionLayout(
                tmp.resolve("source-validation-layout"));
        coldLayout.ensureLayout();
        SourceValidation.Verification cold =
                SourceValidation.verifyForExtraction(coldLayout, probe);
        check(cold.dataChainBuild == 18273 &&
                "enUS".equals(cold.locale) &&
                cold.fingerprint.equals(verified.fingerprint),
                "cold reopen verifies persisted source");

        Path outputSentinel = layout.extractionOutputDir().resolve(
                "retained-sentinel.bin");
        Files.createDirectories(outputSentinel.getParent());
        writeFile(outputSentinel, new byte[]{1, 2, 3});
        String legacy = "format=loa-extraction-source/v1\n" +
                "locale=enUS\n" +
                "build=18414\n" +
                "fingerprint=" + verified.fingerprint + "\n" +
                "opened=9\n" +
                "rules=loa-source-rules/v1\n";
        Files.writeString(layout.extractionSourceFile(), legacy);
        check(!SourceValidation.hasPersisted(
                layout.extractionSourceFile()));
        expectFail(() -> SourceValidation.verifyForExtraction(layout, probe),
                "EXTRACTION_SOURCE_UNVALIDATED");
        check(Files.isRegularFile(outputSentinel),
                "legacy source state rejection retains completed outputs");
        Files.writeString(layout.extractionSourceFile(),
                state.replace("target=18414", "target=18413"));
        check(!SourceValidation.hasPersisted(
                layout.extractionSourceFile()));
        expectFail(() -> SourceValidation.verifyForExtraction(layout, probe),
                "EXTRACTION_SOURCE_UNVALIDATED");
        Files.writeString(layout.extractionSourceFile(),
                state.replace("build=18273", "build=18414"));
        check(!SourceValidation.hasPersisted(
                layout.extractionSourceFile()));
        expectFail(() -> SourceValidation.verifyForExtraction(layout, probe),
                "EXTRACTION_SOURCE_UNVALIDATED");
        Files.writeString(layout.extractionSourceFile(),
                state.replace("build=18273", "build=SWAP")
                        .replace("target=18414", "target=18273")
                        .replace("build=SWAP", "build=18414"));
        check(!SourceValidation.hasPersisted(
                layout.extractionSourceFile()));
        expectFail(() -> SourceValidation.verifyForExtraction(layout, probe),
                "EXTRACTION_SOURCE_UNVALIDATED");
        Files.writeString(layout.extractionSourceFile(),
                state.replace("target=18414", "build=18273"));
        check(!SourceValidation.hasPersisted(
                layout.extractionSourceFile()));
        expectFail(() -> SourceValidation.verifyForExtraction(layout, probe),
                "EXTRACTION_SOURCE_UNVALIDATED");
        Files.writeString(layout.extractionSourceFile(),
                state.replace("target=18414", "other=18414"));
        check(!SourceValidation.hasPersisted(
                layout.extractionSourceFile()));
        expectFail(() -> SourceValidation.verifyForExtraction(layout, probe),
                "EXTRACTION_SOURCE_UNVALIDATED");
        Files.writeString(layout.extractionSourceFile(),
                state.replace("build=18273", "build=018273"));
        check(!SourceValidation.hasPersisted(
                layout.extractionSourceFile()));
        expectFail(() -> SourceValidation.verifyForExtraction(layout, probe),
                "EXTRACTION_SOURCE_UNVALIDATED");
        Files.writeString(layout.extractionSourceFile(), "corrupt\n");
        check(!SourceValidation.hasPersisted(
                layout.extractionSourceFile()));
        expectFail(() -> SourceValidation.verifyForExtraction(layout, probe),
                "EXTRACTION_SOURCE_UNVALIDATED");
        SourceValidation.persist(layout.extractionSourceFile(), verified);
        check(SourceValidation.hasPersisted(
                layout.extractionSourceFile()));

        Path changed = layout.gameImportDir().resolve("Data")
                .resolve("world.MPQ");
        writeSourceMpq(changed, 7);
        expectFail(() -> SourceValidation.verifyForExtraction(layout, probe),
                "EXTRACTION_SOURCE_CHANGED");
        check(SourceValidation.OK.equals(SourceValidation
                .verifyPrivateSource(layout.gameImportDir(), probe,
                        "enUS").code));
        SourceValidation.clearPersisted(layout.extractionSourceFile());
        check(!SourceValidation.hasPersisted(
                layout.extractionSourceFile()));
        expectFail(() -> SourceValidation.verifyForExtraction(layout, probe),
                "EXTRACTION_SOURCE_UNVALIDATED");
        assertions++;
    }

    private static void testAccountAdmin() throws Exception {
        check("PLAYER_ONE".equals(
                AccountAdmin.normalizeUsername("Player_One")));
        check("A".equals(AccountAdmin.normalizeUsername("a")));
        check("ABCDEFGHIJKLMNOP".equals(
                AccountAdmin.normalizeUsername("abcdefghijklmnop")));
        expectFail(() -> AccountAdmin.normalizeUsername(null),
                "INVALID_ACCOUNT_USERNAME");
        expectFail(() -> AccountAdmin.normalizeUsername(""),
                "INVALID_ACCOUNT_USERNAME");
        expectFail(() -> AccountAdmin.normalizeUsername("bad-name"),
                "INVALID_ACCOUNT_USERNAME");
        expectFail(() -> AccountAdmin.normalizeUsername(
                "abcdefghijklmnopq"),
                "INVALID_ACCOUNT_USERNAME");
        AccountAdmin.validatePassword("a");
        AccountAdmin.validatePassword(" a!?");
        AccountAdmin.validatePassword("ABCDEFGHIJKLMNOP");
        expectFail(() -> AccountAdmin.validatePassword(null),
                "INVALID_ACCOUNT_PASSWORD");
        expectFail(() -> AccountAdmin.validatePassword(""),
                "INVALID_ACCOUNT_PASSWORD");
        expectFail(() -> AccountAdmin.validatePassword(
                new String(new char[17]).replace('\0', 'A')),
                "INVALID_ACCOUNT_PASSWORD");
        expectFail(() -> AccountAdmin.validatePassword("line1\nline2"),
                "INVALID_ACCOUNT_PASSWORD");
        expectFail(() -> AccountAdmin.validatePassword("tab\there"),
                "INVALID_ACCOUNT_PASSWORD");
        expectFail(() -> AccountAdmin.validatePassword("caf\u00e9"),
                "INVALID_ACCOUNT_PASSWORD");
        byte[] wire = AccountAdmin.passwordStdin(" a! ");
        check(new String(wire, StandardCharsets.US_ASCII).equals(
                " a! \n"));
        AccountAdmin.wipe(wire);
        check(wire[0] == 0 && wire[wire.length - 1] == 0);
        String madePlayer = "COMPANION_DB_ACCOUNT_OK username=PLAYER_ONE id=12\n";
        String madeGm = "COMPANION_DB_ACCOUNT_OK username=PLAYER_ONE id=12 " +
                "role=gm\n";
        check(AccountAdmin.createdSummary(madePlayer, false).equals(
                "Account PLAYER_ONE created (id 12). Role: player, without " +
                "GM rights."));
        check(AccountAdmin.createdSummary(madeGm, true).equals(
                "Account PLAYER_ONE created (id 12). Role: GM, with full " +
                "administrator rights in the game."));
        // A role other than the chosen one is never told as a success.
        expectFail(() -> AccountAdmin.createdSummary(madePlayer, true),
                "ACCOUNT_OUTPUT_INVALID");
        expectFail(() -> AccountAdmin.createdSummary(madeGm, false),
                "ACCOUNT_OUTPUT_INVALID");
        expectFail(() -> AccountAdmin.createdSummary(
                madeGm.replace("role=gm", "role=player"), true),
                "ACCOUNT_OUTPUT_INVALID");
        expectFail(() -> AccountAdmin.createdSummary(
                "COMPANION_DB_ACCOUNT_OK username=player id=1\n", false),
                "ACCOUNT_OUTPUT_INVALID");
        expectFail(() -> AccountAdmin.createdSummary(
                "COMPANION_DB_ACCOUNT_OK username=PLAYER_ONE id=0\n", false),
                "ACCOUNT_OUTPUT_INVALID");
        expectFail(() -> AccountAdmin.createdSummary(
                "COMPANION_DB_ACCOUNT_OK username=PLAYER_ONE extra=1\n", false),
                "ACCOUNT_OUTPUT_INVALID");
        expectFail(() -> AccountAdmin.createdSummary(null, false),
                "ACCOUNT_OUTPUT_INVALID");
        check(AccountAdmin.parseAccountCount(
                "COMPANION_DB_ACCOUNT_COUNT count=0\n") == 0);
        check(AccountAdmin.parseAccountCount(
                "COMPANION_DB_ACCOUNT_COUNT count=123\n") == 123);
        expectFail(() -> AccountAdmin.parseAccountCount(
                "COMPANION_DB_ACCOUNT_COUNT count=-1\n"),
                "ACCOUNT_COUNT_OUTPUT_INVALID");
        expectFail(() -> AccountAdmin.parseAccountCount(
                "COMPANION_DB_ACCOUNT_COUNT count=1 extra\n"),
                "ACCOUNT_COUNT_OUTPUT_INVALID");
        expectFail(() -> AccountAdmin.parseAccountCount(
                "COMPANION_DB_ACCOUNT_OK count=1\n"),
                "ACCOUNT_COUNT_OUTPUT_INVALID");
        expectFail(() -> AccountAdmin.parseAccountCount(null),
                "ACCOUNT_COUNT_OUTPUT_INVALID");
        assertions++;
    }

    private static void testAccountGuide(Path tmp) throws Exception {
        check(AccountGuide.ACTION_NONE.equals(
                AccountGuide.action(true, true, 0)));
        check(AccountGuide.ACTION_NONE.equals(
                AccountGuide.action(false, false, 0)));
        check(AccountGuide.ACTION_CREATE_FIRST.equals(
                AccountGuide.action(false, true, 0)));
        check(AccountGuide.ACTION_NONE.equals(
                AccountGuide.action(false, true, 1)));
        check(AccountGuide.ACTION_NONE.equals(
                AccountGuide.action(false, true, 500)));
        check(AccountGuide.ACTION_CHECK_AGAIN.equals(
                AccountGuide.action(false, true, null)));
        check(AccountGuide.ACTION_CHECK_AGAIN.equals(
                AccountGuide.action(false, true, -1)));
        CompanionLayout layout = new CompanionLayout(
                tmp.resolve("account-guide"));
        layout.ensureLayout();
        check(!AccountGuide.loadSkipped(layout));
        AccountGuide.saveSkipped(layout, true);
        check(AccountGuide.loadSkipped(layout));
        AccountGuide.saveSkipped(layout, false);
        check(!AccountGuide.loadSkipped(layout));
        Path path = AccountGuide.path(layout);
        Files.write(path, "format=loa-account-guide/v1\nskipped=maybe\n"
                .getBytes(StandardCharsets.UTF_8));
        expectFail(() -> AccountGuide.loadSkipped(layout),
                "ACCOUNT_GUIDE_INVALID");
        Files.write(path, new byte[300]);
        expectFail(() -> AccountGuide.loadSkipped(layout),
                "ACCOUNT_GUIDE_UNSAFE");
        Files.delete(path);
        Files.createSymbolicLink(path, tmp.resolve("guide-target"));
        expectFail(() -> AccountGuide.loadSkipped(layout),
                "SYMLINK_REJECTED");
        assertions++;
    }

    private static void testServerLifecycle(Path tmp) throws Exception {
        Path files = tmp.resolve("lifecycle-files");
        CompanionLayout layout = new CompanionLayout(files);
        layout.ensureLayout();
        check(!ServerLifecycle.manualStopRequested(layout));
        ServerLifecycle.markManualStop(layout);
        check(ServerLifecycle.manualStopRequested(layout));
        ServerLifecycle.clearManualStop(layout);
        check(!ServerLifecycle.manualStopRequested(layout));
        check(ServerLifecycle.isConfirmedLost("identity_lost", true,
                "dead", false));
        check(ServerLifecycle.isConfirmedLost("identity_lost", true,
                "mismatch", false));
        check(ServerLifecycle.isConfirmedLost("identity_lost", true,
                "zombie", false));
        check(!ServerLifecycle.isConfirmedLost("identity_lost", false,
                "dead", false));
        check(!ServerLifecycle.isConfirmedLost("identity_lost", true,
                "unreadable", false));
        check(!ServerLifecycle.isConfirmedLost("identity_lost", true,
                "dead", true));
        check(!ServerLifecycle.isConfirmedLost("service", true,
                "dead", false));
        check(ServerLifecycle.isRecoverablePersistedState("running"));
        check(ServerLifecycle.isRecoverablePersistedState("degraded"));
        check(!ServerLifecycle.isRecoverablePersistedState("starting"));
        check(!ServerLifecycle.isRecoverablePersistedState("stopping"));
        check(ServerLifecycle.recoveryDelayMillis(1) == 5000L);
        check(ServerLifecycle.recoveryDelayMillis(2) == 10000L);
        check(ServerLifecycle.recoveryDelayMillis(3) == 20000L);
        check(ServerLifecycle.recoveryDelayMillis(4) == 40000L);
        check(ServerLifecycle.recoveryDelayMillis(5) == 60000L);
        check(ServerLifecycle.recoveryDelayMillis(99) == 60000L);
        check(ServerLifecycle.recoveryDelayMillis(0) == 5000L);
        check(ServerLifecycle.isDeterministicFailure("RECOVERY_DB_IN_USE"));
        check(ServerLifecycle.isDeterministicFailure("SOCKET_STATE_AMBIGUOUS"));
        check(ServerLifecycle.isDeterministicFailure("RUNTIME_NOT_STOPPED"));
        check(ServerLifecycle.isDeterministicFailure("RECOVERY_MANUAL_STOP"));
        check(!ServerLifecycle.isDeterministicFailure("RECOVERY_BUSY"));
        check(!ServerLifecycle.isDeterministicFailure("RECOVERY_LOCK_UNAVAILABLE"));
        check(!ServerLifecycle.isDeterministicFailure("RECOVERY_TIMEOUT"));
        check(!ServerLifecycle.isDeterministicFailure(""));
        check(ServerLifecycle.isDeterministicFailure("RECOVERY_STATE_LOST"));
        check(!ServerLifecycle.automaticRetryPossible("stopped"));
        check(ServerLifecycle.automaticRetryPossible("degraded"));
        check(ServerLifecycle.automaticRetryPossible("running"));
        check(ServerLifecycle.automaticRetryPossible("unknown"));
        expectFail(() -> ServerLifecycle.markManualStop(null),
                "LAYOUT_NULL");
        expectFail(() -> ServerLifecycle.manualStopRequested(null),
                "LAYOUT_NULL");
        assertions++;
    }

    private static void writeValidDbArtifacts(CompanionLayout layout,
                                              boolean marker)
            throws Exception {
        Files.writeString(layout.dbDataDir().resolve("mariadb_upgrade_info"),
                "11.8.10-MariaDB\n");
        Files.createDirectories(layout.dbDataDir().resolve("mysql"));
        Files.writeString(layout.dbDataDir().resolve("mysql/db.opt"), "x\n");
        Files.writeString(layout.configDir().resolve("mariadb.cnf"), "x\n");
        Files.writeString(layout.configDir().resolve("authserver.conf"), "x\n");
        Files.writeString(layout.configDir().resolve("worldserver.conf"), "x\n");
        Files.writeString(layout.configDir().resolve("db-credentials"), "x\n");
        if (marker) {
            Files.writeString(layout.dbDataDir().resolve(".loa-init-complete"),
                    "format=loa-db-init/v1\nengine_version=11.8.10-MariaDB\n");
        }
    }

    private static void writeValidGameArtifacts(CompanionLayout layout)
            throws Exception {
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            Path dir = layout.gameDataDir().resolve(root);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("fixture.bin"), "x\n");
        }
        String manifest =
                "{\"build\":18414,\"schema\":\"loa-game-data-manifest/v1\"}";
        Files.writeString(layout.gameManifest(), manifest + "\n");
        Files.writeString(layout.gameDataDir().resolve(
                ".loa-game-data-staged.json"),
                "{\"build\":18414,\"manifest_sha256\":\"" +
                        GameDataManifest.sha256Hex(manifest.getBytes(
                                StandardCharsets.UTF_8)) +
                        "\",\"schema\":\"loa-game-data-staged/v1\"}\n");
    }

    private static void testActionNote() {
        ActionNote busy = ActionNote.busy("Creating backup");
        check(busy.tone == ActionNote.Tone.BUSY &&
                "Creating backup\u2026".equals(busy.text));
        ActionNote waiting = ActionNote.waiting("Creating backup");
        check(waiting.tone == ActionNote.Tone.BUSY &&
                waiting.text.endsWith("Next: Creating backup"));
        check(ActionNote.done(null).text.isEmpty());
        check("a\nb".equals(ActionNote.done(" a\nb\n").text));

        // The cause in plain words, the code and the time, in that order.
        ActionNote failed = ActionNote.failed("RUNTIME_NOT_STOPPED", "23:14",
                1000L);
        check(failed.tone == ActionNote.Tone.FAILED);
        check(failed.text.startsWith("Did not work (23:14).\n"));
        String hint = FailureHints.hint("RUNTIME_NOT_STOPPED");
        check(!hint.isEmpty() && failed.text.indexOf(hint) > 0 &&
                failed.text.indexOf(hint) < failed.text.indexOf(
                        "Code: RUNTIME_NOT_STOPPED"), failed.text);
        check(ActionNote.failed("disk is full", "23:14", 1000L).text.endsWith(
                "\ndisk is full"));

        StringBuilder lines = new StringBuilder("1");
        for (int i = 2; i <= 9; i++) {
            lines.append('\n').append(i);
        }
        check("1\n2\n3\n4\n5\n6\n7\n8\u2026".equals(
                ActionNote.done(lines.toString()).text));
        check("Backup now\n1\n2\n3\u2026".equals(
                ActionNote.done(lines.toString()).brief("Backup now")));
        check("ok".equals(ActionNote.done("ok").brief("")));
        String wide = "x".repeat(1000);
        check(ActionNote.done(wide).text.length() == 601);
        check(ActionNote.done(wide).brief("").length() == 201);
    }

    private static void testImportFeedback(Path tmp) throws Exception {
        ImportProgress start = ImportProgress.initial("0123456789abcdef", 1L,
                ImportProgress.ROUTE_DATA, "", 1000L);
        for (ImportProgress first : new ImportProgress[]{null, start}) {
            ImportFeedback view = ImportFeedback.running(first, null, false,
                    0L, false);
            check("Importing game data".equals(view.heading));
            check("Step 1 of 6: Checking the folder".equals(view.step));
            check(view.percent == ImportFeedback.BAR_BUSY);
            check(view.action == ImportFeedback.Action.CANCEL);
            check(view.next.startsWith("Keep the app open") &&
                    ImportFeedback.running(first, null, false, 0L, true)
                            .next.startsWith("You can leave the app"));
        }
        ImportProgress copying = start.advance(ImportProgress.STAGE_PREFLIGHT,
                1, 1, "ok", 1001L).advance(ImportProgress.STAGE_COPY, 0, -1,
                "copy", 1002L);
        check(ImportFeedback.running(copying, null, false, 0L, false).step
                .contains("Listing the files"));

        long mb = 1024L * 1024L;
        ImportFeedback half = ImportFeedback.running(copying,
                new ImportFeedback.Copy(1000L, 500L, 500L * mb, 3000L,
                        1000L * mb, 100000L), false, 65000L, false);
        check(half.percent == 50 && half.detail.startsWith(
                "1,500 of 3,000 files\n500.0 MB of 1000.0 MB"), half.detail);
        check(half.detail.contains("500 were already here"));
        // 500 MB in 100 s, 500 MB left: 100 s, shown as whole minutes.
        check("Running for 1m 05s\nAbout 2 min left in this step".equals(
                half.time), half.time);
        check("Step 2 of 6: Copying game data, 50%".equals(half.shortLine()));

        ImportFeedback early = ImportFeedback.running(copying,
                new ImportFeedback.Copy(1000L, 0L, 300L * mb, 3000L,
                        1000L * mb, 5000L), false, 5000L, false);
        ImportFeedback tooLittle = ImportFeedback.running(copying,
                new ImportFeedback.Copy(9L, 0L, 10L * mb, 3000L, 1000L * mb,
                        60000L), false, 60000L, false);
        ImportFeedback unknownSize = ImportFeedback.running(copying,
                new ImportFeedback.Copy(750L, 0L, 300L * mb, 3000L, -1L,
                        60000L), false, 60000L, false);
        for (ImportFeedback view : new ImportFeedback[]{early, tooLittle,
                unknownSize}) {
            check(!view.time.contains("left"), view.time);
        }
        check(unknownSize.percent == 25 &&
                "750 of 3,000 files".equals(unknownSize.detail));

        ImportFeedback copied = ImportFeedback.running(copying,
                new ImportFeedback.Copy(3000L, 0L, 1000L * mb, 3000L,
                        1000L * mb, 60000L), false, 60000L, false);
        check(copied.percent == ImportFeedback.BAR_BUSY &&
                copied.step.contains("folder did not change"));
        ImportFeedback stopping = ImportFeedback.running(copying, null, true,
                1000L, false);
        check("Stopping the import".equals(stopping.heading) &&
                stopping.action == ImportFeedback.Action.NONE);

        ImportProgress checking = copying.advance(ImportProgress.STAGE_COPY,
                1, 1, "ok", 1003L).advance(ImportProgress.STAGE_MANIFEST, 0,
                -1, "check", 1004L);
        ImportFeedback counted = ImportFeedback.running(checking,
                new ImportFeedback.Copy(1500L, 0L, 500L * mb, 3000L,
                        1000L * mb, 100000L), false, 1000L, false);
        check("Step 3 of 6: Checking the copied files, 50%".equals(
                counted.shortLine()) && counted.detail.startsWith(
                "1,500 of 3,000 files"), counted.shortLine());
        check(counted.action == ImportFeedback.Action.CANCEL);
        ImportFeedback uncounted = ImportFeedback.running(checking,
                new ImportFeedback.Copy(1500L, 0L, 500L * mb, -1L, -1L,
                        100000L), false, 1000L, false);
        check("1,500 files checked".equals(uncounted.detail) &&
                uncounted.percent == ImportFeedback.BAR_BUSY &&
                !uncounted.time.contains("left"));

        ImportProgress manifest = copying.advance(ImportProgress.STAGE_COPY,
                1, 1, "ok", 1003L).advance(ImportProgress.STAGE_MANIFEST, 1,
                1, "ok", 1004L);
        ImportProgress staging = manifest.advance(ImportProgress.STAGE_STAGE,
                0, -1, "stage", 1005L);
        // Publishing cannot be cancelled, so it must not claim to be.
        for (boolean cancel : new boolean[]{false, true}) {
            for (ImportFeedback.Copy copy : new ImportFeedback.Copy[]{null,
                    ImportFeedback.Copy.switching()}) {
                ImportFeedback view = ImportFeedback.running(staging, copy,
                        cancel, 1000L, false);
                check("Importing game data".equals(view.heading) &&
                        view.action == ImportFeedback.Action.NONE &&
                        view.percent == ImportFeedback.BAR_BUSY);
            }
        }
        // The parts share one bar that only moves forward.
        int before = -1;
        for (String part : new String[]{"source files=0/4 bytes=0/400 0 1",
                "source files=2/4 bytes=200/400 12 1",
                "source files=4/4 bytes=400/400 25 1",
                "existing files=1/4 bytes=100/400 25 1",
                "copy files=1/2 bytes=100/200 37 2",
                "staged files=2/4 bytes=200/400 62 3",
                "verify files=2/4 bytes=200/400 87 4",
                "verify files=4/4 bytes=400/400 99 4"}) {
            String[] want = part.split(" ");
            ImportFeedback view = ImportFeedback.running(staging,
                    ImportFeedback.Copy.saving(StagingProgress.parse(
                            "COMPANION_DATA_PROGRESS pass=" + want[0] + " " +
                                    want[1] + " " + want[2]), 100000L), false,
                    200000L, false);
            check(view.percent == Integer.parseInt(want[3]) &&
                    view.percent >= before, part + " " + view.percent);
            before = view.percent;
            check(view.detail.startsWith("Part " + want[4] + " of 4: ") &&
                    view.action == ImportFeedback.Action.CANCEL, view.detail);
            check(!view.time.contains("this step"), view.time);
        }
        ImportFeedback saving = ImportFeedback.running(staging,
                ImportFeedback.Copy.saving(StagingProgress.parse(
                        "COMPANION_DATA_PROGRESS pass=copy files=1/2 " +
                                "bytes=100/200"), 100000L), false, 200000L,
                false);
        check(saving.time.endsWith("About 2 min left in this part") &&
                saving.detail.startsWith("Part 2 of 4: saving the files\n" +
                        "1 of 2 files"), saving.time);
        ImportFeedback leaving = ImportFeedback.running(staging,
                new ImportFeedback.Copy(5L, 0L, 1L, -1L, -1L, 1L), true, 1L,
                false);
        check("Stopping the import".equals(leaving.heading) &&
                "5 files checked".equals(leaving.detail));

        ImportFeedback stopped = ImportFeedback.stopped(copying.fail(
                "FAILED", "x", 1006L), false, "why", true);
        check("Stopped at step 2 of 6: Copying game data".equals(
                stopped.step) && "why".equals(stopped.detail));
        check(stopped.action == ImportFeedback.Action.RESUME &&
                stopped.percent == ImportFeedback.BAR_NONE);
        check(ImportFeedback.stopped(null, false, "why", false).action ==
                ImportFeedback.Action.CHOOSE_FOLDER);
        check(ImportFeedback.stopped(copying.fail("GRANT_REVOKED", "x",
                1006L), false, "why", true).action ==
                ImportFeedback.Action.CHOOSE_FOLDER);
        check("Import cancelled".equals(ImportFeedback.stopped(copying, true,
                "why", true).heading));

        ImportFeedback.Copy result = new ImportFeedback.Copy(2500L, 500L,
                1000L * mb, 3000L, 1000L * mb, 60000L);
        ImportFeedback done = ImportFeedback.completed(staging, result,
                ImportFeedback.Action.WORLD_PACKAGE);
        check(done.action == ImportFeedback.Action.WORLD_PACKAGE &&
                "3,000 files, 1000.0 MB\n500 were already here".equals(
                        done.detail), done.detail);
        check(ImportFeedback.completed(staging, null,
                ImportFeedback.Action.NONE).action ==
                ImportFeedback.Action.NONE);
        check(ImportFeedback.completed(ImportProgress.initial(
                "0123456789abcdef", 1L, ImportProgress.ROUTE_ORIGINAL, "enUS",
                1L), null, ImportFeedback.Action.WORLD_PACKAGE).action ==
                ImportFeedback.Action.EXTRACT);

        CompanionLayout layout = new CompanionLayout(
                tmp.resolve("import-feedback"));
        layout.ensureLayout();
        SetupState.Snapshot fresh = SetupState.evaluate(layout);
        check(ImportFeedback.reopened(null, fresh, true) == null);
        ImportFeedback again = ImportFeedback.reopened(copying, fresh, true);
        check("Import was interrupted".equals(again.heading) &&
                again.action == ImportFeedback.Action.RESUME);
        check(ImportFeedback.reopened(copying.fail("FAILED",
                "RUNTIME_NOT_STOPPED", 1006L), fresh, false).detail.contains(
                "Code: RUNTIME_NOT_STOPPED"));
        ImportFeedback pending = ImportFeedback.databasePending("note", true);
        check(pending.settled(fresh) == pending);
        writeValidDbArtifacts(layout, true);
        writeValidGameArtifacts(layout);
        SetupState.Snapshot ready = SetupState.evaluate(layout);
        check(ImportFeedback.reopened(copying, ready, true) == null);
        check(pending.settled(ready) == null);
        ImportFeedback settled = done.settled(ready);
        check(settled.action == ImportFeedback.Action.NONE &&
                settled.next.contains("start the server"));

        final long[] listed = new long[]{-5L, -5L};
        TestSource source = new TestSource();
        for (String root : GameDataManifest.REQUIRED_ROOTS) {
            source.addDir("tree-root", "fb-" + root, root);
            source.addFile("fb-" + root, "fb-file-" + root, root + ".bin",
                    new byte[]{1, 2, 3});
        }
        Path target = tmp.resolve("import-feedback-copy");
        Files.createDirectories(target);
        for (int run = 0; run < 2; run++) {
            final long[] last = new long[3];
            SafImport.Listener listener = new SafImport.Listener() {
                @Override
                public boolean isCancelled() {
                    return false;
                }

                @Override
                public void heartbeat() {
                }

                @Override
                public void listed(long files, long bytes) {
                    check(last[0] + last[1] == 0L);
                    listed[0] = files;
                    listed[1] = bytes;
                }

                @Override
                public void progress(SafImport.Progress progress) {
                    last[0] = progress.files;
                    last[1] = progress.skipped;
                    last[2] = progress.bytes;
                }
            };
            SafImport.copyRoots(source, "tree-root",
                    GameDataManifest.REQUIRED_ROOTS, target,
                    SafImport.Limits.DEFAULT, listener);
            long roots = GameDataManifest.REQUIRED_ROOTS.length;
            check(listed[0] == roots && listed[1] == roots * 3L);
            check(last[run] == roots && last[1 - run] == 0L);
            check(last[2] == listed[1]);
        }
        Path full = tmp.resolve("import-low-space");
        Files.createDirectories(full);
        expectFail(() -> SafImport.copyRoots(source, "tree-root",
                GameDataManifest.REQUIRED_ROOTS, full,
                SafImport.Limits.DEFAULT, new SafImport.Listener() {
                    @Override
                    public boolean isCancelled() {
                        return false;
                    }

                    @Override
                    public void heartbeat() {
                    }

                    @Override
                    public void listed(long files, long bytes)
                            throws IOException {
                        ExtractionStorage.requireImport(1L, bytes, 0L);
                    }

                    @Override
                    public void progress(SafImport.Progress progress) {
                        throw new IllegalStateException("copied");
                    }
                }), "IMPORT_LOW_SPACE");
        try (java.util.stream.Stream<Path> inside = Files.list(full)) {
            check(inside.count() == 0L);
        }
    }

    private static ImportFeedback.Copy worldPart(String counts, long earlier,
                                                 long millis) {
        return ImportFeedback.Copy.database(StagingProgress.parse(
                "COMPANION_DB_PROGRESS pass=world " + counts), earlier,
                millis);
    }

    private static void testDatabaseImportView(Path tmp) throws Exception {
        long mb = 1024L * 1024L;
        for (ImportFeedback.Copy copy : new ImportFeedback.Copy[]{null,
                ImportFeedback.Copy.unpacking(5L * mb, -1L, 90000L)}) {
            ImportFeedback view = ImportFeedback.database(copy, false, 2000L,
                    false);
            check("Importing the server database".equals(view.heading) &&
                    "Step 1 of 2: Unpacking the package".equals(view.step));
            check(view.percent == ImportFeedback.BAR_BUSY &&
                    view.action == ImportFeedback.Action.CANCEL &&
                    view.next.startsWith("Keep the app open"));
            check((copy == null ? "" : "5.0 MB").equals(view.detail) &&
                    "Running for 2s".equals(view.time), view.time);
        }
        ImportFeedback unpack = ImportFeedback.database(
                ImportFeedback.Copy.unpacking(50L * mb, 200L * mb, 30000L),
                false, 30000L, true);
        check(unpack.percent == 25 && "50.0 MB of 200.0 MB".equals(
                unpack.detail) && unpack.time.endsWith(
                "About 2 min left in this step"), unpack.time);
        check(unpack.next.startsWith("You can leave the app"));
        ImportFeedback stopping = ImportFeedback.database(
                ImportFeedback.Copy.unpacking(50L * mb, 200L * mb, 30000L),
                true, 30000L, true);
        check("Stopping the import".equals(stopping.heading) &&
                stopping.action == ImportFeedback.Action.NONE &&
                !stopping.time.contains("left"));

        // The helper is never stopped, so the card must not offer or claim it.
        String[][] parts = {{null, "Starting the database", "-1", ""},
                {"files=0/3 bytes=0/400", "Filling the database", "0", ""},
                {"files=1/3 bytes=100/400", "Filling the database", "25",
                        "About 3 min left in this step"},
                {"files=2/3 bytes=400/400", "Filling the database", "99", ""},
                {"files=3/3 bytes=400/400", "Checking the result", "-1", ""}};
        for (String[] want : parts) {
            for (boolean cancel : new boolean[]{false, true}) {
                ImportFeedback view = ImportFeedback.database(want[0] == null ?
                        ImportFeedback.Copy.startingDatabase() :
                        worldPart(want[0], 0L, 60000L), cancel, 1000L, true);
                check(("Step 2 of 2: " + want[1]).equals(view.step) &&
                        view.percent == Integer.parseInt(want[2]), view.step);
                check("Importing the server database".equals(view.heading) &&
                        view.action == ImportFeedback.Action.NONE);
                check(want[3].isEmpty() ? !view.time.contains("left") :
                        view.time.endsWith(want[3]), view.time);
            }
        }
        // What an earlier attempt did says nothing about today's speed.
        check(ImportFeedback.database(worldPart("files=3/4 bytes=300/400",
                200L, 60000L), false, 1L, true).time.endsWith(
                "About 1 min left in this step"));
        check(!ImportFeedback.database(worldPart("files=3/4 bytes=300/400",
                299L, 60000L), false, 1L, true).time.contains("left"));

        check(ImportFeedback.databaseImported(true).next.contains(
                "start the server") && !ImportFeedback
                .databaseImported(false).next.contains("start the server"));
        CompanionLayout layout = new CompanionLayout(
                tmp.resolve("database-view"));
        layout.ensureLayout();
        writeValidDbArtifacts(layout, true);
        writeValidGameArtifacts(layout);
        SetupState.Snapshot ready = SetupState.evaluate(layout);
        check(!SetupState.needsWorldPackage(ready));
        Files.createDirectories(layout.dbDataDir().resolve("world"));
        SetupState.Snapshot empty = SetupState.evaluate(layout);
        ImportFeedback needed = ImportFeedback.databaseStopped(false,
                "DB_PACKAGE_EMPTY", "why", empty, null);
        check("why".equals(needed.detail) && needed.tone ==
                ImportFeedback.Tone.ATTENTION && needed.action ==
                ImportFeedback.Action.WORLD_PACKAGE);
        check(ImportFeedback.databaseStopped(false, "code", "why", ready, null)
                .action == ImportFeedback.Action.NONE);

        ImportSession session = new ImportSession();
        check(session.beginDatabase(1000L) && !session.begin(1000L) &&
                session.databaseRunning());
        session.copy(ImportFeedback.Copy.unpacking(1L, 4L, 1L));
        check(session.view(3000L).percent == 25 &&
                session.view(3000L).step.contains("Unpacking"));
        check(session.databaseFailure() == null);
        session.end(needed);
        check(!session.databaseRunning() &&
                session.databaseFailure() == needed);
        session.clearGameDataOutcome();
        check(session.view(1L) == needed);
        // A failure that needs no new package must stay visible.
        check(session.settle(ready) && session.view(1L) == null);
        ImportFeedback other = ImportFeedback.databaseStopped(false, "code",
                "why", ready, null);
        check(session.beginDatabase(2000L));
        session.end(other);
        session.settle(ready);
        check(session.view(1L) == other);
        session.refuse("busy");
        check(session.databaseFailure() == null);
        check(session.begin(3000L) && !session.databaseRunning());
        session.end(needed);
        check(session.databaseFailure() == null);
        session.clearGameDataOutcome();
        check(session.view(1L) == null);
    }

    private static void testImportSession(Path tmp) throws Exception {
        final ImportSession session = new ImportSession();
        final int[] ended = new int[2];
        ImportSession.Listener oldScreen = () -> ended[0]++;
        ImportSession.Listener newScreen = () -> {
            check(!session.running());
            ended[1]++;
        };
        session.listen(oldScreen);
        session.screenVisible(true);
        check(session.view(5L) == null && session.outcomeSeen());
        session.cancel();
        session.keep(true);
        check(!session.cancelled() && !session.kept());

        check(session.begin(1000L) && !session.begin(2000L));
        check(session.running() && session.id() == 1000L);
        check(session.view(3000L).time.startsWith("Running for 2s") &&
                session.view(3000L).next.startsWith("Keep the app open"));
        session.keep(true);
        check(session.view(3000L).next.startsWith("You can leave the app"));
        session.refuse("busy");
        check("Importing game data".equals(session.view(3000L).heading));

        ImportProgress copying = ImportProgress.initial("0123456789abcdef",
                1L, ImportProgress.ROUTE_DATA, "", 1000L).advance(
                ImportProgress.STAGE_PREFLIGHT, 1, 1, "ok", 1001L).advance(
                ImportProgress.STAGE_COPY, 0, -1, "copy", 1002L);
        session.copy(new ImportFeedback.Copy(1L, 0L, 1L, 4L, 4L, 1L));
        session.check(new ImportFeedback.Copy(3L, 0L, 3L, 4L, 4L, 1L));
        session.record(copying);
        check(session.view(3000L).percent == 25);
        session.record(copying.advance(ImportProgress.STAGE_COPY, 1, 1, "ok",
                1003L).advance(ImportProgress.STAGE_MANIFEST, 0, -1, "check",
                1004L));
        check(session.view(3000L).percent == 75);

        // A new screen takes over before the old one is told to close.
        session.listen(newScreen);
        session.screenVisible(true);
        session.unlisten(oldScreen);
        check(session.screenVisible());
        session.cancel();
        check(session.cancelled() && "Stopping the import".equals(
                session.view(3000L).heading));
        ImportFeedback result = ImportFeedback.stopped(session.record(),
                true, "why", true);
        session.end(result);
        session.end(null);
        check(ended[0] == 0 && ended[1] == 1);
        check(session.view(9000L) == result && !session.outcomeSeen() &&
                !session.kept());
        session.outcomeShown();
        check(session.outcomeSeen());

        CompanionLayout layout = new CompanionLayout(
                tmp.resolve("import-session"));
        layout.ensureLayout();
        SetupState.Snapshot fresh = SetupState.evaluate(layout);
        check(session.settle(fresh) && session.view(9000L) != null);
        ImportFeedback found = ImportFeedback.reopened(copying, fresh, true);
        session.clearGameDataOutcome();
        session.reopen(copying, found);
        check(session.view(9000L) == null && session.settle(fresh));

        // The next import starts clean.
        check(session.begin(10000L) && !session.cancelled() &&
                session.record() == null && session.copy() == null);
        session.unlisten(newScreen);
        check(!session.screenVisible());
        session.end(null);
        check(ended[1] == 1 && session.outcomeSeen());

        ImportSession opened = new ImportSession();
        check(!opened.settle(fresh));
        opened.reopen(copying, found);
        check(opened.view(1L) == found && opened.record() == copying &&
                opened.outcomeSeen());
    }

    private static void testWorldContent(Path tmp) throws Exception {
        CompanionLayout layout = new CompanionLayout(
                tmp.resolve("setup-world"));
        layout.ensureLayout();
        check(WorldContent.startBlocker(null).isEmpty());
        check(WorldContent.startBlocker(layout).isEmpty());
        writeValidDbArtifacts(layout, true);
        check(WorldContent.startBlocker(layout).isEmpty());

        Path world = layout.dbDataDir().resolve("world");
        Files.createDirectories(world);
        check(WorldContent.MISSING.equals(WorldContent.startBlocker(layout)));
        Files.writeString(world.resolve("db.opt"), "default\n");
        check(WorldContent.MISSING.equals(WorldContent.startBlocker(layout)));
        SetupState.Snapshot dbOnly = SetupState.evaluate(layout);
        check(!SetupState.needsWorldPackage(dbOnly));
        check(!dbOnly.setupComplete);

        writeValidGameArtifacts(layout);
        SetupState.markOnboardingComplete(layout, SetupState.ROUTE_IMPORT);
        SetupState.Snapshot missing = SetupState.evaluate(layout);
        check(SetupState.PHASE_INCOMPLETE.equals(missing.phase));
        check(missing.dbValid && missing.gameDataValid);
        check(!missing.setupComplete && !missing.repairRequired);
        check(WorldContent.MISSING.equals(missing.worldBlocker));
        check(SetupState.needsWorldPackage(missing));
        check(SetupState.showHomeSetupCard(missing));
        check(SetupState.showSettingsSetupRow(missing));
        check(!SetupState.showInitDatabaseAction(missing));

        Path journal = layout.dbDataDir().resolve(".loa-world-import/state");
        Files.createDirectories(journal.getParent());
        Files.writeString(world.resolve("creature.frm"), "x");
        Files.writeString(journal,
                "format=loa-world-import/v1\nstate=in_progress\n");
        SetupState.Snapshot partial = SetupState.evaluate(layout);
        check(WorldContent.INCOMPLETE.equals(partial.worldBlocker));
        check(SetupState.needsWorldPackage(partial));

        Files.writeString(journal,
                "format=loa-world-import/v1\nstate=complete\n");
        SetupState.Snapshot ready = SetupState.evaluate(layout);
        check(ready.worldBlocker.isEmpty() && ready.setupComplete);
        check(SetupState.PHASE_READY.equals(ready.phase));
        check(!SetupState.needsWorldPackage(ready));
        check(!SetupState.showHomeSetupCard(ready));
        check(!SetupState.needsWorldPackage(null));

        String[][] hints = {{WorldContent.MISSING, "Finish it on Home"},
                {WorldContent.INCOMPLETE, "Continue it on Home"}};
        for (String[] hint : hints) {
            check(FailureHints.failureReport(FailureRecord.fromMessage(
                    "Start failed: " + hint[0], 1000L)).contains(hint[1]));
        }
    }

    private static void testUnfinishedDatabase(Path tmp) throws Exception {
        CompanionLayout layout = new CompanionLayout(
                tmp.resolve("unfinished-world"));
        layout.ensureLayout();
        writeValidDbArtifacts(layout, true);
        writeValidGameArtifacts(layout);
        Path world = layout.dbDataDir().resolve("world");
        Path state = layout.dbDataDir().resolve(".loa-world-import");
        Files.createDirectories(world);
        Files.createDirectories(state);
        Path sql = WorldContent.unpackedSql(layout);
        check(WorldContent.unfinishedImport(null) == null);
        SetupState.Snapshot missing = SetupState.evaluate(layout);
        check(missing.worldUnfinished == null &&
                ImportFeedback.databaseStep(missing, null) ==
                        ImportFeedback.Action.WORLD_PACKAGE);
        check(ImportFeedback.databaseStep(null, null) ==
                ImportFeedback.Action.NONE);

        // Nothing has been imported from it, so it only takes space.
        Files.writeString(sql, "1234567");
        WorldContent.removeUnneededSql(layout);
        check(!Files.exists(sql));

        String journal = "format=loa-world-import/v1\nstate=in_progress\n" +
                "sql_sha256=" + "a".repeat(64) + "\nsql_size=7\n" +
                "prefix_len=0\nexpected_tables=3\nchunks=3\nchunk_0=0:3\n" +
                "chunk_1=3:3\nchunk_2=6:1\n";
        Files.writeString(state.resolve("state"), journal);
        Files.writeString(state.resolve("chunk_0.done"), "x");
        Files.writeString(state.resolve("chunk_2.done"), "x");
        check(WorldContent.unfinishedImport(layout) == null,
                "no unpacked file, nothing to go on with");
        SetupState.Snapshot lost = SetupState.evaluate(layout);
        check(lost.worldUnfinished == null &&
                ImportFeedback.databaseStep(lost, null) ==
                        ImportFeedback.Action.WORLD_PACKAGE);
        Files.writeString(sql, "1234567");
        WorldContent.removeUnneededSql(layout);
        SetupState.Snapshot open = SetupState.evaluate(layout);
        check(open.worldUnfinished != null &&
                open.worldUnfinished.doneParts == 1 &&
                open.worldUnfinished.parts == 3);
        check(ImportFeedback.databaseStep(open, null) ==
                ImportFeedback.Action.WORLD_CONTINUE);

        for (String broken : new String[]{"", journal.replace("=3\nchunk",
                "=x\nchunk"), journal.replace("sql_size=7", "sql_size=8"),
                journal.replace("sql_size=7\n", ""),
                journal.replace("in_progress", "complete")}) {
            Files.writeString(state.resolve("state"), broken);
            check(WorldContent.unfinishedImport(layout) == null, broken);
        }
        Files.writeString(state.resolve("state"), journal);
        Path real = tmp.resolve("unfinished-real.sql");
        Files.writeString(real, "1234567");
        Files.delete(sql);
        Files.createSymbolicLink(sql, real);
        check(WorldContent.unfinishedImport(layout) == null);
        Files.delete(sql);
        Files.writeString(sql, "1234567");

        // Each failure leads to a step that can succeed.
        String[][] cases = {{"WORLD_IMPORT_LOCKED", "Continue import"},
                {"WORLD_SQL_CHANGED", "Start over with this package"},
                {"WORLD_IMPORT_INCOMPLETE", "Start over with this package"}};
        for (String[] want : cases) {
            ImportFeedback stopped = ImportFeedback.databaseStopped(false,
                    want[0], "why", open, null);
            check(want[1].equals(stopped.action.label) &&
                    "why".equals(stopped.detail) && !stopped.next.isEmpty() &&
                    stopped.asksForDatabase(), stopped.action.label);
        }
        check(ImportFeedback.databaseStopped(false, "WORLD_SQL_CHANGED",
                "why", lost, null).action == ImportFeedback.Action.WORLD_RESTART);
        check(ImportFeedback.databaseStopped(true, "IMPORT_CANCELLED", "",
                open, null).action == ImportFeedback.Action.WORLD_CONTINUE);
        check(ImportFeedback.databaseStopped(false, "WORLD_SQL_CHANGED",
                "why", missing, null).action ==
                ImportFeedback.Action.WORLD_PACKAGE,
                "nothing unfinished, nothing to start over");

        Files.writeString(world.resolve("creature.frm"), "x");
        Files.writeString(state.resolve("state"), journal.replace(
                "in_progress", "complete"));
        SetupState.Snapshot ready = SetupState.evaluate(layout);
        // A finished database is never offered for replacement.
        check(ready.setupComplete && ImportFeedback.databaseStopped(false,
                "WORLD_SQL_CHANGED", "why", ready, null).action ==
                ImportFeedback.Action.NONE);
        for (String code : new String[]{"WORLD_IMPORT_LOCKED",
                "WORLD_SQL_CHANGED"}) {
            check(ImportFeedback.databaseStopped(false, code, "why", open, null)
                    .settled(ready) == null);
            check(ImportFeedback.databaseStopped(false, code, "why", open, null)
                    .settled(open) != null);
        }
        WorldContent.removeUnneededSql(layout);
        check(!Files.exists(sql));
    }

    private static final class SeedSource implements BundledWorld.Source {
        String info;
        byte[] archive;
        int opened;

        @Override
        public InputStream open(String name) throws IOException {
            if (BundledWorld.INFO_NAME.equals(name) && info != null) {
                return new ByteArrayInputStream(info.getBytes(
                        StandardCharsets.UTF_8));
            }
            if (BundledWorld.ARCHIVE_NAME.equals(name) && archive != null) {
                opened++;
                return new ByteArrayInputStream(archive);
            }
            throw new java.io.FileNotFoundException(name);
        }
    }

    /** The server database content inside the app, and how it is used. */
    private static void testBundledWorld(Path tmp) throws Exception {
        String sql = "CREATE TABLE `creature` (id INT);\n";
        SeedSource source = new SeedSource();
        check(BundledWorld.load(source) == null, "a build without content");
        source.archive = zipEntries(new String[]{"world.sql", sql});
        String digest = sha256Bytes(sql.getBytes(StandardCharsets.UTF_8));
        String info = "{\"schema\":\"loa-world-seed/v1\",\"id\":\"seed-1\"," +
                "\"archive_bytes\":" + source.archive.length +
                ",\"world_bytes\":" + sql.length() + ",\"world_sha256\":\"" +
                digest + "\",\"database_bytes\":1000,\"license\":\"x\"}";
        for (String broken : new String[]{"", "{", "[]", info.replace("/v1",
                "/v2"), info.replace("seed-1", "../x"), info.replace(":1000",
                ":0"), info.replace(digest, "abc"), info.replace(
                "\"world_bytes\"", "\"other\""), info.replace("\"x\"}",
                "\"" + "x".repeat(17000) + "\"}")}) {
            source.info = broken;
            check(BundledWorld.load(source) == null, broken);
        }
        source.info = info;
        BundledWorld world = BundledWorld.load(source);
        check(world != null && "seed-1".equals(world.id) &&
                world.archiveBytes == source.archive.length &&
                world.worldBytes == sql.length());
        long needed = sql.length() + 1000L +
                ExtractionStorage.MIN_FREE_BYTES;
        world.requireSpace(needed);
        expectFail(() -> world.requireSpace(needed - 1L),
                BundledWorld.STORAGE_LOW + " required=" + needed);
        check(FailureHints.hintFromMessage(BundledWorld.STORAGE_LOW +
                " required=1 available=0").contains("free space"));

        CompanionLayout layout = new CompanionLayout(
                tmp.resolve("bundled-world"));
        layout.ensureLayout();
        check(!world.fits(null) && !world.fits(SetupState.evaluate(layout)),
                "no database yet");
        writeValidDbArtifacts(layout, true);
        writeValidGameArtifacts(layout);
        check(!world.fits(SetupState.evaluate(layout)), "nothing is missing");
        Path tables = layout.dbDataDir().resolve("world");
        Path state = layout.dbDataDir().resolve(".loa-world-import");
        Files.createDirectories(tables);
        Files.createDirectories(state);
        SetupState.Snapshot empty = SetupState.evaluate(layout);
        check(world.fits(empty) && empty.worldDigest.isEmpty());
        check(ImportFeedback.databaseStep(empty, world) ==
                ImportFeedback.Action.WORLD_BUNDLED);
        ImportFeedback stopped = ImportFeedback.databaseStopped(true,
                "IMPORT_CANCELLED", "", empty, world);
        check(stopped.action == ImportFeedback.Action.WORLD_BUNDLED &&
                stopped.asksForDatabase() && !stopped.next.contains("zip") &&
                stopped.next.contains(stopped.action.label), stopped.next);
        ImportFeedback done = ImportFeedback.completed(null, null,
                ImportFeedback.Action.WORLD_BUNDLED);
        check(done.action == ImportFeedback.Action.WORLD_BUNDLED &&
                !done.next.contains("zip"), done.next);

        // Unpacked once; an interrupted import goes on with the same file.
        Path file = WorldContent.unpackedSql(layout);
        check(world.unpack(layout, null).equals(file) &&
                sql.equals(Files.readString(file)) && source.opened == 1);
        String journal = "format=loa-world-import/v1\nstate=in_progress\n" +
                "sql_sha256=" + digest + "\nsql_size=" + sql.length() +
                "\nchunks=2\n";
        Files.writeString(state.resolve("state"), journal);
        SetupState.Snapshot open = SetupState.evaluate(layout);
        check(world.fits(open) && digest.equals(open.worldDigest) &&
                ImportFeedback.databaseStep(open, world) ==
                        ImportFeedback.Action.WORLD_CONTINUE);
        world.unpack(layout, null);
        check(source.opened == 1, "unpacked again without need");
        Files.delete(file);
        SetupState.Snapshot lost = SetupState.evaluate(layout);
        check(ImportFeedback.databaseStep(lost, world) ==
                ImportFeedback.Action.WORLD_BUNDLED,
                "the app has the missing file");
        world.unpack(layout, null);
        check(source.opened == 2 && Files.exists(file));
        // Another package's unfinished import is not this one's to finish.
        Files.delete(file);
        Files.writeString(state.resolve("state"), journal.replace(digest,
                "b".repeat(64)));
        SetupState.Snapshot other = SetupState.evaluate(layout);
        check(!world.fits(other) && ImportFeedback.databaseStep(other,
                world) == ImportFeedback.Action.WORLD_PACKAGE);
        Files.delete(state.resolve("state"));
        source.info = info.replace(digest, "c".repeat(64));
        BundledWorld damaged = BundledWorld.load(source);
        expectFail(() -> damaged.unpack(layout, null),
                "DB_PACKAGE_CHECKSUM");
        try (java.util.stream.Stream<Path> left = Files.list(
                layout.dbTmpDir())) {
            check(left.count() == 0, "a refused file was kept");
        }

        // The whole step with a stand-in for the database helper.
        Path libs = tmp.resolve("bundled-world-libs");
        Files.createDirectories(libs);
        for (String name : new String[]{"libmariadbd.so",
                "libmariadb_cli.so", "libcompanion_db.so"}) {
            Files.writeString(libs.resolve(name), "#!/bin/sh\nexit 0\n");
            libs.resolve(name).toFile().setExecutable(true);
        }
        Path helper = libs.resolve("libcompanion_db.so");
        Path calls = tmp.resolve("bundled-world-calls");
        String began = "#!/bin/sh\necho x >> '" + calls + "'\n";
        int[] alive = new int[1];
        ImportSession session = new ImportSession();
        check(!session.continueWithDatabase(1L), "nothing to go on from");
        check(session.begin(1L));
        session.keep(true);
        session.cancel();
        check(!session.continueWithDatabase(2L), "Cancel was tapped");
        session.end(null);
        check(session.begin(3L));
        session.keep(true);
        check(session.continueWithDatabase(4L) && session.databaseRunning() &&
                session.kept() && !session.cancelled() && session.id() == 4L &&
                !session.continueWithDatabase(5L));

        // Cancelled while unpacking: the helper never starts.
        Files.writeString(helper, began);
        session.cancel();
        IOException[] failure = new IOException[1];
        try {
            WorldSetup.fill(layout, libs, WorldSetup.bundled(world, session,
                    () -> alive[0]++), false, session, () -> alive[0]++);
        } catch (IOException exc) {
            failure[0] = exc;
        }
        check(alive[0] == 0, "unpacking went on after Cancel");
        check(failure[0] != null && "IMPORT_CANCELLED".equals(
                failure[0].getMessage()) && !Files.exists(calls) &&
                !Files.exists(file));
        WorldSetup.end(layout, session, world, failure[0],
                failure[0].getMessage());
        check(!session.running() && session.databaseFailure() != null &&
                session.databaseFailure().action ==
                        ImportFeedback.Action.WORLD_BUNDLED);

        // The helper stops half way: the unpacked file stays for the rest.
        check(session.beginDatabase(6L));
        Files.writeString(helper, began + "printf '" + journal.replace("\n",
                "\\n") + "' > '" + state.resolve("state") +
                "'\necho 'code=WORLD_IMPORT_LOCKED' >&2\nexit 1\n");
        alive[0] = 0;
        expectFail(() -> WorldSetup.fill(layout, libs, WorldSetup.bundled(
                world, session, () -> alive[0]++), false, session,
                () -> alive[0]++), "WORLD_IMPORT_LOCKED");
        check(Files.exists(file) && alive[0] > 0);
        WorldSetup.end(layout, session, world, new IOException(
                "WORLD_IMPORT_LOCKED"), "WORLD_IMPORT_LOCKED");
        check(session.databaseFailure().action ==
                ImportFeedback.Action.WORLD_CONTINUE);

        // Then it succeeds; the unpacked file has done its work.
        check(session.beginDatabase(7L));
        Files.writeString(helper, began + "echo 'COMPANION_DB_PROGRESS " +
                "pass=world files=1/2 bytes=10/20'\n" +
                "rm '" + state.resolve("state") + "'\necho x > '" +
                tables.resolve("creature.frm") + "'\n" +
                "echo 'COMPANION_DB_WORLD_IMPORT_OK tables=1'\n");
        check("Server world database imported".equals(WorldSetup.fill(layout,
                libs, WorldSetup.UNPACKED, false, session,
                () -> alive[0]++)));
        check(!Files.exists(file) && session.copy().readBytes == 10L);
        WorldSetup.end(layout, session, world, null, "");
        check(session.databaseFailure() == null && "Server database imported"
                .equals(session.view(8L).heading));
        SetupState.Snapshot ready = SetupState.evaluate(layout);
        check(ready.setupComplete && !world.fits(ready) &&
                Files.readAllLines(calls).size() == 2);

        // Without an initialized database nothing is unpacked or started.
        CompanionLayout fresh = new CompanionLayout(
                tmp.resolve("bundled-world-fresh"));
        fresh.ensureLayout();
        int opened = source.opened;
        expectFail(() -> WorldSetup.fill(fresh, libs, WorldSetup.bundled(
                world, session, () -> { }), false, session, () -> { }),
                "DB_NOT_INITIALIZED");
        check(source.opened == opened);
        // The session ends even when the setup cannot be read.
        check(session.beginDatabase(9L));
        WorldSetup.end(null, session, null, new IOException("x"), "x");
        check(!session.running());
    }

    private static void testSetupState(Path tmp) throws Exception {
        CompanionLayout fresh = new CompanionLayout(tmp.resolve("setup-fresh"));
        fresh.ensureLayout();
        SetupState.Snapshot initial = SetupState.evaluate(fresh);
        check(SetupState.PHASE_NEW.equals(initial.phase));
        check(initial.showOnboarding && !initial.existingInstall);
        check(SetupState.ONBOARDING_PENDING.equals(initial.onboarding));
        check(!initial.stateError && !initial.repairRequired);
        check(SetupState.showHomeSetupCard(initial));
        check(SetupState.showSettingsSetupRow(initial));
        check(SetupState.showInitDatabaseAction(initial));
        check(!Files.exists(SetupState.statePath(fresh),
                LinkOption.NOFOLLOW_LINKS));

        SetupState.markOnboardingSkipped(fresh, SetupState.ROUTE_IMPORT);
        SetupState.Snapshot skipped = SetupState.evaluate(fresh);
        check(!skipped.showOnboarding && skipped.onboardingDone);
        check(!SetupState.showHomeSetupCard(skipped));
        check(SetupState.showSettingsSetupRow(skipped));
        check(SetupState.showInitDatabaseAction(skipped));
        check(SetupState.ROUTE_IMPORT.equals(skipped.route));
        check(SetupState.ONBOARDING_SKIPPED.equals(skipped.onboarding));
        SetupState.setRoute(fresh, SetupState.ROUTE_EXTRACT);
        SetupState.Snapshot routed = SetupState.evaluate(fresh);
        check(SetupState.ROUTE_EXTRACT.equals(routed.route));
        expectFail(() -> SetupState.setRoute(fresh, "bogus"),
                "SETUP_ROUTE_INVALID");
        SetupState.markOnboardingComplete(fresh, null);
        check(SetupState.ONBOARDING_COMPLETE.equals(
                SetupState.evaluate(fresh).onboarding));
        check(SetupState.ROUTE_EXTRACT.equals(
                SetupState.load(fresh).route));
        SetupState.Persisted skippedAgain = SetupState.markOnboardingSkipped(
                fresh, null);
        check(SetupState.ROUTE_EXTRACT.equals(skippedAgain.route));

        CompanionLayout existing = new CompanionLayout(
                tmp.resolve("setup-existing"));
        existing.ensureLayout();
        writeValidDbArtifacts(existing, true);
        writeValidGameArtifacts(existing);
        SetupState.Snapshot ready = SetupState.evaluate(existing);
        check(SetupState.PHASE_READY.equals(ready.phase));
        check(ready.existingInstall && ready.setupComplete);
        check(!ready.showOnboarding && !ready.repairRequired);
        check(!ready.stateError);
        check(!SetupState.showHomeSetupCard(ready));
        check(!SetupState.showSettingsSetupRow(ready));
        check(!SetupState.showInitDatabaseAction(ready));
        check(!Files.exists(SetupState.statePath(existing),
                LinkOption.NOFOLLOW_LINKS));

        CompanionLayout legacy = new CompanionLayout(
                tmp.resolve("setup-legacy"));
        legacy.ensureLayout();
        writeValidDbArtifacts(legacy, false);
        writeValidGameArtifacts(legacy);
        SetupState.Snapshot legacyReady = SetupState.evaluate(legacy);
        check(SetupState.PHASE_READY.equals(legacyReady.phase));
        check(legacyReady.existingInstall);

        CompanionLayout corruptState = new CompanionLayout(
                tmp.resolve("setup-corrupt-state"));
        corruptState.ensureLayout();
        writeValidDbArtifacts(corruptState, true);
        writeValidGameArtifacts(corruptState);
        Files.writeString(SetupState.statePath(corruptState),
                "format=loa-setup-state/v999\nonboarding=weird\n");
        SetupState.Snapshot protectedExisting = SetupState.evaluate(
                corruptState);
        check(SetupState.PHASE_READY.equals(protectedExisting.phase));
        check(protectedExisting.existingInstall);
        check(!protectedExisting.showOnboarding);
        check(protectedExisting.stateError);
        check(SetupState.showHomeSetupCard(protectedExisting));
        check(SetupState.showSettingsSetupRow(protectedExisting));
        check(!SetupState.showInitDatabaseAction(protectedExisting));
        check(!SetupState.showHomeSetupCard(null));
        check(!SetupState.showSettingsSetupRow(null));
        check(!SetupState.showInitDatabaseAction(null));
        expectFail(() -> SetupState.load(corruptState),
                "SETUP_STATE_FORMAT_INVALID");
        Files.writeString(SetupState.statePath(corruptState),
                "format=loa-setup-state/v1\nonboarding=skipped\nroute=none\n");
        Files.writeString(corruptState.stateDir().resolve(".tmp-stale.tmp"),
                "partial\n");
        SetupState.Snapshot afterInterruptedWrite = SetupState.evaluate(
                corruptState);
        check(SetupState.ONBOARDING_SKIPPED.equals(
                afterInterruptedWrite.onboarding));
        check(!afterInterruptedWrite.stateError);

        testWorldContent(tmp);
        testImportFeedback(tmp);
        testImportSession(tmp);
        testDatabaseImportView(tmp);
        testUnfinishedDatabase(tmp);
        testBundledWorld(tmp);
        testActionNote();

        CompanionLayout dbOnly = new CompanionLayout(tmp.resolve("setup-db"));
        dbOnly.ensureLayout();
        writeValidDbArtifacts(dbOnly, true);
        SetupState.Snapshot dbOnlyState = SetupState.evaluate(dbOnly);
        check(SetupState.PHASE_INCOMPLETE.equals(dbOnlyState.phase));
        check(dbOnlyState.dbValid && !dbOnlyState.gameDataValid);
        check(!dbOnlyState.repairRequired);
        check(dbOnlyState.showOnboarding);

        CompanionLayout gameOnly = new CompanionLayout(
                tmp.resolve("setup-game"));
        gameOnly.ensureLayout();
        writeValidGameArtifacts(gameOnly);
        SetupState.Snapshot gameOnlyState = SetupState.evaluate(gameOnly);
        check(SetupState.PHASE_INCOMPLETE.equals(gameOnlyState.phase));
        check(!gameOnlyState.dbValid && gameOnlyState.gameDataValid);
        check(!gameOnlyState.repairRequired);

        CompanionLayout damagedDb = new CompanionLayout(
                tmp.resolve("setup-damaged-db"));
        damagedDb.ensureLayout();
        Files.writeString(damagedDb.dbDataDir().resolve("partial.dat"), "x");
        SetupState.Snapshot damagedDbState = SetupState.evaluate(damagedDb);
        check(SetupState.PHASE_REPAIR.equals(damagedDbState.phase));
        check(damagedDbState.repairRequired);
        check(damagedDbState.dbEvidence && !damagedDbState.dbValid);
        check(SetupState.showHomeSetupCard(damagedDbState));
        check(SetupState.showSettingsSetupRow(damagedDbState));
        check(!SetupState.showInitDatabaseAction(damagedDbState));
        check(SetupState.REPAIR_DB_INIT_INCOMPLETE.equals(
                damagedDbState.repairCode));

        CompanionLayout badMarker = new CompanionLayout(
                tmp.resolve("setup-bad-marker"));
        badMarker.ensureLayout();
        writeValidDbArtifacts(badMarker, true);
        Files.writeString(badMarker.dbDataDir().resolve(".loa-init-complete"),
                "format=bogus\n");
        SetupState.Snapshot badMarkerState = SetupState.evaluate(badMarker);
        check(SetupState.REPAIR_DB_MARKER_INVALID.equals(
                badMarkerState.repairCode));
        SetupState.markOnboardingSkipped(badMarker, SetupState.ROUTE_IMPORT);
        SetupState.Snapshot skippedRepair = SetupState.evaluate(badMarker);
        check(!skippedRepair.showOnboarding &&
                skippedRepair.repairRequired);
        check(SetupState.showHomeSetupCard(skippedRepair));
        check(SetupState.showSettingsSetupRow(skippedRepair));
        check(!SetupState.showInitDatabaseAction(skippedRepair));

        CompanionLayout previouslyComplete = new CompanionLayout(
                tmp.resolve("setup-previously-complete"));
        previouslyComplete.ensureLayout();
        writeValidDbArtifacts(previouslyComplete, true);
        writeValidGameArtifacts(previouslyComplete);
        Files.writeString(previouslyComplete.gameManifest(), "{}");
        SetupState.Snapshot completeRepair = SetupState.evaluate(
                previouslyComplete);
        check(completeRepair.repairRequired && completeRepair.dbValid);
        check(SetupState.showHomeSetupCard(completeRepair));
        check(SetupState.showSettingsSetupRow(completeRepair));
        check(!SetupState.showInitDatabaseAction(completeRepair));

        CompanionLayout missingConfig = new CompanionLayout(
                tmp.resolve("setup-missing-config"));
        missingConfig.ensureLayout();
        writeValidDbArtifacts(missingConfig, true);
        Files.delete(missingConfig.configDir().resolve("authserver.conf"));
        check(SetupState.REPAIR_DB_CONFIG_MISSING.equals(
                SetupState.evaluate(missingConfig).repairCode));

        CompanionLayout incompleteData = new CompanionLayout(
                tmp.resolve("setup-incomplete-data"));
        incompleteData.ensureLayout();
        writeValidDbArtifacts(incompleteData, true);
        deleteTree(incompleteData.dbDataDir().resolve("mysql"));
        check(SetupState.REPAIR_DB_DATA_INCOMPLETE.equals(
                SetupState.evaluate(incompleteData).repairCode));

        CompanionLayout pending = new CompanionLayout(
                tmp.resolve("setup-pending"));
        pending.ensureLayout();
        writeValidDbArtifacts(pending, true);
        writeValidGameArtifacts(pending);
        Files.writeString(pending.gameManifestPending(), "{}\n");
        SetupState.Snapshot pendingState = SetupState.evaluate(pending);
        check(pendingState.pendingManifest);
        check(SetupState.REPAIR_GAME_PENDING.equals(pendingState.repairCode));
        check(!pendingState.existingInstall);

        CompanionLayout notStaged = new CompanionLayout(
                tmp.resolve("setup-not-staged"));
        notStaged.ensureLayout();
        writeValidDbArtifacts(notStaged, true);
        writeValidGameArtifacts(notStaged);
        Files.delete(notStaged.gameDataDir().resolve(
                ".loa-game-data-staged.json"));
        check(SetupState.REPAIR_GAME_NOT_STAGED.equals(
                SetupState.evaluate(notStaged).repairCode));

        CompanionLayout mixedSet = new CompanionLayout(
                tmp.resolve("setup-mixed-set"));
        mixedSet.ensureLayout();
        writeValidDbArtifacts(mixedSet, true);
        writeValidGameArtifacts(mixedSet);
        check(SetupState.evaluate(mixedSet).gameDataValid,
                "matching marker and manifest are ready");
        Files.writeString(mixedSet.gameManifest(),
                "{\"build\":18414,\"other\":1," +
                        "\"schema\":\"loa-game-data-manifest/v1\"}\n");
        SetupState.Snapshot mixedState = SetupState.evaluate(mixedSet);
        check(!mixedState.gameDataValid &&
                SetupState.REPAIR_GAME_NOT_STAGED.equals(
                        mixedState.repairCode),
                "marker from another set is not ready");

        CompanionLayout missingManifest = new CompanionLayout(
                tmp.resolve("setup-missing-manifest"));
        missingManifest.ensureLayout();
        writeValidDbArtifacts(missingManifest, true);
        writeValidGameArtifacts(missingManifest);
        Files.delete(missingManifest.gameManifest());
        check(SetupState.REPAIR_GAME_MANIFEST_MISSING.equals(
                SetupState.evaluate(missingManifest).repairCode));

        CompanionLayout badGameMarker = new CompanionLayout(
                tmp.resolve("setup-bad-game-marker"));
        badGameMarker.ensureLayout();
        writeValidDbArtifacts(badGameMarker, true);
        writeValidGameArtifacts(badGameMarker);
        Files.writeString(badGameMarker.gameDataDir().resolve(
                ".loa-game-data-staged.json"), "bogus\n");
        check(SetupState.REPAIR_GAME_MARKER_INVALID.equals(
                SetupState.evaluate(badGameMarker).repairCode));

        CompanionLayout missingRoot = new CompanionLayout(
                tmp.resolve("setup-missing-root"));
        missingRoot.ensureLayout();
        writeValidDbArtifacts(missingRoot, true);
        writeValidGameArtifacts(missingRoot);
        deleteTree(missingRoot.gameDataDir().resolve("mmaps"));
        check(SetupState.REPAIR_GAME_CONTENT_MISSING.equals(
                SetupState.evaluate(missingRoot).repairCode));

        CompanionLayout symlinkState = new CompanionLayout(
                tmp.resolve("setup-symlink-state"));
        symlinkState.ensureLayout();
        Path outside = tmp.resolve("setup-outside-state");
        Files.writeString(outside,
                "format=loa-setup-state/v1\nonboarding=skipped\nroute=none\n");
        Files.createSymbolicLink(SetupState.statePath(symlinkState), outside);
        SetupState.Snapshot symlinkResult = SetupState.evaluate(symlinkState);
        check(symlinkResult.stateError);
        check(symlinkResult.showOnboarding);
        expectFail(() -> SetupState.load(symlinkState), "SYMLINK_REJECTED");
        expectFail(() -> SetupState.save(symlinkState,
                SetupState.defaults()), "SYMLINK_REJECTED");

        String[][] setupFixtures = {
                {"empty", "", SetupState.KIND_CORRUPT},
                {"missing-format",
                        "onboarding=skipped\nroute=import\n",
                        SetupState.KIND_CORRUPT},
                {"empty-format",
                        "format=\nonboarding=skipped\nroute=import\n",
                        SetupState.KIND_CORRUPT},
                {"damaged-v1",
                        "format=loa-setup-state/v1\n" +
                                "onboarding=weird\nroute=none\n",
                        SetupState.KIND_CORRUPT},
                {"trailing-ws",
                        "format=loa-setup-state/v1 \n" +
                                "onboarding=skipped\nroute=import\n",
                        SetupState.KIND_OK},
                {"crlf",
                        "format=loa-setup-state/v1\r\n" +
                                "onboarding=skipped\r\nroute=import\r\n",
                        SetupState.KIND_OK},
                {"duplicate-format",
                        "format=loa-setup-state/v1\n" +
                                "format=loa-setup-state/v1\n" +
                                "onboarding=skipped\nroute=none\n",
                        SetupState.KIND_CORRUPT},
                {"v2",
                        "format=loa-setup-state/v2\n" +
                                "onboarding=skipped\nroute=none\n",
                        SetupState.KIND_NEWER},
                {"v2-unknown",
                        "format=loa-setup-state/v2\n" +
                                "onboarding=skipped\nroute=none\n" +
                                "future=1\n",
                        SetupState.KIND_NEWER},
                {"v999",
                        "format=loa-setup-state/v999\n" +
                                "onboarding=weird\n",
                        SetupState.KIND_NEWER},
                {"v20digit",
                        "format=loa-setup-state/v12345678901234567890\n" +
                                "onboarding=skipped\nroute=none\n",
                        SetupState.KIND_NEWER},
                {"vzero",
                        "format=loa-setup-state/v0\n" +
                                "onboarding=skipped\nroute=none\n",
                        SetupState.KIND_CORRUPT},
                {"vleadzero",
                        "format=loa-setup-state/v01\n" +
                                "onboarding=skipped\nroute=none\n",
                        SetupState.KIND_CORRUPT},
                {"vsign",
                        "format=loa-setup-state/v+2\n" +
                                "onboarding=skipped\nroute=none\n",
                        SetupState.KIND_CORRUPT},
                {"vnonascii",
                        "format=loa-setup-state/v\u0662\n" +
                                "onboarding=skipped\nroute=none\n",
                        SetupState.KIND_CORRUPT}
        };
        for (String[] fixture : setupFixtures) {
            CompanionLayout fixtureLayout = new CompanionLayout(
                    tmp.resolve("setup-fixture-" + fixture[0]));
            fixtureLayout.ensureLayout();
            Files.write(SetupState.statePath(fixtureLayout),
                    fixture[1].getBytes(StandardCharsets.UTF_8));
            SetupState.Snapshot fixtureState =
                    SetupState.evaluate(fixtureLayout);
            check(fixture[2].equals(fixtureState.stateKind));
            check(fixtureState.stateError ==
                    !(SetupState.KIND_OK.equals(fixture[2]) ||
                            SetupState.KIND_MISSING.equals(fixture[2])));
            if (SetupState.KIND_CORRUPT.equals(fixture[2]) ||
                    SetupState.KIND_NEWER.equals(fixture[2])) {
                Path stateFile = SetupState.statePath(fixtureLayout);
                byte[] before = Files.readAllBytes(stateFile);
                Action[] mutators = new Action[]{
                        () -> SetupState.markOnboardingSkipped(
                                fixtureLayout, SetupState.ROUTE_IMPORT),
                        () -> SetupState.markOnboardingComplete(
                                fixtureLayout, SetupState.ROUTE_EXTRACT),
                        () -> SetupState.setRoute(fixtureLayout,
                                SetupState.ROUTE_IMPORT),
                        () -> SetupState.save(fixtureLayout,
                                SetupState.defaults())
                };
                for (Action mutator : mutators) {
                    boolean refused = false;
                    try {
                        mutator.run();
                    } catch (IOException exc) {
                        refused = true;
                    }
                    check(refused);
                    check(Arrays.equals(before,
                            Files.readAllBytes(stateFile)));
                }
            }
        }
        CompanionLayout badUtf8Setup = new CompanionLayout(
                tmp.resolve("setup-bad-utf8"));
        badUtf8Setup.ensureLayout();
        Files.write(SetupState.statePath(badUtf8Setup),
                new byte[]{(byte) 0xff, (byte) 0xfe, 'x'});
        SetupState.Snapshot badUtf8State = SetupState.evaluate(badUtf8Setup);
        check(SetupState.KIND_CORRUPT.equals(badUtf8State.stateKind));
        check(badUtf8State.stateError);
        SetupState.repairCorruptState(badUtf8Setup);
        check(!SetupState.evaluate(badUtf8Setup).stateError);

        CompanionLayout repairStateLayout = new CompanionLayout(
                tmp.resolve("setup-repair-state"));
        repairStateLayout.ensureLayout();
        writeValidDbArtifacts(repairStateLayout, true);
        writeValidGameArtifacts(repairStateLayout);
        byte[] dbMarkerBefore = Files.readAllBytes(
                repairStateLayout.dbDataDir().resolve(".loa-init-complete"));
        byte[] manifestBefore = Files.readAllBytes(
                repairStateLayout.gameManifest());
        String corruptSetup = "not a valid setup record\n";
        Files.writeString(SetupState.statePath(repairStateLayout),
                corruptSetup);
        SetupState.Snapshot corruptSetupState =
                SetupState.evaluate(repairStateLayout);
        check(corruptSetupState.stateError);
        check(SetupState.KIND_CORRUPT.equals(
                corruptSetupState.stateKind));
        check("SETUP_STATE_INVALID".equals(
                corruptSetupState.stateErrorCode));
        check(corruptSetupState.existingInstall &&
                !corruptSetupState.showOnboarding);
        SetupState.RepairResult repairedSetup =
                SetupState.repairCorruptState(repairStateLayout);
        check(SetupState.OUTCOME_RESET.equals(repairedSetup.outcome));
        check(SetupState.ONBOARDING_PENDING.equals(
                repairedSetup.state.onboarding));
        check(SetupState.ROUTE_NONE.equals(repairedSetup.state.route));
        Path setupQuarantine = repairStateLayout.stateDir().resolve(
                SetupState.QUARANTINE_FILE_NAME);
        check(Arrays.equals(corruptSetup.getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(setupQuarantine)));
        SetupState.Snapshot resetSetupState =
                SetupState.evaluate(repairStateLayout);
        check(!resetSetupState.stateError);
        check(SetupState.KIND_OK.equals(resetSetupState.stateKind));
        check(SetupState.PHASE_READY.equals(resetSetupState.phase));
        check(resetSetupState.existingInstall);
        check(resetSetupState.setupComplete);
        check(!resetSetupState.showOnboarding);
        check(SetupState.ONBOARDING_PENDING.equals(
                resetSetupState.onboarding));
        check(SetupState.ROUTE_NONE.equals(resetSetupState.route));
        check(Arrays.equals(dbMarkerBefore, Files.readAllBytes(
                repairStateLayout.dbDataDir().resolve(
                        ".loa-init-complete"))));
        check(Arrays.equals(manifestBefore, Files.readAllBytes(
                repairStateLayout.gameManifest())));

        SetupState.markOnboardingSkipped(repairStateLayout,
                SetupState.ROUTE_IMPORT);
        SetupState.Persisted validBefore = SetupState.load(
                repairStateLayout);
        SetupState.RepairResult validAfter =
                SetupState.repairCorruptState(repairStateLayout);
        check(SetupState.OUTCOME_ALREADY_VALID.equals(validAfter.outcome));
        check(SetupState.ONBOARDING_SKIPPED.equals(validAfter.state.onboarding));
        check(SetupState.ROUTE_IMPORT.equals(validAfter.state.route));
        check(SetupState.ONBOARDING_SKIPPED.equals(
                validBefore.onboarding));
        check(Arrays.equals(corruptSetup.getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(setupQuarantine)));

        Files.writeString(SetupState.statePath(repairStateLayout),
                corruptSetup);
        SetupState.repairCorruptState(repairStateLayout);
        check(!SetupState.evaluate(repairStateLayout).stateError);
        String secondCorrupt = "format=loa-setup-state/v1\nroute=bogus\n";
        Files.writeString(SetupState.statePath(repairStateLayout),
                secondCorrupt);
        SetupState.repairCorruptState(repairStateLayout);
        Path secondQuarantine = repairStateLayout.stateDir().resolve(
                SetupState.QUARANTINE_FILE_NAME + ".2");
        check(Arrays.equals(secondCorrupt.getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(secondQuarantine)));
        String thirdCorrupt = "format=loa-setup-state/v1\n" +
                "onboarding=bogus\nroute=none\n";
        Files.writeString(SetupState.statePath(repairStateLayout),
                thirdCorrupt);
        SetupState.repairCorruptState(repairStateLayout);
        Path thirdQuarantine = repairStateLayout.stateDir().resolve(
                SetupState.QUARANTINE_FILE_NAME + ".3");
        check(Arrays.equals(thirdCorrupt.getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(thirdQuarantine)));
        String fourthCorrupt = "format=loa-setup-state/v1\n" +
                "onboarding=complete\nroute=bogus\n";
        Files.writeString(SetupState.statePath(repairStateLayout),
                fourthCorrupt);
        expectFail(() -> SetupState.repairCorruptState(repairStateLayout),
                "SETUP_STATE_QUARANTINE_CONFLICT");
        check(fourthCorrupt.equals(Files.readString(
                SetupState.statePath(repairStateLayout))));
        check(Arrays.equals(corruptSetup.getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(setupQuarantine)));
        Files.writeString(SetupState.statePath(repairStateLayout),
                secondCorrupt);
        SetupState.RepairResult reusedSlot =
                SetupState.repairCorruptState(repairStateLayout);
        check(SetupState.OUTCOME_RESET.equals(reusedSlot.outcome));
        check(!Files.exists(repairStateLayout.stateDir().resolve(
                SetupState.QUARANTINE_FILE_NAME + ".4"),
                LinkOption.NOFOLLOW_LINKS));

        CompanionLayout slotScanLayout = new CompanionLayout(
                tmp.resolve("setup-slot-scan"));
        slotScanLayout.ensureLayout();
        String slotScanRaw = "format=loa-setup-state/v1\n" +
                "onboarding=skipped\nroute=bogus\n";
        Files.writeString(SetupState.statePath(slotScanLayout), slotScanRaw);
        Files.writeString(slotScanLayout.stateDir().resolve(
                SetupState.QUARANTINE_FILE_NAME + ".2"), slotScanRaw);
        SetupState.RepairResult slotScanResult =
                SetupState.repairCorruptState(slotScanLayout);
        check(SetupState.OUTCOME_RESET.equals(slotScanResult.outcome));
        check(!Files.exists(slotScanLayout.stateDir().resolve(
                SetupState.QUARANTINE_FILE_NAME),
                LinkOption.NOFOLLOW_LINKS));
        check(Files.exists(slotScanLayout.stateDir().resolve(
                SetupState.QUARANTINE_FILE_NAME + ".2"),
                LinkOption.NOFOLLOW_LINKS));
        check(!Files.exists(slotScanLayout.stateDir().resolve(
                SetupState.QUARANTINE_FILE_NAME + ".3"),
                LinkOption.NOFOLLOW_LINKS));

        CompanionLayout validSetupLayout = new CompanionLayout(
                tmp.resolve("setup-valid-outcome"));
        validSetupLayout.ensureLayout();
        check(SetupState.OUTCOME_MISSING.equals(
                SetupState.repairCorruptState(validSetupLayout).outcome));
        Files.writeString(SetupState.statePath(validSetupLayout),
                "format=loa-setup-state/v1\nonboarding=skipped\n" +
                        "route=import\n");
        check(SetupState.OUTCOME_ALREADY_VALID.equals(
                SetupState.repairCorruptState(validSetupLayout).outcome));

        CompanionLayout exact4096Setup = new CompanionLayout(
                tmp.resolve("setup-4096-state"));
        exact4096Setup.ensureLayout();
        String exact4096 = "x".repeat(4096);
        Files.writeString(SetupState.statePath(exact4096Setup), exact4096);
        check(SetupState.KIND_CORRUPT.equals(
                SetupState.evaluate(exact4096Setup).stateKind));
        SetupState.repairCorruptState(exact4096Setup);
        check(!SetupState.evaluate(exact4096Setup).stateError);
        CompanionLayout over4096Setup = new CompanionLayout(
                tmp.resolve("setup-4097-state"));
        over4096Setup.ensureLayout();
        String over4096 = "x".repeat(4097);
        Files.writeString(SetupState.statePath(over4096Setup), over4096);
        check(SetupState.KIND_UNSAFE.equals(
                SetupState.evaluate(over4096Setup).stateKind));
        expectFail(() -> SetupState.repairCorruptState(over4096Setup),
                "SETUP_STATE_REPAIR_UNSAFE");
        check(over4096.equals(Files.readString(
                SetupState.statePath(over4096Setup))));

        CompanionLayout danglingSetup = new CompanionLayout(
                tmp.resolve("setup-dangling-state"));
        danglingSetup.ensureLayout();
        Path danglingTarget = tmp.resolve("setup-dangling-target");
        Files.createSymbolicLink(SetupState.statePath(danglingSetup),
                danglingTarget);
        SetupState.Snapshot danglingState =
                SetupState.evaluate(danglingSetup);
        check(SetupState.KIND_UNSAFE.equals(danglingState.stateKind));
        expectFail(() -> SetupState.repairCorruptState(danglingSetup),
                "SETUP_STATE_REPAIR_UNSAFE");
        check(!Files.exists(danglingTarget,
                LinkOption.NOFOLLOW_LINKS));

        CompanionLayout dirSetup = new CompanionLayout(
                tmp.resolve("setup-dir-state"));
        dirSetup.ensureLayout();
        Files.createDirectory(SetupState.statePath(dirSetup));
        check(SetupState.KIND_UNSAFE.equals(
                SetupState.evaluate(dirSetup).stateKind));
        expectFail(() -> SetupState.repairCorruptState(dirSetup),
                "SETUP_STATE_REPAIR_UNSAFE");

        CompanionLayout quarantineLink = new CompanionLayout(
                tmp.resolve("setup-quarantine-link"));
        quarantineLink.ensureLayout();
        Path linkedOutside = tmp.resolve("setup-quarantine-outside");
        Files.writeString(linkedOutside, "keep\n");
        Files.createSymbolicLink(quarantineLink.stateDir().resolve(
                SetupState.QUARANTINE_FILE_NAME), linkedOutside);
        Files.writeString(SetupState.statePath(quarantineLink), "garbage\n");
        expectFail(() -> SetupState.repairCorruptState(quarantineLink),
                "SETUP_STATE_QUARANTINE_UNSAFE");
        check("keep\n".equals(Files.readString(linkedOutside)));
        check("garbage\n".equals(Files.readString(
                SetupState.statePath(quarantineLink))));

        CompanionLayout linkedParent = new CompanionLayout(
                tmp.resolve("setup-linked-parent"));
        linkedParent.ensureLayout();
        Path realStateParent = tmp.resolve("setup-linked-parent-real");
        Files.createDirectories(realStateParent);
        Files.writeString(realStateParent.resolve("setup-state.conf"),
                "garbage\n");
        deleteTree(linkedParent.stateDir());
        Files.createSymbolicLink(linkedParent.stateDir(), realStateParent);
        check(SetupState.KIND_UNSAFE.equals(
                SetupState.evaluate(linkedParent).stateKind));
        expectFail(() -> SetupState.repairCorruptState(linkedParent),
                "SETUP_STATE_REPAIR_UNSAFE");
        check("garbage\n".equals(Files.readString(
                realStateParent.resolve("setup-state.conf"))));

        CompanionLayout combinedDamage = new CompanionLayout(
                tmp.resolve("setup-combined-damage"));
        combinedDamage.ensureLayout();
        Files.writeString(combinedDamage.dbDataDir().resolve("partial.dat"),
                "x");
        Files.writeString(SetupState.statePath(combinedDamage), "garbage\n");
        SetupState.Snapshot combinedState =
                SetupState.evaluate(combinedDamage);
        check(combinedState.repairRequired && combinedState.stateError);
        check(SetupState.KIND_CORRUPT.equals(combinedState.stateKind));

        CompanionLayout foreignSetup = new CompanionLayout(
                tmp.resolve("setup-foreign-state"));
        foreignSetup.ensureLayout();
        String foreignText = "format=loa-setup-state/v999\n" +
                "onboarding=skipped\nroute=import\n";
        Files.writeString(SetupState.statePath(foreignSetup), foreignText);
        expectFail(() -> SetupState.repairCorruptState(foreignSetup),
                "SETUP_STATE_FOREIGN_FORMAT");
        check(foreignText.equals(Files.readString(
                SetupState.statePath(foreignSetup))));
        check(!Files.exists(foreignSetup.stateDir().resolve(
                SetupState.QUARANTINE_FILE_NAME),
                LinkOption.NOFOLLOW_LINKS));
        check("SETUP_STATE_FORMAT_INVALID".equals(
                SetupState.evaluate(foreignSetup).stateErrorCode));

        expectFail(() -> SetupState.repairCorruptState(symlinkState),
                "SETUP_STATE_REPAIR_UNSAFE");
        check(Files.readString(outside).contains("onboarding=skipped"));
        check(!Files.exists(symlinkState.stateDir().resolve(
                SetupState.QUARANTINE_FILE_NAME),
                LinkOption.NOFOLLOW_LINKS));

        CompanionLayout concurrentSetup = new CompanionLayout(
                tmp.resolve("setup-concurrent-writers"));
        concurrentSetup.ensureLayout();
        ExecutorService setupPool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 200; i++) {
                Files.writeString(SetupState.statePath(concurrentSetup),
                        "format=" + SetupState.FORMAT + "\n" +
                                "onboarding=pending\nroute=none\n");
                CountDownLatch setupReady = new CountDownLatch(2);
                CountDownLatch setupGo = new CountDownLatch(1);
                Future<?> skipFuture = setupPool.submit(() -> {
                    setupReady.countDown();
                    setupGo.await();
                    SetupState.markOnboardingSkipped(concurrentSetup,
                            null);
                    return null;
                });
                Future<?> routeFuture = setupPool.submit(() -> {
                    setupReady.countDown();
                    setupGo.await();
                    SetupState.setRoute(concurrentSetup,
                            SetupState.ROUTE_EXTRACT);
                    return null;
                });
                setupReady.await(5, TimeUnit.SECONDS);
                setupGo.countDown();
                skipFuture.get(5, TimeUnit.SECONDS);
                routeFuture.get(5, TimeUnit.SECONDS);
                SetupState.Persisted concurrentState =
                        SetupState.load(concurrentSetup);
                check(SetupState.ONBOARDING_SKIPPED.equals(
                        concurrentState.onboarding));
                check(SetupState.ROUTE_EXTRACT.equals(
                        concurrentState.route));
            }
        } finally {
            setupPool.shutdownNow();
        }
        try (java.util.stream.Stream<Path> stateFiles =
                     Files.list(concurrentSetup.stateDir())) {
            check(stateFiles.noneMatch(path -> path.getFileName()
                    .toString().startsWith(".tmp-")));
        }

        CompanionLayout unsafeDb = new CompanionLayout(
                tmp.resolve("setup-unsafe-db"));
        unsafeDb.ensureLayout();
        deleteTree(unsafeDb.dbDataDir());
        Files.writeString(unsafeDb.dbDataDir(), "not a dir\n");
        check(SetupState.REPAIR_DB_PATH_UNSAFE.equals(
                SetupState.evaluate(unsafeDb).repairCode));
        expectFail(() -> SetupState.evaluate(null), "SETUP_LAYOUT_NULL");
        expectFail(() -> SetupState.save(fresh, null), "SETUP_STATE_NULL");
        assertions++;
    }

    private static void writePortConfigs(Path configDir, int authPort,
                                         int worldPort, String bind)
            throws Exception {
        Files.writeString(configDir.resolve("authserver.conf"),
                "RealmServerPort = " + authPort + "\n" +
                "BindIP = " + bind + "\n");
        Files.writeString(configDir.resolve("worldserver.conf"),
                "WorldServerPort = " + worldPort + "\n" +
                "BindIP = " + bind + "\n");
    }

    private static void writePortMarker(CompanionLayout layout)
            throws Exception {
        Files.writeString(layout.dbDataDir().resolve(".loa-init-complete"),
                "format=loa-db-init/v1\nengine_version=11.8.10-MariaDB\n");
    }

    /** An app with other standard ports must not move an existing server. */
    private static void testKeptPorts(Path tmp) throws Exception {
        Path libs = tmp.resolve("kept-ports-libs");
        Files.createDirectories(libs);
        CompanionLayout layout = new CompanionLayout(
                tmp.resolve("kept-ports-files"));
        layout.ensureLayout();
        CompanionSettings fresh = CompanionSettings.load(layout);
        check(fresh.standardPorts() && fresh.authPort == 3724 &&
                fresh.worldPort == 8085, "a new server: standard ports");
        check(!Files.exists(layout.settingsFile()), "reading saves nothing");

        writePortMarker(layout);
        writePortConfigs(layout.configDir(), 16724, 21085,
                "\"127.0.0.1\"");
        CompanionSettings kept = CompanionSettings.load(layout);
        check(kept.authPort == 16724 && kept.worldPort == 21085 &&
                !kept.standardPorts() &&
                kept.controlPort == fresh.controlPort &&
                kept.playerbotsBots == fresh.playerbotsBots,
                kept.diagnosticsSummary());
        check("127.0.0.1:16724".equals(
                CompanionSettings.address(kept.authPort)) &&
                "127.0.0.1".equals(CompanionSettings.address(3724)));

        // The change on request, first interrupted at its last step.
        BackendConfig.create(layout, libs, kept)
                .write(layout.backendConfig());
        java.util.List<String> calls = new java.util.ArrayList<>();
        PortSync.RealmUpdater realm = (oldPort, newPort) ->
                calls.add(oldPort + ">" + newPort);
        CompanionSettings standard = kept.withGamePorts(
                CompanionSettings.STANDARD_AUTH_PORT,
                CompanionSettings.STANDARD_WORLD_PORT);
        boolean stopped = false;
        try {
            PortSync.apply(layout, kept, standard, libs, realm, saved -> {
                throw new Error("killed");
            });
        } catch (Error exc) {
            stopped = "killed".equals(exc.getMessage());
        }
        check(stopped && PortSync.hasPending(layout) &&
                calls.equals(Arrays.asList("21085>8085")), "" + calls);
        CompanionSettings open = CompanionSettings.load(layout);
        check(open.authPort == 16724 && open.worldPort == 21085,
                "still the former ports");
        PortSync.recover(layout, open, libs, realm);
        check(calls.get(1).equals("8085>21085") &&
                !PortSync.hasPending(layout) &&
                CompanionSettings.load(layout).authPort == 16724,
                "the change is taken back completely");

        PortSync.apply(layout, kept, standard, libs, realm,
                saved -> saved.save(layout.settingsFile()));
        CompanionSettings changed = CompanionSettings.load(layout);
        check(changed.standardPorts() && calls.size() == 3 &&
                calls.get(2).equals("21085>8085"), "" + calls);
        check(Files.readAllLines(layout.configDir().resolve(
                "authserver.conf")).get(0).equals("RealmServerPort = 3724"));

        // What the owner has saved counts, whatever the files say.
        CompanionSettings own = kept.withGamePorts(4000, 9000);
        own.save(layout.settingsFile());
        check(CompanionSettings.load(layout).authPort == 4000 &&
                CompanionSettings.load(layout).worldPort == 9000);
        Files.delete(layout.settingsFile());
        writeFile(layout.configDir().resolve("authserver.conf"),
                "RealmServerPort = x\n".getBytes(StandardCharsets.UTF_8));
        check(CompanionSettings.load(layout).standardPorts(),
                "damaged files are for the start to report");

        check("MoPDroid Server".equals(AppIdentity.title("")) &&
                "MoPDroid Server Beta".equals(
                        AppIdentity.title("Beta")) &&
                AppIdentity.title(3724).endsWith(" \u00b7 port 3724"));
        for (String code : new String[]{"AUTH_PORT_IN_USE",
                "WORLD_PORT_IN_USE"}) {
            check(FailureHints.hint(code).contains("Another app") &&
                    FailureHints.hint(code).contains("Nothing was changed"),
                    FailureHints.hint(code));
        }
        assertions++;
    }

    private static void testPortSync(Path tmp) throws Exception {
        Path files = tmp.resolve("port-sync-files");
        Path libs = tmp.resolve("port-sync-libs");
        Files.createDirectories(libs);
        CompanionLayout layout = new CompanionLayout(files);
        layout.ensureLayout();
        writePortMarker(layout);
        writePortConfigs(layout.configDir(), 3724, 8085, "\"127.0.0.1\"");
        CompanionSettings oldSettings = CompanionSettings.defaults();
        oldSettings.save(layout.settingsFile());
        BackendConfig.create(layout, libs, oldSettings)
                .write(layout.backendConfig());
        java.util.List<String> calls = new java.util.ArrayList<>();
        PortSync.RealmUpdater updater = (oldPort, newPort) ->
                calls.add(oldPort + ">" + newPort);
        PortSync.SettingsWriter writer =
                settings -> settings.save(layout.settingsFile());

        CompanionSettings newSettings = CompanionSettings.defaults();
        newSettings.authPort = 3824;
        newSettings.worldPort = 8185;
        PortSync.apply(layout, oldSettings, newSettings, libs, updater,
                writer);
        check(calls.size() == 1 && calls.get(0).equals("8085>8185"));
        check(!PortSync.hasPending(layout));
        check(Files.readAllLines(layout.configDir().resolve(
                "authserver.conf")).get(0).equals("RealmServerPort = 3824"));
        check(Files.readAllLines(layout.configDir().resolve(
                "worldserver.conf")).get(0).equals("WorldServerPort = 8185"));
        check(new String(Files.readAllBytes(layout.backendConfig()),
                StandardCharsets.UTF_8).contains("auth_port=3824"));
        check(CompanionSettings.load(layout.settingsFile()).worldPort == 8185);
        check(Files.isRegularFile(layout.stateDir().resolve(
                "port-backups/authserver.conf.bak")));
        check(Files.isRegularFile(layout.stateDir().resolve(
                "port-backups/worldserver.conf.bak")));

        CompanionSettings failSettings = CompanionSettings.defaults();
        failSettings.authPort = 3924;
        failSettings.worldPort = 8285;
        calls.clear();
        PortSync.RealmUpdater failing = (oldPort, newPort) -> {
            calls.add(oldPort + ">" + newPort);
            if (newPort == 8285) {
                throw new IOException("REALMLIST_PORT_SYNC_FAILED");
            }
        };
        expectFail(() -> PortSync.apply(layout, newSettings, failSettings,
                libs, failing, writer), "REALMLIST_PORT_SYNC_FAILED");
        check(!PortSync.hasPending(layout));
        check(calls.size() == 2 && calls.get(1).equals("8285>8185"));
        check(Files.readAllLines(layout.configDir().resolve(
                "authserver.conf")).get(0).equals("RealmServerPort = 3824"));
        check(Files.readAllLines(layout.configDir().resolve(
                "worldserver.conf")).get(0).equals("WorldServerPort = 8185"));
        check(CompanionSettings.load(layout.settingsFile()).worldPort == 8185);

        // A restored backup was made with other ports than the settings have.
        calls.clear();
        check(!PortSync.adoptRestored(layout, newSettings, libs, updater) &&
                calls.isEmpty());
        writePortConfigs(layout.configDir(), 4001, 4002, "\"127.0.0.1\"");
        CompanionSettings current = CompanionSettings.load(
                layout.settingsFile());
        check(PortSync.adoptRestored(layout, current, libs, updater) &&
                calls.toString().equals("[4002>8185]") &&
                !PortSync.hasPending(layout));
        check(Files.readAllLines(layout.configDir().resolve(
                "authserver.conf")).get(0).equals("RealmServerPort = 3824") &&
                Files.readAllLines(layout.configDir().resolve(
                "worldserver.conf")).get(0).equals("WorldServerPort = 8185"));
        check(CompanionSettings.load(layout.settingsFile()).toMap().equals(
                current.toMap()), "the settings changed");
        // One of them is this device's control port: still no conflict.
        writePortConfigs(layout.configDir(), current.controlPort, 4002,
                "\"127.0.0.1\"");
        check(PortSync.adoptRestored(layout, current, libs, updater));

        writePortConfigs(layout.configDir(), 3924, 8285, "\"127.0.0.1\"");
        Files.writeString(layout.stateDir().resolve("port-backups/authserver.conf.bak"),
                "RealmServerPort = 3824\nBindIP = \"127.0.0.1\"\n");
        Files.writeString(layout.stateDir().resolve("port-backups/worldserver.conf.bak"),
                "WorldServerPort = 8185\nBindIP = \"127.0.0.1\"\n");
        Files.writeString(layout.stateDir().resolve("port-backups/backend.conf.bak"),
                "auth_port=3824\nworld_port=8185\n");
        Files.writeString(layout.stateDir().resolve("port-sync.journal"),
                "format=loa-port-sync/v1\nold_auth=3824\nold_world=8185\n" +
                "new_auth=3924\nnew_world=8285\n");
        calls.clear();
        PortSync.recover(layout, newSettings, libs, updater);
        check(calls.size() == 1 && calls.get(0).equals("8285>8185"));
        check(!PortSync.hasPending(layout));
        check(Files.readAllLines(layout.configDir().resolve(
                "authserver.conf")).get(0).equals("RealmServerPort = 3824"));
        check(Files.readAllLines(layout.configDir().resolve(
                "worldserver.conf")).get(0).equals("WorldServerPort = 8185"));
        check(CompanionSettings.load(layout.settingsFile()).worldPort == 8185);

        writePortConfigs(layout.configDir(), 3824, 8285, "\"127.0.0.1\"");
        Files.writeString(layout.stateDir().resolve("port-sync.journal"),
                "format=loa-port-sync/v1\nold_auth=3824\nold_world=8185\n" +
                "new_auth=3924\nnew_world=8285\n");
        failSettings.save(layout.settingsFile());
        calls.clear();
        PortSync.recover(layout, failSettings, libs, updater);
        check(calls.size() == 1 && calls.get(0).equals("8185>8285"));
        check(!PortSync.hasPending(layout));
        check(Files.readAllLines(layout.configDir().resolve(
                "authserver.conf")).get(0).equals("RealmServerPort = 3924"));
        check(Files.readAllLines(layout.configDir().resolve(
                "worldserver.conf")).get(0).equals("WorldServerPort = 8285"));

        writePortConfigs(layout.configDir(), 3924, 8285, "\"0.0.0.0\"");
        CompanionSettings next = CompanionSettings.defaults();
        next.authPort = 4024;
        next.worldPort = 8385;
        calls.clear();
        expectFail(() -> PortSync.apply(layout, failSettings, next, libs,
                updater, writer), "UNEXPECTED_ENDPOINT");
        check(calls.isEmpty() && !PortSync.hasPending(layout));
        writePortConfigs(layout.configDir(), 3924, 8285, "\"127.0.0.1\"");
        Files.writeString(layout.configDir().resolve("worldserver.conf"),
                "WorldServerPort = 9999\nBindIP = \"127.0.0.1\"\n");
        expectFail(() -> PortSync.apply(layout, failSettings, next, libs,
                updater, writer), "UNEXPECTED_SERVER_PORT");
        writePortConfigs(layout.configDir(), 3924, 8285, "\"127.0.0.1\"");
        Files.writeString(layout.configDir().resolve("authserver.conf"),
                "RealmServerPort = 4024\nBindIP = \"127.0.0.1\"\n");
        expectFail(() -> PortSync.apply(layout, failSettings, next, libs,
                updater, writer), "UNEXPECTED_SERVER_PORT");
        expectFail(() -> PortSync.apply(layout, null, next, libs, updater,
                writer), "PORT_SYNC_ARGUMENT_NULL");
        assertions++;
    }

    /** The realm of the login database, with the rules of its helper. */
    private static class FakeRealm implements PortSync.RealmUpdater {
        int port;
        String address;
        int calls;

        FakeRealm(int port, String address) {
            this.port = port;
            this.address = address;
        }

        @Override
        public void setWorldPort(int oldPort, int newPort)
                throws IOException {
            calls++;
            if (!"127.0.0.1".equals(address)) {
                throw new IOException("REALMLIST_ENDPOINT_UNEXPECTED");
            }
            change(oldPort, newPort);
        }

        @Override
        public void setAddress(int oldPort, int newPort, String to)
                throws IOException {
            calls++;
            change(oldPort, newPort);
            address = to;
        }

        private void change(int oldPort, int newPort) throws IOException {
            if (port != oldPort && port != newPort) {
                throw new IOException("REALMLIST_PORT_UNEXPECTED");
            }
            port = newPort;
        }

        String at() {
            return address + ":" + port;
        }
    }

    private static String endpoint(CompanionLayout layout, FakeRealm realm)
            throws Exception {
        StringBuilder out = new StringBuilder();
        for (String name : new String[]{"authserver.conf",
                "worldserver.conf"}) {
            for (String line : Files.readAllLines(
                    layout.configDir().resolve(name))) {
                out.append(line.substring(line.indexOf('=') + 1)
                        .trim()).append(' ');
            }
        }
        for (String line : Files.readAllLines(layout.backendConfig())) {
            if (line.matches("(auth_port|world_port|bind_address)=.*")) {
                out.append(line).append(' ');
            }
        }
        return out + realm.at() + (PortSync.hasPending(layout) ?
                " pending" : "");
    }

    /** Every byte of both files, readable whatever the encoding is. */
    private static String[] fileBytes(CompanionLayout layout)
            throws IOException {
        String[] both = new String[2];
        for (int i = 0; i < 2; i++) {
            both[i] = new String(Files.readAllBytes(layout.configDir()
                    .resolve(i == 0 ? "authserver.conf" : "worldserver.conf")),
                    StandardCharsets.ISO_8859_1);
        }
        return both;
    }

    private static void sameBytes(String[] expected, CompanionLayout layout,
                                  String what) throws IOException {
        String[] now = fileBytes(layout);
        for (int i = 0; i < 2; i++) {
            check(expected[i].equals(now[i]), what + " " + i + "\n" +
                    expected[i] + "\n---\n" + now[i]);
        }
    }

    /**
     * What a start, an update and a change of the address do to the two
     * server files: their own values, and not one other byte.
     */
    private static void testServerFileBytes(Path tmp) throws Exception {
        Path libs = Files.createTempDirectory(tmp, "bytes-libs");
        for (String ends : new String[]{"\n", "\r\n"}) {
            // Not UTF-8, odd spacing, tabs, and no end of the last line.
            for (String note : new String[]{"# \u00fc\u00ff\t ",
                    "# \u00c3\u00bc", "#"}) {
                CompanionLayout layout = new CompanionLayout(
                        Files.createTempDirectory(tmp, "bytes"));
                layout.ensureLayout();
                writePortMarker(layout);
                CompanionSettings local = CompanionSettings.defaults();
                local.save(layout.settingsFile());
                String shared = "\n\n  Rate.XP=1  \n;x\n" +
                        "MySQLExecutable = \"/data/app/~~old1/lib/" +
                        "libmariadb_cli.so\"\n" + note;
                String[] text = {note + "\n[authserver]\n" +
                        "RealmServerPort=3724 \nBindIP =\t\"127.0.0.1\"" +
                        shared, "[worldserver]\n\tWorldServerPort  =  8085\n" +
                        "BindIP=\"127.0.0.1\"  " + shared};
                for (int i = 0; i < 2; i++) {
                    text[i] = text[i].replace("\n", ends);
                    FileModes.writeAtomic(layout.configDir().resolve(i == 0 ?
                            "authserver.conf" : "worldserver.conf"),
                            text[i].getBytes(StandardCharsets.ISO_8859_1));
                }
                BackendConfig.create(layout, libs, local).write(
                        layout.backendConfig());

                // The first start after an update, and every later one.
                Path client = libs.resolve("libmariadb_cli.so");
                Files.write(client, "#!/bin/sh\n".getBytes(
                        StandardCharsets.UTF_8));
                Files.setPosixFilePermissions(client,
                        PosixFilePermissions.fromString("rwx------"));
                for (int i = 0; i < 2; i++) {
                    text[i] = text[i].replace("/data/app/~~old1/lib/" +
                            "libmariadb_cli.so", client.toString());
                }
                Object written = null;
                for (int start = 0; start < 3; start++) {
                    CompanionOperations.rebaseClient(layout, client);
                    sameBytes(text, layout, "start " + start);
                    Object file = Files.readAttributes(layout.configDir()
                            .resolve("worldserver.conf"), java.nio.file
                            .attribute.BasicFileAttributes.class).fileKey();
                    check(start == 0 || file.equals(written),
                            "written again without a reason");
                    written = file;
                }

                // To the local network, to other ports, and back.
                FakeRealm realm = new FakeRealm(8085, "127.0.0.1");
                PortSync.SettingsWriter writer = settings -> settings.save(
                        layout.settingsFile());
                CompanionSettings lan = local.withNetwork(
                        CompanionSettings.MODE_LAN, "192.168.1.20");
                CompanionSettings moved = lan.withGamePorts(3725, 8086);
                String[] there = {text[0].replace("127.0.0.1",
                        "192.168.1.20"), text[1].replace("127.0.0.1",
                        "192.168.1.20")};
                PortSync.apply(layout, local, lan, libs, realm, writer);
                sameBytes(there, layout, "local network");
                PortSync.apply(layout, lan, moved, libs, realm, writer);
                sameBytes(new String[]{there[0].replace("3724", "3725"),
                        there[1].replace("8085", "8086")}, layout, "ports");
                PortSync.apply(layout, moved, local, libs, realm, writer);
                sameBytes(text, layout, "and back");

                // Refused, or cut off and put back at the next start.
                expectFail(() -> PortSync.apply(layout, local, lan, libs,
                        realm, settings -> {
                            if (!settings.thisDeviceOnly()) {
                                throw new IOException("DISK_FULL");
                            }
                            settings.save(layout.settingsFile());
                        }), "DISK_FULL");
                sameBytes(text, layout, "refused");
                try {
                    PortSync.apply(layout, local, lan, libs, realm, ready -> {
                        throw new Error("killed");
                    });
                    check(false);
                } catch (Error exc) {
                    check("killed".equals(exc.getMessage()));
                }
                sameBytes(there, layout, "cut off");
                PortSync.recover(layout, local, libs, realm);
                sameBytes(text, layout, "put back");

                // Edited and brought back.
                StoppedHold hold = StoppedHold.acquire(holdHelper(tmp,
                        "echo COMPANION_STOPPED_HELD; cat > /dev/null"),
                        layout.backendConfig());
                for (ConfigFiles.Kind kind : ConfigFiles.Kind.values()) {
                    ConfigFiles.Opened opened = ConfigFiles.open(layout, kind);
                    check(ConfigFiles.save(layout, opened, opened.text +
                            "\n# mine", hold));
                    String[] mine = text.clone();
                    mine[kind.ordinal()] += ends + "# mine";
                    sameBytes(mine, layout, "edited");
                    CompanionOperations.rebaseClient(layout, client);
                    sameBytes(mine, layout, "started with it");
                    check(ConfigFiles.restore(layout, ConfigFiles.open(layout,
                            kind), ConfigFiles.versions(layout, kind).get(0),
                            hold));
                    sameBytes(text, layout, "brought back");
                }
                hold.close();
            }
        }
    }

    private static void testLocalNetwork(Path tmp) throws Exception {
        for (String good : new String[]{"192.168.1.20", "10.0.0.1",
                "172.16.0.2", "172.31.255.254"}) {
            check(LocalNetwork.problem(good).isEmpty() &&
                    LocalNetwork.allowed(good), good);
        }
        for (String bad : new String[]{"", null, "192.168.1", "localhost",
                "192.168.1.256", "192.168.01.2", "192.168.1.2 ",
                "192.168.1.2.3", "192.168.1.-2", "1921.68.1.2",
                "192.168.1.\u0662", "\"192.168.1.2\""}) {
            check(LocalNetwork.problem(bad).contains("four numbers") &&
                    !LocalNetwork.allowed(bad), "" + bad);
        }
        for (String bad : new String[]{"0.0.0.0", "8.8.8.8", "172.32.0.1",
                "172.15.0.1", "192.169.1.1", "100.64.0.1", "169.254.1.1",
                "224.0.0.1", "255.255.255.255"}) {
            check(LocalNetwork.problem(bad).contains("private network") &&
                    !LocalNetwork.allowed(bad), bad);
        }
        check(LocalNetwork.problem("127.0.0.1").contains("This device") &&
                LocalNetwork.allowed("127.0.0.1") &&
                !LocalNetwork.allowed("127.0.0.2"));

        for (String name : new String[]{"wlan0", "swlan0", "softap0", "ap0",
                "ap_0", "wifi", "eth0", "rndis0", "usb0", "ncm0", "bt-pan",
                "bnep0"}) {
            check(!LocalNetwork.stem(name).isEmpty() && !new LocalNetwork
                    .Found("10.0.0.1", name, true).label().isEmpty(), name);
        }
        for (String name : new String[]{"rmnet0", "rmnet_data1", "tun0",
                "ppp0", "ccmni0", "lo", "dummy0", "wlan0x", "apcli", "p2p0",
                "v4-wlan0", ""}) {
            check(LocalNetwork.stem(name).isEmpty(), name);
        }
        java.util.List<LocalNetwork.Found> all = Arrays.asList(
                new LocalNetwork.Found("127.0.0.1", "lo", false),
                new LocalNetwork.Found("192.168.1.20", "wlan0", true),
                new LocalNetwork.Found("10.8.0.2", "tun0", false),
                new LocalNetwork.Found("192.168.49.1", "ap0", true),
                new LocalNetwork.Found("192.168.49.1", "ap1", true),
                new LocalNetwork.Found("203.0.113.5", "eth0", true));
        java.util.List<LocalNetwork.Found> choices =
                LocalNetwork.choices(all);
        check(choices.size() == 1 && choices.get(0).address.equals(
                "192.168.1.20") && choices.get(0).label().equals("Wi-Fi"));
        check(LocalNetwork.refusal(all, "127.0.0.1").isEmpty() &&
                LocalNetwork.refusal(all, "192.168.1.20").isEmpty() &&
                LocalNetwork.refusal(all, "192.168.1.21").equals(
                        "LAN_ADDRESS_MISSING") &&
                LocalNetwork.refusal(all, "10.8.0.2").equals(
                        "LAN_INTERFACE_REFUSED") &&
                LocalNetwork.refusal(all, "192.168.49.1").equals(
                        "LAN_ADDRESS_AMBIGUOUS"));
        for (String code : new String[]{"LAN_ADDRESS_MISSING",
                "LAN_INTERFACE_REFUSED", "LAN_ADDRESS_AMBIGUOUS",
                "LAN_ADDRESS_INVALID", "LAN_INTERFACES_UNREADABLE"}) {
            check(FailureHints.hint(code).contains(
                    "Realm Network Settings"), code);
        }
        LocalNetwork.read();

        Path libs = tmp.resolve("network-libs");
        Files.createDirectories(libs);
        CompanionLayout layout = new CompanionLayout(
                tmp.resolve("network-files"));
        layout.ensureLayout();
        CompanionSettings local = CompanionSettings.defaults();
        local.save(layout.settingsFile());
        byte[] untouched = Files.readAllBytes(layout.settingsFile());
        check(!new String(untouched, StandardCharsets.UTF_8).contains(
                "network"), "a server for this device: file as ever");
        String lanAddress = "192.168.1.20";
        CompanionSettings lan = local.withNetwork(
                CompanionSettings.MODE_LAN, lanAddress);
        check(CompanionSettings.backendChanged(local, lan) &&
                lan.realmlist().equals(lanAddress) &&
                lan.withGamePorts(3725, 8086).realmlist().equals(
                        lanAddress + ":3725") &&
                local.realmlist().equals("127.0.0.1") &&
                lan.withNetwork(CompanionSettings.MODE_LOCAL, lanAddress)
                        .toMap().equals(local.toMap()));
        check(!lan.diagnosticsSummary().contains(lanAddress) &&
                lan.diagnosticsSummary().endsWith("network_mode=lan"));
        lan.save(layout.settingsFile());
        check(CompanionSettings.load(layout).toMap().equals(lan.toMap()) &&
                !CompanionSettings.load(layout).thisDeviceOnly());
        String saved = Files.readString(layout.settingsFile());
        for (String[] change : new String[][]{
                {"network_mode=lan", "network_mode=internet"},
                {"network_mode=lan", "network_mode=local"},
                {"network_mode=lan\n", ""},
                {"=" + lanAddress, "=0.0.0.0"},
                {"=" + lanAddress, "=127.0.0.1"},
                {"network_address=" + lanAddress + "\n", ""}}) {
            Files.writeString(layout.settingsFile(),
                    saved.replace(change[0], change[1]));
            expectFail(() -> CompanionSettings.load(layout),
                    "CONFIG_INVALID network_address");
        }
        local.save(layout.settingsFile());
        check(Arrays.equals(untouched,
                Files.readAllBytes(layout.settingsFile())));
        expectFail(() -> local.withNetwork(CompanionSettings.MODE_CUSTOM,
                "8.8.8.8"), "CONFIG_INVALID network_address");
        check(!BackendConfig.create(layout, libs, local).render().contains(
                "bind_address") && BackendConfig.create(layout, libs, lan)
                .render().contains("\nbind_address=" + lanAddress + "\n"));

        // The whole change, there and back.
        writePortMarker(layout);
        writePortConfigs(layout.configDir(), 3724, 8085, "\"127.0.0.1\"");
        BackendConfig.create(layout, libs, local).write(
                layout.backendConfig());
        FakeRealm realm = new FakeRealm(8085, "127.0.0.1");
        PortSync.SettingsWriter writer = settings -> settings.save(
                layout.settingsFile());
        String atHome = endpoint(layout, realm);
        PortSync.apply(layout, local, lan, libs, realm, writer);
        String atLan = endpoint(layout, realm);
        check(atLan.equals("3724 \"" + lanAddress + "\" 8085 \"" +
                lanAddress + "\" auth_port=3724 bind_address=" + lanAddress +
                " world_port=8085 " + lanAddress + ":8085"), atLan);
        CompanionSettings custom = lan.withNetwork(
                CompanionSettings.MODE_CUSTOM, lanAddress);
        PortSync.apply(layout, lan, custom, libs, realm, writer);
        check(realm.calls == 1 && CompanionSettings.load(layout)
                .networkMode().equals("custom"), "the same address");
        check(!PortSync.adoptRestored(layout, custom, libs, realm));
        // Other ports keep the address.
        CompanionSettings moved = custom.withGamePorts(3725, 8086);
        PortSync.apply(layout, custom, moved, libs, realm, writer);
        check(endpoint(layout, realm).equals(atLan.replace("3724", "3725")
                .replace("8085", "8086")), endpoint(layout, realm));
        PortSync.apply(layout, moved, local, libs, realm, writer);
        check(endpoint(layout, realm).equals(atHome) && Arrays.equals(
                untouched, Files.readAllBytes(layout.settingsFile())),
                "nothing of it is left");

        // A refusal of the database takes everything back.
        FakeRealm refusing = new FakeRealm(8085, "127.0.0.1") {
            @Override
            public void setAddress(int oldPort, int newPort, String to)
                    throws IOException {
                if (!"127.0.0.1".equals(to)) {
                    throw new IOException("REALMLIST_ADDRESS_SYNC_FAILED");
                }
                super.setAddress(oldPort, newPort, to);
            }
        };
        expectFail(() -> PortSync.apply(layout, local, lan, libs, refusing,
                writer), "REALMLIST_ADDRESS_SYNC_FAILED");
        check(endpoint(layout, refusing).equals(atHome) && Arrays.equals(
                untouched, Files.readAllBytes(layout.settingsFile())));

        // Cut off anywhere: the settings decide, and all follow them.
        CompanionSettings both = lan.withGamePorts(3725, 8086);
        String atBoth = atLan.replace("3724", "3725").replace("8085", "8086");
        for (CompanionSettings[] way : new CompanionSettings[][]{
                {local, lan}, {lan, local}, {local, both}, {both, local},
                {lan, both}, {lan, lan.withNetwork("lan", "10.0.0.5")}}) {
            for (int done = 0; done < 32; done++) {
                CompanionSettings from = way[0];
                CompanionSettings to = way[1];
                from.save(layout.settingsFile());
                writePortConfigs(layout.configDir(), from.authPort,
                        from.worldPort, "\"" + from.networkAddress() + "\"");
                BackendConfig.create(layout, libs, from).write(
                        layout.backendConfig());
                FakeRealm row = new FakeRealm(from.worldPort,
                        from.networkAddress());
                String before = endpoint(layout, row);
                byte[] auth = Files.readAllBytes(layout.configDir().resolve(
                        "authserver.conf"));
                byte[] world = Files.readAllBytes(layout.configDir().resolve(
                        "worldserver.conf"));
                boolean killed = false;
                try {
                    PortSync.apply(layout, from, to, libs, row, ready -> {
                        throw new Error("killed");
                    });
                } catch (Error exc) {
                    killed = "killed".equals(exc.getMessage());
                }
                check(killed && PortSync.hasPending(layout) &&
                        CompanionSettings.load(layout).toMap().equals(
                                from.toMap()), "cut off before the settings");
                String after = endpoint(layout, row).replace(" pending", "");
                if ((done & 1) != 0) {
                    Files.write(layout.configDir().resolve(
                            "authserver.conf"), auth);
                }
                if ((done & 2) != 0) {
                    Files.write(layout.configDir().resolve(
                            "worldserver.conf"), world);
                }
                if ((done & 4) != 0) {
                    BackendConfig.create(layout, libs, from).write(
                            layout.backendConfig());
                }
                if ((done & 8) != 0) {
                    row.port = from.worldPort;
                    row.address = from.networkAddress();
                }
                boolean forward = (done & 16) != 0;
                if (forward) {
                    to.save(layout.settingsFile());
                }
                expectFail(() -> PortSync.apply(layout, from, to, libs, row,
                        writer), "PORT_SYNC_PENDING");
                PortSync.recover(layout, CompanionSettings.load(layout),
                        libs, row);
                check(endpoint(layout, row).equals(forward ? after : before),
                        done + " " + endpoint(layout, row) + " / " +
                                (forward ? after : before));
                check(forward ? after.contains(to.networkAddress() + ":" +
                        to.worldPort) : before.contains(
                        from.networkAddress() + ":" + from.worldPort));
            }
        }
        check(atBoth.contains("3725"));

        // A backup brings another address; the settings of here count.
        for (CompanionSettings own : new CompanionSettings[]{local, lan}) {
            own.save(layout.settingsFile());
            writePortConfigs(layout.configDir(), 3724, 8085,
                    "\"10.1.1.1\"");
            FakeRealm row = new FakeRealm(8085, "10.1.1.1");
            check(PortSync.adoptRestored(layout, own, libs, row) &&
                    endpoint(layout, row).equals(own == lan ? atLan :
                            atHome), endpoint(layout, row));
        }
        // A start that read its settings before the owner changed them does
        // not bring the former address back.
        local.save(layout.settingsFile());
        writePortConfigs(layout.configDir(), 3724, 8085, "\"127.0.0.1\"");
        BackendConfig.create(layout, libs, local).write(
                layout.backendConfig());
        FakeRealm closed = new FakeRealm(8085, "127.0.0.1");
        String now = endpoint(layout, closed);
        expectFail(() -> PortSync.adoptRestored(layout, lan, libs, closed),
                "SETTINGS_CHANGED_MEANWHILE");
        check(now.equals(endpoint(layout, closed)) && closed.calls == 0);
        check(FailureHints.hint("SETTINGS_CHANGED_MEANWHILE").contains(
                "Start it again"));
        // Without saved settings the server is for this device again.
        writePortConfigs(layout.configDir(), 3724, 8085, "\"10.1.1.1\"");
        Files.delete(layout.settingsFile());
        check(CompanionSettings.load(layout).thisDeviceOnly());
        // Files that do not agree, or listen everywhere, are not guessed at.
        for (String odd : new String[]{"\"0.0.0.0\"", "10.1.1.1", "\"\"",
                "\"10.1.1.1\"\nBindIP = \"10.1.1.1\""}) {
            writePortConfigs(layout.configDir(), 3724, 8085, odd);
            expectFail(() -> PortSync.adoptRestored(layout, local, libs,
                    realm), "UNEXPECTED_ENDPOINT");
        }
        writePortConfigs(layout.configDir(), 3724, 8085, "\"127.0.0.1\"");
        Files.writeString(layout.configDir().resolve("worldserver.conf"),
                "WorldServerPort = 8085\nBindIP = \"10.1.1.1\"\n");
        expectFail(() -> PortSync.adoptRestored(layout, local, libs, realm),
                "UNEXPECTED_ENDPOINT");
        String apart = endpoint(layout, realm);
        for (CompanionSettings to : new CompanionSettings[]{lan,
                local.withGamePorts(3725, 8086)}) {
            expectFail(() -> PortSync.apply(layout, local, to, libs, realm,
                    writer), "UNEXPECTED_ENDPOINT");
        }
        check(apart.equals(endpoint(layout, realm)), "nothing was changed");
        // Also if one of the files has the new address already.
        Files.writeString(layout.configDir().resolve("worldserver.conf"),
                "WorldServerPort = 8085\nBindIP = \"" + lanAddress + "\"\n");
        apart = endpoint(layout, realm);
        expectFail(() -> PortSync.apply(layout, local, lan, libs, realm,
                writer), "UNEXPECTED_ENDPOINT");
        check(apart.equals(endpoint(layout, realm)), "nothing was guessed");
        // The hold on the stopped server is gone: nothing is changed.
        writePortConfigs(layout.configDir(), 3724, 8085, "\"127.0.0.1\"");
        local.save(layout.settingsFile());
        FakeRealm later = new FakeRealm(8085, "127.0.0.1");
        String stopped = endpoint(layout, later);
        StoppedHold hold = StoppedHold.acquire(holdHelper(tmp,
                "echo COMPANION_STOPPED_HELD; cat > /dev/null"),
                layout.backendConfig());
        hold.close();
        expectFail(() -> PortSync.moveTo(layout, lan, libs, later, hold),
                "RUNTIME_HOLD_LOST");
        expectFail(() -> PortSync.moveTo(layout, lan, libs, later, null),
                "PORT_SYNC_ARGUMENT_NULL");
        check(stopped.equals(endpoint(layout, later)) && later.calls == 0 &&
                CompanionSettings.load(layout).thisDeviceOnly());
        Files.delete(layout.settingsFile());
        // Windows line ends, spacing and comments stay.
        Files.writeString(layout.configDir().resolve("authserver.conf"),
                "# a\r\nRealmServerPort=3724\r\nBindIP =\"127.0.0.1\"\r\n");
        writeFile(layout.configDir().resolve("worldserver.conf"),
                "WorldServerPort = 8085\nBindIP = \"127.0.0.1\"\n\n#z"
                        .getBytes(StandardCharsets.UTF_8));
        PortSync.apply(layout, local, lan, libs,
                new FakeRealm(8085, "127.0.0.1"), writer);
        check(Files.readString(layout.configDir().resolve("authserver.conf"))
                .equals("# a\r\nRealmServerPort=3724\r\nBindIP =\"" +
                        lanAddress + "\"\r\n") &&
                Files.readString(layout.configDir().resolve(
                        "worldserver.conf")).equals("WorldServerPort = 8085" +
                        "\nBindIP = \"" + lanAddress + "\"\n\n#z"));
        assertions++;
    }

    private static void testFailureRecord(Path tmp) throws Exception {
        Path dir = tmp.resolve("failure-record");
        Files.createDirectories(dir);
        FailureRecord record = FailureRecord.fromMessage(
                "Start failed: RECOVERY_DB_IN_USE" +
                        "[stage=lease_flock errno=EWOULDBLOCK]",
                1700000000000L);
        check("RECOVERY_DB_IN_USE".equals(record.code()));
        check("[stage=lease_flock errno=EWOULDBLOCK]".equals(record.detail()));
        check("RECOVERY_DB_IN_USE[stage=lease_flock errno=EWOULDBLOCK]"
                .equals(record.diagnosticValue()));
        FailureRecord nullRecord = FailureRecord.fromMessage(null, 10L);
        check(!nullRecord.hasFailure());
        check("".equals(nullRecord.code()) && "".equals(nullRecord.detail()));
        check(!nullRecord.diagnosticValue().contains("null"));
        check(!FailureRecord.fromMessage("", 10L).hasFailure());
        FailureRecord sensitive = FailureRecord.fromMessage(
                "Start failed: BOOT_FAILED password=secret " +
                        "[stage=lease_open errno=EACCES] trailing-value",
                20L);
        check("BOOT_FAILED".equals(sensitive.code()));
        check("[stage=lease_open errno=EACCES]".equals(sensitive.detail()));
        check(!sensitive.diagnosticValue().contains("secret"));
        check(!sensitive.diagnosticValue().contains("trailing"));
        String longDetail = "[stage=" + "a".repeat(200) + "]";
        check("".equals(FailureRecord.create("BOOT_FAILED", longDetail, 30L)
                .detail()));
        check(!FailureRecord.create("lower", "bad", 30L).hasFailure());
        check("".equals(FailureRecord.sanitizeDetail(
                "[stage=x password=secret]")));
        check(record.historicalLabel().contains("previous failure at ") &&
                record.historicalLabel().contains("2023-11-14T22:13:20Z"));
        Path file = FailureRecord.defaultPath(dir);
        check("loa-failure-record/v1".equals(
                record.serialize().split("\n")[0].substring(7)));
        record.store(file);
        FailureRecord loaded = FailureRecord.load(file);
        check(loaded.hasFailure());
        check("RECOVERY_DB_IN_USE".equals(loaded.code()));
        check(record.detail().equals(loaded.detail()));
        check(record.recordedAtMillis() == loaded.recordedAtMillis());
        if (Files.getFileStore(file).supportsFileAttributeView(
                "posix")) {
            check("rw-------".equals(PosixFilePermissions.toString(
                    Files.getPosixFilePermissions(file))));
        }
        FailureRecord newer = FailureRecord.create(
                "RECOVERY_DB_IN_USE",
                "[stage=lease_flock errno=EWOULDBLOCK]", 1700000005000L);
        newer.store(file);
        FailureRecord latest = FailureRecord.load(file);
        check(latest.recordedAtMillis() == 1700000005000L);
        check(latest.timestampUtc().equals("2023-11-14T22:13:25Z"));
        Path link = dir.resolve("link-failure.txt");
        Files.createSymbolicLink(link, file);
        check(!FailureRecord.load(link).hasFailure());
        check(!FailureRecord.parseSerialized(
                "format=loa-failure-record/v1\nrecorded_at_millis=bad\n")
                .hasFailure());
        check(!FailureRecord.parseSerialized(null).hasFailure());
        testFailureChain(dir);
    }

    /** A refused retry must never replace the failure that caused it. */
    private static void testFailureChain(Path dir) throws Exception {
        Path file = dir.resolve("chain.txt");
        for (String code : new String[]{"START_FAILED", "RUNTIME_FAILED",
                "START_TIMEOUT"}) {
            check(!ServerLifecycle.isDeterministicFailure(code));
            FailureRecord first = FailureRecord.fromMessage(
                    "Start failed: " + code +
                            "[stage=start_lock_open errno=EACCES]", 1000L);
            first.withOpen(true).store(file);
            FailureRecord chained = FailureRecord.load(file).followedBy(
                    FailureRecord.fromMessage(
                            "Recovery failed: RECOVERY_NOT_SAFE", 6000L));
            chained.store(file);
            FailureRecord loaded = FailureRecord.load(file);
            check(code.equals(loaded.code()));
            check("[stage=start_lock_open errno=EACCES]".equals(
                    loaded.detail()));
            check("RECOVERY_NOT_SAFE".equals(loaded.retryCode()));
            check(loaded.recordedAtMillis() == 1000L && loaded.isOpen());
            check((code + "[stage=start_lock_open errno=EACCES]" +
                    "; retry RECOVERY_NOT_SAFE").equals(
                    loaded.diagnosticValue()));
            String report = FailureHints.failureReport(loaded);
            check(report.contains("Code: " + loaded.diagnosticValue()));
            check(report.startsWith(FailureHints.userMessage(code)));
            check(report.contains("The automatic retry also failed: " +
                    FailureHints.userMessage("RECOVERY_NOT_SAFE")));
            FailureRecord third = loaded.followedBy(
                    FailureRecord.fromMessage("RECOVERY_BUSY", 9000L));
            check(code.equals(third.code()) &&
                    "RECOVERY_BUSY".equals(third.retryCode()));
            check(!loaded.withOpen(false).isOpen() &&
                    loaded.withOpen(false).hasRetry());
        }
        FailureRecord single = FailureRecord.create("START_FAILED", "", 5L);
        check(!single.followedBy(FailureRecord.create("START_FAILED", "", 9L))
                .hasRetry());
        check(!single.followedBy(FailureRecord.empty()).hasRetry());
        check(!single.followedBy(null).hasRetry());
        check("START_FAILED".equals(FailureRecord.empty().followedBy(single)
                .code()));
        check(!FailureRecord.empty().withOpen(true).isOpen());
        check(!single.isOpen() && !single.serialize().contains("retry_") &&
                !single.serialize().contains("open="));
        FailureRecord hostile = FailureRecord.parseSerialized(
                "format=loa-failure-record/v1\nrecorded_at_millis=5\n" +
                        "code=START_FAILED\ndetail=\n" +
                        "retry_code=password=secret\n" +
                        "retry_detail=/data/secret\nopen=yes\n");
        check(hostile.isOpen() && !hostile.hasRetry());
        check("START_FAILED".equals(hostile.diagnosticValue()));
        check("".equals(FailureHints.failureReport(FailureRecord.empty())));
        check("".equals(FailureHints.failureReport(null)));
        String unknown = FailureHints.failureReport(
                FailureRecord.create("UNKNOWN", "", 5L));
        check(!unknown.isEmpty() && unknown.endsWith("Code: UNKNOWN"));
    }

    private static void testFailureHints() {
        check(FailureHints.hint("AUTH_PORT_IN_USE").contains("Settings"));
        for (String busy : new String[]{
                "DB_ALREADY_RUNNING", "DB_INIT_LOCKED"}) {
            check(FailureHints.hint(busy).contains("Wait a minute") &&
                    !FailureHints.hint(busy).contains("storage"), busy);
        }
        check(FailureHints.hint("GAME_DATA_MISSING").contains("game-data"));
        check(FailureHints.hint("RECOVERY_STATE_LOST").contains(
                "Restart the device, then tap Start server"));
        check(FailureHints.hint("RECOVERY_STATE_LOST").contains(
                "Do not clear app data"));
        for (String code : new String[]{"LISTENER_PROOF_REJECTED",
                "AUTH_LISTENER_BIND_FAILED",
                "WORLD_LISTENER_NOT_TCP_AF_INET"}) {
            check(FailureHints.hint(code).contains("listens only at"), code);
        }
        check(FailureHints.hint("AUTH_LISTENER_REVOKED").contains(
                "Stop and start"));
        check(FailureHints.hint("DB_ALREADY_INITIALIZED").contains("Start server"));
        check(FailureHints.hint("RUNTIME_STATE_UNKNOWN").contains(
                "Refresh status"));
        check(FailureHints.RECOVERY_TAP_MESSAGE.equals(
                FailureHints.hint("SUPERVISOR_IDENTITY_DEAD")));
        check(FailureHints.RECOVERY_TAP_MESSAGE.equals(
                FailureHints.hint("SUPERVISOR_IDENTITY_MISMATCH")));
        check(FailureHints.RECOVERY_TAP_MESSAGE.equals(
                FailureHints.hint("SUPERVISOR_IDENTITY_ZOMBIE")));
        check(FailureHints.RECOVERY_CHECKING_MESSAGE.equals(
                FailureHints.recoveryMessage(true, true)));
        check(FailureHints.RECOVERY_RESTARTING_MESSAGE.equals(
                FailureHints.recoveryMessage(true, false)));
        check(FailureHints.RECOVERY_TAP_MESSAGE.equals(
                FailureHints.recoveryMessage(false, false)));
        check(FailureHints.RECOVERY_TAP_MESSAGE.equals(
                FailureHints.userMessage("Start failed: " +
                        "SUPERVISOR_IDENTITY_DEAD [stage=socket errno=EPERM]")));
        String unknownDisplay = FailureHints.userMessage(
                "Start failed: SOMETHING_NEW [stage=socket errno=EPERM]");
        check(!unknownDisplay.contains("SOMETHING_NEW"));
        check(unknownDisplay.contains("Diagnostics"));
        check(("The server stopped unexpectedly. Checking your data and " +
                "restarting the server\u2026").equals(
                        FailureHints.RECOVERY_CHECKING_MESSAGE));
        check(("The server stopped unexpectedly. Restarting the server\u2026")
                .equals(FailureHints.RECOVERY_RESTARTING_MESSAGE));
        check(("The server stopped unexpectedly. Tap Recover server to " +
                "restart it.").equals(FailureHints.RECOVERY_TAP_MESSAGE));
        check("Retrying server start (2/3) in 10s".equals(
                FailureHints.startRetryNotice(2, 3, 10L)));
        check(("The server stopped unexpectedly in an earlier run. " +
                "Waiting for the current start to finish.").equals(
                        FailureHints.historicalMessage(
                                "SUPERVISOR_IDENTITY_DEAD")));
        check(!FailureHints.historicalMessage("SUPERVISOR_IDENTITY_DEAD")
                .contains("Tap Recover server"));
        check(!FailureHints.hint("SUPERVISOR_IDENTITY_DEAD").contains(
                "notification"));
        check(!FailureHints.hint("RUNTIME_STATE_INVALID").contains(
                "notification"));
        check(FailureHints.hint("RECOVERY_MANUAL_STOP").contains(
                "stopped manually"));
        check(FailureHints.hint("RUNTIME_NOT_STOPPED").contains("Wait until") &&
                !FailureHints.hint("RUNTIME_NOT_STOPPED").contains("backup"));
        check(FailureHints.hint("SOCKET_ACCESS_DENIED").contains(
                "left untouched"));
        check(FailureHints.hint("SOCKET_STATE_AMBIGUOUS").contains(
                "left untouched"));
        check(FailureHints.hint("SOCKET_CHANGED").contains("left untouched"));
        check(FailureHints.hint("SOCKET_TYPE_UNSAFE").contains(
                "left untouched"));
        check(FailureHints.hint("SOCKET_PARENT_UNSAFE").contains(
                "left untouched"));
        check(FailureHints.hint("SOCKET_CLEANUP_FAILED").contains("retry"));
        check(FailureHints.hint("RECOVERY_PENDING_ACTION").contains(
                "Restart the device"));
        check(FailureHints.hint("RECOVERY_PENDING_ACTION").contains(
                "Do not clear app data"));
        check(FailureHints.hint("RECOVERY_BOOT_UNVERIFIED").contains(
                "Restart the device"));
        check(FailureHints.hint("RUNTIME_STOP_PENDING").contains("stopping"));
        check(FailureHints.hint("STOP_UNVERIFIED").contains(
                "Cleanup is unverified"));
        check(FailureHints.hint("RUNTIME_LOCKED").contains("Wait"));
        check(FailureHints.hint("RECOVERY_DB_IN_USE").contains(
                "existing data was not changed"));
        check(FailureHints.hint("EXTRACTION_RUNNING").contains(
                "extraction"));
        check(FailureHints.hint("FOREGROUND_SERVICE_START_FAILED").contains(
                "Keep the app visible"));
        check(FailureHints.hint("EXTRACTION_CHILD_NOT_REAPED").contains(
                "did not stop in time"));
        check(FailureHints.hint("EXPORT_OPEN_FAILED").contains("export location"));
        check(FailureHints.hint("EXPORT_PICKER_UNAVAILABLE").contains(
                "document picker"));
        check(FailureHints.hintFromMessage(
                "START_FAILED failed exit=1 code=AUTH_PORT_IN_USE").equals(
                FailureHints.hint("AUTH_PORT_IN_USE")));
        check(FailureHints.hintFromMessage("no_failure_code").isEmpty());
        check(FailureHints.hint("").isEmpty());
        check(FailureHints.hint("bad code").isEmpty());
        check(FailureHints.hint("SOMETHING_NEW").contains("SOMETHING_NEW"));
        check(FailureHints.hint("INVALID_ACCOUNT_USERNAME").contains(
                "1-16"));
        check(FailureHints.hint("INVALID_ACCOUNT_PASSWORD").contains(
                "never logged"));
        check(FailureHints.hint("ACCOUNT_EXISTS").contains("already exists"));
        check(FailureHints.hint("AUTH_SCHEMA_IMPORT_FAILED").contains("schema"));
        check(FailureHints.hint("DB_NOT_RUNNING").contains("Start the server"));
        check(FailureHints.hint("DB_NOT_INITIALIZED").contains("Initialize"));
        check(FailureHints.hint("WORLD_ALREADY_POPULATED").contains(
                "never overwritten"));
        check(FailureHints.hint("WORLD_SQL_CHANGED").contains("same package"));
        check(FailureHints.hint("DB_PACKAGE_ENTRY_INVALID").contains(
                "owner-supplied"));
        check(FailureHints.hint("DB_PACKAGE_TOO_LARGE").contains("2 GiB"));
        check(FailureHints.hint("MMAP_COVERAGE_SIDECAR_INVALID").contains(
                "incomplete map tiles"));
        check(FailureHints.hintFromMessage(
                "ACCOUNT_CREATE_FAILED failed exit=1 code=ACCOUNT_EXISTS")
                .equals(FailureHints.hint("ACCOUNT_EXISTS")));
        assertions++;
    }

    private static void testDatabasePackage(Path tmp) throws Exception {
        check(DatabasePackage.MAX_BYTES == 2147483648L);
        Path pkgDir = tmp.resolve("db-package-dir");
        String worldText =
                "DROP TABLE IF EXISTS t;\nCREATE TABLE t (id INT);\n";
        byte[] world = worldText.getBytes(StandardCharsets.UTF_8);
        byte[] zip = zipEntries(new String[]{
                "auth.sql", "chars", "characters.sql", "chars2",
                "playerbots.sql", "bots", "world.sql", worldText});
        Path extracted = DatabasePackage.extractWorldSql(
                new ByteArrayInputStream(zip), pkgDir, null);
        check(extracted.equals(pkgDir.resolve(DatabasePackage.WORLD_SQL_NAME)));
        check(Arrays.equals(Files.readAllBytes(extracted), world));
        check(FileModes.MODE_0600.equals(
                Files.getPosixFilePermissions(extracted)));
        check(Files.list(pkgDir).count() == 1);
        byte[] replacement = "CREATE TABLE replacement (id INT);\n"
                .getBytes(StandardCharsets.UTF_8);
        Path replaced = DatabasePackage.extractWorldSql(
                new ByteArrayInputStream(zipEntries(new String[]{
                        "world.sql", "CREATE TABLE replacement (id INT);\n"})),
                pkgDir, null);
        check(replaced.equals(extracted));
        check(Arrays.equals(Files.readAllBytes(extracted), replacement));
        check(Files.list(pkgDir).count() == 1);
        expectFail(() -> DatabasePackage.extractWorldSql(
                null, pkgDir, null), "DB_PACKAGE_ARGUMENT_NULL");
        expectFail(() -> DatabasePackage.extractWorldSql(
                new ByteArrayInputStream(zip), null, null),
                "DB_PACKAGE_ARGUMENT_NULL");
        Path notDir = tmp.resolve("db-package-file");
        Files.writeString(notDir, "x");
        expectFail(() -> DatabasePackage.extractWorldSql(
                new ByteArrayInputStream(zip), notDir, null),
                "DB_PACKAGE_DIR_UNSAFE");
        Path linkDir = tmp.resolve("db-package-link");
        Files.createSymbolicLink(linkDir, pkgDir);
        expectFail(() -> DatabasePackage.extractWorldSql(
                new ByteArrayInputStream(zip), linkDir, null),
                "DB_PACKAGE_DIR_UNSAFE");
        expectFail(() -> DatabasePackage.extractWorldSql(
                new ByteArrayInputStream(zipEntries(new String[]{
                        "auth.sql", "chars"})),
                tmp.resolve("db-package-missing"), null),
                "DB_PACKAGE_WORLD_MISSING");
        expectFail(() -> DatabasePackage.extractWorldSql(
                new ByteArrayInputStream(zipEntries(new String[]{})),
                tmp.resolve("db-package-empty"), null), "DB_PACKAGE_EMPTY");
        expectFail(() -> DatabasePackage.extractWorldSql(
                new ByteArrayInputStream(zipEntries(new String[]{
                        "world.sql", "x", "extra.sql", "y"})),
                tmp.resolve("db-package-extra"), null),
                "DB_PACKAGE_ENTRY_INVALID");
        expectFail(() -> DatabasePackage.extractWorldSql(
                new ByteArrayInputStream(zipEntries(new String[]{
                        "../world.sql", "x"})),
                tmp.resolve("db-package-traversal"), null),
                "DB_PACKAGE_ENTRY_INVALID");
        expectFail(() -> DatabasePackage.extractWorldSql(
                new ByteArrayInputStream(zipEntriesRaw(new String[]{
                        "world.sql", "one", "world.sql", "two"})),
                tmp.resolve("db-package-duplicate"), null),
                "DB_PACKAGE_DUPLICATE");
        expectFail(() -> DatabasePackage.extractWorldSql(
                new ByteArrayInputStream(zipEntries(new String[]{
                        "world.sql", ""})),
                tmp.resolve("db-package-empty-world"), null),
                "DB_PACKAGE_WORLD_EMPTY");

        // An import that was killed leaves its partial file behind.
        Path killed = tmp.resolve("db-package-killed");
        Files.createDirectories(killed);
        Files.setPosixFilePermissions(killed,
                PosixFilePermissions.fromString("rwx------"));
        Path kept = tmp.resolve("db-package-kept");
        Files.writeString(kept, "kept");
        Files.writeString(killed.resolve(".world-sql.1.tmp"), "partial");
        Files.writeString(killed.resolve(DatabasePackage.WORLD_SQL_NAME),
                "old");
        Files.createSymbolicLink(killed.resolve(".world-sql.2.tmp"), kept);
        Files.writeString(killed.resolve("other.tmp"), "other");
        final long[] seen = new long[2];
        DatabasePackage.extractWorldSql(new ByteArrayInputStream(zip), killed,
                read -> {
                    check(read >= seen[0]);
                    seen[0] = read;
                    if (seen[1]++ == 0L) {
                        // The complete one may still be needed.
                        check(!Files.exists(killed.resolve(
                                ".world-sql.1.tmp")) && Files.exists(
                                killed.resolve(DatabasePackage
                                        .WORLD_SQL_NAME)));
                    }
                });
        check(seen[1] >= 4L && seen[0] > 0L && seen[0] <= zip.length);
        check("kept".equals(Files.readString(kept)) && Files.isSymbolicLink(
                killed.resolve(".world-sql.2.tmp")) && Files.exists(
                killed.resolve("other.tmp")));
        check(Arrays.equals(Files.readAllBytes(killed.resolve(
                DatabasePackage.WORLD_SQL_NAME)), world));

        Path stopped = tmp.resolve("db-package-stopped");
        expectFail(() -> DatabasePackage.extractWorldSql(
                new ByteArrayInputStream(zip), stopped, read -> {
                    throw new IOException("IMPORT_CANCELLED");
                }), "IMPORT_CANCELLED");
        try (java.util.stream.Stream<Path> left = Files.list(stopped)) {
            check(left.count() == 0L);
        }
        assertions++;
    }

    private static byte[] zipEntries(String[] nameData)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes,
                StandardCharsets.UTF_8)) {
            for (int i = 0; i < nameData.length; i += 2) {
                zip.putNextEntry(new ZipEntry(nameData[i]));
                zip.write(nameData[i + 1].getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] zipEntriesRaw(String[] nameData)
            throws IOException {
        java.io.ByteArrayOutputStream body = new ByteArrayOutputStream();
        java.io.ByteArrayOutputStream central = new ByteArrayOutputStream();
        int count = 0;
        for (int i = 0; i < nameData.length; i += 2) {
            byte[] name = nameData[i].getBytes(StandardCharsets.UTF_8);
            byte[] data = nameData[i + 1].getBytes(StandardCharsets.UTF_8);
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            crc.update(data);
            int offset = body.size();
            java.nio.ByteBuffer local = java.nio.ByteBuffer.allocate(
                            30 + name.length)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            local.putInt(0x04034b50).putShort((short) 20)
                    .putShort((short) 0x0800).putShort((short) 0)
                    .putShort((short) 0).putShort((short) 0)
                    .putInt((int) crc.getValue()).putInt(data.length)
                    .putInt(data.length).putShort((short) name.length)
                    .putShort((short) 0).put(name);
            body.write(local.array());
            body.write(data);
            java.nio.ByteBuffer cd = java.nio.ByteBuffer.allocate(
                            46 + name.length)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            cd.putInt(0x02014b50).putShort((short) 20)
                    .putShort((short) 20).putShort((short) 0x0800)
                    .putShort((short) 0).putShort((short) 0)
                    .putShort((short) 0).putInt((int) crc.getValue())
                    .putInt(data.length).putInt(data.length)
                    .putShort((short) name.length).putShort((short) 0)
                    .putShort((short) 0).putShort((short) 0)
                    .putShort((short) 0).putInt(0).putInt(offset)
                    .put(name);
            central.write(cd.array());
            count++;
        }
        int centralOffset = body.size();
        body.write(central.toByteArray());
        java.nio.ByteBuffer eocd = java.nio.ByteBuffer.allocate(22)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        eocd.putInt(0x06054b50).putShort((short) 0).putShort((short) 0)
                .putShort((short) count).putShort((short) count)
                .putInt(central.size()).putInt(centralOffset)
                .putShort((short) 0);
        body.write(eocd.array());
        return body.toByteArray();
    }

    private static void testRuntimeAssets(Path tmp) throws Exception {
        RuntimeFixture fixture = runtimeFixture();
        MemoryAssetSource source = fixture.source();
        Path runtime = tmp.resolve("runtime-assets");
        AssetListener listener = new AssetListener();
        RuntimeAssets.Result first = RuntimeAssets.extract(source, runtime,
                RuntimeAssets.Limits.DEFAULT, listener);
        check(first.totalFiles == RUNTIME_FIXTURE_FILES.length);
        check(first.written == first.totalFiles && first.skipped == 0);
        check(!first.cancelled && first.reset);
        check(first.completed == first.totalFiles);
        check(first.copiedBytes == first.totalBytes);
        check(first.manifestSha256.equals(
                sha256Bytes(fixture.manifestBytes)));
        expectPerms(runtime, "rwx------");
        expectPerms(runtime.resolve("templates"), "rwx------");
        expectPerms(runtime.resolve("manifest.json"), "rw-------");
        expectPerms(runtime.resolve(".runtime-state"), "rw-------");
        for (String path : RUNTIME_FIXTURE_FILES) {
            Path local = runtime.resolve(path);
            check(Files.isRegularFile(local));
            check(Arrays.equals(Files.readAllBytes(local),
                    fixtureBytes(fixture, path)));
            expectPerms(local, "rw-------");
        }
        check(!Files.exists(runtime.resolve("lib")));
        check(Arrays.equals(Files.readAllBytes(runtime.resolve("manifest.json")),
                fixture.manifestBytes));
        assertNoRuntimeTemp(runtime);

        int opensAfterFirst = source.opens;
        RuntimeAssets.Result second = RuntimeAssets.extract(source, runtime);
        check(!second.reset && !second.cancelled);
        check(second.written == 0);
        check(second.skipped == first.totalFiles);
        check(source.opens == opensAfterFirst + 1);

        Path corruptPath = runtime.resolve("share/mariadb/bootstrap.sql");
        Files.write(corruptPath, "corrupt".getBytes(StandardCharsets.UTF_8));
        Path missingPath = runtime.resolve("sql/base/auth.sql");
        Files.delete(missingPath);
        Path staleTemp = runtime.resolve("templates/.tmp-stale.tmp");
        Files.write(staleTemp, new byte[]{1});
        MemoryAssetSource repairSource = fixture.source();
        RuntimeAssets.Result repaired = RuntimeAssets.extract(repairSource,
                runtime);
        check(!repaired.reset && repaired.written == 2);
        check(repaired.skipped == first.totalFiles - 2);
        check(Arrays.equals(Files.readAllBytes(corruptPath),
                fixtureBytes(fixture, "share/mariadb/bootstrap.sql")));
        check(Arrays.equals(Files.readAllBytes(missingPath),
                fixtureBytes(fixture, "sql/base/auth.sql")));
        check(!Files.exists(staleTemp));
        check(repairSource.opens == 3);
        assertNoRuntimeTemp(runtime);

        Path localManifest = runtime.resolve("manifest.json");
        Files.write(localManifest, "bad".getBytes(StandardCharsets.UTF_8));
        RuntimeAssets.Result manifestRepair = RuntimeAssets.extract(
                fixture.source(), runtime);
        check(!manifestRepair.reset && manifestRepair.written == 0);
        check(Arrays.equals(Files.readAllBytes(localManifest),
                fixture.manifestBytes));

        Path unexpected = runtime.resolve("extra.txt");
        Files.write(unexpected, "unexpected".getBytes(StandardCharsets.UTF_8));
        expectFail(() -> RuntimeAssets.extract(fixture.source(), runtime),
                "RUNTIME_UNEXPECTED_FILE");
        Files.delete(unexpected);

        Path outside = tmp.resolve("runtime-outside.txt");
        Files.write(outside, "outside".getBytes(StandardCharsets.UTF_8));
        Path symlinkFile = runtime.resolve("templates/link.conf");
        Files.createSymbolicLink(symlinkFile, outside);
        expectFail(() -> RuntimeAssets.extract(fixture.source(), runtime),
                "RUNTIME_SYMLINK");
        Files.delete(symlinkFile);
        check(readText(outside).equals("outside"));

        Path rootLink = tmp.resolve("runtime-link");
        Files.createSymbolicLink(rootLink, runtime);
        expectFail(() -> RuntimeAssets.extract(fixture.source(), rootLink),
                "RUNTIME_ROOT_SYMLINK");
        Path rootFile = tmp.resolve("runtime-file");
        Files.write(rootFile, new byte[]{1});
        expectFail(() -> RuntimeAssets.extract(fixture.source(), rootFile),
                "RUNTIME_ROOT_NOT_DIRECTORY");

        Path stateLinkDir = tmp.resolve("runtime-state-link");
        RuntimeAssets.extract(fixture.source(), stateLinkDir);
        Path stateFile = stateLinkDir.resolve(".runtime-state");
        Files.delete(stateFile);
        Files.createSymbolicLink(stateFile, outside);
        expectFail(() -> RuntimeAssets.extract(fixture.source(), stateLinkDir),
                "RUNTIME_STATE_SYMLINK");
        check(readText(outside).equals("outside"));

        Path junkRoot = tmp.resolve("runtime-junk");
        Files.createDirectories(junkRoot);
        Files.write(junkRoot.resolve("junk.txt"),
                new byte[]{1, 2, 3});
        RuntimeAssets.Result junkResult = RuntimeAssets.extract(
                fixture.source(), junkRoot);
        check(junkResult.reset && junkResult.written == first.totalFiles);
        check(!Files.exists(junkRoot.resolve("junk.txt")));

        Path cancelDir = tmp.resolve("runtime-cancel");
        AssetListener cancelListener = new AssetListener();
        cancelListener.cancelAfterCompleted = 2;
        RuntimeAssets.Result cancelled = RuntimeAssets.extract(
                fixture.source(), cancelDir, RuntimeAssets.Limits.DEFAULT,
                cancelListener);
        check(cancelled.cancelled && cancelled.completed == 2);
        check(!Files.exists(cancelDir.resolve("manifest.json")));
        check(Files.isRegularFile(cancelDir.resolve(".runtime-state")));
        assertNoRuntimeTemp(cancelDir);
        RuntimeAssets.Result resumed = RuntimeAssets.extract(
                fixture.source(), cancelDir);
        check(!resumed.cancelled && !resumed.reset);
        check(resumed.skipped == 2);
        check(resumed.written == first.totalFiles - 2);
        check(resumed.completed == first.totalFiles);

        Path midCancelDir = tmp.resolve("runtime-cancel-mid");
        MemoryAssetSource midSource = fixture.source();
        AssetListener midListener = new AssetListener();
        midSource.flipPath = "sql/base/auth.sql";
        midSource.flipListener = midListener;
        RuntimeAssets.Result midCancelled = RuntimeAssets.extract(midSource,
                midCancelDir, RuntimeAssets.Limits.DEFAULT, midListener);
        check(midCancelled.cancelled);
        check(!Files.exists(midCancelDir.resolve("sql/base/auth.sql")));
        check(!Files.exists(midCancelDir.resolve("manifest.json")));
        assertNoRuntimeTemp(midCancelDir);
        RuntimeAssets.Result midResume = RuntimeAssets.extract(
                fixture.source(), midCancelDir);
        check(!midResume.cancelled && midResume.completed == first.totalFiles);
        check(Arrays.equals(
                Files.readAllBytes(midCancelDir.resolve("sql/base/auth.sql")),
                fixtureBytes(fixture, "sql/base/auth.sql")));

        RuntimeFixture old = runtimeFixture();
        old.all.put("sql/base/olddir/old.sql",
                "old-only".getBytes(StandardCharsets.UTF_8));
        old.refreshManifest();
        Path upgradeRoot = tmp.resolve("runtime-upgrade");
        RuntimeAssets.Result oldResult = RuntimeAssets.extract(old.source(),
                upgradeRoot);
        check(oldResult.reset && oldResult.written ==
                old.all.size() - RUNTIME_ARTIFACTS.length);

        RuntimeFixture upgrade = runtimeFixture();
        upgrade.all.remove("licenses/MariaDB-COPYING");
        upgrade.all.put("sql/base/extra.sql",
                "new".getBytes(StandardCharsets.UTF_8));
        upgrade.all.put("share/mariadb/bootstrap.sql",
                "upgraded-bootstrap".getBytes(StandardCharsets.UTF_8));
        upgrade.refreshManifest();
        RuntimeAssets.Result upgraded = RuntimeAssets.extract(
                upgrade.source(), upgradeRoot);
        check(upgraded.reset && !upgraded.cancelled);
        check(upgraded.written == upgrade.all.size() - RUNTIME_ARTIFACTS.length);
        check(upgraded.skipped == 0);
        check(!Files.exists(upgradeRoot.resolve("licenses/MariaDB-COPYING")));
        check(!Files.exists(upgradeRoot.resolve("sql/base/olddir")));
        check(Arrays.equals(
                Files.readAllBytes(upgradeRoot.resolve("sql/base/extra.sql")),
                upgrade.all.get("sql/base/extra.sql")));
        check(Arrays.equals(
                Files.readAllBytes(
                        upgradeRoot.resolve("share/mariadb/bootstrap.sql")),
                upgrade.all.get("share/mariadb/bootstrap.sql")));
        check(upgraded.manifestSha256.equals(
                sha256Bytes(upgrade.manifestBytes)));
        check(regularFiles(upgradeRoot).equals(expectedRuntimeFiles(upgrade)));

        RuntimeAssets.Result downgraded = RuntimeAssets.extract(old.source(),
                upgradeRoot);
        check(downgraded.reset && !downgraded.cancelled);
        check(downgraded.written == old.all.size() - RUNTIME_ARTIFACTS.length);
        check(!Files.exists(upgradeRoot.resolve("sql/base/extra.sql")));
        check(Files.exists(upgradeRoot.resolve("sql/base/olddir/old.sql")));
        check(Arrays.equals(
                Files.readAllBytes(
                        upgradeRoot.resolve("share/mariadb/bootstrap.sql")),
                old.all.get("share/mariadb/bootstrap.sql")));
        check(regularFiles(upgradeRoot).equals(expectedRuntimeFiles(old)));

        Path elfRoot = tmp.resolve("runtime-elf");
        RuntimeFixture elf = runtimeFixture();
        elf.all.put("sql/base/auth.sql",
                new byte[]{0x7f, 'E', 'L', 'F', 1, 2, 3, 4});
        elf.refreshManifest();
        expectRuntimeFail(elf.source(), elfRoot, RuntimeAssets.Limits.DEFAULT,
                "RUNTIME_ELF_REJECTED");
        check(!Files.exists(elfRoot.resolve("sql/base/auth.sql")));
        assertNoRuntimeTemp(elfRoot);

        Path concurrentRoot = tmp.resolve("runtime-concurrent");
        MemoryAssetSource concurrentOne = fixture.source();
        concurrentOne.delayMs = 50L;
        MemoryAssetSource concurrentTwo = fixture.source();
        concurrentTwo.delayMs = 50L;
        final RuntimeAssets.Result[] concurrentResults =
                new RuntimeAssets.Result[2];
        final AtomicReference<Throwable> concurrentError =
                new AtomicReference<>();
        Thread firstThread = new Thread(() -> {
            try {
                concurrentResults[0] = RuntimeAssets.extract(concurrentOne,
                        concurrentRoot);
            } catch (Throwable exc) {
                concurrentError.compareAndSet(null, exc);
            }
        });
        Thread secondThread = new Thread(() -> {
            try {
                concurrentResults[1] = RuntimeAssets.extract(concurrentTwo,
                        concurrentRoot);
            } catch (Throwable exc) {
                concurrentError.compareAndSet(null, exc);
            }
        });
        firstThread.start();
        secondThread.start();
        firstThread.join();
        secondThread.join();
        check(concurrentError.get() == null);
        check(concurrentResults[0] != null && concurrentResults[1] != null);
        check(!concurrentResults[0].cancelled &&
                !concurrentResults[1].cancelled);
        boolean oneFresh =
                (concurrentResults[0].reset &&
                 concurrentResults[1].written == 0 &&
                 concurrentResults[1].skipped ==
                         concurrentResults[1].totalFiles) ||
                (concurrentResults[1].reset &&
                 concurrentResults[0].written == 0 &&
                 concurrentResults[0].skipped ==
                         concurrentResults[0].totalFiles);
        check(oneFresh);
        for (String path : RUNTIME_FIXTURE_FILES) {
            check(Arrays.equals(
                    Files.readAllBytes(concurrentRoot.resolve(path)),
                    fixtureBytes(fixture, path)));
        }
        assertNoRuntimeTemp(concurrentRoot);

        Path resetLinkRoot = tmp.resolve("runtime-reset-link");
        Files.createDirectories(resetLinkRoot);
        Path resetLink = resetLinkRoot.resolve("existing");
        Files.createSymbolicLink(resetLink, outside);
        expectRuntimeFail(fixture.source(), resetLinkRoot,
                RuntimeAssets.Limits.DEFAULT, "RUNTIME_SYMLINK");
        check(readText(outside).equals("outside"));
        deleteTree(resetLinkRoot);

        expectFail(() -> RuntimeAssets.extract(null, tmp.resolve("r-null")),
                "RUNTIME_ARGUMENT_NULL");
        expectFail(() -> RuntimeAssets.extract(fixture.source(), null),
                "RUNTIME_ARGUMENT_NULL");
        try {
            new RuntimeAssets.Limits(0, 1, 1);
            throw new AssertionError("expected invalid limits");
        } catch (IllegalArgumentException expected) {
            assertions++;
        }

        String manifestText = new String(fixture.manifestBytes,
                StandardCharsets.UTF_8);
        Path reject = tmp.resolve("runtime-reject");

        MemoryAssetSource bad = fixture.source();
        bad.files.remove("templates/mariadb.cnf.in");
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "SOURCE_MISSING");

        bad = fixture.source();
        bad.extraList.add("sql/base/evil.sql");
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "SOURCE_UNEXPECTED");

        bad = fixture.source();
        bad.extraList.add("manifest.json");
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "SOURCE_DUPLICATE");

        bad = fixture.source();
        bad.extraList.add("../escape");
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "INVALID_PATH");

        bad = fixture.source();
        bad.extraList.add("sql/base/AUTH.sql");
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "SOURCE_CASE_COLLISION");

        bad = fixture.source();
        bad.nullList = true;
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "SOURCE_LIST_NULL");

        bad = fixture.source();
        bad.extraList.add(null);
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "SOURCE_PATH_NULL");

        bad = fixture.source();
        bad.failList = true;
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "SOURCE_LIST_FAILED_TEST");

        bad = fixture.source();
        bad.failOpen = true;
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "SOURCE_OPEN_FAILED_TEST");

        bad = fixture.source();
        bad.nullOpen = true;
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "SOURCE_OPEN_NULL");

        bad = fixture.source();
        setManifest(bad, "{");
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_JSON_INVALID");

        bad = fixture.source();
        setManifest(bad, manifestText.replace(
                "\"schema\":\"loa-android-runtime-stage/v1\"",
                "\"schema\":\"loa-android-runtime-stage/v2\""));
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_SCHEMA_INVALID");

        bad = fixture.source();
        setManifest(bad, manifestText.replace(
                "\"abi\":\"arm64-v8a\"", "\"abi\":\"x86_64\""));
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_ABI_INVALID");

        bad = fixture.source();
        setManifest(bad, manifestText.replace(
                "\"cross_build_only\":true", "\"cross_build_only\":false"));
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_CROSS_BUILD_LABEL_REQUIRED");

        bad = fixture.source();
        setManifest(bad, manifestText.replace(
                "\"file_count\":" + fixture.all.size(),
                "\"file_count\":" + (fixture.all.size() + 1)));
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_FILE_COUNT_MISMATCH");

        bad = fixture.source();
        setManifest(bad, manifestText.replace(
                "\"total_bytes\":" + fixture.totalBytes,
                "\"total_bytes\":" + (fixture.totalBytes + 1)));
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_TOTAL_BYTES_MISMATCH");

        bad = fixture.source();
        setManifest(bad, manifestText.replace(
                "\"path\":\"sql/base/auth.sql\"",
                "\"path\":\"sql/../auth.sql\""));
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "INVALID_PATH");

        bad = fixture.source();
        setManifest(bad, manifestText.replace(
                "\"path\":\"sql/base/auth.sql\"",
                "\"path\":\"/sql/base/auth.sql\""));
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "INVALID_PATH");

        bad = fixture.source();
        setManifest(bad, manifestText.replace(
                "\"path\":\"sql/base/characters.sql\"",
                "\"path\":\"sql/base/auth.sql\""));
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_DUPLICATE_PATH");

        bad = fixture.source();
        setManifest(bad, manifestText.replace(
                "\"path\":\"sql/base/characters.sql\"",
                "\"path\":\"sql/base/AUTH.sql\""));
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_CASE_COLLISION");

        bad = fixture.source();
        setManifest(bad, manifestText.replace(
                "\"path\":\"templates/post-init.sql.in\"",
                "\"path\":\"templates/other.in\""));
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_REQUIRED_FILE_MISSING");

        bad = fixture.source();
        setManifest(bad, manifestText.replace(
                "\"path\":\"sql/updates/world/001.sql\"",
                "\"path\":\"sql/other/001.sql\""));
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_REQUIRED_GROUP_MISSING");

        bad = fixture.source();
        setManifest(bad, manifestText.replace(
                "\"path\":\"lib/arm64-v8a/libmariadbd.so\"",
                "\"path\":\"lib/x86_64/libmariadbd.so\""));
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_LIB_OUTSIDE_ABI");

        bad = fixture.source();
        setManifest(bad, manifestText.replace(
                "\"mariadbd\":{\"path\"",
                "\"mariadbdX\":{\"path\""));
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_ARTIFACTS_INVALID");

        bad = fixture.source();
        int artifactsIndex = manifestText.indexOf("\"artifacts\"");
        int shaIndex = manifestText.indexOf("\"sha256\":\"", artifactsIndex);
        char flip = manifestText.charAt(shaIndex + 10) == '0' ? '1' : '0';
        String artifactBad = manifestText.substring(0, shaIndex + 10) +
                flip + manifestText.substring(shaIndex + 11);
        setManifest(bad, artifactBad);
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_ARTIFACT_MISMATCH");

        bad = fixture.source();
        int filesIndex = manifestText.indexOf("\"files\"");
        int filesShaIndex = manifestText.indexOf("\"sha256\":\"", filesIndex);
        String badShaText = manifestText.substring(0, filesShaIndex + 10) +
                "g" + manifestText.substring(filesShaIndex + 11);
        setManifest(bad, badShaText);
        expectRuntimeFail(bad, reject, RuntimeAssets.Limits.DEFAULT,
                "MANIFEST_SHA256_INVALID");

        Path rejectFs = tmp.resolve("runtime-reject-fs");
        bad = fixture.source();
        bad.putTruncated("share/mariadb/bootstrap.sql");
        expectRuntimeFail(bad, rejectFs, RuntimeAssets.Limits.DEFAULT,
                "SOURCE_SIZE_MISMATCH");

        bad = fixture.source();
        bad.putAppended("share/mariadb/bootstrap.sql");
        expectRuntimeFail(bad, rejectFs, RuntimeAssets.Limits.DEFAULT,
                "SOURCE_SIZE_MISMATCH");

        bad = fixture.source();
        bad.putCorrupted("share/mariadb/bootstrap.sql");
        expectRuntimeFail(bad, rejectFs, RuntimeAssets.Limits.DEFAULT,
                "SOURCE_HASH_MISMATCH");

        bad = fixture.source();
        expectRuntimeFail(bad, reject,
                new RuntimeAssets.Limits(20000,
                        1000000L, 16L),
                "SOURCE_TOO_LARGE");

        bad = fixture.source();
        expectRuntimeFail(bad, reject,
                new RuntimeAssets.Limits(20000, 10L,
                        4L * 1024L * 1024L),
                "MANIFEST_RUNTIME_BYTES_LIMIT");

        bad = fixture.source();
        expectRuntimeFail(bad, reject,
                new RuntimeAssets.Limits(5, 1000000L,
                        4L * 1024L * 1024L),
                "MANIFEST_TOO_MANY_FILES");
        check(!Files.exists(reject));
    }

    private static void assertNoRuntimeTemp(Path root) throws Exception {
        final List<String> bad = new ArrayList<>();
        Files.walk(root).forEach(path -> {
            String name = path.getFileName().toString();
            if (name.startsWith(".tmp-")) {
                bad.add(path.toString());
            }
        });
        check(bad.isEmpty());
    }

    private static Set<String> regularFiles(Path root) throws Exception {
        Set<String> files = new TreeSet<>();
        Files.walk(root).forEach(path -> {
            if (Files.isRegularFile(path,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                Path rel = root.relativize(path);
                StringBuilder out = new StringBuilder();
                for (Path part : rel) {
                    if (out.length() > 0) {
                        out.append('/');
                    }
                    out.append(part.toString());
                }
                files.add(out.toString());
            }
        });
        return files;
    }

    private static Set<String> expectedRuntimeFiles(RuntimeFixture fixture) {
        Set<String> files = new TreeSet<>();
        for (String path : fixture.all.keySet()) {
            if (!path.startsWith("lib/")) {
                files.add(path);
            }
        }
        files.add("manifest.json");
        files.add(".runtime-state");
        return files;
    }

    private static String sha256Bytes(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) {
            hex.append(String.format("%02x", b & 0xff));
        }
        return hex.toString();
    }

    private static void expectRuntimeFail(MemoryAssetSource source, Path dir,
                                          RuntimeAssets.Limits limits,
                                          String expected) throws Exception {
        expectFail(() -> RuntimeAssets.extract(source, dir, limits, null),
                expected);
    }

    private static void expectPerms(Path path, String expected) throws Exception {
        try {
            String actual = PosixFilePermissions.toString(
                    Files.getPosixFilePermissions(path));
            check(expected.equals(actual));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX hosts cannot verify modes.
        }
    }

    private static void expectFail(Action action, String expected) throws Exception {
        try {
            action.run();
        } catch (IOException exc) {
            String message = exc.getMessage() == null ? "" : exc.getMessage();
            if (!message.contains(expected)) {
                throw new AssertionError("expected " + expected +
                        " but got " + message, exc);
            }
            assertions++;
            return;
        }
        throw new AssertionError("expected failure containing " + expected);
    }

    private static void check(boolean condition) {
        check(condition, "check failed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static String sha256(String text) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) {
            hex.append(String.format("%02x", b & 0xff));
        }
        return hex.toString();
    }

    private static void deleteTree(Path root) {
        try {
            Files.walk(root)
                    .sorted(java.util.Comparator.reverseOrder())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                        }
                    });
        } catch (IOException ignored) {
        }
    }
}
