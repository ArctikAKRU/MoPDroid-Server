package org.loa.companion.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure terrain-coverage validation and sidecar generation for build-18414 data. */
public final class TerrainCoverage {
    public static final String SIDECAR_SCHEMA = "loa-terrain-coverage/v1";
    public static final String SIDECAR_REL = "dbc/terrain-coverage.json";
    public static final int TARGET_BUILD = 18414;
    public static final int REQUIRED_DATA_CHAIN_BUILD = 18273;
    private static final int MAP_MAGIC = 0x5350414d;
    private static final int MAP_VERSION = 10;
    private static final int MAP_HEADER_SIZE = 44;
    private static final int WDT_MAIN_SIZE = 64 * 64 * 8;
    private static final Pattern TILE_NAME = Pattern.compile(
            "^([0-9]{4,})_([0-9]{2})_([0-9]{2})\\.map$");

    private TerrainCoverage() {
    }

    public static final class CoverageException extends IOException {
        public CoverageException(String message) {
            super(message);
        }
    }

    public static final class Expected {
        public final SortedMap<Integer, String> mapNames;
        public final SortedMap<Integer, SortedSet<String>> tilesByMap;
        public final TreeSet<String> tilePaths;

        private Expected(Map<Integer, String> mapNames,
                         SortedMap<Integer, SortedSet<String>> tilesByMap) {
            this.mapNames = Collections.unmodifiableSortedMap(
                    new TreeMap<>(mapNames));
            SortedMap<Integer, SortedSet<String>> copy = new TreeMap<>();
            TreeSet<String> paths = new TreeSet<>();
            for (Map.Entry<Integer, SortedSet<String>> entry :
                    tilesByMap.entrySet()) {
                SortedSet<String> names = Collections.unmodifiableSortedSet(
                        new TreeSet<>(entry.getValue()));
                copy.put(entry.getKey(), names);
                for (String name : names) {
                    paths.add("maps/" + name);
                }
            }
            this.tilesByMap = Collections.unmodifiableSortedMap(copy);
            this.tilePaths = new TreeSet<>(paths);
        }

        public List<Integer> mapIds() {
            return new ArrayList<>(tilesByMap.keySet());
        }
    }

    public static Map<Integer, String> parseMapDbc(Path path)
            throws IOException {
        byte[] data = readRegular(path, "TERRAIN_SOURCE_MISSING");
        if (data.length < 20 || data[0] != 'W' || data[1] != 'D' ||
                data[2] != 'B' || data[3] != 'C') {
            throw new CoverageException("TERRAIN_SOURCE_INVALID map-dbc-magic");
        }
        ByteBuffer buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        long recordCount = u32(buffer, 4);
        long fieldCount = u32(buffer, 8);
        long recordSize = u32(buffer, 12);
        long stringSize = u32(buffer, 16);
        if (fieldCount < 2 || recordSize < 8 || stringSize > data.length ||
                recordSize != fieldCount * 4) {
            throw new CoverageException(
                    "TERRAIN_SOURCE_INVALID map-dbc-header");
        }
        long recordsOffset = 20;
        if (recordCount > (Long.MAX_VALUE - recordsOffset) / recordSize) {
            throw new CoverageException(
                    "TERRAIN_SOURCE_INVALID map-dbc-size");
        }
        long stringsOffset = recordsOffset + recordCount * recordSize;
        if (stringsOffset < recordsOffset ||
                stringsOffset + stringSize > data.length) {
            throw new CoverageException(
                    "TERRAIN_SOURCE_INVALID map-dbc-size");
        }
        int stringsStart = (int) stringsOffset;
        int stringsEnd = stringsStart + (int) stringSize;
        Map<Integer, String> result = new TreeMap<>();
        Map<String, Boolean> seenNames = new HashMap<>();
        for (long index = 0; index < recordCount; index++) {
            int base = (int) (recordsOffset + index * recordSize);
            int mapId = buffer.getInt(base);
            long nameOffset = u32(buffer, base + 4);
            if (result.containsKey(mapId)) {
                throw new CoverageException(
                        "TERRAIN_SOURCE_INVALID map-dbc-id " + mapId);
            }
            if (nameOffset >= stringSize) {
                throw new CoverageException(
                        "TERRAIN_SOURCE_INVALID map-dbc-name-offset " + mapId);
            }
            int start = stringsStart + (int) nameOffset;
            int end = start;
            while (end < stringsEnd && data[end] != 0) {
                end++;
            }
            if (end >= stringsEnd) {
                throw new CoverageException(
                        "TERRAIN_SOURCE_INVALID map-dbc-name " + mapId);
            }
            String name = new String(data, start, end - start,
                    StandardCharsets.US_ASCII);
            if (!validMapName(name)) {
                throw new CoverageException(
                        "TERRAIN_SOURCE_INVALID map-dbc-name " + mapId);
            }
            String folded = name.toLowerCase(Locale.ROOT);
            if (seenNames.put(folded, Boolean.TRUE) != null) {
                throw new CoverageException(
                        "TERRAIN_SOURCE_INVALID map-dbc-name-dup " + mapId);
            }
            result.put(mapId, name);
        }
        return result;
    }

    private static boolean validMapName(String name) {
        if (name.isEmpty() || !name.equals(name.trim()) ||
                name.contains("/") || name.contains("\\") ||
                ".".equals(name) || "..".equals(name)) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c > 0x7e || c == 0x7f) {
                return false;
            }
        }
        return true;
    }

    public static List<int[]> parseWdtActiveTiles(Path path)
            throws IOException {
        ParsedWdt parsed = parseWdt(path);
        List<int[]> active = new ArrayList<>();
        byte[] main = parsed.mainChunk;
        ByteBuffer buffer = ByteBuffer.wrap(main).order(ByteOrder.LITTLE_ENDIAN);
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 64; x++) {
                int flags = buffer.getInt((y * 64 + x) * 8);
                if ((flags & 0x1) != 0) {
                    active.add(new int[]{x, y});
                }
            }
        }
        return active;
    }

    private static final class ParsedWdt {
        byte[] mainChunk;
    }

    private static ParsedWdt parseWdt(Path path) throws IOException {
        byte[] data = readRegular(path, "TERRAIN_SOURCE_MISSING");
        ByteBuffer buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        boolean orientationSet = false;
        Boolean reversed = null;
        Set<String> seen = new TreeSet<>();
        boolean versionFound = false;
        long version = -1;
        byte[] main = null;
        int offset = 0;
        while (offset < data.length) {
            if (offset + 8 > data.length) {
                throw new CoverageException(
                        "TERRAIN_SOURCE_INVALID wdt-truncated");
            }
            byte[] fourccBytes = Arrays.copyOfRange(data, offset, offset + 4);
            String fourcc = new String(fourccBytes, StandardCharsets.US_ASCII);
            long size = buffer.getInt(offset + 4) & 0xffffffffL;
            offset += 8;
            if (size > data.length - offset) {
                throw new CoverageException(
                        "TERRAIN_SOURCE_INVALID wdt-chunk");
            }
            byte[] chunk = Arrays.copyOfRange(data, offset,
                    offset + (int) size);
            String kind = null;
            Boolean chunkReversed = null;
            if ("MVER".equals(fourcc)) {
                kind = "MVER";
                chunkReversed = Boolean.FALSE;
            } else if ("REVM".equals(fourcc)) {
                kind = "MVER";
                chunkReversed = Boolean.TRUE;
            } else if ("MAIN".equals(fourcc)) {
                kind = "MAIN";
                chunkReversed = Boolean.FALSE;
            } else if ("NIAM".equals(fourcc)) {
                kind = "MAIN";
                chunkReversed = Boolean.TRUE;
            } else if ("MWMO".equals(fourcc)) {
                kind = "MWMO";
                chunkReversed = Boolean.FALSE;
            } else if ("OMWM".equals(fourcc)) {
                kind = "MWMO";
                chunkReversed = Boolean.TRUE;
            } else if ("MPHD".equals(fourcc)) {
                kind = "MPHD";
                chunkReversed = Boolean.FALSE;
            } else if ("DHPM".equals(fourcc)) {
                kind = "MPHD";
                chunkReversed = Boolean.TRUE;
            }
            if (kind != null) {
                if (!orientationSet) {
                    orientationSet = true;
                    reversed = chunkReversed;
                } else if (!reversed.equals(chunkReversed)) {
                    throw new CoverageException(
                            "TERRAIN_SOURCE_INVALID wdt-magic-order");
                }
                if (!seen.add(kind)) {
                    throw new CoverageException(
                            "TERRAIN_SOURCE_INVALID wdt-duplicate-chunk");
                }
                if ("MVER".equals(kind)) {
                    if (chunk.length != 4) {
                        throw new CoverageException(
                                "TERRAIN_SOURCE_INVALID wdt-version");
                    }
                    versionFound = true;
                    version = ByteBuffer.wrap(chunk)
                            .order(ByteOrder.LITTLE_ENDIAN).getInt(0)
                            & 0xffffffffL;
                } else if ("MAIN".equals(kind)) {
                    main = chunk;
                }
            }
            offset += (int) size;
        }
        if (!versionFound || version != 18) {
            throw new CoverageException(
                    "TERRAIN_SOURCE_INVALID wdt-version");
        }
        if (main == null) {
            throw new CoverageException(
                    "TERRAIN_SOURCE_INVALID wdt-no-main");
        }
        if (main.length != WDT_MAIN_SIZE) {
            throw new CoverageException(
                    "TERRAIN_SOURCE_INVALID wdt-main");
        }
        ParsedWdt result = new ParsedWdt();
        result.mainChunk = main;
        return result;
    }

    public static Expected expectedFromWdt(Path mapDbcPath, Path wdtRoot)
            throws IOException {
        Map<Integer, String> maps = parseMapDbc(mapDbcPath);
        if (!Files.isDirectory(wdtRoot, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(wdtRoot)) {
            throw new CoverageException("TERRAIN_SOURCE_MISSING wdt-root");
        }
        SortedMap<Integer, SortedSet<String>> tiles = new TreeMap<>();
        int wdtFound = 0;
        for (Map.Entry<Integer, String> map : maps.entrySet()) {
            Path wdt = findWdt(wdtRoot, map.getValue());
            if (wdt == null) {
                continue;
            }
            wdtFound++;
            TreeSet<String> names = new TreeSet<>();
            for (int[] tile : parseWdtActiveTiles(wdt)) {
                int x = tile[0];
                int y = tile[1];
                names.add(String.format(Locale.US, "%04d_%02d_%02d.map",
                        map.getKey(), y, x));
            }
            tiles.put(map.getKey(), names);
        }
        if (maps.isEmpty() || wdtFound == 0) {
            throw new CoverageException(
                    "TERRAIN_SOURCE_MISSING no-readable-wdt");
        }
        return new Expected(maps, tiles);
    }

    public static Expected expectedFromInventories(
            Map<Integer, String> mapNames,
            Map<Integer, Set<String>> inventoryTiles) throws IOException {
        if (mapNames == null || inventoryTiles == null ||
                mapNames.isEmpty()) {
            throw new CoverageException(
                    "TERRAIN_SOURCE_MISSING map-inventory");
        }
        SortedMap<Integer, SortedSet<String>> tiles = new TreeMap<>();
        for (Map.Entry<Integer, Set<String>> entry :
                inventoryTiles.entrySet()) {
            int mapId = entry.getKey();
            TreeSet<String> names = new TreeSet<>();
            for (String value : entry.getValue()) {
                String rel = value.startsWith("maps/") ? value :
                        "maps/" + value;
                Matcher match = Pattern.compile(
                        "^maps/([0-9]{4,})_([0-9]{2})_([0-9]{2})\\.map$")
                        .matcher(rel);
                if (!match.matches()) {
                    throw new CoverageException(
                            "TERRAIN_SOURCE_INVALID inventory-tile");
                }
                int parsedMap = Integer.parseInt(match.group(1));
                int y = Integer.parseInt(match.group(2));
                int x = Integer.parseInt(match.group(3));
                if (parsedMap != mapId || x >= 64 || y >= 64) {
                    throw new CoverageException(
                            "TERRAIN_SOURCE_INVALID inventory-tile");
                }
                String canonical = String.format(Locale.US,
                        "%04d_%02d_%02d.map", mapId, y, x);
                if (!rel.equals("maps/" + canonical) || !names.add(canonical)) {
                    throw new CoverageException(
                            "TERRAIN_SOURCE_INVALID inventory-tile");
                }
            }
            tiles.put(mapId, names);
        }
        if (tiles.isEmpty()) {
            throw new CoverageException(
                    "TERRAIN_SOURCE_MISSING no-readable-wdt");
        }
        return new Expected(mapNames, tiles);
    }

    private static Path findWdt(Path root, String name) throws IOException {
        Path[] candidates = new Path[]{
                root.resolve(name).resolve(name + ".wdt"),
                root.resolve("World").resolve("Maps").resolve(name)
                        .resolve(name + ".wdt")
        };
        for (Path candidate : candidates) {
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isSymbolicLink(candidate)) {
                continue;
            }
            if (Files.isSymbolicLink(candidate) ||
                    !Files.isRegularFile(candidate,
                            LinkOption.NOFOLLOW_LINKS)) {
                throw new CoverageException(
                        "TERRAIN_SOURCE_INVALID wdt");
            }
            return candidate;
        }
        return null;
    }

    public static int validateMapFile(Path path) throws IOException {
        String name = path.getFileName().toString();
        if (Files.isSymbolicLink(path) ||
                !Files.isRegularFile(path,
                        LinkOption.NOFOLLOW_LINKS)) {
            throw new CoverageException(
                    "TERRAIN_HEADER_INVALID unsafe " + name);
        }
        long size = Files.size(path);
        if (size < MAP_HEADER_SIZE) {
            throw new CoverageException(
                    "TERRAIN_HEADER_INVALID size " + name);
        }
        byte[] header = new byte[MAP_HEADER_SIZE];
        try (FileChannel channel = FileChannel.open(path,
                StandardOpenOption.READ)) {
            ByteBuffer buffer = ByteBuffer.wrap(header);
            while (buffer.hasRemaining()) {
                int read = channel.read(buffer);
                if (read < 0) {
                    break;
                }
            }
            if (buffer.hasRemaining()) {
                throw new CoverageException(
                        "TERRAIN_HEADER_INVALID size " + name);
            }
            int magic = ByteBuffer.wrap(header, 0, 4)
                    .order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (magic != MAP_MAGIC) {
                throw new CoverageException(
                        "TERRAIN_HEADER_INVALID magic " + name);
            }
            ByteBuffer values = ByteBuffer.wrap(header)
                    .order(ByteOrder.LITTLE_ENDIAN);
            long version = values.getInt(4) & 0xffffffffL;
            if (version != MAP_VERSION) {
                throw new CoverageException(
                        "TERRAIN_HEADER_INVALID version " + name);
            }
            long build = values.getInt(8) & 0xffffffffL;
            if (build == 0) {
                throw new CoverageException(
                        "TERRAIN_HEADER_INVALID build " + name);
            }
            validateSection(channel, name, size, values, 3, 4, null);
            validateSection(channel, name, size, values, 5, 6,
                    "MHGT".getBytes(StandardCharsets.US_ASCII));
            validateSection(channel, name, size, values, 7, 8,
                    "MLIQ".getBytes(StandardCharsets.US_ASCII));
            validateSection(channel, name, size, values, 9, 10, null);
            return (int) build;
        }
    }

    private static void validateSection(FileChannel channel, String name,
                                        long size, ByteBuffer values,
                                        int offsetIndex, int sizeIndex,
                                        byte[] magic)
            throws IOException {
        long offset = values.getInt(offsetIndex * 4) & 0xffffffffL;
        long length = values.getInt(sizeIndex * 4) & 0xffffffffL;
        if (length == 0) {
            return;
        }
        if (offset < MAP_HEADER_SIZE || offset > size ||
                length > size - offset) {
            throw new CoverageException(
                    "TERRAIN_HEADER_INVALID section " + name);
        }
        if (magic != null && length >= 4) {
            channel.position(offset);
            ByteBuffer tag = ByteBuffer.allocate(4);
            while (tag.hasRemaining()) {
                if (channel.read(tag) < 0) {
                    throw new CoverageException(
                            "TERRAIN_HEADER_INVALID section " + name);
                }
            }
            if (!Arrays.equals(tag.array(), magic)) {
                throw new CoverageException(
                        "TERRAIN_HEADER_INVALID fourcc " + name);
            }
        }
    }

    public static final class Sidecar {
        public final int targetBuild;
        public final Integer headerBuild;
        public final int expectedTiles;
        public final int presentTiles;
        public final int mapsExpected;
        public final int mapsPresent;
        public final String expectedTilesSha256;
        public final boolean buildOverride;

        private Sidecar(int targetBuild, Integer headerBuild, int expectedTiles,
                        int presentTiles, int mapsExpected, int mapsPresent,
                        String expectedTilesSha256, boolean buildOverride) {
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

    public static Sidecar writeSidecar(Path dataDir, Set<String> expectedPaths,
                                       int targetBuild,
                                       boolean allowBuildOverride,
                                       Path outputPath) throws IOException {
        if (dataDir == null || expectedPaths == null ||
                outputPath == null) {
            throw new CoverageException("TERRAIN_ARGUMENT_NULL");
        }
        if (expectedPaths.isEmpty()) {
            throw new CoverageException("TERRAIN_SOURCE_MISSING inventory");
        }
        Path mapsDir = dataDir.resolve("maps");
        if (Files.isSymbolicLink(mapsDir) ||
                !Files.isDirectory(mapsDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new CoverageException(
                    "TERRAIN_SOURCE_MISSING maps-dir");
        }
        TreeMap<String, Integer> present = new TreeMap<>();
        TreeMap<Integer, Integer> builds = new TreeMap<>();
        try (java.util.stream.Stream<Path> stream = Files.list(mapsDir)) {
            List<Path> entries = new ArrayList<>();
            stream.forEach(entries::add);
            Collections.sort(entries, (a, b) -> a.getFileName().toString()
                    .compareTo(b.getFileName().toString()));
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (Files.isSymbolicLink(entry) ||
                        !Files.isRegularFile(entry,
                                LinkOption.NOFOLLOW_LINKS)) {
                    throw new CoverageException(
                            "TERRAIN_NAME_INVALID " + name);
                }
                Matcher match = TILE_NAME.matcher(name);
                if (!match.matches()) {
                    throw new CoverageException(
                            "TERRAIN_NAME_INVALID " + name);
                }
                int mapId = Integer.parseInt(match.group(1));
                int y = Integer.parseInt(match.group(2));
                int x = Integer.parseInt(match.group(3));
                if (x >= 64 || y >= 64) {
                    throw new CoverageException(
                            "TERRAIN_NAME_INVALID " + name);
                }
                String canonical = String.format(Locale.US,
                        "%04d_%02d_%02d.map", mapId, y, x);
                if (!name.equals(canonical)) {
                    throw new CoverageException(
                            "TERRAIN_NAME_INVALID " + name);
                }
                String rel = "maps/" + name;
                int build = validateMapFile(entry);
                present.put(rel, build);
                Integer count = builds.get(build);
                builds.put(build, count == null ? 1 : count + 1);
            }
        }
        TreeSet<String> expected = new TreeSet<>(expectedPaths);
        List<String> missing = new ArrayList<>();
        for (String rel : expected) {
            if (!present.containsKey(rel)) {
                missing.add(rel);
            }
        }
        if (!missing.isEmpty()) {
            throw new CoverageException(
                    "TERRAIN_TILES_MISSING missing=" + missing.size());
        }
        List<String> orphan = new ArrayList<>();
        for (String rel : present.keySet()) {
            if (!expected.contains(rel)) {
                orphan.add(rel);
            }
        }
        if (!orphan.isEmpty()) {
            throw new CoverageException(
                    "TERRAIN_TILES_ORPHAN count=" + orphan.size());
        }
        if (builds.size() > 1) {
            throw new CoverageException("TERRAIN_BUILD_INCONSISTENT");
        }
        Integer headerBuild = builds.isEmpty() ? null :
                builds.firstKey();
        boolean buildOverride = false;
        if (headerBuild != null && headerBuild != targetBuild) {
            if (!allowBuildOverride ||
                    headerBuild != REQUIRED_DATA_CHAIN_BUILD) {
                throw new CoverageException(
                        "TERRAIN_BUILD_MISMATCH expected=" + targetBuild +
                                " observed=" + headerBuild);
            }
            buildOverride = true;
        }
        String hash = expectedHash(expected);
        Sidecar sidecar = new Sidecar(targetBuild, headerBuild,
                expected.size(), present.size(),
                countMaps(expected), countMaps(present.keySet()), hash,
                buildOverride);
        String json = renderSidecar(sidecar);
        FileModes.writeAtomic(outputPath,
                (json + "\n").getBytes(StandardCharsets.UTF_8));
        return sidecar;
    }

    private static int countMaps(Set<String> paths) {
        Set<String> maps = new TreeSet<>();
        for (String path : paths) {
            int slash = path.indexOf('/');
            int underscore = path.indexOf('_', slash + 1);
            if (slash >= 0 && underscore > slash) {
                maps.add(path.substring(slash + 1, underscore));
            }
        }
        return maps.size();
    }

    public static String expectedHash(Set<String> paths) {
        StringBuilder canonical = new StringBuilder();
        TreeSet<String> sorted = new TreeSet<>(paths);
        for (String path : sorted) {
            canonical.append(path).append('\n');
        }
        return sha256Hex(canonical.toString()
                .getBytes(StandardCharsets.US_ASCII));
    }

    private static String renderSidecar(Sidecar sidecar) {
        StringBuilder out = new StringBuilder();
        out.append("{\n");
        out.append("  \"schema\": \"").append(SIDECAR_SCHEMA)
                .append("\",\n");
        out.append("  \"target_build\": ").append(sidecar.targetBuild)
                .append(",\n");
        out.append("  \"header_build\": ");
        if (sidecar.headerBuild == null) {
            out.append("null");
        } else {
            out.append(sidecar.headerBuild);
        }
        out.append(",\n");
        out.append("  \"expected_tiles\": ").append(sidecar.expectedTiles)
                .append(",\n");
        out.append("  \"present_tiles\": ").append(sidecar.presentTiles)
                .append(",\n");
        out.append("  \"maps_expected\": ").append(sidecar.mapsExpected)
                .append(",\n");
        out.append("  \"maps_present\": ").append(sidecar.mapsPresent)
                .append(",\n");
        out.append("  \"expected_tiles_sha256\": \"")
                .append(sidecar.expectedTilesSha256).append("\",\n");
        out.append("  \"result\": \"pass\",\n");
        out.append("  \"build_override\": ")
                .append(sidecar.buildOverride).append("\n");
        out.append('}');
        return out.toString();
    }

    private static byte[] readRegular(Path path, String missingCode)
            throws IOException {
        if (path == null) {
            throw new CoverageException(missingCode);
        }
        if (Files.isSymbolicLink(path)) {
            throw new CoverageException(
                    "TERRAIN_SOURCE_INVALID symlink");
        }
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new CoverageException(missingCode);
            }
            return Files.readAllBytes(path);
        } catch (IOException exc) {
            if (exc instanceof CoverageException) {
                throw exc;
            }
            throw new CoverageException(missingCode);
        }
    }

    private static long u32(ByteBuffer buffer, int offset) {
        return buffer.getInt(offset) & 0xffffffffL;
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data);
            StringBuilder out = new StringBuilder(hash.length * 2);
            final char[] digits = "0123456789abcdef".toCharArray();
            for (byte value : hash) {
                int v = value & 0xff;
                out.append(digits[v >>> 4]).append(digits[v & 0x0f]);
            }
            return out.toString();
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA256_UNAVAILABLE", exc);
        }
    }
}
