package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class CompanionOperations {
    private static final Duration INIT_TIMEOUT = Duration.ofSeconds(300);
    private static final Duration STAGE_TIMEOUT = Duration.ofMillis(7_000_000);
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(3600);
    private static final Duration PREFLIGHT_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration PUBLISH_TIMEOUT = Duration.ofSeconds(900);
    private static final Duration ACCOUNT_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration BACKUP_TIMEOUT = Duration.ofSeconds(3600);
    private static final Duration WORLD_IMPORT_TIMEOUT = Duration.ofMillis(7_000_000);
    private static final String DB_INIT_MARKER = ".loa-init-complete";

    private CompanionOperations() {
    }

    public static HelperRunner.Result initDatabase(Path dbHelper,
                                                   CompanionLayout layout,
                                                   Path nativeLibDir,
                                                   CompanionSettings settings,
                                                   int playerbotsBots)
            throws IOException {
        HelperRunner.requireExecutable(dbHelper, "DB_HELPER");
        if (layout == null || nativeLibDir == null || settings == null) {
            throw new IOException("INIT_ARGUMENT_NULL");
        }
        if (playerbotsBots < 0 || playerbotsBots > 1000) {
            throw new IOException("INVALID_PLAYERBOTS_BOTS");
        }
        settings.validate();
        layout.ensureLayout();
        layout.requireWithin(layout.dbDataDir());
        Path libs = nativeLibDir.toAbsolutePath().normalize();
        Path mariadbd = libs.resolve("libmariadbd.so");
        Path client = libs.resolve("libmariadb_cli.so");
        HelperRunner.requireExecutable(mariadbd, "MARIADBD");
        HelperRunner.requireExecutable(client, "MARIADB_CLIENT");
        List<String> argv = new ArrayList<>();
        argv.add(dbHelper.toAbsolutePath().normalize().toString());
        argv.add("init");
        argv.add("--runtime-dir");
        argv.add(layout.runtimeDir().toString());
        argv.add("--config-dir");
        argv.add(layout.configDir().toString());
        argv.add("--db-data-dir");
        argv.add(layout.dbDataDir().toString());
        argv.add("--run-dir");
        argv.add(layout.runDir().toString());
        argv.add("--tmp-dir");
        argv.add(layout.dbTmpDir().toString());
        argv.add("--log-dir");
        argv.add(layout.logsDir().toString());
        argv.add("--game-data-dir");
        argv.add(layout.gameDataDir().toString());
        argv.add("--socket");
        argv.add(layout.socketPath().toString());
        argv.add("--native-lib-dir");
        argv.add(libs.toString());
        argv.add("--mariadbd");
        argv.add(mariadbd.toString());
        argv.add("--mariadb-cli");
        argv.add(client.toString());
        argv.add("--auth-port");
        argv.add(Integer.toString(settings.authPort));
        argv.add("--world-port");
        argv.add(Integer.toString(settings.worldPort));
        argv.add("--ready-timeout");
        argv.add("25");
        argv.add("--init-timeout");
        argv.add("60");
        argv.add("--playerbots-bots");
        argv.add(Integer.toString(playerbotsBots));
        return HelperRunner.runProcess(argv, cleanEnv(), INIT_TIMEOUT);
    }

    public static HelperRunner.Result createAccount(Path dbHelper,
                                                    CompanionLayout layout,
                                                    Path nativeLibDir,
                                                    String username,
                                                    String password)
            throws IOException {
        return createAccount(dbHelper, layout, nativeLibDir, username,
                password, false);
    }

    /** Administrator rights only if asked for here, whatever the name is. */
    public static HelperRunner.Result createAccount(Path dbHelper,
                                                    CompanionLayout layout,
                                                    Path nativeLibDir,
                                                    String username,
                                                    String password,
                                                    boolean gameMaster)
            throws IOException {
        HelperRunner.requireExecutable(dbHelper, "DB_HELPER");
        if (layout == null || nativeLibDir == null) {
            throw new IOException("ACCOUNT_ARGUMENT_NULL");
        }
        String normalized = AccountAdmin.normalizeUsername(username);
        AccountAdmin.validatePassword(password);
        layout.ensureLayout();
        Path socket = layout.requireWithin(layout.socketPath());
        Path libs = nativeLibDir.toAbsolutePath().normalize();
        Path client = libs.resolve("libmariadb_cli.so");
        HelperRunner.requireExecutable(client, "MARIADB_CLIENT");
        List<String> argv = new ArrayList<>();
        argv.add(dbHelper.toAbsolutePath().normalize().toString());
        argv.add("account-create");
        argv.add("--config-dir");
        argv.add(layout.configDir().toString());
        argv.add("--run-dir");
        argv.add(layout.runDir().toString());
        argv.add("--mariadb-cli");
        argv.add(client.toString());
        argv.add("--socket");
        argv.add(socket.toString());
        argv.add("--username");
        argv.add(normalized);
        if (gameMaster) {
            argv.add("--role");
            argv.add("gm");
        }
        byte[] stdin = AccountAdmin.passwordStdin(password);
        try {
            return HelperRunner.runProcess(argv, cleanEnv(), ACCOUNT_TIMEOUT, stdin);
        } finally {
            AccountAdmin.wipe(stdin);
        }
    }

    public static HelperRunner.Result accountCount(Path dbHelper,
                                                   CompanionLayout layout,
                                                   Path nativeLibDir)
            throws IOException {
        return askDatabase(dbHelper, layout, nativeLibDir, "account-count");
    }

    /** Asks the running database how it can be reached; starts nothing. */
    public static DatabaseAccess databaseAccess(CompanionLayout layout,
                                                Path nativeLibDir)
            throws IOException {
        HelperRunner.Result result = askDatabase(nativeLibDir.resolve(
                "libcompanion_db.so"), layout, nativeLibDir,
                "database-access");
        if (!result.ok()) {
            throw new IOException("DATABASE_ACCESS_FAILED " +
                    result.redactedSummary());
        }
        return DatabaseAccess.parse(result.stdout);
    }

    private static HelperRunner.Result askDatabase(Path dbHelper,
                                                   CompanionLayout layout,
                                                   Path nativeLibDir,
                                                   String question)
            throws IOException {
        HelperRunner.requireExecutable(dbHelper, "DB_HELPER");
        if (layout == null || nativeLibDir == null) {
            throw new IOException("ACCOUNT_ARGUMENT_NULL");
        }
        layout.ensureLayout();
        Path socket = layout.requireWithin(layout.socketPath());
        Path libs = nativeLibDir.toAbsolutePath().normalize();
        Path client = libs.resolve("libmariadb_cli.so");
        HelperRunner.requireExecutable(client, "MARIADB_CLIENT");
        List<String> argv = new ArrayList<>();
        argv.add(dbHelper.toAbsolutePath().normalize().toString());
        argv.add(question);
        argv.add("--config-dir");
        argv.add(layout.configDir().toString());
        argv.add("--run-dir");
        argv.add(layout.runDir().toString());
        argv.add("--mariadb-cli");
        argv.add(client.toString());
        argv.add("--socket");
        argv.add(socket.toString());
        return HelperRunner.runProcess(argv, cleanEnv(), ACCOUNT_TIMEOUT);
    }

    public static HelperRunner.Result stageGameData(Path dataHelper,
                                                    CompanionLayout layout,
                                                    Path sourceDir)
            throws IOException {
        if (layout == null) {
            throw new IOException("STAGE_ARGUMENT_NULL");
        }
        return stageGameData(dataHelper, layout, sourceDir,
                layout.gameManifest());
    }

    public static HelperRunner.Result stageGameData(Path dataHelper,
                                                    CompanionLayout layout,
                                                    Path sourceDir,
                                                    Path manifestFile)
            throws IOException {
        return stageGameData(dataHelper, layout, sourceDir, manifestFile,
                null, null);
    }

    /** Stages beside the published directory, which is never modified here. */
    private static HelperRunner.Result stageGameData(Path dataHelper,
                                                     CompanionLayout layout,
                                                     Path sourceDir,
                                                     Path manifestFile,
                                                     String manifestSha256,
                                                     CancellationCheck monitor)
            throws IOException {
        HelperRunner.requireExecutable(dataHelper, "DATA_HELPER");
        if (layout == null) {
            throw new IOException("STAGE_ARGUMENT_NULL");
        }
        layout.ensureLayout();
        Path source = requireDirectory(sourceDir, "GAME_DATA_SOURCE");
        Path manifest = HelperRunner.requireAbsFile(manifestFile,
                "GAME_MANIFEST");
        List<String> argv = new ArrayList<>();
        argv.add(dataHelper.toAbsolutePath().normalize().toString());
        argv.add("stage");
        argv.add("--anchor");
        argv.add(layout.root().toString());
        argv.add("--manifest");
        argv.add(manifest.toString());
        argv.add("--source");
        argv.add(source.toString());
        argv.add("--target");
        argv.add(layout.gameDataStagingDir().toString());
        argv.add("--live");
        argv.add(layout.gameDataDir().toString());
        argv.add("--state");
        argv.add(stageStateFile(layout).toString());
        addExpectedManifest(argv, manifestSha256);
        argv.add("--require-terrain-coverage");
        if (monitor != null) {
            argv.add("--progress");
        }
        return HelperRunner.runProcess(argv, cleanEnv(), STAGE_TIMEOUT, null,
                monitor);
    }

    public static HelperRunner.Result verifyGameData(Path dataHelper,
                                                     CompanionLayout layout)
            throws IOException {
        if (layout == null) {
            throw new IOException("VERIFY_ARGUMENT_NULL");
        }
        return verifyGameData(dataHelper, layout, layout.gameManifest());
    }

    public static HelperRunner.Result verifyGameData(Path dataHelper,
                                                     CompanionLayout layout,
                                                     Path manifestFile)
            throws IOException {
        return verifyGameData(dataHelper, layout, manifestFile, true);
    }

    /** The published set with its mark; the monitor can end the check. */
    static HelperRunner.Result verifyInstalledGameData(
            Path dataHelper, CompanionLayout layout,
            CancellationCheck monitor) throws IOException {
        return verifyGameDataDirectory(dataHelper, layout,
                layout.gameManifest(), layout.gameDataDir(), true, null,
                monitor);
    }

    public static HelperRunner.Result verifyGameDataForRepair(
            Path dataHelper, CompanionLayout layout) throws IOException {
        if (layout == null) {
            throw new IOException("VERIFY_ARGUMENT_NULL");
        }
        return verifyGameData(dataHelper, layout, layout.gameManifest(),
                false);
    }

    private static HelperRunner.Result verifyGameData(Path dataHelper,
                                                      CompanionLayout layout,
                                                      Path manifestFile,
                                                      boolean requireMarker)
            throws IOException {
        return verifyGameDataDirectory(dataHelper, layout, manifestFile,
                layout.gameDataDir(), requireMarker);
    }

    public static HelperRunner.Result verifyGameDataDirectory(Path dataHelper,
                                                              CompanionLayout layout,
                                                              Path manifestFile,
                                                              Path dataDir,
                                                              boolean requireMarker)
            throws IOException {
        return verifyGameDataDirectory(dataHelper, layout, manifestFile,
                dataDir, requireMarker, null, null);
    }

    public static HelperRunner.Result verifyGameDataDirectory(Path dataHelper,
                                                              CompanionLayout layout,
                                                              Path manifestFile,
                                                              Path dataDir,
                                                              boolean requireMarker,
                                                              String manifestSha256,
                                                              CancellationCheck monitor)
            throws IOException {
        HelperRunner.requireExecutable(dataHelper, "DATA_HELPER");
        if (layout == null) {
            throw new IOException("VERIFY_ARGUMENT_NULL");
        }
        layout.ensureLayout();
        Path manifest = HelperRunner.requireAbsFile(manifestFile,
                "GAME_MANIFEST");
        Path dataDirectory = layout.requireWithin(
                requireDirectory(dataDir, "GAME_DATA_TARGET"));
        List<String> argv = new ArrayList<>();
        argv.add(dataHelper.toAbsolutePath().normalize().toString());
        argv.add("verify");
        argv.add("--anchor");
        argv.add(layout.root().toString());
        argv.add("--manifest");
        argv.add(manifest.toString());
        argv.add("--data-dir");
        argv.add(dataDirectory.toString());
        addExpectedManifest(argv, manifestSha256);
        if (requireMarker) {
            argv.add("--require-marker");
        }
        argv.add("--require-terrain-coverage");
        if (monitor != null) {
            argv.add("--progress");
        }
        return HelperRunner.runProcess(argv, cleanEnv(), VERIFY_TIMEOUT, null,
                monitor);
    }

    // Verdicts about the files themselves. Anything else (timeout, signal, busy
    // lock, read error) says nothing about them and must not discard work.
    private static final java.util.Set<String> DAMAGE_CODES =
            new java.util.HashSet<>(java.util.Arrays.asList(
                    "GAME_DATA_HASH_MISMATCH", "GAME_DATA_MISSING",
                    "GAME_DATA_EXTRA_FILE", "GAME_DATA_FORMAT_INVALID",
                    "GAME_DATA_PLACEHOLDER", "GAME_DATA_UNSAFE",
                    "GAME_DATA_MANIFEST_INVALID", "GAME_DATA_MARKER_INVALID",
                    "MANIFEST_DIGEST_MISMATCH", "TERRAIN_SOURCE_MISSING",
                    "TERRAIN_SIDECAR_MISMATCH"));

    /**
     * Rechecks extraction output kept from an earlier run. Returns false only
     * when the files are proven unusable; an inconclusive check throws.
     */
    static boolean retainedOutputIntact(Path dataHelper,
                                        CompanionLayout layout,
                                        Path manifestFile,
                                        String manifestSha256,
                                        CancellationCheck monitor)
            throws IOException {
        HelperRunner.Result result = verifyGameDataDirectory(dataHelper,
                layout, manifestFile, layout.extractionOutputDir(), false,
                manifestSha256, monitor);
        if (result.ok() &&
                result.stdout.contains("COMPANION_DATA_VERIFY_OK")) {
            return true;
        }
        if (!result.timedOut && DAMAGE_CODES.contains(result.errorCode())) {
            return false;
        }
        throw new IOException("DATA_VERIFY_FAILED " +
                result.redactedSummary());
    }

    public static HelperRunner.Result preflightStaging(Path dataHelper,
                                                       CompanionLayout layout)
            throws IOException {
        return runPublication(dataHelper, layout, "preflight", null, null,
                PREFLIGHT_TIMEOUT);
    }

    /**
     * Runs a helper command on the real lock, state, live and manifest paths.
     * The helper derives its own staging, previous and scratch names, so no
     * argument here can direct a deletion at published or source data.
     */
    private static HelperRunner.Result runPublication(Path dataHelper,
                                                      CompanionLayout layout,
                                                      String command,
                                                      Path manifestFile,
                                                      String manifestSha256,
                                                      Duration timeout)
            throws IOException {
        HelperRunner.requireExecutable(dataHelper, "DATA_HELPER");
        if (layout == null) {
            throw new IOException("PUBLICATION_ARGUMENT_NULL");
        }
        layout.ensureLayout();
        List<String> argv = new ArrayList<>();
        argv.add(dataHelper.toAbsolutePath().normalize().toString());
        argv.add(command);
        argv.add("--anchor");
        argv.add(layout.root().toString());
        argv.add("--state");
        argv.add(stageStateFile(layout).toString());
        argv.add("--live");
        argv.add(layout.gameDataDir().toString());
        argv.add("--live-manifest");
        argv.add(layout.gameManifest().toString());
        argv.add("--pending");
        argv.add(layout.gameManifestPending().toString());
        if (manifestFile != null) {
            argv.add("--manifest");
            argv.add(HelperRunner.requireAbsFile(manifestFile,
                    "GAME_MANIFEST").toString());
        }
        addExpectedManifest(argv, manifestSha256);
        return HelperRunner.runProcess(argv, cleanEnv(), timeout);
    }

    private static Path stageStateFile(CompanionLayout layout) {
        return layout.stateDir().resolve("game-data-stage.state");
    }

    private static void addExpectedManifest(List<String> argv,
                                            String manifestSha256) {
        if (manifestSha256 != null) {
            argv.add("--expected-manifest-sha256");
            argv.add(manifestSha256);
        }
    }

    /**
     * Resolves a publication interrupted by process death or power loss: either
     * the previous set is restored or the new one is committed. Costs two file
     * checks when there is nothing to resolve. Returns whether state changed.
     */
    public static boolean recoverPublication(Path dataHelper,
                                             CompanionLayout layout)
            throws IOException {
        if (layout == null) {
            throw new IOException("PUBLICATION_ARGUMENT_NULL");
        }
        if (!Files.exists(layout.gameManifestPending(),
                LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(layout.gameDataPreviousDir(),
                        LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        HelperRunner.Result result = runPublication(dataHelper, layout,
                "recover", null, null, PUBLISH_TIMEOUT);
        if (!result.ok() ||
                !result.stdout.contains("COMPANION_DATA_RECOVER_OK")) {
            throw new IOException("DATA_RECOVER_FAILED " +
                    result.redactedSummary());
        }
        // An older version's unfinished in-place staging stays blocked as it was.
        return !result.stdout.contains("state=unresolved");
    }

    /** Frees an abandoned staging directory. Published data is not touched. */
    public static void discardStaging(Path dataHelper, CompanionLayout layout)
            throws IOException {
        if (layout == null) {
            throw new IOException("PUBLICATION_ARGUMENT_NULL");
        }
        if (!Files.exists(layout.gameDataStagingDir(),
                LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        HelperRunner.Result result = runPublication(dataHelper, layout,
                "discard", null, null, PUBLISH_TIMEOUT);
        if (!result.ok() ||
                !result.stdout.contains("COMPANION_DATA_DISCARD_OK")) {
            throw new IOException("DATA_DISCARD_FAILED " +
                    result.redactedSummary());
        }
    }

    public static void requireStagingPreflight(Path dataHelper,
                                               CompanionLayout layout)
            throws IOException {
        HelperRunner.Result preflight = preflightStaging(dataHelper, layout);
        if (!preflight.ok() ||
                !preflight.stdout.contains("COMPANION_DATA_PREFLIGHT_OK")) {
            throw new IOException("DATA_PREFLIGHT_FAILED " +
                    preflight.redactedSummary());
        }
    }

    /** Also polled while a long helper runs, so it doubles as a heartbeat. */
    public interface CancellationCheck extends HelperRunner.Monitor {
    }

    public static void stageVerifiedGameData(Path dataHelper,
                                             CompanionLayout layout,
                                             Path sourceDir,
                                             GameDataManifest.Result manifest)
            throws IOException {
        stageVerifiedGameData(dataHelper, layout, sourceDir, manifest, null);
    }

    public static void stageVerifiedGameData(Path dataHelper,
                                             CompanionLayout layout,
                                             Path sourceDir,
                                             GameDataManifest.Result manifest,
                                             CancellationCheck cancellation)
            throws IOException {
        stageVerifiedGameData(dataHelper, layout, sourceDir, manifest,
                cancellation, null);
    }

    public static void stageVerifiedGameData(Path dataHelper,
                                             CompanionLayout layout,
                                             Path sourceDir,
                                             GameDataManifest.Result manifest,
                                             CancellationCheck cancellation,
                                             CancellationCheck finalCheck)
            throws IOException {
        if (layout == null || manifest == null) {
            throw new IOException("STAGE_ARGUMENT_NULL");
        }
        layout.ensureLayout();
        recoverPublication(dataHelper, layout);
        Path next = layout.gameManifestNext();
        Path finalManifest = layout.gameManifest();
        try {
            manifest.write(next);
            if (Files.isSymbolicLink(finalManifest) ||
                    (Files.exists(finalManifest, LinkOption.NOFOLLOW_LINKS) &&
                     !Files.isRegularFile(finalManifest,
                             LinkOption.NOFOLLOW_LINKS))) {
                throw new IOException("GAME_MANIFEST_UNSAFE");
            }
            checkCancelled(cancellation);
            boolean alreadyLive = publishedSetMatches(dataHelper, layout, next,
                    manifest.sha256, cancellation);
            if (!alreadyLive) {
                HelperRunner.Result stage = stageGameData(dataHelper, layout,
                        sourceDir, next, manifest.sha256, cancellation);
                if (!stage.ok() ||
                        !stage.stdout.contains("COMPANION_DATA_STAGE_OK")) {
                    throw new IOException("DATA_STAGE_FAILED " +
                            stage.redactedSummary());
                }
                checkCancelled(cancellation);
                HelperRunner.Result verify = verifyGameDataDirectory(
                        dataHelper, layout, next, layout.gameDataStagingDir(),
                        true, manifest.sha256, cancellation);
                if (!verify.ok() ||
                        !verify.stdout.contains("COMPANION_DATA_VERIFY_OK")) {
                    throw new IOException("DATA_VERIFY_FAILED " +
                            verify.redactedSummary());
                }
            }
            checkCancelled(cancellation);
            checkCancelled(finalCheck);
            checkCancelled(cancellation);
            if (alreadyLive) {
                manifest.write(finalManifest);
                return;
            }
            HelperRunner.Result publish = runPublication(dataHelper, layout,
                    "publish", next, manifest.sha256, PUBLISH_TIMEOUT);
            if (!publish.ok() ||
                    !publish.stdout.contains("COMPANION_DATA_PUBLISH_OK")) {
                throw new IOException("DATA_PUBLISH_FAILED " +
                        publish.redactedSummary());
            }
        } finally {
            try {
                Files.deleteIfExists(next);
            } catch (IOException ignored) {
            }
        }
    }

    /** True when the published directory already is this exact, intact set. */
    private static boolean publishedSetMatches(Path dataHelper,
                                               CompanionLayout layout,
                                               Path manifestFile,
                                               String manifestSha256,
                                               CancellationCheck monitor)
            throws IOException {
        if (!manifestSha256.equals(stagedMarkerDigest(layout))) {
            return false;
        }
        HelperRunner.Result verify = verifyGameDataDirectory(dataHelper,
                layout, manifestFile, layout.gameDataDir(), true,
                manifestSha256, monitor);
        return verify.ok() &&
                verify.stdout.contains("COMPANION_DATA_VERIFY_OK");
    }

    private static void checkCancelled(CancellationCheck cancellation)
            throws IOException {
        if (cancellation != null) {
            cancellation.check();
        }
    }

    public static boolean hasRunningExtraction(CompanionLayout layout)
            throws IOException {
        if (layout == null) {
            return false;
        }
        ExtractionStatusStore.Stored stored = ExtractionStatusStore.read(
                layout.extractionStatusFile());
        return stored != null &&
                ExtractionAvailability.RUNNING.equals(stored.state);
    }

    public static HelperRunner.Result backup(Path backupHelper,
                                             CompanionLayout layout,
                                             String backupName)
            throws IOException {
        return backupOrRestore(backupHelper, layout, backupName, "backup");
    }

    public static HelperRunner.Result restore(Path backupHelper,
                                              CompanionLayout layout,
                                              String backupName)
            throws IOException {
        return backupOrRestore(backupHelper, layout, backupName, "restore");
    }

    private static HelperRunner.Result backupOrRestore(Path backupHelper,
                                                       CompanionLayout layout,
                                                       String backupName,
                                                       String command)
            throws IOException {
        HelperRunner.requireExecutable(backupHelper, "BACKUP_HELPER");
        if (layout == null) {
            throw new IOException("BACKUP_ARGUMENT_NULL");
        }
        layout.ensureLayout();
        if (backupName == null ||
                !backupName.matches("[A-Za-z0-9._-]{1,64}") ||
                ".".equals(backupName) || "..".equals(backupName)) {
            throw new IOException("INVALID_BACKUP_NAME");
        }
        Path backupDir = layout.dbBackupsDir().resolve(backupName)
                .toAbsolutePath().normalize();
        if (!backupDir.startsWith(layout.dbBackupsDir().toAbsolutePath().normalize())
                || backupDir.equals(layout.dbBackupsDir().toAbsolutePath().normalize())) {
            throw new IOException("INVALID_BACKUP_PATH");
        }
        if ("restore".equals(command)) {
            requireDirectory(backupDir, "BACKUP_DIR");
        }
        return runBackupHelper(backupHelper, layout, command, "--backup-dir",
                backupDir.toString());
    }

    private static HelperRunner.Result runBackupHelper(Path backupHelper,
                                                       CompanionLayout layout,
                                                       String command,
                                                       String... more)
            throws IOException {
        List<String> argv = new ArrayList<>();
        argv.add(backupHelper.toAbsolutePath().normalize().toString());
        argv.add(command);
        argv.add("--config-dir");
        argv.add(layout.configDir().toString());
        argv.add("--db-data-dir");
        argv.add(layout.dbDataDir().toString());
        argv.add("--run-dir");
        argv.add(layout.runDir().toString());
        argv.add("--log-dir");
        argv.add(layout.logsDir().toString());
        Collections.addAll(argv, more);
        return HelperRunner.runProcess(argv, cleanEnv(), BACKUP_TIMEOUT);
    }

    /** Exchanges the live database for the prepared one of another device. */
    static HelperRunner.Result installTransfer(Path backupHelper,
                                               CompanionLayout layout,
                                               Path incomingDir)
            throws IOException {
        HelperRunner.requireExecutable(backupHelper, "BACKUP_HELPER");
        return runBackupHelper(backupHelper, layout, "install-transfer",
                "--incoming-dir", layout.requireWithin(incomingDir).toString());
    }

    /**
     * Ends a restore or transfer that was killed during the exchange. The
     * server refuses to start before that. False when there was none.
     */
    public static boolean recoverRestore(Path backupHelper,
                                         CompanionLayout layout)
            throws IOException {
        if (layout == null || Files.notExists(layout.runDir().resolve(
                ".restore-journal"), LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        HelperRunner.requireExecutable(backupHelper, "BACKUP_HELPER");
        HelperRunner.Result result = runBackupHelper(backupHelper, layout,
                "recover");
        if (!result.ok() ||
                !result.stdout.contains("COMPANION_RESTORE_RECOVERED")) {
            throw new IOException(result.errorCode().isEmpty() ?
                    "RESTORE_RECOVERY_FAILED" : result.errorCode());
        }
        return true;
    }

    /** Prepares another device's database in its own directory. */
    static HelperRunner.Result adoptTransfer(CompanionLayout layout,
                                             Path nativeLibDir,
                                             Path incomingDir, int worldPort)
            throws IOException {
        if (layout == null || nativeLibDir == null) {
            throw new IOException("TRANSFER_ARGUMENT_NULL");
        }
        layout.ensureLayout();
        Path libs = nativeLibDir.toAbsolutePath().normalize();
        Path helper = libs.resolve("libcompanion_db.so");
        Path mariadbd = libs.resolve("libmariadbd.so");
        Path client = libs.resolve("libmariadb_cli.so");
        HelperRunner.requireExecutable(helper, "DB_HELPER");
        HelperRunner.requireExecutable(mariadbd, "MARIADBD");
        HelperRunner.requireExecutable(client, "MARIADB_CLIENT");
        List<String> argv = new ArrayList<>();
        Collections.addAll(argv, helper.toString(), "adopt-transfer",
                "--config-dir", layout.configDir().toString(),
                "--runtime-dir", layout.runtimeDir().toString(),
                "--run-dir", layout.runDir().toString(),
                "--tmp-dir", layout.dbTmpDir().toString(),
                "--log-dir", layout.logsDir().toString(),
                "--socket", layout.socketPath().toString(),
                "--native-lib-dir", libs.toString(),
                "--mariadbd", mariadbd.toString(),
                "--mariadb-cli", client.toString(),
                "--incoming-dir",
                layout.requireWithin(incomingDir).toString(),
                "--world-port", Integer.toString(worldPort));
        return HelperRunner.runProcess(argv, cleanEnv(), BACKUP_TIMEOUT);
    }

    public static List<String> listBackups(CompanionLayout layout)
            throws IOException {
        if (layout == null) {
            throw new IOException("LAYOUT_NULL");
        }
        layout.ensureLayout();
        List<String> names = new ArrayList<>();
        Path backups = layout.dbBackupsDir();
        try (java.util.stream.Stream<Path> entries = Files.list(backups)) {
            for (Path entry : (Iterable<Path>) entries::iterator) {
                String name = entry.getFileName().toString();
                if (!name.matches("[A-Za-z0-9._-]{1,64}") ||
                        Files.isSymbolicLink(entry) ||
                        !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                names.add(name);
            }
        }
        Collections.sort(names);
        return names;
    }

    public static boolean hasCompletedDbInit(CompanionLayout layout)
            throws IOException {
        if (layout == null) {
            return false;
        }
        Path marker = layout.dbDataDir().resolve(DB_INIT_MARKER);
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(marker) ||
                !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(marker) > 4096) {
            return false;
        }
        String text = new String(Files.readAllBytes(marker),
                StandardCharsets.UTF_8);
        return text.contains("format=loa-db-init/v1") &&
                text.contains("engine_version=11.8.10-MariaDB");
    }

    public static boolean hasGameDataManifest(CompanionLayout layout) {
        if (layout == null) {
            return false;
        }
        Path pending = layout.gameManifestPending();
        if (Files.exists(pending, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        Path manifest = layout.gameManifest();
        return Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(manifest);
    }

    public static boolean hasStagedGameDataMarker(CompanionLayout layout) {
        if (layout == null) {
            return false;
        }
        Path marker = layout.gameDataDir().resolve(
                ".loa-game-data-staged.json");
        return Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(marker);
    }

    /** Manifest digest claimed by the published marker, or empty. */
    static String stagedMarkerDigest(CompanionLayout layout) {
        Path marker = layout.gameDataDir().resolve(
                ".loa-game-data-staged.json");
        try {
            if (Files.isSymbolicLink(marker) ||
                    !Files.isRegularFile(marker,
                            LinkOption.NOFOLLOW_LINKS) ||
                    Files.size(marker) > 4096L) {
                return "";
            }
            Object parsed = Json.parse(new String(Files.readAllBytes(marker),
                    StandardCharsets.UTF_8), "STAGED_MARKER_INVALID");
            Object digest = parsed instanceof Map ?
                    ((Map<?, ?>) parsed).get("manifest_sha256") : null;
            return digest instanceof String ? (String) digest : "";
        } catch (IOException | RuntimeException exc) {
            return "";
        }
    }

    public static boolean hasValidStagedMarker(CompanionLayout layout) {
        if (layout == null) {
            return false;
        }
        Path marker = layout.gameDataDir().resolve(
                ".loa-game-data-staged.json");
        try {
            if (Files.isSymbolicLink(marker) ||
                    !Files.isRegularFile(marker,
                            LinkOption.NOFOLLOW_LINKS) ||
                    Files.size(marker) > 4096L) {
                return false;
            }
            String text = new String(Files.readAllBytes(marker),
                    StandardCharsets.UTF_8);
            Object parsed = Json.parse(text, "STAGED_MARKER_INVALID");
            if (!(parsed instanceof Map)) {
                return false;
            }
            Map<?, ?> fields = (Map<?, ?>) parsed;
            if (!"loa-game-data-staged/v1".equals(fields.get("schema")) ||
                    !(fields.get("build") instanceof Number) ||
                    !(fields.get("files") instanceof Number)) {
                return false;
            }
            if (((Number) fields.get("build")).longValue() !=
                    GameDataManifest.BUILD) {
                return false;
            }
            GameDataManifest.Stored manifest =
                    GameDataManifest.read(layout.gameManifest());
            if (!manifest.sha256.equals(fields.get("manifest_sha256")) ||
                    manifest.fileCount !=
                            ((Number) fields.get("files")).intValue() ||
                    !manifest.locale.equals(fields.get("locale"))) {
                return false;
            }
            return true;
        } catch (IOException | RuntimeException exc) {
            return false;
        }
    }

    private static Path requireDirectory(Path path, String label)
            throws IOException {
        if (path == null) {
            throw new IOException(label + "_NULL");
        }
        Path absolute = path.toAbsolutePath().normalize();
        if (!Files.exists(absolute, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(absolute) ||
                !Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(label + "_MISSING");
        }
        return absolute;
    }

    public static void rebaseClient(CompanionLayout layout, Path client)
            throws IOException {
        synchronized (ConfigFiles.WRITERS) {
            rebaseClientLocked(layout, client);
        }
    }

    private static void rebaseClientLocked(CompanionLayout layout, Path client)
            throws IOException {
        HelperRunner.requireExecutable(client, "MARIADB_CLIENT");
        if (!client.isAbsolute() ||
                !"libmariadb_cli.so".equals(
                        client.getFileName().toString())) {
            throw new IOException("CLI_PATH");
        }
        if (layout == null) {
            throw new IOException("MARIADB_ARGUMENT_NULL");
        }
        layout.ensureLayout();
        Path normalizedClient = client.toAbsolutePath().normalize();
        if (!Files.notExists(layout.socketPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("RUNTIME_NOT_STOPPED");
        }
        Path auth = layout.configDir().resolve("authserver.conf");
        Path world = layout.configDir().resolve("worldserver.conf");
        boolean hasAuth = Files.exists(auth, LinkOption.NOFOLLOW_LINKS);
        boolean hasWorld = Files.exists(world, LinkOption.NOFOLLOW_LINKS);
        if (!hasAuth && !hasWorld) {
            return;
        }
        if (!hasAuth || !hasWorld) {
            throw new IOException("CONFIG_MISSING");
        }
        FileModes.requireNotSymlink(auth);
        FileModes.requireNotSymlink(world);
        if (!Files.isRegularFile(auth, LinkOption.NOFOLLOW_LINKS) ||
                !Files.isRegularFile(world, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("CONFIG_UNSAFE");
        }
        // An update moves the app, and this path with it. It is the only part
        // that changes; the rest may be in any encoding.
        String desired = new String(("MySQLExecutable = \"" +
                normalizedClient + "\"").getBytes(StandardCharsets.UTF_8),
                PortSync.EVERY_BYTE);
        Map<Path, String> original = new java.util.LinkedHashMap<>();
        Map<Path, String> updated = new java.util.LinkedHashMap<>();
        for (Path config : new Path[]{auth, world}) {
            byte[] bytes = Files.readAllBytes(config);
            if (bytes.length > 4 * 1024 * 1024) {
                throw new IOException("CONFIG_INVALID");
            }
            String text = new String(bytes, PortSync.EVERY_BYTE);
            original.put(config, text);
            if (text.contains(desired + "\n") ||
                    text.contains(desired + "\r\n") ||
                    text.endsWith(desired)) {
                updated.put(config, text);
                continue;
            }
            String found = null;
            int count = 0;
            for (String line : text.split("\n", -1)) {
                if (line.startsWith("MySQLExecutable = ")) {
                    count++;
                    if (found != null) {
                        throw new IOException("AMBIGUOUS_CLI");
                    }
                    found = line.endsWith("\r") ?
                            line.substring(0, line.length() - 1) : line;
                }
            }
            if (count != 1 || found == null ||
                    !found.startsWith("MySQLExecutable = \"/") ||
                    !found.endsWith("/libmariadb_cli.so\"")) {
                throw new IOException("UNEXPECTED_MYSQL_CLIENT");
            }
            updated.put(config, replaceSingleLine(text, found, desired));
        }
        if (updated.get(auth).equals(original.get(auth)) &&
                updated.get(world).equals(original.get(world))) {
            return;
        }
        for (Path config : new Path[]{auth, world}) {
            Path backup = layout.stateDir().resolve(
                    config.getFileName().toString() +
                            ".before-cli-rebase");
            FileModes.requireNotSymlink(backup);
            FileModes.writeAtomic(backup, original.get(config).getBytes(
                    PortSync.EVERY_BYTE));
        }
        try {
            for (Path config : new Path[]{auth, world}) {
                if (!updated.get(config).equals(original.get(config))) {
                    FileModes.writeAtomic(config, updated.get(config)
                            .getBytes(PortSync.EVERY_BYTE));
                }
            }
        } catch (IOException exc) {
            for (Path config : new Path[]{auth, world}) {
                try {
                    FileModes.writeAtomic(config, original.get(config)
                            .getBytes(PortSync.EVERY_BYTE));
                } catch (IOException ignored) {
                }
            }
            throw exc;
        }
    }

    private static String replaceSingleLine(String text, String oldLine,
                                            String newLine) throws IOException {
        int first = text.indexOf(oldLine);
        if (first < 0 || text.indexOf(oldLine, first + oldLine.length()) >= 0) {
            throw new IOException("AMBIGUOUS_CLI");
        }
        return text.substring(0, first) + newLine +
                text.substring(first + oldLine.length());
    }

    /** Port and address of the realm, changed by the database helper. */
    public static PortSync.RealmUpdater realmUpdater(CompanionLayout layout,
                                                     Path nativeLibDir) {
        return new PortSync.RealmUpdater() {
            @Override
            public void setWorldPort(int oldPort, int newPort)
                    throws IOException {
                updateRealmPort(layout, nativeLibDir, oldPort, newPort);
            }

            @Override
            public void setAddress(int oldPort, int newPort, String address)
                    throws IOException {
                requireRealmPorts(oldPort, newPort);
                if (!LocalNetwork.allowed(address)) {
                    throw new IOException("REALMLIST_ADDRESS_INVALID");
                }
                HelperRunner.Result result = realmCommand(layout,
                        nativeLibDir, "update-realm-address",
                        "--world-port", Integer.toString(newPort),
                        "--expected-world-port", Integer.toString(oldPort),
                        "--realm-address", address);
                if (!result.ok() || !result.stdout.contains(
                        "COMPANION_DB_REALM_ADDRESS_OK")) {
                    throw new IOException("REALMLIST_ADDRESS_SYNC_FAILED " +
                            result.redactedSummary());
                }
            }
        };
    }

    public static void updateRealmPort(CompanionLayout layout,
                                       Path nativeLibDir, int oldPort,
                                       int newPort) throws IOException {
        requireRealmPorts(oldPort, newPort);
        if (oldPort == newPort) {
            return;
        }
        HelperRunner.Result result = realmCommand(layout, nativeLibDir,
                "update-realm-port",
                "--world-port", Integer.toString(newPort),
                "--expected-world-port", Integer.toString(oldPort));
        if (!result.ok() ||
                !result.stdout.contains("COMPANION_DB_REALM_PORT_OK")) {
            throw new IOException("REALMLIST_PORT_SYNC_FAILED " +
                    result.redactedSummary());
        }
    }

    /**
     * What the login database tells game clients: address, address for the
     * local network, port. An unusual address is only told as "other". Asks
     * the running server's database, or starts it alone for the question; the
     * caller keeps a stopped server stopped meanwhile.
     */
    public static String[] readRealm(CompanionLayout layout,
                                     Path nativeLibDir) throws IOException {
        HelperRunner.Result result = realmCommand(layout, nativeLibDir,
                "read-realm");
        Matcher told = Pattern.compile("(?m)^COMPANION_DB_REALM " +
                "port=([0-9]{1,5}) address=(\\S{1,64}) " +
                "local_address=(\\S{1,64})$").matcher(result.stdout);
        if (!result.ok() || !told.find()) {
            throw new IOException("REALMLIST_QUERY_FAILED " +
                    result.redactedSummary());
        }
        return new String[]{told.group(2), told.group(3), told.group(1)};
    }

    private static void requireRealmPorts(int oldPort, int newPort)
            throws IOException {
        if (oldPort < 1 || oldPort > 65535 ||
                newPort < 1 || newPort > 65535) {
            throw new IOException("REALMLIST_PORT_INVALID");
        }
    }

    /** The character commands of the helper; the server has to be stopped. */
    static HelperRunner.Result character(CompanionLayout layout,
                                         Path nativeLibDir, Duration timeout,
                                         String... command)
            throws IOException {
        return databaseCommand(layout, nativeLibDir, timeout, command);
    }

    private static HelperRunner.Result realmCommand(CompanionLayout layout,
                                                    Path nativeLibDir,
                                                    String... command)
            throws IOException {
        return databaseCommand(layout, nativeLibDir, Duration.ofSeconds(180),
                command);
    }

    private static HelperRunner.Result databaseCommand(CompanionLayout layout,
                                                       Path nativeLibDir,
                                                       Duration timeout,
                                                       String... command)
            throws IOException {
        if (layout == null || nativeLibDir == null) {
            throw new IOException("REALMLIST_ARGUMENT_NULL");
        }
        layout.ensureLayout();
        Path libs = nativeLibDir.toAbsolutePath().normalize();
        Path dbHelper = libs.resolve("libcompanion_db.so");
        Path mariadbd = libs.resolve("libmariadbd.so");
        Path client = libs.resolve("libmariadb_cli.so");
        HelperRunner.requireExecutable(dbHelper, "DB_HELPER");
        HelperRunner.requireExecutable(mariadbd, "MARIADBD");
        HelperRunner.requireExecutable(client, "MARIADB_CLIENT");
        List<String> argv = new ArrayList<>();
        argv.add(dbHelper.toString());
        argv.add(command[0]);
        argv.add("--config-dir");
        argv.add(layout.configDir().toString());
        argv.add("--db-data-dir");
        argv.add(layout.dbDataDir().toString());
        argv.add("--run-dir");
        argv.add(layout.runDir().toString());
        argv.add("--tmp-dir");
        argv.add(layout.dbTmpDir().toString());
        argv.add("--log-dir");
        argv.add(layout.logsDir().toString());
        argv.add("--socket");
        argv.add(layout.socketPath().toString());
        argv.add("--native-lib-dir");
        argv.add(libs.toString());
        argv.add("--mariadbd");
        argv.add(mariadbd.toString());
        argv.add("--mariadb-cli");
        argv.add(client.toString());
        argv.addAll(Arrays.asList(command).subList(1, command.length));
        return HelperRunner.runProcess(argv, cleanEnv(), timeout);
    }

    public static HelperRunner.Result importWorldDatabase(Path dbHelper,
                                                          CompanionLayout layout,
                                                          Path nativeLibDir,
                                                          Path worldSql,
                                                          boolean startOver,
                                                          HelperRunner.Monitor
                                                                  monitor)
            throws IOException {
        HelperRunner.requireExecutable(dbHelper, "DB_HELPER");
        if (layout == null || nativeLibDir == null || worldSql == null) {
            throw new IOException("WORLD_IMPORT_ARGUMENT_NULL");
        }
        if (!worldSql.isAbsolute()) {
            throw new IOException("WORLD_SQL_UNSAFE");
        }
        Path normalizedSql;
        try {
            normalizedSql = layout.requireWithin(worldSql);
        } catch (IOException exc) {
            throw new IOException("WORLD_SQL_UNSAFE", exc);
        }
        if (!Files.exists(normalizedSql, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("WORLD_SQL_MISSING");
        }
        if (Files.isSymbolicLink(normalizedSql) ||
                !Files.isRegularFile(normalizedSql, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("WORLD_SQL_UNSAFE");
        }
        layout.ensureLayout();
        Path socket = layout.requireWithin(layout.socketPath());
        Path libs = nativeLibDir.toAbsolutePath().normalize();
        Path mariadbd = libs.resolve("libmariadbd.so");
        Path client = libs.resolve("libmariadb_cli.so");
        HelperRunner.requireExecutable(mariadbd, "MARIADBD");
        HelperRunner.requireExecutable(client, "MARIADB_CLIENT");
        List<String> argv = new ArrayList<>();
        argv.add(dbHelper.toAbsolutePath().normalize().toString());
        argv.add("import-world");
        argv.add("--config-dir");
        argv.add(layout.configDir().toString());
        argv.add("--db-data-dir");
        argv.add(layout.dbDataDir().toString());
        argv.add("--run-dir");
        argv.add(layout.runDir().toString());
        argv.add("--tmp-dir");
        argv.add(layout.dbTmpDir().toString());
        argv.add("--log-dir");
        argv.add(layout.logsDir().toString());
        argv.add("--socket");
        argv.add(socket.toString());
        argv.add("--native-lib-dir");
        argv.add(libs.toString());
        argv.add("--mariadbd");
        argv.add(mariadbd.toString());
        argv.add("--mariadb-cli");
        argv.add(client.toString());
        argv.add("--world-sql");
        argv.add(normalizedSql.toString());
        if (startOver) {
            argv.add("--discard-unfinished");
        }
        if (monitor != null) {
            argv.add("--progress");
        }
        return HelperRunner.runProcess(argv, cleanEnv(), WORLD_IMPORT_TIMEOUT,
                null, monitor);
    }

    private static Map<String, String> cleanEnv() {
        Map<String, String> env = new java.util.LinkedHashMap<>(System.getenv());
        env.remove("LD_PRELOAD");
        env.remove("COMPANION_BACKEND_CONFIG");
        return env;
    }
}
