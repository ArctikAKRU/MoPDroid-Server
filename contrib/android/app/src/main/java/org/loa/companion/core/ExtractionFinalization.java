package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Durable checkpoint for retrying only final staging of verified extraction output. */
public final class ExtractionFinalization {
    public static final String SUMMARY_FILE = "finalization-summary.json";
    public static final String MANIFEST_FILE = "finalization-manifest.json";
    public static final String SCHEMA = "loa-extraction-finalization/v2";
    private static final long MAX_SUMMARY_BYTES = 4096L;
    private static final Set<String> SUMMARY_KEYS = new HashSet<>(Arrays.asList(
            "schema", "manifest_sha256", "producer_sha256",
            "source_fingerprint", "locale",
            "maps", "tiles", "mmap_tiles", "target_build", "header_build",
            "expected_tiles", "present_tiles", "maps_expected",
            "maps_present", "expected_tiles_sha256", "build_override"));

    public static final class Stored {
        public final String manifestSha256;
        public final String producerSha256;
        public final String sourceFingerprint;
        public final String locale;
        public final int maps;
        public final int tiles;
        public final int mmapTiles;
        public final int targetBuild;
        public final Integer headerBuild;
        public final int expectedTiles;
        public final int presentTiles;
        public final int mapsExpected;
        public final int mapsPresent;
        public final String expectedTilesSha256;
        public final boolean buildOverride;

        Stored(String manifestSha256, String producerSha256,
               String sourceFingerprint, String locale,
               int maps, int tiles, int mmapTiles, int targetBuild,
               Integer headerBuild, int expectedTiles, int presentTiles,
               int mapsExpected, int mapsPresent,
               String expectedTilesSha256, boolean buildOverride) {
            this.manifestSha256 = manifestSha256;
            this.producerSha256 = producerSha256;
            this.sourceFingerprint = sourceFingerprint;
            this.locale = locale;
            this.maps = maps;
            this.tiles = tiles;
            this.mmapTiles = mmapTiles;
            this.targetBuild = targetBuild;
            this.headerBuild = headerBuild;
            this.expectedTiles = expectedTiles;
            this.presentTiles = presentTiles;
            this.mapsExpected = mapsExpected;
            this.mapsPresent = mapsPresent;
            this.expectedTilesSha256 = expectedTilesSha256;
            this.buildOverride = buildOverride;
        }
    }

    /** Retained output proven ready to publish without extracting again. */
    public static final class Retained {
        public final Stored stored;
        public final GameDataManifest.Result manifest;

        Retained(Stored stored, GameDataManifest.Result manifest) {
            this.stored = stored;
            this.manifest = manifest;
        }
    }

    private ExtractionFinalization() {
    }

    /**
     * Decides whether a resume may skip extraction. Returns null, with the
     * checkpoint cleared, when the engine has to run: no usable checkpoint,
     * output from another toolchain or policy, or proven damage. The engine
     * rechecks every unit itself, so only affected work is repeated. When the
     * check is merely inconclusive it throws and the checkpoint stays.
     */
    public static Retained openRetained(
            Path dataHelper, CompanionLayout layout,
            ExtractionEngine.Config config,
            CompanionOperations.CancellationCheck monitor)
            throws IOException {
        if (layout == null || config == null) {
            throw new IOException("FINALIZATION_ARGUMENT_NULL");
        }
        Path work = layout.extractionWorkDir();
        Stored stored;
        try {
            stored = read(work);
        } catch (IOException exc) {
            stored = null;
        }
        if (stored == null || !stored.locale.equals(config.locale) ||
                !stored.producerSha256.equals(
                        ExtractionEngine.producerIdentity(config))) {
            clear(work);
            return null;
        }
        try {
            ExtractionEngine.requireUnchangedSource(config.sourceRoot,
                    stored.sourceFingerprint);
        } catch (IOException exc) {
            String message = String.valueOf(exc.getMessage());
            if (message.startsWith("EXTRACTION_SOURCE_CHANGED") ||
                    message.startsWith("EXTRACTION_SOURCE_UNSAFE")) {
                clear(work);
            }
            throw exc;
        }
        GameDataManifest.Result manifest = loadManifest(work, stored);
        if (!CompanionOperations.retainedOutputIntact(dataHelper, layout,
                manifestPath(work), stored.manifestSha256, monitor)) {
            clear(work);
            return null;
        }
        return new Retained(stored, manifest);
    }

    public static Path summaryPath(Path workDir) {
        return workDir.resolve(SUMMARY_FILE);
    }

    public static Path manifestPath(Path workDir) {
        return workDir.resolve(MANIFEST_FILE);
    }

    public static void write(Path workDir, GameDataManifest.Result manifest,
                             ExtractionEngine.Result result,
                             String producerSha256)
            throws IOException {
        if (workDir == null || manifest == null || result == null ||
                result.sidecar == null) {
            throw new IOException("FINALIZATION_ARGUMENT_NULL");
        }
        Path work = requireWorkDir(workDir);
        FileModes.requireNotSymlink(summaryPath(work));
        FileModes.requireNotSymlink(manifestPath(work));
        if (result.sidecar.targetBuild != GameDataManifest.BUILD ||
                result.maps < 0 || result.tiles < 0 ||
                result.mmapTiles < 0 ||
                result.sidecar.expectedTiles < 0 ||
                result.sidecar.presentTiles < 0 ||
                result.sidecar.mapsExpected < 0 ||
                result.sidecar.mapsPresent < 0 ||
                !validSha256(result.sourceFingerprint) ||
                !validSha256(result.sidecar.expectedTilesSha256) ||
                !validLocale(manifest.locale)) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        write(work, manifest, producerSha256, result.sourceFingerprint,
                result.maps,
                result.tiles, result.mmapTiles,
                result.sidecar.targetBuild, result.sidecar.headerBuild,
                result.sidecar.expectedTiles,
                result.sidecar.presentTiles,
                result.sidecar.mapsExpected,
                result.sidecar.mapsPresent,
                result.sidecar.expectedTilesSha256,
                result.sidecar.buildOverride);
    }

    static void write(Path workDir, GameDataManifest.Result manifest,
                      String producerSha256, String sourceFingerprint,
                      int maps, int tiles,
                      int mmapTiles, int targetBuild, Integer headerBuild,
                      int expectedTiles, int presentTiles, int mapsExpected,
                      int mapsPresent, String expectedTilesSha256,
                      boolean buildOverride) throws IOException {
        if (workDir == null || manifest == null) {
            throw new IOException("FINALIZATION_ARGUMENT_NULL");
        }
        Path work = requireWorkDir(workDir);
        FileModes.requireNotSymlink(summaryPath(work));
        FileModes.requireNotSymlink(manifestPath(work));
        if (targetBuild != GameDataManifest.BUILD ||
                maps < 0 || tiles < 0 || mmapTiles < 0 ||
                expectedTiles < 0 || presentTiles < 0 ||
                mapsExpected < 0 || mapsPresent < 0 ||
                (headerBuild != null && headerBuild.intValue() < 0) ||
                !validSha256(producerSha256) ||
                !validSha256(sourceFingerprint) ||
                !validSha256(expectedTilesSha256) ||
                !validLocale(manifest.locale)) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        manifest.write(manifestPath(work));
        String summary = summaryJson(manifest.sha256, producerSha256,
                sourceFingerprint,
                manifest.locale, maps, tiles, mmapTiles, targetBuild,
                headerBuild, expectedTiles, presentTiles, mapsExpected,
                mapsPresent, expectedTilesSha256, buildOverride);
        FileModes.writeAtomic(summaryPath(work),
                summary.getBytes(StandardCharsets.UTF_8));
    }

    public static Stored read(Path workDir) throws IOException {
        Path work = requireWorkDir(workDir);
        Path summary = summaryPath(work);
        Path manifest = manifestPath(work);
        FileModes.requireNotSymlink(summary);
        FileModes.requireNotSymlink(manifest);
        boolean hasSummary = Files.exists(summary, LinkOption.NOFOLLOW_LINKS);
        boolean hasManifest = Files.exists(manifest, LinkOption.NOFOLLOW_LINKS);
        if (!hasSummary && !hasManifest) {
            return null;
        }
        if (!hasSummary || !hasManifest ||
                !Files.isRegularFile(summary, LinkOption.NOFOLLOW_LINKS) ||
                !Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        long size = Files.size(summary);
        if (size <= 0 || size > MAX_SUMMARY_BYTES) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        byte[] raw = Files.readAllBytes(summary);
        if (raw.length <= 0 || raw.length > MAX_SUMMARY_BYTES) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        Object parsed;
        try {
            parsed = Json.parse(text, "FINALIZATION_CHECKPOINT_INVALID");
        } catch (IOException exc) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID", exc);
        }
        Map<String, Object> root = object(parsed);
        if (!root.keySet().equals(SUMMARY_KEYS)) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        String schema = string(root.get("schema"));
        String manifestSha = string(root.get("manifest_sha256"));
        String producerSha = string(root.get("producer_sha256"));
        String sourceFp = string(root.get("source_fingerprint"));
        String locale = string(root.get("locale"));
        int maps = integer(root.get("maps"));
        int tiles = integer(root.get("tiles"));
        int mmapTiles = integer(root.get("mmap_tiles"));
        int targetBuild = integer(root.get("target_build"));
        Integer headerBuild = nullableInteger(root.get("header_build"));
        int expectedTiles = integer(root.get("expected_tiles"));
        int presentTiles = integer(root.get("present_tiles"));
        int mapsExpected = integer(root.get("maps_expected"));
        int mapsPresent = integer(root.get("maps_present"));
        String expectedSha = string(root.get("expected_tiles_sha256"));
        Object override = root.get("build_override");
        if (!SCHEMA.equals(schema) || !validSha256(manifestSha) ||
                !validSha256(producerSha) ||
                !validSha256(sourceFp) || !validLocale(locale) ||
                targetBuild != GameDataManifest.BUILD ||
                !validSha256(expectedSha) || !(override instanceof Boolean) ||
                (headerBuild != null && headerBuild.longValue() < 0)) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        GameDataManifest.Stored manifestStored;
        try {
            manifestStored = GameDataManifest.read(manifest);
        } catch (IOException exc) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID", exc);
        }
        if (!manifestStored.sha256.equals(manifestSha) ||
                !manifestStored.locale.equals(locale)) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        Stored stored = new Stored(manifestSha, producerSha, sourceFp,
                locale, maps,
                tiles, mmapTiles, targetBuild, headerBuild, expectedTiles,
                presentTiles, mapsExpected, mapsPresent, expectedSha,
                ((Boolean) override).booleanValue());
        return stored;
    }

    public static GameDataManifest.Result loadManifest(Path workDir,
                                                       Stored stored)
            throws IOException {
        if (workDir == null || stored == null) {
            throw new IOException("FINALIZATION_ARGUMENT_NULL");
        }
        Path work = requireWorkDir(workDir);
        if (Files.isSymbolicLink(manifestPath(work)) ||
                !Files.isRegularFile(manifestPath(work),
                        LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        GameDataManifest.Stored manifestStored;
        try {
            manifestStored = GameDataManifest.read(manifestPath(work));
        } catch (IOException exc) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID", exc);
        }
        if (!manifestStored.sha256.equals(stored.manifestSha256) ||
                !manifestStored.locale.equals(stored.locale)) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        return manifestStored.asResult();
    }

    public static void clear(Path workDir) throws IOException {
        if (workDir == null) {
            throw new IOException("FINALIZATION_ARGUMENT_NULL");
        }
        Path work = workDir.toAbsolutePath().normalize();
        FileModes.requireNotSymlink(work);
        if (Files.exists(work, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isDirectory(work, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("FINALIZATION_WORK_UNSAFE");
        }
        for (Path path : new Path[]{summaryPath(work), manifestPath(work)}) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
            }
        }
        if (Files.exists(summaryPath(work), LinkOption.NOFOLLOW_LINKS)) {
            // Extraction must not start while an old checkpoint still counts.
            throw new IOException("FINALIZATION_CLEAR_FAILED");
        }
        if (Files.isDirectory(work, LinkOption.NOFOLLOW_LINKS)) {
            FileModes.fsyncDir(work);
        }
    }

    public static boolean isRetainedFailure(String reason) {
        return reason != null &&
                reason.toUpperCase(java.util.Locale.US)
                        .contains("FINALIZATION_RETAINED");
    }

    private static Path requireWorkDir(Path workDir) throws IOException {
        Path work = workDir.toAbsolutePath().normalize();
        FileModes.requireNotSymlink(work);
        if (!Files.exists(work, LinkOption.NOFOLLOW_LINKS) ||
                !Files.isDirectory(work, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        return work;
    }

    private static String summaryJson(String manifestSha,
                                      String producerSha, String sourceFp,
                                      String locale, int maps, int tiles,
                                      int mmapTiles, int targetBuild,
                                      Integer headerBuild, int expectedTiles,
                                      int presentTiles, int mapsExpected,
                                      int mapsPresent,
                                      String expectedTilesSha256,
                                      boolean buildOverride) {
        StringBuilder out = new StringBuilder(512);
        out.append("{\"schema\":\"").append(SCHEMA)
                .append("\",\"manifest_sha256\":\"").append(manifestSha)
                .append("\",\"producer_sha256\":\"").append(producerSha)
                .append("\",\"source_fingerprint\":\"").append(sourceFp)
                .append("\",\"locale\":\"").append(locale)
                .append("\",\"maps\":").append(maps)
                .append(",\"tiles\":").append(tiles)
                .append(",\"mmap_tiles\":").append(mmapTiles)
                .append(",\"target_build\":").append(targetBuild)
                .append(",\"header_build\":");
        if (headerBuild == null) {
            out.append("null");
        } else {
            out.append(headerBuild.intValue());
        }
        out.append(",\"expected_tiles\":").append(expectedTiles)
                .append(",\"present_tiles\":").append(presentTiles)
                .append(",\"maps_expected\":").append(mapsExpected)
                .append(",\"maps_present\":").append(mapsPresent)
                .append(",\"expected_tiles_sha256\":\"")
                .append(expectedTilesSha256)
                .append("\",\"build_override\":")
                .append(buildOverride).append("}\n");
        return out.toString();
    }

    private static Map<String, Object> object(Object value)
            throws IOException {
        if (!(value instanceof Map<?, ?>)) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) value;
        return map;
    }

    private static String string(Object value) throws IOException {
        if (!(value instanceof String)) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        return (String) value;
    }

    private static int integer(Object value) throws IOException {
        if (!(value instanceof Long)) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        long number = ((Long) value).longValue();
        if (number < 0 || number > 10_000_000L) {
            throw new IOException("FINALIZATION_CHECKPOINT_INVALID");
        }
        return (int) number;
    }

    private static Integer nullableInteger(Object value) throws IOException {
        if (value == null) {
            return null;
        }
        return Integer.valueOf(integer(value));
    }

    private static boolean validSha256(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private static boolean validLocale(String value) {
        return value != null && value.matches("[a-z]{2}[A-Z]{2}");
    }
}
