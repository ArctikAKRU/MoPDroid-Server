package org.loa.companion.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Resumable on-phone extraction orchestration for the packaged ARM64 tools. */
public final class ExtractionEngine {
    public static final int TARGET_BUILD = TerrainCoverage.TARGET_BUILD;
    private static final long SMALL_SOURCE_HASH_LIMIT = 64L * 1024L * 1024L;
    private static final int SAMPLE_BYTES = 64 * 1024;
    private static final java.util.regex.Pattern TILE_NAME =
            java.util.regex.Pattern.compile(
                    "^([0-9]{4,})_([0-9]{2})_([0-9]{2})\\.map$");
    private static final String[] TABLE_TARGETS = {"dbc", "cameras"};
    private static final String[] VMAP_TARGETS = {"vmaps"};
    private static final java.util.regex.Pattern MMTILE_NAME =
            java.util.regex.Pattern.compile(
                    "^([0-9]{4,})_([0-9]{2})_([0-9]{2})\\.mmtile$");
    /** Side of a terrain tile. */
    private static final double TILE_YARDS = 1600.0 / 3.0;
    private static final int MMAP_BASE_HEADER_BYTES = 28;
    private static final long MAX_INVENTORY_BYTES = 256L * 1024L;

    public static final class Config {
        public final Path sourceRoot;
        public final Path dataDir;
        public final Path workDir;
        public final String locale;
        public final int targetBuild;
        public final boolean allowBuildOverride;
        public final int threads;
        public final Path mapExtractor;
        public final Path vmapExtractor;
        public final Path vmapAssembler;
        public final Path mmapGenerator;

        public Config(Path sourceRoot, Path dataDir, Path workDir,
                      String locale, int targetBuild,
                      boolean allowBuildOverride, int threads,
                      Path mapExtractor, Path vmapExtractor,
                      Path vmapAssembler, Path mmapGenerator) {
            this.sourceRoot = sourceRoot;
            this.dataDir = dataDir;
            this.workDir = workDir;
            this.locale = locale;
            this.targetBuild = targetBuild;
            this.allowBuildOverride = allowBuildOverride;
            this.threads = threads;
            this.mapExtractor = mapExtractor;
            this.vmapExtractor = vmapExtractor;
            this.vmapAssembler = vmapAssembler;
            this.mmapGenerator = mmapGenerator;
        }
    }

    public static final class ToolResult {
        public final int exitCode;
        public final boolean cancelled;

        public ToolResult(int exitCode, boolean cancelled) {
            this.exitCode = exitCode;
            this.cancelled = cancelled;
        }
    }

    public interface Executor {
        ToolResult run(String stage, List<String> argv, Path cwd, Path logFile,
                       Listener listener) throws IOException;
    }

    public interface Listener {
        boolean isCancelled();
        void heartbeat() throws IOException;
        void progress(String stage, int completed, int total);

        default void stageProgress(String stage, int stageCompleted,
                                   int stageTotal, int overallCompleted,
                                   int overallTotal) {
            progress(stage, overallCompleted, overallTotal);
        }

        default void stageProgress(String stage, int stageCompleted,
                                   int stageTotal, int overallCompleted,
                                   int overallTotal, boolean reused) {
            stageProgress(stage, stageCompleted, stageTotal,
                    overallCompleted, overallTotal);
        }

        default void mmapTileProgress(int mapId, int done, int total,
                                      int generated, int skipped,
                                      int reused) {
        }

        default void mmapProgress(int mapId, int mapsDone, int mapsTotal,
                                  int mapDone, int mapTotal, int generated,
                                  int skipped, int reused, int tilesDone,
                                  int tilesTotal, int reusedTiles,
                                  boolean reusedMap) {
        }
    }

    public static final class Result {
        public final int maps;
        public final int tiles;
        public final int mmapTiles;
        public final TerrainCoverage.Sidecar sidecar;
        public final String sourceFingerprint;

        Result(int maps, int tiles, int mmapTiles,
               TerrainCoverage.Sidecar sidecar,
               String sourceFingerprint) {
            this.maps = maps;
            this.tiles = tiles;
            this.mmapTiles = mmapTiles;
            this.sidecar = sidecar;
            this.sourceFingerprint = sourceFingerprint;
        }
    }

    private final Config config;
    private final Executor executor;
    private final Listener listener;
    private final Map<String, String> toolHashes = new TreeMap<>();
    private volatile int activeMmapMapId = -1;
    private volatile int activeMmapMapsDone;
    private volatile int activeMmapMapsTotal;
    private volatile int activeMmapTilesBase;
    private volatile int activeMmapTilesExpected;
    private volatile int activeMmapReusedBase;
    private volatile int activeMmapMapExpected;
    private volatile int lastNativeDone;
    private volatile int lastNativeGenerated;
    private volatile int lastNativeSkipped;
    private volatile int lastNativeReused;
    private volatile int lastMmapReusedTiles;

    public ExtractionEngine(Config config, Executor executor,
                            Listener listener) {
        this.config = config;
        this.executor = executor;
        this.listener = listener;
    }

    public Result run(boolean resume) throws IOException {
        validateConfig();
        ExtractionLock lease = ExtractionLock.acquire(config.workDir);
        try {
            return runWithRetain(resume, lease);
        } finally {
            lease.close();
        }
    }

    public Result runLeased(boolean resume, ExtractionLock lease)
            throws IOException {
        validateConfig();
        if (lease == null || !lease.covers(config.workDir)) {
            throw new IOException("EXTRACTION_LOCK_MISMATCH");
        }
        return runWithRetain(resume, lease);
    }

    private Result runWithRetain(boolean resume, ExtractionLock lease)
            throws IOException {
        try {
            return runLocked(resume);
        } catch (ExtractionProcessExecutor.ChildNotReapedException exc) {
            try {
                lease.retainUntilExited(exc.child());
            } catch (IOException retainExc) {
                exc.addSuppressed(retainExc);
            }
            throw exc;
        }
    }

    private Result runLocked(boolean resume) throws IOException {
        listener.heartbeat();
        listener.stageProgress("preflight", 0, -1, 0, -1);
        String sourceFp = sourceFingerprint(config.sourceRoot);
        for (Path tool : new Path[]{config.mapExtractor,
                config.vmapExtractor, config.vmapAssembler,
                config.mmapGenerator}) {
            requireTool(tool);
            toolHashes.put(tool.getFileName().toString(),
                    sha256File(tool));
        }
        if (!resume) {
            clearDirectory(config.dataDir, "EXTRACTION_DATA_UNSAFE");
            clearDirectory(config.workDir, "EXTRACTION_WORK_UNSAFE");
        }
        ensureDir(config.dataDir, "EXTRACTION_DATA_UNSAFE");
        ensureDir(config.workDir, "EXTRACTION_WORK_UNSAFE");
        checkStorage("preflight");
        Path statePath = config.workDir.resolve("state.txt");
        ExtractionState state = ExtractionState.open(statePath, resume,
                sourceFp);
        Path dataDbc = config.dataDir.resolve("dbc");
        Path dataCameras = config.dataDir.resolve("cameras");
        Path dataMaps = config.dataDir.resolve("maps");
        Path dataVmaps = config.dataDir.resolve("vmaps");
        Path dataMmaps = config.dataDir.resolve("mmaps");
        ensureDir(dataDbc, "EXTRACTION_DATA_UNSAFE");
        ensureDir(dataCameras, "EXTRACTION_DATA_UNSAFE");
        ensureDir(dataMaps, "EXTRACTION_DATA_UNSAFE");
        ensureDir(dataVmaps, "EXTRACTION_DATA_UNSAFE");
        ensureDir(dataMmaps, "EXTRACTION_DATA_UNSAFE");
        Path logs = config.workDir.resolve("logs");
        Path legacyStaging = config.workDir.resolve("staging");
        Path attempts = config.workDir.resolve("attempts");
        Path inventoryDir = config.workDir.resolve("inventories");
        Path reports = config.workDir.resolve("reports");
        ensureDir(logs, "EXTRACTION_WORK_UNSAFE");
        deleteTree(legacyStaging);
        ensureDir(attempts, "EXTRACTION_WORK_UNSAFE");
        ensureDir(inventoryDir, "EXTRACTION_WORK_UNSAFE");
        ensureDir(reports, "EXTRACTION_WORK_UNSAFE");
        if (!resume) {
            ExtractionAttempt.sweep(attempts, null);
        }

        int completed = 0;
        int total = 2;
        String tablesSig = signature("tables", sourceFp,
                toolHashes.get(config.mapExtractor.getFileName().toString()),
                String.valueOf(config.targetBuild));
        boolean tablesReused = tablesComplete(state, tablesSig, dataDbc,
                dataCameras);
        if (!tablesReused) {
            ExtractionAttempt.Ready ready = ExtractionAttempt.findReady(
                    attempts, "tables", "tables", tablesSig, -1);
            if (ready != null) {
                checkCancelled("publish_tables");
                ready.attempt.promoteDirectories(state, ready,
                        config.dataDir, TABLE_TARGETS);
                ready.attempt.cleanupQuietly();
                tablesReused = true;
            } else {
                ExtractionAttempt.sweep(attempts, "tables");
                runTables(attempts, logs, state, tablesSig, sourceFp);
            }
        } else {
            ExtractionAttempt.sweep(attempts, "tables");
        }
        completed++;
        listener.stageProgress("tables", 1, 1, completed, total,
                tablesReused);

        Map<Integer, String> mapNames = TerrainCoverage.parseMapDbc(
                dataDbc.resolve("Map.dbc"));
        if (mapNames.isEmpty()) {
            throw new IOException("TERRAIN_SOURCE_INVALID map-dbc-empty");
        }
        int processedMaps = 0;
        int mapCandidates = mapNames.size();
        List<Integer> mapIds = new ArrayList<>();
        List<Integer> withoutTerrain = new ArrayList<>();
        Map<Integer, Set<String>> mapInventories = new TreeMap<>();
        String mapToolHash = toolHashes.get(
                config.mapExtractor.getFileName().toString());
        for (int mapId : mapNames.keySet()) {
            checkCancelled("map");
            String key = "map:" + mapId;
            String baseSig = signature("map", sourceFp, mapToolHash,
                    String.valueOf(config.targetBuild), String.valueOf(mapId));
            String mapLabel = String.format(Locale.US, "map_%04d", mapId);
            Path inventoryPath = inventoryDir.resolve(
                    String.format(Locale.US, "%04d.txt", mapId));
            boolean mapReused = mapComplete(state, key, baseSig,
                    inventoryPath, dataMaps, mapId);
            if (!mapReused) {
                ExtractionAttempt.Ready ready =
                        ExtractionAttempt.findReadyValidated(attempts,
                                mapLabel, key, mapId, candidate -> {
                                    byte[] inventory = mapInventoryBytes(
                                            mapId, candidate.files);
                                    String expectedSig = signature(baseSig,
                                            sha256Bytes(inventory));
                                    if (!expectedSig.equals(
                                            candidate.signature)) {
                                        throw new IOException(
                                                "EXTRACTION_ATTEMPT_" +
                                                "SIGNATURE_MISMATCH");
                                    }
                                });
                if (ready != null) {
                    checkCancelled("publish_map_" + mapId);
                    try {
                        byte[] inventory = mapInventoryBytes(mapId,
                                ready.files);
                        ready.attempt.promoteFlat(state, ready,
                                config.dataDir, "maps", false,
                                inventoryPath, inventory);
                        ready.attempt.cleanupQuietly();
                        mapReused = true;
                    } catch (ExtractionAttempt.Unpromotable exc) {
                        ready.attempt.cleanupQuietly();
                        ExtractionAttempt.sweep(attempts, mapLabel);
                        checkCancelled("map_" + mapId);
                        runMap(mapId, attempts, logs, inventoryPath,
                                dataMaps, key, baseSig, sourceFp, state);
                    }
                } else {
                    ExtractionAttempt.sweep(attempts, mapLabel);
                    runMap(mapId, attempts, logs, inventoryPath, dataMaps,
                            key, baseSig, sourceFp, state);
                }
            } else {
                ExtractionAttempt.sweep(attempts, mapLabel);
            }
            Inventory inventory = parseInventory(inventoryPath, mapId);
            if (inventory.present && !inventory.tiles.isEmpty()) {
                mapIds.add(mapId);
                mapInventories.put(mapId, inventory.tiles);
            } else if (inventory.present) {
                withoutTerrain.add(mapId);
            }
            processedMaps++;
            listener.stageProgress("maps", processedMaps, mapCandidates,
                    -1, -1, mapReused);
        }
        if (mapIds.isEmpty()) {
            throw new IOException("TERRAIN_SOURCE_INVALID no-map-tiles");
        }
        TerrainCoverage.Expected expected =
                TerrainCoverage.expectedFromInventories(mapNames,
                        mapInventories);
        total += mapIds.size() + 1 + mapIds.size() + 1;
        completed = 1 + mapIds.size();
        listener.stageProgress("maps", processedMaps, mapCandidates,
                completed, total, false);

        Path sidecarPath = config.dataDir.resolve(
                TerrainCoverage.SIDECAR_REL);
        TerrainCoverage.Sidecar sidecar = TerrainCoverage.writeSidecar(
                config.dataDir, expected.tilePaths, config.targetBuild,
                config.allowBuildOverride, sidecarPath);
        completed++;
        listener.stageProgress("coverage", 1, 1, completed, total);

        String vmapToolEx = toolHashes.get(
                config.vmapExtractor.getFileName().toString());
        String vmapToolAsm = toolHashes.get(
                config.vmapAssembler.getFileName().toString());
        // What the movement maps of a map with terrain depend on. Still the
        // text of older versions, whose finished maps stay valid.
        String terrainSig = signature("vmaps", sourceFp, vmapToolEx,
                vmapToolAsm, joinIds(mapIds));
        List<Integer> allMaps = new ArrayList<>(mapNames.keySet());
        String vmapsSig = signature("vmaps", sourceFp, vmapToolEx,
                vmapToolAsm, "all-maps", joinIds(allMaps), "doors",
                sha256File(config.dataDir.resolve(
                        SolidObjects.DOOR_TABLE)));
        listener.stageProgress("vmaps", 0, 1, completed, total, false);
        boolean vmapsReused = vmapsComplete(state, vmapsSig, dataVmaps);
        if (!vmapsReused) {
            ExtractionAttempt.Ready ready = ExtractionAttempt.findReady(
                    attempts, "vmaps", "vmaps", vmapsSig, -1);
            if (ready != null) {
                checkCancelled("publish_vmaps");
                ready.attempt.promoteDirectories(state, ready,
                        config.dataDir, VMAP_TARGETS);
                ready.attempt.cleanupQuietly();
                vmapsReused = true;
            } else {
                ExtractionAttempt.sweep(attempts, "vmaps");
                runVmaps(allMaps, withoutTerrain, attempts, logs, state,
                        vmapsSig);
            }
        } else {
            ExtractionAttempt.sweep(attempts, "vmaps");
        }
        List<Walkable> walkables = new ArrayList<>();
        for (int mapId : mapIds) {
            Set<String> tiles = mapInventories.get(mapId);
            walkables.add(new Walkable(mapId, tiles, tiles.size(),
                    terrainSig));
        }
        List<Integer> objectMaps = objectMaps(dataVmaps,
                mapInventories.keySet());
        for (int mapId : objectMaps) {
            walkables.add(new Walkable(mapId, null, objectTiles(
                    dataVmaps.resolve(treeName(mapId))), vmapsSig));
        }
        total += objectMaps.size();
        completed++;
        listener.stageProgress("vmaps", 1, 1, completed, total,
                vmapsReused);

        String mmapToolHash = toolHashes.get(
                config.mmapGenerator.getFileName().toString());
        int mmapTiles = 0;
        int mmapDone = 0;
        long totalMmapTileCount = 0L;
        for (Walkable map : walkables) {
            totalMmapTileCount += map.tiles;
        }
        int totalMmapTiles = (int) Math.min(Integer.MAX_VALUE / 4L,
                totalMmapTileCount);
        int mmapTilesBase = 0;
        int mmapReusedBase = 0;
        listener.stageProgress("mmaps", 0, walkables.size(), completed,
                total, false);
        for (Walkable map : walkables) {
            final int mapId = map.id;
            checkCancelled("mmaps");
            String key = "mmap:" + mapId;
            // Not the worker count: it never changes tile contents, and a
            // thermal resume lowers it. Signing it would discard every
            // finished map and partial tile after one overheat pause.
            String baseSig = signature("mmaps", sourceFp, mmapToolHash,
                    mapToolHash, String.valueOf(mapId), map.vmaps);
            String mmapLabel = String.format(Locale.US, "mmap_%04d",
                    mapId);
            Path reportPath = reports.resolve(
                    String.format(Locale.US, "%04d.txt", mapId));
            boolean mmapReused = mmapComplete(state, key, baseSig,
                    reportPath, dataMmaps, mapId, map.terrain);
            int mmapTilesBefore = mmapTiles;
            if (!mmapReused) {
                ExtractionAttempt.Ready ready =
                        ExtractionAttempt.findReadyValidated(attempts,
                                mmapLabel, key, mapId, candidate -> {
                                    Path rawReport = candidate.attempt.root()
                                            .resolve("raw/skip-report.txt");
                                    if (Files.isSymbolicLink(rawReport) ||
                                            !Files.isRegularFile(rawReport,
                                                    LinkOption.NOFOLLOW_LINKS)) {
                                        throw new IOException(
                                                "EXTRACTION_ATTEMPT_" +
                                                "SIGNATURE_MISMATCH");
                                    }
                                    String expectedSig = signature(baseSig,
                                            sha256File(rawReport));
                                    if (!expectedSig.equals(
                                            candidate.signature)) {
                                        throw new IOException(
                                                "EXTRACTION_ATTEMPT_" +
                                                "SIGNATURE_MISMATCH");
                                    }
                                });
                if (ready != null) {
                    checkCancelled("publish_mmap_" + mapId);
                    try {
                        Path rawReport = ready.attempt.root()
                                .resolve("raw/skip-report.txt");
                        byte[] report = Files.readAllBytes(rawReport);
                        ready.attempt.promoteFlat(state, ready,
                                config.dataDir, "mmaps", true, reportPath,
                                report);
                        mmapReused = true;
                        for (String rel : ready.files.keySet()) {
                            if (rel.endsWith(".mmtile")) {
                                mmapTiles++;
                            }
                        }
                        ready.attempt.cleanupQuietly();
                        ExtractionAttempt.sweep(attempts, mmapLabel);
                    } catch (ExtractionAttempt.Unpromotable exc) {
                        ready.attempt.cleanupQuietly();
                        checkCancelled("mmap_" + mapId);
                        mmapTiles += runMmapTracked(map, mmapDone,
                                walkables.size(), mmapTilesBase,
                                totalMmapTiles, mmapReusedBase, attempts,
                                reportPath, logs, dataMmaps, key, baseSig,
                                sourceFp, state);
                    }
                } else {
                    mmapTiles += runMmapTracked(map, mmapDone,
                            walkables.size(), mmapTilesBase, totalMmapTiles,
                            mmapReusedBase, attempts, reportPath, logs,
                            dataMmaps, key, baseSig, sourceFp, state);
                }
            } else {
                ExtractionAttempt.sweep(attempts, mmapLabel);
                for (String rel : state.receipt(key).files.keySet()) {
                    if (rel.endsWith(".mmtile")) {
                        mmapTiles++;
                    }
                }
            }
            int mapExpected = map.tiles;
            if (mmapReused) {
                int reusedCount = Math.max(0, Math.min(mapExpected,
                        mmapTiles - mmapTilesBefore));
                int skippedCount = Math.max(0,
                        mapExpected - reusedCount);
                int doneTiles = Math.min(totalMmapTiles,
                        mmapTilesBase + mapExpected);
                int reusedTiles = Math.min(doneTiles,
                        mmapReusedBase + reusedCount);
                listener.mmapProgress(mapId, mmapDone, walkables.size(),
                        mapExpected, mapExpected, 0, skippedCount,
                        reusedCount, doneTiles, totalMmapTiles, reusedTiles,
                        true);
                mmapTilesBase = doneTiles;
                mmapReusedBase = reusedTiles;
            } else {
                mmapTilesBase = Math.min(totalMmapTiles,
                        mmapTilesBase + mapExpected);
                mmapReusedBase = Math.min(mmapTilesBase,
                        mmapReusedBase + Math.max(0, lastMmapReusedTiles));
            }
            completed++;
            mmapDone++;
            listener.stageProgress("mmaps", mmapDone, walkables.size(),
                    completed, total, mmapReused);
        }
        checkCancelled("mmap_evidence");
        publishSkips(walkables, state, reports, dataMmaps);
        MmapSkips.publishObjectMaps(config.dataDir, objectMaps);
        return new Result(walkables.size(), expected.tilePaths.size(),
                mmapTiles, sidecar, sourceFp);
    }

    /**
     * Keeps the generator's reasons for tiles without a movement map with
     * the data; the reports themselves go away with the work folder. Maps
     * finished by an earlier run count the same, so each one is checked
     * against its report again.
     */
    private void publishSkips(List<Walkable> maps, ExtractionState state,
                              Path reports, Path dataMmaps)
            throws IOException {
        TreeMap<String, String> skips = new TreeMap<>();
        for (Walkable map : maps) {
            Path report = reports.resolve(String.format(Locale.US,
                    "%04d.txt", map.id));
            MmapValidation found = validateMmapOutputs(map.id, report,
                    dataMmaps, map.terrain);
            ExtractionState.Receipt receipt = state.receipt("mmap:" +
                    map.id);
            if (receipt == null || !found.present.equals(
                    new TreeSet<>(receipt.files.keySet()))) {
                throw new IOException("EXTRACTION_MMAP_UNEXPECTED map=" +
                        map.id);
            }
            skips.putAll(found.skips);
        }
        MmapSkips.publish(config.dataDir, skips);
    }

    /** A map that gets movement maps. */
    private static final class Walkable {
        final int id;
        /** Its terrain tiles; null for one large object without terrain. */
        final Set<String> terrain;
        /** How many tiles to expect, for an object only from its size. */
        final int tiles;
        /** Names the solid objects that the movement maps are made of. */
        final String vmaps;

        Walkable(int id, Set<String> terrain, int tiles, String vmaps) {
            this.id = id;
            this.terrain = terrain;
            this.tiles = tiles;
            this.vmaps = vmaps;
        }
    }

    private static String treeName(int mapId) {
        return String.format(Locale.US, "%04d.vmtree", mapId);
    }

    /**
     * Maps that consist of one large object and have no terrain, as many
     * dungeons do: there is a tree of solid objects but no terrain tile.
     */
    private static List<Integer> objectMaps(Path vmaps,
                                            Set<Integer> terrain)
            throws IOException {
        TreeSet<Integer> maps = new TreeSet<>();
        try (java.nio.file.DirectoryStream<Path> trees =
                     Files.newDirectoryStream(vmaps, "*.vmtree")) {
            for (Path tree : trees) {
                String name = tree.getFileName().toString();
                if (name.matches("[0-9]{4}\\.vmtree")) {
                    maps.add(Integer.parseInt(name.substring(0, 4)));
                }
            }
        } catch (java.nio.file.DirectoryIteratorException exc) {
            throw exc.getCause();
        }
        maps.removeAll(terrain);
        return new ArrayList<>(maps);
    }

    /**
     * Tiles that such an object covers, from the bounds in its tree file.
     * Only for the progress; the generator decides on the tiles itself.
     */
    static int objectTiles(Path tree) throws IOException {
        byte[] head = new byte[37];
        try (java.io.DataInputStream in = new java.io.DataInputStream(
                Files.newInputStream(tree, LinkOption.NOFOLLOW_LINKS))) {
            in.readFully(head);
        } catch (java.io.EOFException exc) {
            return 1;
        }
        // Magic (8), one flag, "NODE", then the lowest and highest corner.
        ByteBuffer bounds = ByteBuffer.wrap(head)
                .order(ByteOrder.LITTLE_ENDIAN);
        long tiles = 1L;
        for (int axis = 0; axis < 2; axis++) {
            double low = Math.floor(bounds.getFloat(13 + axis * 4) /
                    TILE_YARDS);
            double high = Math.floor(bounds.getFloat(25 + axis * 4) /
                    TILE_YARDS);
            if (!(low >= 0.0 && high < 64.0 && low <= high)) {
                return 1;
            }
            tiles *= (long) (high - low) + 1L;
        }
        return (int) tiles;
    }

    private void validateConfig() throws IOException {
        if (config == null || config.sourceRoot == null ||
                config.dataDir == null || config.workDir == null ||
                config.mapExtractor == null || config.vmapExtractor == null ||
                config.vmapAssembler == null || config.mmapGenerator == null) {
            throw new IOException("EXTRACTION_ARGUMENT_NULL");
        }
        if (config.locale == null ||
                !config.locale.matches("[a-z]{2}[A-Z]{2}")) {
            throw new IOException("EXTRACTION_INVALID_LOCALE");
        }
        if (config.targetBuild != TARGET_BUILD) {
            throw new IOException("EXTRACTION_INVALID_TARGET_BUILD");
        }
        if (config.threads < 1 || config.threads > 4) {
            throw new IOException("EXTRACTION_INVALID_THREADS");
        }
        Path source = config.sourceRoot.toAbsolutePath().normalize();
        Path data = config.dataDir.toAbsolutePath().normalize();
        Path work = config.workDir.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(source) ||
                !Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(source.resolve("Data")) ||
                !Files.isDirectory(source.resolve("Data"),
                        LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_SOURCE_MISSING");
        }
        if (data.equals(work) || data.startsWith(work) ||
                work.startsWith(data) || data.startsWith(source) ||
                source.startsWith(data) || data.equals(source) ||
                work.equals(source) || work.startsWith(source) ||
                source.startsWith(work)) {
            throw new IOException("EXTRACTION_DIRECTORY_UNSAFE");
        }
    }

    /**
     * Identifies everything besides the source that decides extraction output:
     * bundled tools, formats, build, locale and coverage policy. Retained
     * output may only be finalized by the producer that made it.
     */
    public static String producerIdentity(Config config) throws IOException {
        if (config == null) {
            throw new IOException("EXTRACTION_ARGUMENT_NULL");
        }
        List<String> parts = new ArrayList<>(java.util.Arrays.asList(
                "loa-extraction-producer/v1", ExtractionState.SCHEMA,
                GameDataManifest.SCHEMA, TerrainCoverage.SIDECAR_SCHEMA,
                String.valueOf(config.targetBuild), config.locale,
                "terrain-coverage=required", "mmap-skips=published",
                "object-maps=included", "doors=included",
                "build-override=" + config.allowBuildOverride));
        for (Path tool : new Path[]{config.mapExtractor,
                config.vmapExtractor, config.vmapAssembler,
                config.mmapGenerator}) {
            requireTool(tool);
            parts.add(sha256File(tool));
        }
        return signature(parts.toArray(new String[0]));
    }

    private static void requireTool(Path tool) throws IOException {
        if (tool == null || Files.isSymbolicLink(tool) ||
                !Files.isRegularFile(tool, LinkOption.NOFOLLOW_LINKS) ||
                !Files.isExecutable(tool)) {
            throw new IOException("EXTRACTION_TOOL_MISSING " +
                    (tool == null ? "null" : tool.getFileName()));
        }
    }

    private void checkStorage(String stage) throws IOException {
        ExtractionStorage.check(config.dataDir, stage);
    }

    public static void requireUnchangedSource(Path sourceRoot,
                                              String expectedFingerprint)
            throws IOException {
        if (expectedFingerprint == null ||
                !expectedFingerprint.matches("[0-9a-f]{64}")) {
            throw new IOException("EXTRACTION_SOURCE_CHANGED");
        }
        String actual;
        try {
            actual = sourceFingerprint(sourceRoot);
        } catch (IOException exc) {
            String message = exc.getMessage();
            if (message != null &&
                    message.startsWith("EXTRACTION_SOURCE_UNSAFE")) {
                throw exc;
            }
            if (!(exc instanceof java.nio.file.NoSuchFileException)) {
                // Could not be read right now, which proves nothing changed.
                throw new IOException("EXTRACTION_SOURCE_UNREADABLE", exc);
            }
            throw new IOException("EXTRACTION_SOURCE_CHANGED", exc);
        }
        if (!expectedFingerprint.equals(actual)) {
            throw new IOException("EXTRACTION_SOURCE_CHANGED");
        }
    }

    static String sourceFingerprint(Path sourceRoot) throws IOException {
        Path data = sourceRoot.resolve("Data");
        final List<Path> files = new ArrayList<>();
        Files.walkFileTree(data, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir,
                                                     BasicFileAttributes attrs)
                    throws IOException {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                    throw new IOException("EXTRACTION_SOURCE_UNSAFE");
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file,
                                             BasicFileAttributes attrs)
                    throws IOException {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(file) ||
                        !attrs.isRegularFile()) {
                    throw new IOException("EXTRACTION_SOURCE_UNSAFE");
                }
                files.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(files, (a, b) -> data.relativize(a).toString()
                .compareTo(data.relativize(b).toString()));
        long total = 0;
        for (Path file : files) {
            total += Files.size(file);
        }
        boolean hashContent = total <= SMALL_SOURCE_HASH_LIMIT;
        MessageDigest digest = sha256();
        update(digest, "loa-extraction-source/v2\n");
        for (Path file : files) {
            String rel = data.relativize(file).toString()
                    .replace('\\', '/');
            if (!validRelativePath(rel)) {
                throw new IOException("EXTRACTION_SOURCE_UNSAFE");
            }
            update(digest, rel + ":" + Files.size(file) + ":");
            if (hashContent) {
                update(digest, sha256File(file));
            } else {
                update(digest, String.valueOf(Files.getLastModifiedTime(file)
                        .toMillis()));
                update(digest, sha256Sample(file));
            }
            update(digest, "\n");
        }
        return hex(digest.digest());
    }

    /** The extractors end with 1 and name the game file if one is bad. */
    private static IOException toolFailed(String stage, ToolResult result,
                                          Path log) {
        SourceProblem problem = result.exitCode == 1 ?
                SourceProblem.inLog(log) : null;
        return new IOException(problem == null ?
                "EXTRACTION_TOOL_FAILED stage=" + stage + " rc=" +
                        result.exitCode :
                SourceProblem.DAMAGED + " stage=" + stage + " " +
                        problem.detail());
    }

    private void runTables(Path attempts, Path logs, ExtractionState state,
                           String sig, String sourceFp) throws IOException {
        ExtractionAttempt attempt = ExtractionAttempt.create(attempts, "tables");
        try {
            Path stageDir = attempt.out();
            List<String> argv = new ArrayList<>();
            argv.add(config.mapExtractor.toString());
            argv.add("-i");
            argv.add(config.sourceRoot.toString());
            argv.add("-o");
            argv.add(stageDir.toString());
            argv.add("-e");
            argv.add("6");
            argv.add("-b");
            argv.add(String.valueOf(config.targetBuild));
            ToolResult result = runTool("tables", argv, attempt.raw(),
                    logs.resolve("tables.log"));
            if (result.exitCode != 0) {
                throw toolFailed("tables", result, logs.resolve("tables.log"));
            }
            Path stagedDbc = stageDir.resolve("dbc");
            Path stagedCameras = stageDir.resolve("cameras");
            if (Files.isSymbolicLink(stagedDbc) ||
                    !Files.isDirectory(stagedDbc, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("EXTRACTION_TABLES_MISSING");
            }
            TerrainCoverage.parseMapDbc(stagedDbc.resolve("Map.dbc"));
            if (!Files.exists(stagedCameras, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isSymbolicLink(stagedCameras)) {
                Files.createDirectories(stagedCameras);
            }
            Map<String, ExtractionState.FileRecord> records =
                    attempt.collectOutputRecords();
            if (!records.containsKey("dbc/Map.dbc") ||
                    records.size() < 2) {
                throw new IOException("EXTRACTION_TABLES_MISSING");
            }
            checkCancelled("publish_tables");
            attempt.writeReady("tables", sig, -1, records);
            ExtractionAttempt.Ready ready = ExtractionAttempt.readReady(
                    attempt.root(), "tables", sig, -1);
            attempt.promoteDirectories(state, ready, config.dataDir,
                    TABLE_TARGETS);
            attempt.cleanupQuietly();
        } catch (IOException exc) {
            if (!(exc instanceof ExtractionProcessExecutor
                    .ChildNotReapedException) &&
                    !Files.exists(attempt.readyPath(),
                            LinkOption.NOFOLLOW_LINKS)) {
                attempt.cleanupQuietly();
            }
            throw exc;
        } catch (RuntimeException exc) {
            if (!Files.exists(attempt.readyPath(),
                    LinkOption.NOFOLLOW_LINKS)) {
                attempt.cleanupQuietly();
            }
            throw exc;
        }
    }

    private boolean tablesComplete(ExtractionState state, String sig,
                                   Path dbc, Path cameras) {
        ExtractionState.Receipt receipt = state.receipt("tables");
        if (receipt == null || !receipt.signature.equals(sig)) {
            return false;
        }
        try {
            Map<String, ExtractionState.FileRecord> actual =
                    collectTableRecords();
            return sameRecords(receipt.files, actual) &&
                    actual.containsKey("dbc/Map.dbc") &&
                    actual.size() >= 2;
        } catch (IOException | RuntimeException exc) {
            return false;
        }
    }

    private void runMap(int mapId, Path attempts, Path logs,
                        Path inventoryPath, Path dataMaps, String key,
                        String baseSig, String sourceFp,
                        ExtractionState state) throws IOException {
        String label = String.format(Locale.US, "map_%04d", mapId);
        ExtractionAttempt attempt = ExtractionAttempt.create(attempts, label);
        try {
            Path out = attempt.out();
            Path stagedMaps = out.resolve("maps");
            ensureDir(stagedMaps, "EXTRACTION_WORK_UNSAFE");
            Path rawInventory = attempt.raw().resolve("inventory.txt");
            List<String> argv = new ArrayList<>();
            argv.add(config.mapExtractor.toString());
            argv.add("-i");
            argv.add(config.sourceRoot.toString());
            argv.add("-o");
            argv.add(out.toString());
            argv.add("-e");
            argv.add("1");
            argv.add("-b");
            argv.add(String.valueOf(config.targetBuild));
            argv.add("-m");
            argv.add(String.valueOf(mapId));
            argv.add("-n");
            argv.add(rawInventory.toString());
            ToolResult result = runTool(String.format(Locale.US,
                    "map_%04d", mapId), argv, attempt.raw(),
                    logs.resolve(String.format(Locale.US,
                            "map_%04d.log", mapId)));
            if (result.exitCode != 0) {
                throw toolFailed("map_" + mapId, result, logs.resolve(
                        String.format(Locale.US, "map_%04d.log", mapId)));
            }
            Inventory inventory = parseInventory(rawInventory, mapId);
            Set<String> produced = listNames(stagedMaps);
            if (!inventory.present) {
                if (!produced.isEmpty()) {
                    throw new IOException(
                            "EXTRACTION_MAP_INVENTORY_MISMATCH map=" +
                                    mapId);
                }
            } else {
                if (!produced.equals(inventory.tiles)) {
                    throw new IOException(
                            "EXTRACTION_MAP_TILE_SET map=" + mapId +
                                    " expected=" + inventory.tiles.size() +
                                    " actual=" + produced.size());
                }
                for (String name : inventory.tiles) {
                    TerrainCoverage.validateMapFile(
                            stagedMaps.resolve(name));
                }
            }
            Map<String, ExtractionState.FileRecord> records =
                    attempt.collectOutputRecords();
            TreeSet<String> expectedRecords = new TreeSet<>();
            for (String name : produced) {
                expectedRecords.add("maps/" + name);
            }
            byte[] inventoryBytes = mapInventoryBytes(mapId, produced);
            if (!new TreeSet<>(records.keySet()).equals(expectedRecords)) {
                throw new IOException(
                        "EXTRACTION_MAP_INVENTORY_MISMATCH map=" + mapId);
            }
            String actualSig = signature(baseSig,
                    sha256Bytes(inventoryBytes));
            checkCancelled("publish_map_" + mapId);
            attempt.writeReady(key, actualSig, mapId, records);
            ExtractionAttempt.Ready ready = ExtractionAttempt.readReady(
                    attempt.root(), key, actualSig, mapId);
            attempt.promoteFlat(state, ready, config.dataDir, "maps", false,
                    inventoryPath, inventoryBytes);
            attempt.cleanupQuietly();
        } catch (IOException exc) {
            if (!(exc instanceof ExtractionProcessExecutor
                    .ChildNotReapedException) &&
                    (exc instanceof ExtractionAttempt.Unpromotable ||
                            !Files.exists(attempt.readyPath(),
                                    LinkOption.NOFOLLOW_LINKS))) {
                attempt.cleanupQuietly();
            }
            throw exc;
        } catch (RuntimeException exc) {
            if (!Files.exists(attempt.readyPath(),
                    LinkOption.NOFOLLOW_LINKS)) {
                attempt.cleanupQuietly();
            }
            throw exc;
        }
    }

    private boolean mapComplete(ExtractionState state, String key,
                                String baseSig, Path inventoryPath,
                                Path dataMaps, int mapId) {
        ExtractionState.Receipt receipt = state.receipt(key);
        if (receipt == null) {
            return false;
        }
        try {
            boolean repair = false;
            Inventory inventory;
            String actualSig;
            byte[] inventoryBytes = null;
            if (ExtractionState.exists(inventoryPath)) {
                inventory = parseInventory(inventoryPath, mapId);
                actualSig = signature(baseSig, sha256File(inventoryPath));
            } else {
                inventoryBytes = mapInventoryBytes(mapId, receipt.files);
                inventory = parseInventoryLines(java.util.Arrays.asList(
                        new String(inventoryBytes,
                                StandardCharsets.UTF_8).split("\n")),
                        mapId);
                actualSig = signature(baseSig,
                        sha256Bytes(inventoryBytes));
                repair = true;
            }
            if (!receipt.signature.equals(actualSig)) {
                return false;
            }
            boolean complete;
            if (!inventory.present) {
                complete = receipt.files.isEmpty() &&
                        noMapFiles(dataMaps, mapId);
            } else {
                TreeSet<String> expectedPaths = new TreeSet<>();
                for (String name : inventory.tiles) {
                    String rel = "maps/" + name;
                    expectedPaths.add(rel);
                    Path path = dataMaps.resolve(name);
                    if (!Files.isRegularFile(path,
                            LinkOption.NOFOLLOW_LINKS)) {
                        return false;
                    }
                    TerrainCoverage.validateMapFile(path);
                }
                if (!new TreeSet<>(receipt.files.keySet())
                        .equals(expectedPaths)) {
                    return false;
                }
                Map<String, ExtractionState.FileRecord> actual =
                        collectRecords(config.dataDir, "maps");
                for (String rel : expectedPaths) {
                    ExtractionState.FileRecord recorded =
                            receipt.files.get(rel);
                    ExtractionState.FileRecord found = actual.get(rel);
                    if (recorded == null || found == null ||
                            recorded.size != found.size ||
                            !recorded.sha256.equals(found.sha256)) {
                        return false;
                    }
                }
                complete = mapFileNames(dataMaps, mapId)
                        .equals(inventory.tiles);
            }
            if (complete && repair) {
                FileModes.requireNotSymlink(inventoryPath);
                FileModes.writeAtomic(inventoryPath, inventoryBytes);
            }
            return complete;
        } catch (IOException | RuntimeException exc) {
            return false;
        }
    }

    private final class Inventory {
        final boolean present;
        final TreeSet<String> tiles;

        Inventory(boolean present, TreeSet<String> tiles) {
            this.present = present;
            this.tiles = tiles;
        }
    }

    private Inventory parseInventory(Path path, int mapId)
            throws IOException {
        if (Files.isSymbolicLink(path) ||
                !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_INVENTORY_MISSING map=" +
                    mapId);
        }
        byte[] data;
        try (SeekableByteChannel channel = Files.newByteChannel(path,
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long length = channel.size();
            if (length <= 0 || length > MAX_INVENTORY_BYTES) {
                throw new IOException("EXTRACTION_INVENTORY_INVALID map=" +
                        mapId);
            }
            ByteArrayOutputStream output =
                    new ByteArrayOutputStream((int) length);
            ByteBuffer buffer = ByteBuffer.allocate(8192);
            int total = 0;
            for (;;) {
                buffer.clear();
                int count = channel.read(buffer);
                if (count < 0) {
                    break;
                }
                if (count == 0) {
                    continue;
                }
                total += count;
                if (total > MAX_INVENTORY_BYTES) {
                    throw new IOException(
                            "EXTRACTION_INVENTORY_INVALID map=" + mapId);
                }
                output.write(buffer.array(), 0, count);
            }
            data = output.toByteArray();
            if (data.length != length || data.length == 0 ||
                    data[data.length - 1] != '\n') {
                throw new IOException("EXTRACTION_INVENTORY_INVALID map=" +
                        mapId);
            }
        }
        for (byte value : data) {
            int unsigned = value & 0xff;
            if (unsigned != '\n' &&
                    (unsigned < 0x20 || unsigned > 0x7e)) {
                throw new IOException(
                        "EXTRACTION_INVENTORY_INVALID map=" + mapId);
            }
        }
        String text = new String(data, 0, data.length - 1,
                StandardCharsets.US_ASCII);
        return parseInventoryLines(java.util.Arrays.asList(
                text.split("\n", -1)), mapId);
    }

    private Inventory parseInventoryLines(List<String> lines, int mapId)
            throws IOException {
        boolean seenMap = false;
        boolean seenEnd = false;
        boolean present = false;
        TreeSet<String> tiles = new TreeSet<>();
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || !line.equals(raw)) {
                throw new IOException(
                        "EXTRACTION_INVENTORY_INVALID map=" + mapId);
            }
            if (seenEnd) {
                throw new IOException(
                        "EXTRACTION_INVENTORY_INVALID map=" + mapId);
            }
            if (line.startsWith("end ")) {
                String[] parts = line.split(" ");
                if (!seenMap || parts.length != 2 ||
                        !parts[1].matches("0|[1-9][0-9]{0,3}")) {
                    throw new IOException(
                            "EXTRACTION_INVENTORY_INVALID map=" + mapId);
                }
                int declared;
                try {
                    declared = Integer.parseInt(parts[1]);
                } catch (NumberFormatException exc) {
                    throw new IOException(
                            "EXTRACTION_INVENTORY_INVALID map=" + mapId,
                            exc);
                }
                if (declared > 4096 || declared != tiles.size() ||
                        (!present && declared != 0)) {
                    throw new IOException(
                            "EXTRACTION_INVENTORY_INVALID map=" + mapId);
                }
                seenEnd = true;
                continue;
            }
            if (line.startsWith("map ")) {
                String[] parts = line.split(" ");
                if (parts.length != 3 || seenMap ||
                        !String.valueOf(mapId).equals(parts[1]) ||
                        !("present".equals(parts[2]) ||
                                "absent".equals(parts[2]))) {
                    throw new IOException(
                            "EXTRACTION_INVENTORY_INVALID map=" + mapId);
                }
                seenMap = true;
                present = "present".equals(parts[2]);
                continue;
            }
            if (!seenMap || !present || !line.startsWith("maps/")) {
                throw new IOException(
                        "EXTRACTION_INVENTORY_INVALID map=" + mapId);
            }
            String name = line.substring("maps/".length());
            java.util.regex.Matcher match = TILE_NAME.matcher(name);
            if (!match.matches()) {
                throw new IOException(
                        "EXTRACTION_INVENTORY_INVALID map=" + mapId);
            }
            int parsedMap = Integer.parseInt(match.group(1));
            int y = Integer.parseInt(match.group(2));
            int x = Integer.parseInt(match.group(3));
            if (parsedMap != mapId || x >= 64 || y >= 64) {
                throw new IOException(
                        "EXTRACTION_INVENTORY_INVALID map=" + mapId);
            }
            String canonical = String.format(Locale.US,
                    "%04d_%02d_%02d.map", mapId, y, x);
            if (!name.equals(canonical) || !tiles.add(name)) {
                throw new IOException(
                        "EXTRACTION_INVENTORY_INVALID map=" + mapId);
            }
        }
        if (!seenMap) {
            throw new IOException("EXTRACTION_INVENTORY_MISSING map=" +
                    mapId);
        }
        if (!seenEnd) {
            throw new IOException(
                    "EXTRACTION_INVENTORY_INVALID map=" + mapId);
        }
        return new Inventory(present, tiles);
    }

    private void runVmaps(List<Integer> mapIds,
                          Collection<Integer> withoutTerrain, Path attempts,
                          Path logs, ExtractionState state, String sig)
            throws IOException {
        ExtractionAttempt attempt = ExtractionAttempt.create(attempts, "vmaps");
        try {
            Path raw = attempt.raw();
            Path out = attempt.out();
            Path vmapsOut = out.resolve("vmaps");
            ensureDir(vmapsOut, "EXTRACTION_WORK_UNSAFE");
            List<String> exArgs = new ArrayList<>();
            exArgs.add(config.vmapExtractor.toString());
            exArgs.add("-d");
            exArgs.add(config.sourceRoot.resolve("Data").toString());
            exArgs.add("-b");
            exArgs.add(String.valueOf(config.targetBuild));
            exArgs.add("-m");
            exArgs.add(joinIds(mapIds));
            Path doors = config.dataDir.resolve(SolidObjects.DOOR_TABLE);
            exArgs.add("--gameobjects");
            exArgs.add(doors.toString());
            ToolResult exResult = runTool("vmaps_extract", exArgs, raw,
                    logs.resolve("vmap4extractor.log"));
            if (exResult.exitCode != 0) {
                throw toolFailed("vmaps_extract", exResult,
                        logs.resolve("vmap4extractor.log"));
            }
            Path buildings = raw.resolve("Buildings");
            if (Files.isSymbolicLink(buildings) ||
                    !Files.isDirectory(buildings, LinkOption.NOFOLLOW_LINKS) ||
                    listNames(buildings).isEmpty()) {
                throw new IOException("EXTRACTION_VMAPS_NO_RAW_OUTPUT");
            }
            List<String> asmArgs = new ArrayList<>();
            asmArgs.add(config.vmapAssembler.toString());
            asmArgs.add(buildings.toString());
            asmArgs.add(vmapsOut.toString());
            ToolResult asmResult = runTool("vmaps_assemble", asmArgs, raw,
                    logs.resolve("vmap4assembler.log"));
            if (asmResult.exitCode != 0) {
                throw new IOException("EXTRACTION_TOOL_FAILED " +
                        "stage=vmaps_assemble rc=" + asmResult.exitCode);
            }
            if (listNames(vmapsOut).isEmpty()) {
                throw new IOException("EXTRACTION_VMAPS_NO_OUTPUT");
            }
            checkCancelled("verify_vmaps");
            String found = SolidObjects.verify(buildings, vmapsOut, doors,
                    withoutTerrain).summary() + "\n";
            Files.write(logs.resolve("solid-objects.log"),
                    found.getBytes(StandardCharsets.UTF_8));
            Map<String, ExtractionState.FileRecord> records =
                    attempt.collectOutputRecords();
            if (records.isEmpty()) {
                throw new IOException("EXTRACTION_VMAPS_NO_OUTPUT");
            }
            checkCancelled("publish_vmaps");
            attempt.writeReady("vmaps", sig, -1, records);
            ExtractionAttempt.Ready ready = ExtractionAttempt.readReady(
                    attempt.root(), "vmaps", sig, -1);
            attempt.promoteDirectories(state, ready, config.dataDir,
                    VMAP_TARGETS);
            attempt.cleanupQuietly();
        } catch (IOException exc) {
            if (!(exc instanceof ExtractionProcessExecutor
                    .ChildNotReapedException) &&
                    !Files.exists(attempt.readyPath(),
                            LinkOption.NOFOLLOW_LINKS)) {
                attempt.cleanupQuietly();
            }
            throw exc;
        } catch (RuntimeException exc) {
            if (!Files.exists(attempt.readyPath(),
                    LinkOption.NOFOLLOW_LINKS)) {
                attempt.cleanupQuietly();
            }
            throw exc;
        }
    }

    private Map<String, ExtractionState.FileRecord> collectTableRecords()
            throws IOException {
        Map<String, ExtractionState.FileRecord> records =
                collectRecords(config.dataDir, "dbc", "cameras");
        // Written by later steps, not by the table extractor.
        records.remove(TerrainCoverage.SIDECAR_REL);
        records.remove(MmapSkips.SIDECAR_REL);
        records.remove(MmapSkips.OBJECT_MAPS_REL);
        return records;
    }

    private boolean vmapsComplete(ExtractionState state, String sig,
                                  Path dataVmaps) {
        ExtractionState.Receipt receipt = state.receipt("vmaps");
        if (receipt == null || !receipt.signature.equals(sig)) {
            return false;
        }
        try {
            Map<String, ExtractionState.FileRecord> actual =
                    collectRecords(config.dataDir, "vmaps");
            return !actual.isEmpty() && sameRecords(receipt.files, actual);
        } catch (IOException | RuntimeException exc) {
            return false;
        }
    }

    private int runMmapTracked(Walkable map, int mapsDone, int mapsTotal,
                               int tilesBase, int tilesTotal,
                               int reusedBase, Path attempts,
                               Path reportPath, Path logs, Path dataMmaps,
                               String key, String baseSig, String sourceFp,
                               ExtractionState state) throws IOException {
        int mapId = map.id;
        int mapExpected = map.tiles;
        activeMmapMapId = mapId;
        activeMmapMapsDone = mapsDone;
        activeMmapMapsTotal = mapsTotal;
        activeMmapTilesBase = tilesBase;
        activeMmapTilesExpected = tilesTotal;
        activeMmapReusedBase = reusedBase;
        activeMmapMapExpected = mapExpected;
        lastNativeDone = 0;
        lastNativeGenerated = 0;
        lastNativeSkipped = 0;
        lastNativeReused = 0;
        lastMmapReusedTiles = 0;
        listener.mmapProgress(mapId, mapsDone, mapsTotal, 0, mapExpected,
                0, 0, 0, tilesBase, tilesTotal, reusedBase, false);
        try {
            int tiles = runMmap(mapId, attempts, reportPath, logs,
                    dataMmaps, key, baseSig, sourceFp, map.terrain, state);
            int generated = Math.max(0, lastNativeGenerated);
            int skipped = Math.max(0, lastNativeSkipped);
            int reused = Math.max(0, lastNativeReused);
            int sum = generated + skipped + reused;
            if (sum < mapExpected) {
                skipped += mapExpected - sum;
            } else if (sum > mapExpected) {
                int excess = sum - mapExpected;
                int trimmed = Math.min(reused, excess);
                reused -= trimmed;
                excess -= trimmed;
                trimmed = Math.min(skipped, excess);
                skipped -= trimmed;
                excess -= trimmed;
                generated = Math.max(0, generated - excess);
            }
            int doneTiles = Math.min(tilesTotal, tilesBase + mapExpected);
            int reusedTiles = Math.min(doneTiles,
                    reusedBase + reused);
            lastMmapReusedTiles = reused;
            listener.mmapProgress(mapId, mapsDone, mapsTotal, mapExpected,
                    mapExpected, generated, skipped, reused, doneTiles,
                    tilesTotal, reusedTiles, false);
            return tiles;
        } finally {
            activeMmapMapId = -1;
        }
    }

    private int runMmap(int mapId, Path attempts, Path reportPath,
                        Path logs, Path dataMmaps, String key,
                        String baseSig, String sourceFp,
                        Set<String> expectedTiles, ExtractionState state)
            throws IOException {
        String label = String.format(Locale.US, "mmap_%04d", mapId);
        ExtractionAttempt partial = ExtractionAttempt.findPartial(attempts,
                label, key, baseSig, mapId);
        ExtractionAttempt attempt = partial != null ? partial :
                ExtractionAttempt.create(attempts, label);
        try {
            attempt.writePartial(key, baseSig, mapId);
            Path outMmaps = attempt.out().resolve("mmaps");
            ensureDir(outMmaps, "EXTRACTION_WORK_UNSAFE");
            Path rawReport = attempt.raw().resolve("skip-report.txt");
            List<String> argv = new ArrayList<>();
            argv.add(config.mmapGenerator.toString());
            argv.add("--threads");
            argv.add(String.valueOf(config.threads));
            argv.add("--output");
            argv.add(outMmaps.toString());
            argv.add("--silent");
            argv.add(String.valueOf(mapId));
            argv.add("--skipReport");
            argv.add(rawReport.toString());
            ToolResult result = runTool(String.format(Locale.US,
                    "mmap_%04d", mapId), argv, config.dataDir,
                    logs.resolve(String.format(Locale.US,
                            "mmap_%04d.log", mapId)));
            if (result.exitCode != 0) {
                throw new IOException(
                        "EXTRACTION_TOOL_FAILED stage=mmap_" +
                                mapId + " rc=" + result.exitCode);
            }
            MmapValidation validation = validateMmapOutputs(mapId,
                    rawReport, outMmaps, expectedTiles);
            String actualSig = signature(baseSig, sha256File(rawReport));
            Map<String, ExtractionState.FileRecord> records =
                    attempt.collectOutputRecords();
            if (!new TreeSet<>(records.keySet()).equals(validation.present)) {
                throw new IOException(
                        "EXTRACTION_MMAP_UNEXPECTED map=" + mapId);
            }
            checkCancelled("publish_mmap_" + mapId);
            attempt.writeReady(key, actualSig, mapId, records);
            ExtractionAttempt.Ready ready = ExtractionAttempt.readReady(
                    attempt.root(), key, actualSig, mapId);
            byte[] report = Files.readAllBytes(rawReport);
            attempt.promoteFlat(state, ready, config.dataDir, "mmaps", true,
                    reportPath, report);
            attempt.cleanupQuietly();
            return validation.mmapTiles;
        } catch (IOException exc) {
            boolean validationFailure = mmapValidationFailure(exc);
            if (!(exc instanceof ExtractionProcessExecutor
                    .ChildNotReapedException) &&
                    (exc instanceof ExtractionAttempt.Unpromotable ||
                            validationFailure ||
                            !Files.exists(attempt.root().resolve("partial"),
                                    LinkOption.NOFOLLOW_LINKS))) {
                attempt.cleanupQuietly();
            }
            throw exc;
        } catch (RuntimeException exc) {
            if (!Files.exists(attempt.readyPath(),
                    LinkOption.NOFOLLOW_LINKS)) {
                attempt.cleanupQuietly();
            }
            throw exc;
        }
    }

    private static boolean mmapValidationFailure(IOException exc) {
        String message = exc.getMessage();
        if (message == null) {
            return false;
        }
        return message.startsWith("EXTRACTION_MMAP_") ||
                message.startsWith("EXTRACTION_SKIP_REPORT_") ||
                message.startsWith("EXTRACTION_MMTILE_") ||
                message.startsWith("EXTRACTION_ATTEMPT_") ||
                message.startsWith("EXTRACTION_WORK_UNSAFE") ||
                message.startsWith("EXTRACTION_DATA_UNSAFE");
    }

    private boolean mmapComplete(ExtractionState state, String key,
                                 String baseSig, Path reportPath,
                                 Path dataMmaps, int mapId,
                                 Set<String> expectedTiles) {
        if (!Files.isRegularFile(reportPath,
                LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(reportPath)) {
            return false;
        }
        try {
            String actualSig = signature(baseSig, sha256File(reportPath));
            ExtractionState.Receipt receipt = state.receipt(key);
            if (receipt == null || !receipt.signature.equals(actualSig)) {
                return false;
            }
            MmapValidation validation = validateMmapOutputs(mapId,
                    reportPath, dataMmaps, expectedTiles);
            if (!new TreeSet<>(receipt.files.keySet())
                    .equals(validation.present)) {
                return false;
            }
            for (String rel : validation.present) {
                ExtractionState.FileRecord recorded = receipt.files.get(rel);
                ExtractionState.FileRecord found = record(rel,
                        config.dataDir.resolve(rel));
                if (recorded == null || recorded.size != found.size ||
                        !recorded.sha256.equals(found.sha256)) {
                    return false;
                }
            }
            Map<String, ExtractionState.FileRecord> actual =
                    collectRecords(config.dataDir, "mmaps");
            Set<String> expectedAll = new TreeSet<>(validation.present);
            for (Map.Entry<String, ExtractionState.FileRecord> entry :
                    receipt.files.entrySet()) {
                if (!expectedAll.contains(entry.getKey())) {
                    return false;
                }
            }
            for (Map.Entry<String, ExtractionState.FileRecord> entry :
                    receipt.files.entrySet()) {
                ExtractionState.FileRecord found = actual.get(entry.getKey());
                if (found == null || found.size != entry.getValue().size ||
                        !found.sha256.equals(entry.getValue().sha256)) {
                    return false;
                }
            }
            return true;
        } catch (IOException | RuntimeException exc) {
            return false;
        }
    }

    private static final class MmapValidation {
        final TreeSet<String> present;
        final int mmapTiles;
        final TreeMap<String, String> skips;

        MmapValidation(TreeSet<String> present, int mmapTiles,
                       TreeMap<String, String> skips) {
            this.present = present;
            this.mmapTiles = mmapTiles;
            this.skips = skips;
        }
    }

    /** terrain: null for a map that is one large object without terrain. */
    private MmapValidation validateMmapOutputs(int mapId, Path reportPath,
                                               Path mmapsDir,
                                               Set<String> terrain)
            throws IOException {
        TreeMap<String, String> skips = MmapSkips.read(reportPath, mapId,
                terrain);
        String base = String.format(Locale.US, "%04d.mmap", mapId);
        Set<String> expectedTiles = terrain;
        if (terrain == null) {
            // No terrain lists its tiles. Each one is there or has a reason;
            // that none got lost is a matter of the receipt.
            expectedTiles = new TreeSet<>(skips.keySet());
            for (String name : mapMmapFileNames(mmapsDir, mapId)) {
                if (name.endsWith(".mmtile")) {
                    expectedTiles.add(name.substring(0, name.length() -
                            ".mmtile".length()) + ".map");
                }
            }
            if (expectedTiles.isEmpty()) {
                throw new IOException("EXTRACTION_MMAP_EMPTY map=" + mapId);
            }
        }
        Path basePath = mmapsDir.resolve(base);
        if (Files.isSymbolicLink(basePath) ||
                !Files.isRegularFile(basePath,
                        LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_MMAP_BASE_MISSING map=" +
                    mapId);
        }
        validateMmapBase(basePath, mapId);
        TreeSet<String> expectedMmtiles = new TreeSet<>();
        TreeSet<String> present = new TreeSet<>();
        present.add("mmaps/" + base);
        int mmapTiles = 0;
        for (String tile : expectedTiles) {
            if (skips.containsKey(tile)) {
                continue;
            }
            String mmName = tile.substring(0,
                    tile.length() - ".map".length()) + ".mmtile";
            Path path = mmapsDir.resolve(mmName);
            validateMmtile(path, mapId, expectedTiles);
            expectedMmtiles.add(mmName);
            present.add("mmaps/" + mmName);
            mmapTiles++;
        }
        for (String skippedTile : skips.keySet()) {
            String mmName = skippedTile.substring(0,
                    skippedTile.length() - ".map".length()) + ".mmtile";
            if (Files.exists(mmapsDir.resolve(mmName),
                    LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException(
                        "EXTRACTION_MMAP_SKIP_CONFLICT map=" + mapId);
            }
        }
        Set<String> owned = mapMmapFileNames(mmapsDir, mapId);
        TreeSet<String> expectedOwned = new TreeSet<>(expectedMmtiles);
        expectedOwned.add(base);
        if (!owned.equals(expectedOwned)) {
            throw new IOException("EXTRACTION_MMAP_UNEXPECTED map=" + mapId);
        }
        return new MmapValidation(present, mmapTiles, skips);
    }

    private static void validateMmapBase(Path path, int mapId)
            throws IOException {
        if (Files.size(path) != MMAP_BASE_HEADER_BYTES) {
            throw new IOException("EXTRACTION_MMAP_BASE_INVALID map=" +
                    mapId);
        }
        byte[] header = Files.readAllBytes(path);
        ByteBuffer values = ByteBuffer.wrap(header)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 3; i++) {
            float origin = values.getFloat(i * 4);
            if (!Float.isFinite(origin)) {
                throw new IOException("EXTRACTION_MMAP_BASE_INVALID map=" +
                        mapId);
            }
        }
        float tileWidth = values.getFloat(12);
        float tileHeight = values.getFloat(16);
        int maxTiles = values.getInt(20);
        int maxPolys = values.getInt(24);
        if (!Float.isFinite(tileWidth) || tileWidth <= 0f ||
                !Float.isFinite(tileHeight) || tileHeight <= 0f ||
                maxTiles <= 0 || maxTiles > 4096 || maxPolys == 0) {
            throw new IOException("EXTRACTION_MMAP_BASE_INVALID map=" +
                    mapId);
        }
    }

    static void validateMmtile(Path path, int mapId,
                               Set<String> expectedTiles)
            throws IOException {
        String name = path.getFileName().toString();
        java.util.regex.Matcher match = MMTILE_NAME.matcher(name);
        if (!match.matches() ||
                Integer.parseInt(match.group(1)) != mapId ||
                Files.isSymbolicLink(path) ||
                !Files.isRegularFile(path,
                        LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_MMTILE_INVALID map=" + mapId);
        }
        int y = Integer.parseInt(match.group(2));
        int x = Integer.parseInt(match.group(3));
        String mapName = String.format(Locale.US, "%04d_%02d_%02d.map",
                mapId, y, x);
        if (x >= 64 || y >= 64 || !expectedTiles.contains(mapName)) {
            throw new IOException("EXTRACTION_MMTILE_INVALID map=" + mapId);
        }
        long size = Files.size(path);
        if (size < 120) {
            throw new IOException("EXTRACTION_MMTILE_INVALID map=" + mapId);
        }
        byte[] prefix = new byte[120];
        try (java.nio.channels.FileChannel channel =
                     java.nio.channels.FileChannel.open(path,
                             java.nio.file.StandardOpenOption.READ)) {
            ByteBuffer buffer = ByteBuffer.wrap(prefix);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    break;
                }
            }
            if (buffer.hasRemaining()) {
                throw new IOException("EXTRACTION_MMTILE_INVALID map=" +
                        mapId);
            }
        }
        ByteBuffer values = ByteBuffer.wrap(prefix)
                .order(ByteOrder.LITTLE_ENDIAN);
        int magic = values.getInt(0);
        int dtVersion = values.getInt(4);
        int mmapVersion = values.getInt(8);
        long dataSize = values.getInt(12) & 0xffffffffL;
        if (magic != 0x4d4d4150 || dtVersion != 7 ||
                mmapVersion != 7 || dataSize != size - 20 ||
                dataSize < 100) {
            throw new IOException("EXTRACTION_MMTILE_INVALID map=" + mapId);
        }
        int navMagic = values.getInt(20);
        int navVersion = values.getInt(24);
        int navX = values.getInt(28);
        int navY = values.getInt(32);
        int navLayer = values.getInt(36);
        int polyCount = values.getInt(44);
        int vertCount = values.getInt(48);
        if (navMagic != 0x444e4156 || navVersion != 7 ||
                navX < 0 || navX >= 64 || navY < 0 || navY >= 64 ||
                navLayer != 0 || polyCount <= 0 || vertCount <= 0) {
            throw new IOException("EXTRACTION_MMTILE_INVALID map=" + mapId);
        }
    }

    private ToolResult runTool(String stage, List<String> argv, Path cwd,
                               Path logFile) throws IOException {
        checkCancelled(stage);
        checkStorage(stage);
        listener.heartbeat();
        ExtractionEngine.Listener storageListener =
                new ExtractionEngine.Listener() {
                    @Override
                    public boolean isCancelled() {
                        return listener.isCancelled();
                    }

                    @Override
                    public void heartbeat() throws IOException {
                        checkStorage(stage);
                        listener.heartbeat();
                    }

                    @Override
                    public void progress(String progressStage, int completed,
                                         int total) {
                        listener.progress(progressStage, completed, total);
                    }

                    @Override
                    public void mmapTileProgress(int mapId, int done,
                                                 int total, int generated,
                                                 int skipped, int reused) {
                        if (mapId != activeMmapMapId) {
                            return;
                        }
                        lastNativeDone = done;
                        lastNativeGenerated = generated;
                        lastNativeSkipped = skipped;
                        lastNativeReused = reused;
                        int mapDone = Math.min(done,
                                activeMmapMapExpected);
                        int mapReused = Math.min(reused,
                                activeMmapMapExpected);
                        int tilesDone = activeMmapTilesBase + mapDone;
                        int reusedTiles = activeMmapReusedBase + mapReused;
                        listener.mmapProgress(mapId, activeMmapMapsDone,
                                activeMmapMapsTotal, done, total, generated,
                                skipped, reused, tilesDone,
                                activeMmapTilesExpected, reusedTiles, false);
                    }
                };
        ToolResult result = executor.run(stage, argv, cwd, logFile,
                storageListener);
        listener.heartbeat();
        if (result == null) {
            throw new IOException("EXTRACTION_TOOL_NO_RESULT stage=" + stage);
        }
        if (result.cancelled || listener.isCancelled()) {
            throw new IOException("EXTRACTION_CANCELLED stage=" + stage);
        }
        return result;
    }

    private void checkCancelled(String stage) throws IOException {
        if (listener.isCancelled()) {
            throw new IOException("EXTRACTION_CANCELLED stage=" + stage);
        }
    }

    public static void cleanup(Path dataDir, Path workDir)
            throws IOException {
        if (dataDir == null || workDir == null) {
            throw new IOException("EXTRACTION_ARGUMENT_NULL");
        }
        Path data = dataDir.toAbsolutePath().normalize();
        Path work = workDir.toAbsolutePath().normalize();
        if (data.equals(work) || data.startsWith(work) ||
                work.startsWith(data)) {
            throw new IOException("EXTRACTION_DIRECTORY_UNSAFE");
        }
        deleteTree(data);
        deleteTree(work);
    }

    private static void moveFile(Path source, Path dest)
            throws IOException {
        try {
            Files.move(source, dest,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException exc) {
            Files.move(source, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void publishDirectory(Path source, Path target)
            throws IOException {
        if (Files.isSymbolicLink(source) ||
                !Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_STAGE_UNSAFE");
        }
        deleteTree(target);
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException exc) {
            Files.move(source, target);
        }
        FileModes.fsyncDir(target.getParent());
    }

    private static void clearDirectory(Path dir, String errorCode)
            throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(dir)) {
            return;
        }
        if (Files.isSymbolicLink(dir) ||
                !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(errorCode);
        }
        deleteTree(dir);
        Files.createDirectories(dir);
        FileModes.setMode(dir, FileModes.MODE_0700);
    }

    private static void ensureDir(Path dir, String errorCode)
            throws IOException {
        if (Files.isSymbolicLink(dir) ||
                (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) &&
                        !Files.isDirectory(dir,
                                LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException(errorCode);
        }
        Files.createDirectories(dir);
    }

    private static void deleteTree(Path root) throws IOException {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(root)) {
            return;
        }
        if (Files.isSymbolicLink(root)) {
            throw new IOException("EXTRACTION_TREE_UNSAFE");
        }
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file,
                                             BasicFileAttributes attrs)
                    throws IOException {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) {
                    throw new IOException("EXTRACTION_TREE_UNSAFE");
                }
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir,
                                                      IOException exc)
                    throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void deleteFileIfExists(Path path) throws IOException {
        if (Files.isSymbolicLink(path)) {
            throw new IOException("EXTRACTION_WORK_UNSAFE");
        }
        Files.deleteIfExists(path);
    }

    private static Set<String> listNames(Path dir) throws IOException {
        TreeSet<String> names = new TreeSet<>();
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(dir)) {
            return names;
        }
        if (Files.isSymbolicLink(dir) ||
                !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_DIR_UNSAFE");
        }
        try (java.util.stream.Stream<Path> stream = Files.list(dir)) {
            List<Path> entries = new ArrayList<>();
            stream.forEach(entries::add);
            for (Path entry : entries) {
                if (Files.isSymbolicLink(entry) ||
                        !Files.isRegularFile(entry,
                                LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("EXTRACTION_DIR_UNSAFE");
                }
                names.add(entry.getFileName().toString());
            }
        }
        return names;
    }

    private static Set<String> mapFileNames(Path dataMaps, int mapId)
            throws IOException {
        Set<String> names = new TreeSet<>();
        if (!Files.isDirectory(dataMaps, LinkOption.NOFOLLOW_LINKS)) {
            return names;
        }
        try (java.util.stream.Stream<Path> stream = Files.list(dataMaps)) {
            List<Path> entries = new ArrayList<>();
            stream.forEach(entries::add);
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                java.util.regex.Matcher match = TILE_NAME.matcher(name);
                if (match.matches() &&
                        Integer.parseInt(match.group(1)) == mapId &&
                        Integer.parseInt(match.group(2)) < 64 &&
                        Integer.parseInt(match.group(3)) < 64) {
                    if (Files.isSymbolicLink(entry) ||
                            !Files.isRegularFile(entry,
                                    LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("EXTRACTION_DIR_UNSAFE");
                    }
                    names.add(name);
                }
            }
        }
        return names;
    }

    private static boolean noMapFiles(Path dataMaps, int mapId)
            throws IOException {
        return mapFileNames(dataMaps, mapId).isEmpty();
    }

    private static void removeMapFiles(Path dataMaps, int mapId)
            throws IOException {
        for (String name : mapFileNames(dataMaps, mapId)) {
            Files.delete(dataMaps.resolve(name));
        }
    }

    private static Set<String> mapMmapFileNames(Path dataMmaps, int mapId)
            throws IOException {
        String base = String.format(Locale.US, "%04d.mmap", mapId);
        TreeSet<String> names = new TreeSet<>();
        if (!Files.isDirectory(dataMmaps, LinkOption.NOFOLLOW_LINKS)) {
            return names;
        }
        try (java.util.stream.Stream<Path> stream = Files.list(dataMmaps)) {
            List<Path> entries = new ArrayList<>();
            stream.forEach(entries::add);
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                java.util.regex.Matcher match = MMTILE_NAME.matcher(name);
                boolean owned = name.equals(base) ||
                        (match.matches() &&
                                Integer.parseInt(match.group(1)) == mapId &&
                                Integer.parseInt(match.group(2)) < 64 &&
                                Integer.parseInt(match.group(3)) < 64);
                if (owned) {
                    if (Files.isSymbolicLink(entry) ||
                            !Files.isRegularFile(entry,
                                    LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("EXTRACTION_DIR_UNSAFE");
                    }
                    names.add(name);
                }
            }
        }
        return names;
    }

    private static void removeMmapFiles(Path dataMmaps, int mapId)
            throws IOException {
        for (String name : mapMmapFileNames(dataMmaps, mapId)) {
            Files.delete(dataMmaps.resolve(name));
        }
    }

    private static Map<String, ExtractionState.FileRecord> collectRecords(
            Path root, String... roots) throws IOException {
        TreeMap<String, ExtractionState.FileRecord> records = new TreeMap<>();
        for (String name : roots) {
            Path tree = root.resolve(name);
            if (Files.isSymbolicLink(tree) ||
                    !Files.isDirectory(tree, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("EXTRACTION_TREE_MISSING " + name);
            }
            Files.walkFileTree(tree, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir,
                                                         BasicFileAttributes attrs)
                        throws IOException {
                    if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                        throw new IOException("EXTRACTION_TREE_UNSAFE");
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file,
                                                 BasicFileAttributes attrs)
                        throws IOException {
                    if (attrs.isSymbolicLink() || Files.isSymbolicLink(file) ||
                            !attrs.isRegularFile()) {
                        throw new IOException("EXTRACTION_TREE_UNSAFE");
                    }
                    String rel = root.relativize(file).toString()
                            .replace('\\', '/');
                    if (!validRelativePath(rel)) {
                        throw new IOException("EXTRACTION_TREE_UNSAFE");
                    }
                    records.put(rel, record(rel, file));
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        return records;
    }

    private static boolean sameRecords(
            Map<String, ExtractionState.FileRecord> a,
            Map<String, ExtractionState.FileRecord> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (Map.Entry<String, ExtractionState.FileRecord> entry :
                a.entrySet()) {
            ExtractionState.FileRecord other = b.get(entry.getKey());
            if (other == null ||
                    other.size != entry.getValue().size ||
                    !other.sha256.equals(entry.getValue().sha256)) {
                return false;
            }
        }
        return true;
    }

    private static ExtractionState.FileRecord record(String rel, Path file)
            throws IOException {
        return new ExtractionState.FileRecord(rel, Files.size(file),
                sha256File(file));
    }

    private void stateMarkMap(ExtractionState state, String key,
                              String sig, Path dataMaps, int mapId,
                              Set<String> names) throws IOException {
        Map<String, ExtractionState.FileRecord> records = new TreeMap<>();
        for (String name : names) {
            String rel = "maps/" + name;
            records.put(rel, record(rel, dataMaps.resolve(name)));
        }
        state.mark(key, sig, records);
    }

    private static byte[] mapInventoryBytes(int mapId,
                                             Map<String, ExtractionState.FileRecord> files)
            throws IOException {
        TreeSet<String> tiles = new TreeSet<>();
        for (String rel : files.keySet()) {
            if (!rel.startsWith("maps/") ||
                    rel.indexOf('/', "maps/".length()) >= 0) {
                throw new IOException(
                        "EXTRACTION_MAP_INVENTORY_MISMATCH map=" + mapId);
            }
            tiles.add(rel.substring("maps/".length()));
        }
        return mapInventoryBytes(mapId, tiles);
    }

    private static byte[] mapInventoryBytes(int mapId, Set<String> tiles) {
        StringBuilder out = new StringBuilder();
        if (tiles.isEmpty()) {
            out.append("map ").append(mapId).append(" absent\n");
        } else {
            out.append("map ").append(mapId).append(" present\n");
            for (String tile : new TreeSet<>(tiles)) {
                out.append("maps/").append(tile).append('\n');
            }
        }
        out.append("end ").append(tiles.size()).append('\n');
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String sha256Bytes(byte[] data) {
        return hex(sha256().digest(data));
    }

    private static String joinIds(List<Integer> ids) {
        StringBuilder out = new StringBuilder();
        for (int id : ids) {
            if (out.length() > 0) {
                out.append(',');
            }
            out.append(id);
        }
        return out.toString();
    }

    private static String signature(String... parts) {
        MessageDigest digest = sha256();
        for (String part : parts) {
            update(digest, part == null ? "" : part);
            update(digest, "\n");
        }
        return hex(digest.digest());
    }

    private static String sha256Sample(Path file) throws IOException {
        long size = Files.size(file);
        MessageDigest digest = sha256();
        update(digest, "sample-v1\n");
        update(digest, String.valueOf(size) + "\n");
        long[] offsets = new long[]{0L, Math.max(0L, size / 2L),
                Math.max(0L, size - SAMPLE_BYTES)};
        java.util.Arrays.sort(offsets);
        byte[] buffer = new byte[SAMPLE_BYTES];
        try (RandomAccessFile input = new RandomAccessFile(file.toFile(),
                "r")) {
            long previous = -1L;
            for (long offset : offsets) {
                if (offset == previous) {
                    continue;
                }
                previous = offset;
                input.seek(offset);
                int want = (int) Math.min(buffer.length, size - offset);
                int total = 0;
                while (total < want) {
                    int read = input.read(buffer, total, want - total);
                    if (read < 0) {
                        throw new IOException("EXTRACTION_SOURCE_CHANGED");
                    }
                    total += read;
                }
                update(digest, String.valueOf(offset) + ":");
                digest.update(buffer, 0, total);
                update(digest, "\n");
            }
        }
        return hex(digest.digest());
    }

    private static String sha256File(Path path) throws IOException {
        MessageDigest digest = sha256();
        byte[] buffer = new byte[1024 * 1024];
        try (java.io.InputStream in = Files.newInputStream(path)) {
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
        }
        return hex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA256_UNAVAILABLE", exc);
        }
    }

    private static void update(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String hex(byte[] data) {
        StringBuilder out = new StringBuilder(data.length * 2);
        final char[] digits = "0123456789abcdef".toCharArray();
        for (byte b : data) {
            int v = b & 0xff;
            out.append(digits[v >>> 4]).append(digits[v & 0x0f]);
        }
        return out.toString();
    }

    private static boolean validRelativePath(String path) {
        if (path == null || path.isEmpty() || path.startsWith("/") ||
                path.indexOf('\\') >= 0) {
            return false;
        }
        for (String part : path.split("/")) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                return false;
            }
        }
        return true;
    }
}
