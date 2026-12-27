import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.loa.companion.core.*;

/**
 * The app's own setup and start code without a phone, in the order in which
 * ExtractionService and GameServerService call it. Arguments: step, private
 * folder, helper folder, app assets, then what the step needs.
 */
public final class FirstRun {
    static CompanionLayout layout;
    private static Path libs;
    private static Path assets;

    public static void main(String[] args) throws Exception {
        at(args);
        switch (args[0]) {
            case "copy":
                copy(new Folder(Paths.get(args[4])));
                break;
            case "generate":
                generate();
                fillServerDatabase();
                break;
            case "fill":
                fillServerDatabase();
                break;
            case "start":
                start(false);
                break;
            case "ready":
                print(HelperRunner.readiness(lib("backend"),
                        layout.backendConfig()));
                break;
            case "status":
                print(HelperRunner.status(lib("backend"),
                        layout.backendConfig()));
                break;
            case "stop":
                print(HelperRunner.stopDefault(lib("backend"),
                        layout.backendConfig()));
                break;
            case "backup":
                print(CompanionOperations.backup(lib("backup"), layout,
                        args[4]));
                break;
            case "restore":
                restoreLatest();
                break;
            case "account":
                print(CompanionOperations.createAccount(lib("db"), layout,
                        libs, args[4], password()));
                break;
            case "accounts":
                print(CompanionOperations.accountCount(lib("db"), layout,
                        libs));
                break;
            default:
                throw new IOException("UNKNOWN_STEP");
        }
    }

    static void at(String[] args) throws IOException {
        layout = new CompanionLayout(Paths.get(args[1]));
        layout.ensureLayout();
        libs = Paths.get(args[2]);
        assets = Paths.get(args[3]);
    }

    /** The chosen game folder, as the file picker hands it out. */
    static class Folder implements SafImport.TreeSource {
        final Path root;

        Folder(Path root) {
            this.root = root;
        }

        @Override
        public List<SafImport.Doc> children(String parent)
                throws IOException {
            List<SafImport.Doc> docs = new ArrayList<>();
            try (Stream<Path> all = Files.list(root.resolve(parent))) {
                for (Path path : (Iterable<Path>) all::iterator) {
                    boolean folder = Files.isDirectory(path);
                    docs.add(new SafImport.Doc(
                            root.relativize(path).toString(),
                            path.getFileName().toString(), folder ?
                                    SafImport.MIME_TYPE_DIRECTORY :
                                    "application/octet-stream",
                            folder ? 0L : Files.size(path),
                            Files.getLastModifiedTime(path).toMillis()));
                }
            }
            return docs;
        }

        @Override
        public InputStream open(String id) throws IOException {
            return Files.newInputStream(root.resolve(id));
        }
    }

    /** "Generate from MoP 5.4.8 folder": check, copy, verify the copy. */
    private static void copy(Folder folder) throws Exception {
        SetupState.Snapshot before = SetupState.evaluate(layout);
        if (before.dbValid || before.dbEvidence || before.gameDataValid) {
            throw new IOException("NOT_A_FRESH_INSTALLATION");
        }
        SourceValidation.TreeScan scan =
                SourceValidation.scanTree(folder, "");
        SourceValidation.Result plan = valid(SourceValidation.requireSpace(
                valid(SourceValidation.preflight(scan, null)),
                ExtractionStorage.usableSpace(layout.stateDir()),
                SourceValidation.presentBytes(layout)));
        CompanionOperations.requireStagingPreflight(lib("data"), layout);
        Path target = SafImport.prepareRoot(layout.gameImportDir(),
                layout.stateDir(), "made-up-folder");
        List<SafImport.Selection> selected = new ArrayList<>();
        for (String rel : plan.plan.archives) {
            selected.add(new SafImport.Selection(rel, scan.docId(rel),
                    scan.entry(rel).size));
        }
        SafImport.Result copied = SafImport.copySelection(folder, selected,
                target, SafImport.Limits.DEFAULT, new SafImport.Listener() {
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
                });
        Map<String, Long> sizes = new LinkedHashMap<>();
        for (String rel : plan.plan.archives) {
            sizes.put(rel, Files.size(target.resolve(rel)));
        }
        if (!SourceValidation.selectionUnchanged(scan,
                SourceValidation.scanTree(folder, ""), plan.plan.archives,
                sizes)) {
            throw new IOException("EXTRACTION_SOURCE_CHANGED");
        }
        SafImport.pruneSelection(target,
                new LinkedHashSet<>(plan.plan.archives));
        SourceValidation.Result verified =
                SourceValidation.verifyPrivateSource(target,
                        libs.resolve("libmapextractor.so"),
                        plan.plan.locale);
        if (!verified.ok()) {
            throw new IOException(verified.reason());
        }
        SourceValidation.persist(layout.extractionSourceFile(), verified);
        ExtractionRunStore.markAvailable(layout);
        System.out.println("COPIED files=" + copied.files + " locale=" +
                plan.plan.locale + " build=" + verified.dataChainBuild);
    }

    private static SourceValidation.Result valid(
            SourceValidation.Result result) throws IOException {
        if (!SourceValidation.OK.equals(result.code)) {
            throw new IOException(result.reason() + " " +
                    result.userMessage());
        }
        return result;
    }

    /** "Extract game data on phone", up to the filled server database. */
    private static void generate() throws Exception {
        ExtractionStatusStore.Stored known =
                ExtractionRunStore.reconcileIfIdle(layout, now()).status;
        try (ExtractionLock lease = ExtractionLock.acquire(
                layout.extractionWorkDir())) {
            ExtractionRunStore.Run run = ExtractionRunStore.start(layout,
                    known.runId, now(), -1L,
                    ExtractionProgress.UNKNOWN_TEMPERATURE).run;
            System.out.println("RESUME " + run.resume);
            try {
                publish(run, lease);
            } catch (IOException exc) {
                System.out.println("FAILED " + ExtractionAvailability.of(
                        ExtractionAvailability.FAILED, true,
                        ExtractionRunStore.finish(layout, run.runId,
                                ExtractionAvailability.FAILED,
                                exc.getMessage(), now(), -1L,
                                ExtractionProgress.UNKNOWN_TEMPERATURE,
                                null).status.reason, 0).statusText);
                throw exc;
            }
            ExtractionRunStore.Finish finish =
                    ExtractionRunStore.completeCommitted(layout, run.runId,
                            now(), -1L,
                            ExtractionProgress.UNKNOWN_TEMPERATURE, null);
            if (finish.stale || !ExtractionAvailability.COMPLETED.equals(
                    finish.status.state)) {
                throw new IOException("RUN_NOT_COMPLETED");
            }
            CompanionOperations.discardStaging(lib("data"), layout);
            SafImport.cleanup(layout.gameImportDir(), layout.stateDir());
            SourceValidation.clearPersisted(layout.extractionSourceFile());
            ExtractionEngine.cleanup(layout.extractionOutputDir(),
                    layout.extractionWorkDir());
            layout.ensureLayout();
        }
    }

    private static void publish(ExtractionRunStore.Run run,
                                ExtractionLock lease) throws Exception {
        SourceValidation.Verification source =
                SourceValidation.verifyForExtraction(layout,
                        libs.resolve("libmapextractor.so"));
        CompanionOperations.requireStagingPreflight(lib("data"), layout);
        ExtractionEngine.Config config = new ExtractionEngine.Config(
                layout.gameImportDir(), layout.extractionOutputDir(),
                layout.extractionWorkDir(), source.locale,
                ExtractionEngine.TARGET_BUILD, true, 2,
                libs.resolve("libmapextractor.so"),
                libs.resolve("libvmap4extractor.so"),
                libs.resolve("libvmap4assembler.so"),
                libs.resolve("libmmaps_generator.so"));
        ExtractionFinalization.Retained retained = null;
        if (run.resume) {
            retained = ExtractionFinalization.openRetained(lib("data"),
                    layout, config, () -> { });
        } else {
            ExtractionFinalization.clear(layout.extractionWorkDir());
        }
        String fingerprint;
        GameDataManifest.Result manifest;
        if (retained != null) {
            System.out.println("ONLY_PUBLICATION_LEFT");
            fingerprint = retained.stored.sourceFingerprint;
            manifest = retained.manifest;
            ensureDatabase();
        } else {
            ExtractionEngine.Result result = new ExtractionEngine(config,
                    new ExtractionProcessExecutor(lib("runtime"),
                            run.childLock), new Stages()).runLeased(
                                    run.resume, lease);
            fingerprint = result.sourceFingerprint;
            ensureDatabase();
            manifest = GameDataManifest.generate(
                    layout.extractionOutputDir(), source.locale,
                    "android-companion-extraction");
            ExtractionFinalization.write(layout.extractionWorkDir(),
                    manifest, result,
                    ExtractionEngine.producerIdentity(config));
            System.out.println("GENERATED maps=" + result.maps + " tiles=" +
                    result.tiles + " mmap_tiles=" + result.mmapTiles);
        }
        ExtractionStorage.requireSpace(ExtractionStorage.usableSpace(
                layout.gameDataDir()), ExtractionStorage.treeBytes(
                layout.extractionOutputDir()), "stage");
        CompanionOperations.stageVerifiedGameData(lib("data"), layout,
                layout.extractionOutputDir(), manifest, () -> { }, () ->
                ExtractionEngine.requireUnchangedSource(
                        layout.gameImportDir(), fingerprint));
        ExtractionFinalization.clear(layout.extractionWorkDir());
    }

    /** One line for each finished step, for the test to follow. */
    private static final class Stages implements ExtractionEngine.Listener {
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

        @Override
        public void stageProgress(String stage, int done, int all,
                                  int overall, int total, boolean reused) {
            if (done > 0 && (done == all || "mmaps".equals(stage))) {
                System.out.println("STAGE " + stage + " " + done + "/" +
                        all + (reused ? " reused" : ""));
            }
        }
    }

    static void ensureDatabase() throws Exception {
        System.out.println(OfflineSetup.ensureDatabase(layout, libs, files(),
                null, null).summary);
    }

    /**
     * What the app does by itself after generating, or, after an
     * interruption, on a tap on "Continue" in the card.
     */
    private static void fillServerDatabase() throws Exception {
        BundledWorld world = BundledWorld.load(name -> {
            try {
                return Files.newInputStream(assets.resolve("world")
                        .resolve(name));
            } catch (NoSuchFileException exc) {
                throw new FileNotFoundException(name);
            }
        });
        SetupState.Snapshot before = SetupState.evaluate(layout);
        if (world == null || !world.fits(before)) {
            throw new IOException("BUNDLED_WORLD_NOT_OFFERED");
        }
        if (before.worldUnfinished != null) {
            System.out.println("CONTINUE " + before.worldUnfinished.doneParts +
                    "/" + before.worldUnfinished.parts);
        }
        Thread watch = new Thread(FirstRun::printFilledParts);
        watch.setDaemon(true);
        watch.start();
        ImportSession session = ImportSession.shared();
        if (!session.beginDatabase(0L)) {
            throw new IOException("IMPORT_SESSION_BUSY");
        }
        System.out.println(WorldSetup.fill(layout, libs,
                before.worldUnfinished != null ? WorldSetup.UNPACKED :
                        WorldSetup.bundled(world, session, () -> { }),
                false, session, () -> { }));
        WorldSetup.end(layout, session, world, null, "");
        SetupState.Snapshot after = SetupState.evaluate(layout);
        if (!after.dbValid || after.repairRequired ||
                !after.worldBlocker.isEmpty()) {
            throw new IOException("SETUP_INCOMPLETE " + after.worldBlocker);
        }
        System.out.println("SETUP_COMPLETE");
    }

    private static void printFilledParts() {
        int last = 0;
        while (true) {
            WorldContent.Unfinished now = WorldContent.unfinishedImport(layout);
            if (now != null && now.doneParts > last) {
                last = now.doneParts;
                System.out.println("FILLED " + last + "/" + now.parts);
            }
            try {
                Thread.sleep(20L);
            } catch (InterruptedException exc) {
                return;
            }
        }
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    /** "Restore latest backup". */
    private static void restoreLatest() throws Exception {
        BackupCatalog.Entry latest = BackupCatalog.latestUsable(
                BackupCatalog.scan(layout));
        if (latest == null) {
            throw new IOException("NO_USABLE_BACKUP");
        }
        System.out.println("RESTORE " + latest.name);
        CompanionSettings settings = settings();
        print(CompanionOperations.restore(lib("backup"), layout,
                latest.name));
        PortSync.adoptRestored(layout, settings, libs, (oldPort, newPort) ->
                CompanionOperations.updateRealmPort(layout, libs, oldPort,
                        newPort));
    }

    /** As this app reads them; an older one knows the saved file only. */
    private static CompanionSettings settings() throws Exception {
        try {
            return (CompanionSettings) CompanionSettings.class.getMethod(
                    "load", CompanionLayout.class).invoke(null, layout);
        } catch (NoSuchMethodException exc) {
            return CompanionSettings.load(layout.settingsFile());
        }
    }

    /** A recovery never takes over a start or stop that was cut off. */
    static void start(boolean recovery) throws Exception {
        CompanionOperations.recoverPublication(lib("data"), layout);
        String blocker = WorldContent.startBlocker(layout);
        if (!CompanionOperations.hasCompletedDbInit(layout) ||
                !CompanionOperations.hasGameDataManifest(layout) ||
                !CompanionOperations.hasStagedGameDataMarker(layout) ||
                !CompanionOperations.hasValidStagedMarker(layout) ||
                !blocker.isEmpty()) {
            throw new IOException("START_BLOCKED " + blocker);
        }
        if (RuntimeAssets.extract(files(), layout.runtimeDir(),
                RuntimeAssets.Limits.DEFAULT, null).cancelled) {
            throw new IOException("ASSETS_CANCELLED");
        }
        CompanionSettings settings = settings();
        BackendConfig.create(layout, libs, settings).write(
                layout.backendConfig());
        HelperRunner.Result prepared = HelperRunner.prepare(lib("backend"),
                layout.backendConfig(), Duration.ofSeconds(200), !recovery);
        if (!prepared.ok()) {
            throw new IOException("PREPARE_FAILED " +
                    prepared.redactedSummary());
        }
        PlayerbotConfig.sync(
                layout.runtimeDir().resolve("templates/playerbots.conf.in"),
                layout.configDir().resolve("playerbots.conf"),
                settings.playerbotsBots);
        PortSync.RealmUpdater realm = (from, to) ->
                CompanionOperations.updateRealmPort(layout, libs, from, to);
        PortSync.recover(layout, settings, libs, realm);
        if (PortSync.adoptRestored(layout, settings, libs, realm)) {
            throw new IOException("PORTS_WERE_NOT_SET_BY_SETUP");
        }
        CompanionOperations.rebaseClient(layout,
                libs.resolve("libmariadb_cli.so"));
        if (!recovery) {
            ServerLifecycle.clearManualStop(layout);
        }
        print(HelperRunner.start(lib("backend"), layout.backendConfig(),
                Duration.ofSeconds(settings.startBudgetSeconds() + 200L),
                !recovery));
    }

    static Path lib(String name) {
        return libs.resolve("libcompanion_" + name + ".so");
    }

    private static void print(HelperRunner.Result result) {
        System.out.println(result.stdout.trim());
        System.out.println("ok=" + result.ok() + " " +
                (result.ok() ? "" : result.redactedSummary()));
    }

    /** Never an argument: other processes could read it. */
    private static String password() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int next;
        while ((next = System.in.read()) >= 0 && next != '\n') {
            out.write(next);
        }
        return out.toString("UTF-8");
    }

    private static RuntimeAssets.Source files() {
        final Path root = assets.resolve("runtime");
        return new RuntimeAssets.Source() {
            @Override
            public List<String> listFiles() throws IOException {
                List<String> names = new ArrayList<>();
                try (Stream<Path> all = Files.walk(root)) {
                    all.filter(Files::isRegularFile).forEach(path ->
                            names.add(root.relativize(path).toString()));
                }
                return names;
            }

            @Override
            public InputStream open(String name) throws IOException {
                return Files.newInputStream(root.resolve(name));
            }
        };
    }
}
