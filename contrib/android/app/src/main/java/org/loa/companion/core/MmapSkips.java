package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tiles for which the movement map generator had nothing to build, such as
 * open sky. The generator names each one with a reason. Only that evidence,
 * kept next to the game data, tells such a tile from a lost file; a missing
 * file alone never proves anything.
 */
public final class MmapSkips {
    /** The server helper reads this file when it checks the tiles. */
    public static final String SIDECAR_REL = "dbc/mmap-generator-skips.txt";
    /** Maps that are one large object; the server helper wants them named. */
    public static final String OBJECT_MAPS_REL =
            "dbc/mmap-global-wmo-map-ids.txt";
    private static final long MAX_BYTES = 8L * 1024L * 1024L;
    private static final Set<String> REASONS = Collections.unmodifiableSet(
            new TreeSet<>(Arrays.asList("no_data", "no_vertices",
                    "no_polygons", "no_detail_mesh")));
    private static final Pattern LINE = Pattern.compile(
            "^([0-9]{4,})_([0-9]{2})_([0-9]{2}) ([a-z_]+)$");

    private MmapSkips() {
    }

    /**
     * Reads the generator's report for one map: map tile name -> reason.
     * Every line has to name an expected tile of this map, once, with a
     * reason that is no error. A map without terrain has no expected tiles;
     * null accepts all of the map.
     */
    public static TreeMap<String, String> read(Path report, int mapId,
                                               Set<String> expectedTiles)
            throws IOException {
        TreeMap<String, String> skips = parse(report, expectedTiles,
                Collections.singleton(expectedTiles == null ? mapId : -1),
                String.valueOf(mapId));
        for (String tile : skips.keySet()) {
            if (Integer.parseInt(tile.substring(0, tile.indexOf('_'))) !=
                    mapId) {
                throw invalid(String.valueOf(mapId));
            }
        }
        return skips;
    }

    /**
     * Reads the published file with the reasons of all maps: for tiles with
     * terrain and for any tile of the maps without it.
     */
    static TreeMap<String, String> readPublished(Path sidecar,
                                                 Set<String> terrain,
                                                 Set<Integer> objectMaps)
            throws IOException {
        return parse(sidecar, terrain, objectMaps, "all");
    }

    private static TreeMap<String, String> parse(Path report,
                                                 Set<String> expectedTiles,
                                                 Set<Integer> objectMaps,
                                                 String map)
            throws IOException {
        if (Files.isSymbolicLink(report) ||
                !Files.isRegularFile(report, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_SKIP_REPORT_MISSING map=" +
                    map);
        }
        TreeMap<String, String> skips = new TreeMap<>();
        for (String raw : Files.readAllLines(report,
                StandardCharsets.UTF_8)) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher match = LINE.matcher(line);
            if (!match.matches()) {
                throw invalid(map);
            }
            int parsedMap = Integer.parseInt(match.group(1));
            int y = Integer.parseInt(match.group(2));
            int x = Integer.parseInt(match.group(3));
            String reason = match.group(4);
            String canonical = String.format(Locale.US, "%04d_%02d_%02d",
                    parsedMap, y, x);
            if (y >= 64 || x >= 64 || !line.startsWith(canonical + " ") ||
                    !REASONS.contains(reason)) {
                throw invalid(map);
            }
            String tile = canonical + ".map";
            if (!objectMaps.contains(parsedMap) &&
                    (expectedTiles == null ||
                            !expectedTiles.contains(tile)) ||
                    skips.put(tile, reason) != null) {
                throw invalid(map);
            }
        }
        return skips;
    }

    private static IOException invalid(String map) {
        return new IOException("EXTRACTION_SKIP_REPORT_INVALID map=" + map);
    }

    /** The published form: one "map_y_x reason" line per tile, sorted. */
    public static byte[] render(Map<String, String> skips)
            throws IOException {
        StringBuilder out = new StringBuilder(skips.size() * 24);
        for (Map.Entry<String, String> skip :
                new TreeMap<>(skips).entrySet()) {
            String tile = skip.getKey();
            if (!tile.matches("[0-9]{4,}_[0-9]{2}_[0-9]{2}\\.map") ||
                    !REASONS.contains(skip.getValue())) {
                throw new IOException("EXTRACTION_SKIP_EVIDENCE_INVALID");
            }
            out.append(tile, 0, tile.length() - ".map".length())
                    .append(' ').append(skip.getValue()).append('\n');
        }
        if (out.length() > MAX_BYTES) {
            throw new IOException("EXTRACTION_SKIP_EVIDENCE_TOO_LARGE");
        }
        return out.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * Puts the evidence next to the data in one step. Without a skipped tile
     * there is no file, because the manifest refuses empty ones; one left by
     * an earlier run is removed.
     */
    public static void publish(Path dataDir, Map<String, String> skips)
            throws IOException {
        Path sidecar = dataDir.resolve(SIDECAR_REL);
        FileModes.requireNotSymlink(sidecar);
        if (skips.isEmpty()) {
            Files.deleteIfExists(sidecar);
            return;
        }
        FileModes.writeAtomic(sidecar, render(skips));
    }
    /** Names the maps without terrain; without any there is no file. */
    static void publishObjectMaps(Path dataDir, List<Integer> maps)
            throws IOException {
        Path file = dataDir.resolve(OBJECT_MAPS_REL);
        FileModes.requireNotSymlink(file);
        if (maps.isEmpty()) {
            Files.deleteIfExists(file);
            return;
        }
        StringBuilder out = new StringBuilder();
        for (int map : new TreeSet<>(maps)) {
            out.append(String.format(Locale.US, "%04d\n", map));
        }
        FileModes.writeAtomic(file, out.toString().getBytes(
                StandardCharsets.US_ASCII));
    }
}
