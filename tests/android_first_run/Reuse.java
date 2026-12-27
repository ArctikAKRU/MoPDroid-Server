import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.CompanionOperations;
import org.loa.companion.core.ExtractionStorage;
import org.loa.companion.core.GameDataExport;
import org.loa.companion.core.GameDataInspection;
import org.loa.companion.core.GameDataManifest;
import org.loa.companion.core.ImportFeedback;
import org.loa.companion.core.ImportSession;
import org.loa.companion.core.MmapReplay;
import org.loa.companion.core.SafImport;
import org.loa.companion.core.SetupState;
import org.loa.companion.core.TileProgress;

/**
 * Game data that another installation has generated: "Copy game data to a
 * folder", its import into an empty app and "Check movement maps", with the
 * calls MainActivity makes for them.
 */
public final class Reuse {
    public static void main(String[] args) throws Exception {
        CompanionLayout layout = new CompanionLayout(Paths.get(args[1]));
        if ("lose".equals(args[0])) {
            lose(layout, args[4]);
            return;
        }
        if ("export".equals(args[0])) {
            export(layout, Paths.get(args[4]), args.length > 5);
            return;
        }
        if ("import".equals(args[0])) {
            FirstRun.at(args);
            importCopy(layout, Paths.get(args[2]), Paths.get(args[4]),
                    args.length > 5);
            return;
        }
        System.out.println("UNSETTLED " + MmapReplay.unsettled(layout));
        ImportSession session = ImportSession.shared();
        if (!session.beginTiles(0L)) {
            throw new IOException("IMPORT_SESSION_BUSY");
        }
        TileProgress shown = new TileProgress(session, () -> 300);
        MmapReplay.Result result = MmapReplay.run(layout,
                Paths.get(args[2]), new MmapReplay.Listener() {
                    @Override
                    public boolean cancelled() {
                        return shown.cancelled();
                    }

                    @Override
                    public void alive() throws IOException {
                        shown.alive();
                    }

                    @Override
                    public void progress(int done, int total) {
                        shown.progress(done, total);
                        System.out.println("CHECKED " + done + "/" + total +
                                " | " + session.view(1L).shortLine());
                    }
                });
        session.end(ImportFeedback.tilesDone(result));
        System.out.println("SETTLED " + result.explained + "+" +
                result.built + " | " + session.view(2L).detail);
        System.out.println("UNSETTLED " + MmapReplay.unsettled(layout));
    }

    private static final class Shared extends FirstRun.Folder
            implements GameDataExport.Target {
        Shared(Path root) {
            super(root);
        }

        @Override
        public String root() {
            return "";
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
        public OutputStream write(String file) throws IOException {
            return Files.newOutputStream(root.resolve(file));
        }

        @Override
        public void delete(String file) throws IOException {
            Files.delete(root.resolve(file));
        }

        @Override
        public long freeBytes(String file) {
            return root.toFile().getUsableSpace();
        }
    }

    private static void export(CompanionLayout layout, Path folder,
                               boolean stopHalfway) throws Exception {
        GameDataExport.Result result = GameDataExport.run(layout,
                new Shared(folder), new GameDataExport.Listener() {
                    @Override
                    public boolean cancelled() {
                        return false;
                    }

                    @Override
                    public void progress(long done, long total) {
                        if (stopHalfway && done > total / 2) {
                            System.out.println("HALFWAY " + done + "/" +
                                    total);
                            try {
                                Thread.sleep(600000L);
                            } catch (InterruptedException exc) {
                                throw new IllegalStateException(exc);
                            }
                        }
                    }
                });
        System.out.println("EXPORTED files=" + result.files + " | " +
                ImportFeedback.exported(result).detail);
    }

    private static void importCopy(CompanionLayout layout, Path libs,
                                   Path folder, boolean withoutList)
            throws Exception {
        layout.ensureLayout();
        SetupState.Snapshot before = SetupState.evaluate(layout);
        if (before.dbValid || before.dbEvidence || before.gameDataValid) {
            throw new IOException("NOT_A_FRESH_INSTALLATION");
        }
        FirstRun.Folder source = new FirstRun.Folder(folder);
        GameDataInspection.TreeRootSearch found =
                GameDataInspection.findDataRoot(source, "");
        if (found.docId == null || found.ambiguous) {
            throw new IOException("GAME_DATA_ROOT_MISSING");
        }
        GameDataExport.requireFinished(source, found.docId);
        CompanionOperations.requireStagingPreflight(
                libs.resolve("libcompanion_data.so"), layout);
        Path target = SafImport.prepareRoot(layout.gameImportDir(),
                layout.stateDir(), "shared-folder");
        SafImport.Result copied = SafImport.copyRoots(source, found.docId,
                GameDataManifest.REQUIRED_ROOTS, target,
                SafImport.Limits.DEFAULT, new SafImport.Listener() {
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
        GameDataExport.keepList(source, found.docId, layout.gameImportList());
        GameDataManifest.Result manifest = GameDataManifest.generate(target,
                GameDataManifest.localeOf(target, "enUS"),
                "android-companion-saf-import");
        if (Files.exists(layout.gameImportList()) == withoutList) {
            throw new IOException("LIST_IN_THE_COPY " + !withoutList);
        }
        GameDataExport.requireSame(layout.gameImportList(), manifest);
        CompanionOperations.stageVerifiedGameData(
                libs.resolve("libcompanion_data.so"), layout, target,
                manifest, () -> { }, () -> { });
        SafImport.cleanup(target, layout.stateDir());
        layout.ensureLayout();
        FirstRun.ensureDatabase();
        System.out.println("IMPORTED files=" + copied.files + " locale=" +
                manifest.locale);
    }

    /** A set that never had this movement map; its manifest is in order. */
    private static void lose(CompanionLayout layout, String name)
            throws Exception {
        GameDataManifest.Stored old = GameDataManifest.read(
                layout.gameManifest());
        Path data = layout.gameDataDir();
        Files.delete(data.resolve("mmaps").resolve(name));
        GameDataManifest.generate(data, old.locale, old.generatorSource)
                .write(layout.gameManifest());
        Files.write(data.resolve(".loa-game-data-staged.json"),
                (GameDataManifest.read(layout.gameManifest()).markerJson() +
                        "\n").getBytes("UTF-8"));
        if (!CompanionOperations.hasValidStagedMarker(layout)) {
            throw new IOException("NOT_A_VALID_SET");
        }
    }
}
