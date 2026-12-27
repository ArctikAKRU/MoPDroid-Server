package org.loa.companion.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Settles tiles of the installed game data that have neither a movement map
 * nor a reason for having none, as an older app left them. The same generator
 * looks at just these tiles again, on the verified installed data and with
 * its output in a folder of its own. It names its reason or builds the tile;
 * without either nothing changes. What it found is added to the installed
 * set behind a journal, so an interruption is completed later.
 */
public final class MmapReplay {
    private static final String FORMAT = "loa-mmap-replay/v1";
    private static final String RECEIPT = "dbc/mmap-coverage-receipt.json";
    private static final String MARKER = ".loa-game-data-staged.json";
    private static final int WORKERS = 2;

    /** Proves that the installed files are the ones of the manifest. */
    interface Verifier {
        void verify() throws IOException;
    }

    public interface Listener {
        boolean cancelled();

        /** Called now and then; an exception ends the work. */
        void alive() throws IOException;

        void progress(int done, int total);
    }

    public static final class Result {
        /** Tiles for which the generator has nothing to build. */
        public final int explained;
        /** Lost tiles that were built again. */
        public final int built;

        Result(int explained, int built) {
            this.explained = explained;
            this.built = built;
        }
    }

    private static String countedFor = "";
    private static int counted;

    private MmapReplay() {
    }

    /**
     * How many installed tiles are unsettled. Reads the manifest only, and
     * that once for each installed set.
     */
    public static synchronized int unsettled(CompanionLayout layout)
            throws IOException {
        String set = CompanionOperations.stagedMarkerDigest(layout);
        if (!set.isEmpty() && !set.equals(countedFor)) {
            counted = count(layout);
            countedFor = set;
        }
        return set.isEmpty() ? 0 : counted;
    }

    private static int count(CompanionLayout layout) throws IOException {
        GameDataManifest.Stored manifest =
                GameDataManifest.read(layout.gameManifest());
        int count = 0;
        for (Set<String> tiles : unsettled(manifest, reasons(layout,
                manifest).keySet()).values()) {
            count += tiles.size();
        }
        return count;
    }

    public static Result run(CompanionLayout layout, Path nativeLibDir,
                             Listener listener) throws IOException {
        layout.ensureLayout();
        Path childLock = childLock(layout);
        return run(layout, nativeLibDir.resolve("libmmaps_generator.so"),
                new ExtractionProcessExecutor(
                        nativeLibDir.resolve("libcompanion_runtime.so"),
                        childLock), () -> {
                    HelperRunner.Result result =
                            CompanionOperations.verifyInstalledGameData(
                                    nativeLibDir.resolve(
                                            "libcompanion_data.so"), layout,
                                    listener::alive);
                    if (!result.ok() || !result.stdout.contains(
                            "COMPANION_DATA_VERIFY_OK")) {
                        throw new IOException("DATA_VERIFY_FAILED " +
                                result.redactedSummary());
                    }
                }, listener);
    }

    /** The caller has made sure that no server runs. */
    static Result run(CompanionLayout layout, Path generator,
                      ExtractionEngine.Executor executor, Verifier verifier,
                      Listener listener) throws IOException {
        layout.ensureLayout();
        try (ExtractionLock lease =
                     ExtractionLock.acquire(layout.extractionWorkDir())) {
            try {
                Result result = find(layout, generator, executor, verifier,
                        listener);
                apply(layout);
                return result;
            } catch (ExtractionProcessExecutor.ChildNotReapedException exc) {
                lease.retainUntilExited(exc.child());
                throw exc;
            }
        }
    }

    /** Completes what an ended app had begun to add; true if there was any. */
    public static boolean recover(CompanionLayout layout) throws IOException {
        if (!Files.exists(commitFile(layout), LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (ExtractionLock lease =
                     ExtractionLock.acquire(layout.extractionWorkDir())) {
            return apply(layout);
        }
    }

    /** Everything up to the journal; the installed set is only read. */
    static Result find(CompanionLayout layout, Path generator,
                       ExtractionEngine.Executor executor, Verifier verifier,
                       Listener listener) throws IOException {
        apply(layout);
        if (Files.exists(layout.gameRepairJournal(),
                LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("GAME_REPAIR_PENDING");
        }
        GameDataManifest.Stored manifest =
                GameDataManifest.read(layout.gameManifest());
        TreeMap<String, String> reasons = reasons(layout, manifest);
        TreeMap<Integer, TreeSet<String>> open = unsettled(manifest,
                reasons.keySet());
        if (open.isEmpty()) {
            return new Result(0, 0);
        }
        verifier.verify();
        Path work = prepare(layout, manifest.sha256 + " " +
                sha256(generator));
        int total = 0;
        for (Set<String> tiles : open.values()) {
            total += tiles.size();
        }
        int done = 0;
        int built = 0;
        for (Map.Entry<Integer, TreeSet<String>> map : open.entrySet()) {
            listener.progress(done, total);
            Map<String, String> found = replay(layout, manifest, work,
                    map.getKey(), map.getValue(), reasons, generator,
                    executor, listener, done, total);
            reasons.putAll(found);
            done += map.getValue().size();
            built += map.getValue().size() - found.size();
        }
        listener.progress(done, total);
        listener.alive();
        if (listener.cancelled()) {
            throw new IOException("IMPORT_CANCELLED");
        }
        // Without a new reason the installed file of them stays.
        commit(layout, manifest, built == total ?
                Collections.emptyMap() : reasons);
        return new Result(total - built, built);
    }

    /**
     * One map; returns the reasons, all other open tiles have been built.
     * The generator also names the tiles whose reason is known already.
     */
    private static Map<String, String> replay(
            CompanionLayout layout, GameDataManifest.Stored manifest,
            Path work, int mapId, Set<String> open,
            TreeMap<String, String> reasons, Path generator,
            ExtractionEngine.Executor executor, Listener listener,
            int doneBefore, int total) throws IOException {
        String label = String.format(Locale.US, "%04d", mapId);
        Map<String, String> known = new TreeMap<>(reasons.subMap(label + "_",
                label + (char) ('_' + 1)));
        Path report = work.resolve("reports").resolve(label + ".txt");
        Path built = patch(layout).resolve("mmaps");
        if (Files.exists(report, LinkOption.NOFOLLOW_LINKS)) {
            return checked(report, mapId, open, known, built);
        }
        Path installed = layout.gameDataDir().resolve("mmaps");
        Path out = work.resolve("out");
        ExtractionAttempt.deleteTree(out);
        FileModes.ensurePrivateDir(out);
        // The generator leaves tiles alone that it finds in its folder.
        Set<String> present = new TreeSet<>();
        for (GameDataManifest.FileEntry entry : manifest.files()) {
            if (entry.path.startsWith("mmaps/" + label + "_") &&
                    entry.path.endsWith(".mmtile")) {
                String name = entry.path.substring("mmaps/".length());
                Files.createSymbolicLink(out.resolve(name),
                        installed.resolve(name));
                present.add(name);
            }
        }
        Path raw = work.resolve("report.txt");
        Files.deleteIfExists(raw);
        ExtractionEngine.ToolResult result = executor.run("mmap_" + label,
                Arrays.asList(generator.toString(), "--threads",
                        String.valueOf(WORKERS), "--output", out.toString(),
                        "--silent", String.valueOf(mapId), "--skipReport",
                        raw.toString()), layout.gameDataDir(),
                work.resolve("generator.log"),
                new ExtractionEngine.Listener() {
                    @Override
                    public boolean isCancelled() {
                        return listener.cancelled();
                    }

                    @Override
                    public void heartbeat() throws IOException {
                        listener.alive();
                    }

                    @Override
                    public void progress(String stage, int completed,
                                         int all) {
                    }

                    @Override
                    public void mmapTileProgress(int map, int done, int all,
                                                 int generated, int skipped,
                                                 int reused) {
                        listener.progress(doneBefore + Math.min(open.size(),
                                generated + skipped), total);
                    }
                });
        if (result.cancelled) {
            throw new IOException("IMPORT_CANCELLED");
        }
        if (result.exitCode != 0) {
            throw new IOException("EXTRACTION_TOOL_FAILED stage=mmap_" +
                    mapId + " rc=" + result.exitCode);
        }
        // The same data gives the same frame for the tiles of the map.
        String base = label + ".mmap";
        if (Files.isSymbolicLink(out.resolve(base)) ||
                !Arrays.equals(Files.readAllBytes(out.resolve(base)),
                        Files.readAllBytes(installed.resolve(base)))) {
            throw new IOException("MMAP_REPLAY_DIFFERS map=" + mapId);
        }
        Map<String, String> found = checked(raw, mapId, open, known, out);
        present.add(base);
        for (String tile : open) {
            if (!found.containsKey(tile)) {
                present.add(tileName(tile));
            }
        }
        for (String name : list(out)) {
            boolean own = name.equals(base) ||
                    open.contains(name.replace(".mmtile", ".map"));
            if (!present.remove(name) || own ==
                    Files.isSymbolicLink(out.resolve(name))) {
                throw new IOException("MMAP_REPLAY_DIFFERS map=" + mapId);
            }
        }
        if (!present.isEmpty()) {
            throw new IOException("MMAP_REPLAY_DIFFERS map=" + mapId);
        }
        for (String tile : open) {
            if (!found.containsKey(tile)) {
                Files.move(out.resolve(tileName(tile)),
                        built.resolve(tileName(tile)),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            }
        }
        // Last: from here on the map counts as done.
        FileModes.writeAtomic(report, Files.readAllBytes(raw));
        return found;
    }

    /** The new reasons; every other open tile has to be in the folder. */
    private static Map<String, String> checked(Path report, int mapId,
                                               Set<String> open,
                                               Map<String, String> known,
                                               Path folder)
            throws IOException {
        Set<String> expected = new TreeSet<>(open);
        expected.addAll(known.keySet());
        TreeMap<String, String> found = MmapSkips.read(report, mapId,
                expected);
        for (Map.Entry<String, String> tile : known.entrySet()) {
            if (!tile.getValue().equals(found.remove(tile.getKey()))) {
                throw new IOException("MMAP_REPLAY_DIFFERS map=" + mapId);
            }
        }
        for (String tile : open) {
            Path file = folder.resolve(tileName(tile));
            if (!found.containsKey(tile)) {
                ExtractionEngine.validateMmtile(file, mapId, open);
            } else if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("EXTRACTION_MMAP_SKIP_CONFLICT map=" +
                        mapId);
            }
        }
        return found;
    }

    /** Finished maps stay for the next try as long as nothing changed. */
    private static Path prepare(CompanionLayout layout, String inputs)
            throws IOException {
        Path work = layout.mmapReplayDir();
        Path header = work.resolve("inputs.txt");
        String text = FORMAT + " " + inputs + "\n";
        if (!text.equals(small(header))) {
            ExtractionAttempt.deleteTree(work);
            FileModes.ensurePrivateDir(work);
            FileModes.ensurePrivateDir(patch(layout));
            FileModes.ensurePrivateDir(patch(layout).resolve("mmaps"));
            FileModes.ensurePrivateDir(work.resolve("reports"));
            FileModes.writeAtomic(header, text);
        }
        return work;
    }

    private static void commit(CompanionLayout layout,
                               GameDataManifest.Stored manifest,
                               Map<String, String> reasons)
            throws IOException {
        Path patch = patch(layout);
        MmapSkips.publish(patch, reasons);
        List<GameDataManifest.FileEntry> added = new ArrayList<>();
        for (String root : new String[]{"dbc", "mmaps"}) {
            Path folder = patch.resolve(root);
            if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            for (String name : list(folder)) {
                Path file = folder.resolve(name);
                if (Files.isSymbolicLink(file)) {
                    throw new IOException("MMAP_REPLAY_UNSAFE");
                }
                added.add(new GameDataManifest.FileEntry(root + "/" + name,
                        Files.size(file), sha256(file)));
            }
        }
        GameDataManifest.Result next = manifest.with(added);
        next.write(manifestFile(layout));
        FileModes.writeAtomic(commitFile(layout), FORMAT + " " +
                manifest.sha256 + " " + next.sha256 + "\n");
    }

    /**
     * Moves the files into the installed set, then exchanges the manifest and
     * the mark that names it. Every step can be repeated.
     */
    private static boolean apply(CompanionLayout layout) throws IOException {
        Path commit = commitFile(layout);
        if (!Files.exists(commit, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        String[] parts = String.valueOf(small(commit)).trim().split(" ");
        String installed = GameDataManifest.read(layout.gameManifest())
                .sha256;
        if (parts.length != 3 || !FORMAT.equals(parts[0]) ||
                !installed.equals(parts[1]) && !installed.equals(parts[2])) {
            // Other game data has been installed since; nothing of this fits.
            Files.delete(commit);
            ExtractionAttempt.deleteTree(layout.mmapReplayDir());
            return false;
        }
        GameDataManifest.Stored next =
                GameDataManifest.read(manifestFile(layout));
        if (!next.sha256.equals(parts[2])) {
            throw new IOException("MMAP_REPLAY_JOURNAL_INVALID");
        }
        for (String root : new String[]{"mmaps", "dbc"}) {
            Path from = patch(layout).resolve(root);
            Path to = layout.gameDataDir().resolve(root);
            if (!Files.exists(from, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            if (Files.isSymbolicLink(to) || !Files.isDirectory(to,
                    LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("MMAP_REPLAY_UNSAFE");
            }
            for (String name : list(from)) {
                GameDataManifest.FileEntry entry =
                        next.entry(root + "/" + name);
                Path file = from.resolve(name);
                if (entry == null || Files.isSymbolicLink(file) ||
                        Files.size(file) != entry.size ||
                        !sha256(file).equals(entry.sha256)) {
                    throw new IOException("MMAP_REPLAY_JOURNAL_INVALID");
                }
                Files.move(file, to.resolve(name),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            }
            FileModes.fsyncDir(to);
        }
        next.asResult().write(layout.gameManifest());
        FileModes.writeAtomic(layout.gameDataDir().resolve(MARKER),
                next.markerJson() + "\n");
        Files.delete(commit);
        FileModes.fsyncDir(commit.getParent());
        ExtractionAttempt.deleteTree(layout.mmapReplayDir());
        return true;
    }

    /** Installed reasons, as far as the manifest vouches for their file. */
    private static TreeMap<String, String> reasons(
            CompanionLayout layout, GameDataManifest.Stored manifest)
            throws IOException {
        GameDataManifest.FileEntry entry =
                manifest.entry(MmapSkips.SIDECAR_REL);
        if (entry == null) {
            return new TreeMap<>();
        }
        Path file = layout.gameDataDir().resolve(MmapSkips.SIDECAR_REL);
        Set<String> terrain = terrain(manifest);
        Set<Integer> objectMaps = new TreeSet<>();
        for (GameDataManifest.FileEntry tree : manifest.files()) {
            if (tree.path.matches("vmaps/[0-9]{4}\\.vmtree")) {
                objectMaps.add(Integer.parseInt(tree.path.substring(6, 10)));
            }
        }
        for (String tile : terrain) {
            objectMaps.remove(Integer.parseInt(tile.substring(0,
                    tile.indexOf('_'))));
        }
        return MmapSkips.readPublished(file, terrain, objectMaps);
    }

    private static Set<String> terrain(GameDataManifest.Stored manifest) {
        Set<String> tiles = new TreeSet<>();
        for (GameDataManifest.FileEntry entry : manifest.files()) {
            if (entry.path.matches(
                    "maps/[0-9]{4,}_[0-9]{2}_[0-9]{2}\\.map")) {
                tiles.add(entry.path.substring("maps/".length()));
            }
        }
        return tiles;
    }

    private static TreeMap<Integer, TreeSet<String>> unsettled(
            GameDataManifest.Stored manifest, Set<String> explained) {
        TreeMap<Integer, TreeSet<String>> open = new TreeMap<>();
        if (manifest.entry(RECEIPT) != null) {
            // A set with a receipt of its own must stay as it was made.
            return open;
        }
        for (String tile : terrain(manifest)) {
            if (explained.contains(tile) ||
                    manifest.entry("mmaps/" + tileName(tile)) != null) {
                continue;
            }
            int mapId = Integer.parseInt(tile.substring(0,
                    tile.indexOf('_')));
            TreeSet<String> tiles = open.get(mapId);
            if (tiles == null) {
                tiles = new TreeSet<>();
                open.put(mapId, tiles);
            }
            tiles.add(tile);
        }
        return open;
    }

    private static String tileName(String mapFile) {
        return mapFile.substring(0, mapFile.length() - ".map".length()) +
                ".mmtile";
    }

    private static Path patch(CompanionLayout layout) {
        return layout.mmapReplayDir().resolve("patch");
    }

    private static Path manifestFile(CompanionLayout layout) {
        return layout.mmapReplayDir().resolve("manifest.json");
    }

    private static Path commitFile(CompanionLayout layout) {
        return layout.mmapReplayDir().resolve("commit.txt");
    }

    /** Held by the generator; one that outlived its app has to end first. */
    private static Path childLock(CompanionLayout layout)
            throws IOException {
        Path lock = layout.stateDir().resolve("mmap-replay-child.lock");
        FileModes.requireNotSymlink(lock);
        if (!Files.exists(lock, LinkOption.NOFOLLOW_LINKS)) {
            FileModes.writeAtomic(lock, "");
        } else if (ExtractionRunStore.lockBusy(lock)) {
            throw new IOException("EXTRACTION_ALREADY_RUNNING");
        }
        return lock;
    }

    private static List<String> list(Path folder) throws IOException {
        List<String> names = new ArrayList<>();
        try (java.nio.file.DirectoryStream<Path> files =
                     Files.newDirectoryStream(folder)) {
            for (Path file : files) {
                names.add(file.getFileName().toString());
            }
        }
        return names;
    }

    private static String small(Path file) throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file,
                LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 4096L) {
            return null;
        }
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            for (int read = in.read(buffer); read >= 0;
                 read = in.read(buffer)) {
                digest.update(buffer, 0, read);
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest.digest()) {
                hex.append(String.format(Locale.US, "%02x", value));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException exc) {
            throw new IOException("SHA256_UNAVAILABLE", exc);
        }
    }
}
