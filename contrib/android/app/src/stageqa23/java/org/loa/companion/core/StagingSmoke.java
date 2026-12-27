package org.loa.companion.core;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * Staging QA only. Drives the production staging, publication, recovery and
 * resume classes with tiny synthetic files under its own root, so a staging
 * fault shows up in seconds instead of after hours of extraction. The app's
 * real folders only get the same preflight that setup runs.
 */
public final class StagingSmoke {
    public static final String PACKAGE = "org.loa.companion.stageqa23";
    public static final String ROOT_NAME = "stage-smoke";
    private static final String RECEIPT = "last-pass.txt";

    public interface Log {
        void line(String text);
    }

    private interface Step {
        String run() throws IOException;
    }

    private final Path helper;
    private final CompanionLayout app;
    private final CompanionLayout smoke;
    private final Path[] tools;
    private final Log log;
    private int passed;

    private StagingSmoke(Path nativeDir, Path filesDir, Log log)
            throws IOException {
        this.helper = nativeDir.resolve("libcompanion_data.so");
        this.app = new CompanionLayout(filesDir);
        this.smoke = new CompanionLayout(filesDir.resolve(ROOT_NAME));
        this.tools = new Path[]{nativeDir.resolve("libmapextractor.so"),
                nativeDir.resolve("libvmap4extractor.so"),
                nativeDir.resolve("libvmap4assembler.so"),
                nativeDir.resolve("libmmaps_generator.so")};
        this.log = log;
    }

    /** True when this exact data helper already passed on this install. */
    public static boolean passedBefore(Path nativeDir, Path filesDir) {
        try {
            Path receipt = filesDir.resolve(ROOT_NAME).resolve(RECEIPT);
            FileModes.requireNotSymlink(receipt);
            return digest(nativeDir.resolve("libcompanion_data.so")).equals(
                    new String(Files.readAllBytes(receipt),
                            StandardCharsets.UTF_8).trim());
        } catch (IOException exc) {
            return false;
        }
    }

    public static boolean run(Path nativeDir, Path filesDir,
                              String packageName, Log log) {
        StagingSmoke run;
        try {
            Files.deleteIfExists(filesDir.resolve(ROOT_NAME).resolve(RECEIPT));
            run = new StagingSmoke(nativeDir, filesDir, log);
        } catch (IOException exc) {
            log.line("FAIL start " + exc.getMessage());
            log.line("STAGE_SMOKE_FAIL step=start");
            return false;
        }
        return run.runAll(packageName);
    }

    private boolean runAll(String packageName) {
        boolean ok = step("isolation", () -> isolation(packageName)) &&
                step("retained_from_last_run", this::retained) &&
                step("app_preflight", this::appPreflight) &&
                step("publish_first", this::publishFirst) &&
                step("failed_check_keeps_published", this::failedCheck) &&
                step("replace_published", this::replace) &&
                step("republish_copies_nothing", this::republish) &&
                step("interrupted_switch_recovers", this::interrupted) &&
                step("unsafe_link_refused", this::unsafeLink) &&
                step("saved_extraction_resumes", this::resume) &&
                step("final_verify", this::finalVerify);
        if (ok) {
            log.line("STAGE_SMOKE_PASS steps=" + passed);
        }
        return ok;
    }

    private boolean step(String name, Step body) {
        try {
            String detail = body.run();
            passed++;
            log.line("PASS " + name + (detail.isEmpty() ? "" : " " + detail));
            return true;
        } catch (IOException | RuntimeException exc) {
            log.line("FAIL " + name + " " + exc.getClass().getSimpleName() +
                    ": " + exc.getMessage());
            log.line("STAGE_SMOKE_FAIL step=" + name);
            return false;
        }
    }

    private static void require(boolean condition, String code)
            throws IOException {
        if (!condition) {
            throw new IOException(code);
        }
    }

    private String isolation(String packageName) throws IOException {
        require(PACKAGE.equals(packageName), "ISOLATION_PACKAGE " +
                packageName);
        require(app.root().toString().contains("/" + PACKAGE + "/"),
                "ISOLATION_FILES_DIR " + app.root());
        CompanionSettings settings = CompanionSettings.defaults();
        int[] ports = {settings.authPort, settings.worldPort,
                settings.controlPort};
        // The game ports are the same in every app, so they only have to be
        // free; the control port has to be this app's own.
        for (int other : new int[]{49152, 28153, 30153, 31153, 32153}) {
            require(settings.controlPort != other,
                    "ISOLATION_PORT_SHARED " + other);
        }
        StringBuilder text = new StringBuilder();
        for (int port : ports) {
            try (ServerSocket probe = new ServerSocket()) {
                probe.bind(new InetSocketAddress(
                        InetAddress.getByName("127.0.0.1"), port));
            } catch (IOException exc) {
                throw new IOException("ISOLATION_PORT_BUSY " + port);
            }
            text.append(text.length() == 0 ? "" : ",").append(port);
        }
        log.line("files=" + app.root());
        log.line("files_real=" + realPath(app.root()));
        log.line("helper_sha256=" + digest(helper));
        return "ports=" + text;
    }

    private String retained() throws IOException {
        if (!Files.exists(smoke.gameManifest(), LinkOption.NOFOLLOW_LINKS)) {
            return "none";
        }
        // A run that was killed may have left either set published.
        CompanionOperations.recoverPublication(helper, smoke);
        String variant = Files.exists(smoke.gameDataDir().resolve(
                "vmaps/only-a.vmtile")) ? "a" : "b";
        requirePublished(variant);
        return "verified set=" + variant;
    }

    private String appPreflight() throws IOException {
        app.ensureLayout();
        String before = CompanionOperations.stagedMarkerDigest(app);
        CompanionOperations.requireStagingPreflight(helper, app);
        String after = CompanionOperations.stagedMarkerDigest(app);
        require(before == null ? after == null : before.equals(after),
                "APP_PUBLISHED_SET_CHANGED");
        return "";
    }

    private String publishFirst() throws IOException {
        smoke.ensureLayout();
        if (Files.isSymbolicLink(smoke.gameDataStagingDir())) {
            // Left by a run killed inside unsafe_link_refused.
            Files.delete(smoke.gameDataStagingDir());
        }
        CompanionOperations.requireStagingPreflight(helper, smoke);
        publish("a");
        requirePublished("a");
        return "";
    }

    private String failedCheck() throws IOException {
        GameDataManifest.Result next = writeSet("b");
        String failure = "";
        try {
            CompanionOperations.stageVerifiedGameData(helper, smoke,
                    smoke.extractionOutputDir(), next, null, () -> {
                        throw new IOException("SMOKE_FINAL_CHECK");
                    });
        } catch (IOException exc) {
            failure = String.valueOf(exc.getMessage());
        }
        require(failure.equals("SMOKE_FINAL_CHECK"),
                "UNEXPECTED_RESULT " + failure);
        requirePublished("a");
        return "";
    }

    private String replace() throws IOException {
        publish("b");
        requirePublished("b");
        return "";
    }

    private String republish() throws IOException {
        Path marker = smoke.gameDataDir().resolve(
                ".loa-game-data-staged.json");
        Object before = fileKey(marker);
        publish("b");
        require(before != null && before.equals(fileKey(marker)),
                "PUBLISHED_SET_REWRITTEN");
        return "";
    }

    // The state left by a process killed between the two publication renames.
    private String interrupted() throws IOException {
        writeSet("c").write(smoke.gameManifestPending());
        Files.move(smoke.gameDataDir(), smoke.gameDataPreviousDir());
        smoke.ensureLayout();
        require(!CompanionOperations.hasGameDataManifest(smoke),
                "INTERRUPTED_PUBLICATION_LOOKS_READY");
        require(CompanionOperations.recoverPublication(helper, smoke),
                "NOTHING_RECOVERED");
        requirePublished("b");
        return "";
    }

    private String unsafeLink() throws IOException {
        GameDataManifest.Result next = writeSet("c");
        Path link = smoke.gameDataStagingDir();
        Files.createSymbolicLink(link, smoke.gameDataDir());
        String failure = "";
        try {
            CompanionOperations.stageVerifiedGameData(helper, smoke,
                    smoke.extractionOutputDir(), next);
        } catch (IOException exc) {
            failure = String.valueOf(exc.getMessage());
        } finally {
            if (Files.isSymbolicLink(link)) {
                Files.delete(link);
            }
        }
        require(failure.contains("UNSAFE") || failure.contains("SYMLINK"),
                "UNSAFE_LINK_RESULT " + failure);
        requirePublished("b");
        return "";
    }

    private String resume() throws IOException {
        Path archive = smoke.gameImportDir().resolve("Data/synthetic.txt");
        Files.createDirectories(archive.getParent());
        Files.write(archive, "synthetic".getBytes(StandardCharsets.UTF_8));
        ExtractionEngine.Config config = new ExtractionEngine.Config(
                smoke.gameImportDir(), smoke.extractionOutputDir(),
                smoke.extractionWorkDir(), "enUS",
                ExtractionEngine.TARGET_BUILD, true, 2, tools[0], tools[1],
                tools[2], tools[3]);
        GameDataManifest.Result output = writeSet("b");
        saveCheckpoint(config, output);
        ExtractionFinalization.Retained retained =
                ExtractionFinalization.openRetained(helper, smoke, config,
                        null);
        require(retained != null &&
                retained.manifest.sha256.equals(output.sha256),
                "CHECKPOINT_NOT_REUSED");
        CompanionOperations.stageVerifiedGameData(helper, smoke,
                smoke.extractionOutputDir(), retained.manifest);
        requirePublished("b");
        Files.write(smoke.extractionOutputDir().resolve(
                "maps/0001_01_01.map"),
                "damaged".getBytes(StandardCharsets.UTF_8));
        require(ExtractionFinalization.openRetained(helper, smoke, config,
                null) == null, "DAMAGED_OUTPUT_REUSED");
        require(!Files.exists(ExtractionFinalization.summaryPath(
                smoke.extractionWorkDir())), "DAMAGED_CHECKPOINT_KEPT");
        return "";
    }

    private String finalVerify() throws IOException {
        requirePublished("b");
        require(!Files.exists(smoke.gameDataStagingDir(),
                LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(smoke.gameDataPreviousDir(),
                        LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(smoke.gameManifestPending(),
                        LinkOption.NOFOLLOW_LINKS), "LEFTOVER_STAGING_STATE");
        FileModes.writeAtomic(smoke.root().resolve(RECEIPT),
                digest(helper) + "\n");
        return "";
    }

    private void saveCheckpoint(ExtractionEngine.Config config,
                                GameDataManifest.Result output)
            throws IOException {
        ExtractionFinalization.write(smoke.extractionWorkDir(), output,
                ExtractionEngine.producerIdentity(config),
                ExtractionEngine.sourceFingerprint(smoke.gameImportDir()),
                1, 1, 0, GameDataManifest.BUILD,
                Integer.valueOf(GameDataManifest.BUILD), 1, 1, 1, 1,
                TILES_SHA256, false);
    }

    private void publish(String variant) throws IOException {
        CompanionOperations.stageVerifiedGameData(helper, smoke,
                smoke.extractionOutputDir(), writeSet(variant));
    }

    private void requirePublished(String variant) throws IOException {
        Path vmaps = smoke.gameDataDir().resolve("vmaps");
        require(CompanionOperations.hasGameDataManifest(smoke) &&
                CompanionOperations.hasValidStagedMarker(smoke),
                "PUBLISHED_SET_NOT_READY");
        for (String name : new String[]{"a", "b", "c"}) {
            require(Files.exists(vmaps.resolve("only-" + name + ".vmtile")) ==
                    name.equals(variant), "PUBLISHED_SET_CONTENT " + name);
        }
        HelperRunner.Result verify = CompanionOperations.verifyGameData(
                helper, smoke);
        require(verify.ok() &&
                verify.stdout.contains("COMPANION_DATA_VERIFY_OK"),
                "PUBLISHED_SET_VERIFY " + verify.redactedSummary());
    }

    private static final String TILES_SHA256 = GameDataManifest.sha256Hex(
            "maps/0001_01_01.map\n".getBytes(StandardCharsets.UTF_8));

    private GameDataManifest.Result writeSet(String variant)
            throws IOException {
        Path root = smoke.extractionOutputDir();
        for (String name : GameDataManifest.REQUIRED_ROOTS) {
            Files.createDirectories(root.resolve(name));
        }
        List<Path> stale = new ArrayList<>();
        try (java.nio.file.DirectoryStream<Path> entries =
                     Files.newDirectoryStream(root.resolve("vmaps"),
                             "only-*.vmtile")) {
            for (Path entry : entries) {
                stale.add(entry);
            }
        }
        for (Path entry : stale) {
            Files.delete(entry);
        }
        ByteBuffer dbc = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN);
        dbc.put("WDBC".getBytes(StandardCharsets.US_ASCII));
        dbc.putInt(1).putInt(4).putInt(4).putInt(1);
        Files.write(root.resolve("dbc/Test.dbc"), dbc.array());
        Files.write(root.resolve("maps/0001_01_01.map"),
                ("map-" + variant).getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("vmaps/only-" + variant + ".vmtile"),
                variant.getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("dbc/terrain-coverage.json"),
                ("{\"schema\":\"loa-terrain-coverage/v1\"," +
                        "\"target_build\":18414,\"header_build\":18414," +
                        "\"expected_tiles\":1,\"present_tiles\":1," +
                        "\"maps_expected\":1,\"maps_present\":1," +
                        "\"expected_tiles_sha256\":\"" + TILES_SHA256 +
                        "\",\"result\":\"pass\",\"build_override\":false}\n")
                        .getBytes(StandardCharsets.UTF_8));
        return GameDataManifest.generate(root, "enUS",
                "stage-smoke-" + variant);
    }

    // Information for the report only, so it must not fail the check.
    private static String realPath(Path path) {
        try {
            return path.toRealPath().toString();
        } catch (IOException exc) {
            return "unavailable";
        }
    }

    private static Object fileKey(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS).fileKey();
    }

    private static String digest(Path file) throws IOException {
        return GameDataManifest.sha256Hex(Files.readAllBytes(file));
    }
}
