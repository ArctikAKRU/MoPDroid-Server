package org.loa.companion.core;

import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * What a finished set of game data lacks although every file in it is
 * intact: earlier versions of the generation left out whole groups of files
 * and did not say so. The server runs without them.
 */
public final class GameDataGaps {
    /**
     * The maps of client build 18414 that are one large object without
     * terrain, counted in the client's own map files.
     */
    private static final int[] OBJECT_MAPS = {34, 43, 48, 70, 90, 109, 229,
            230, 249, 349, 369, 389, 409, 429, 449, 450, 540, 542, 544, 545,
            546, 547, 548, 550, 552, 553, 554, 555, 556, 557, 558, 565, 576};
    public static final GameDataGaps NONE = new GameDataGaps(
            Collections.emptySet(), false);

    private static String checkedFor = "";
    private static GameDataGaps checked = NONE;

    /** Numbers of the maps without solid objects or movement maps. */
    public final Set<Integer> dungeons;
    /** No list of doors, lifts and bridges that are solid. */
    public final boolean doors;

    private GameDataGaps(Set<Integer> dungeons, boolean doors) {
        this.dungeons = Collections.unmodifiableSet(dungeons);
        this.doors = doors;
    }

    public boolean any() {
        return doors || !dungeons.isEmpty();
    }

    /** Reads the list of files only, and that once for each installed set. */
    public static synchronized GameDataGaps find(CompanionLayout layout)
            throws IOException {
        String set = CompanionOperations.stagedMarkerDigest(layout);
        if (set.isEmpty()) {
            return NONE;
        }
        if (!set.equals(checkedFor)) {
            checked = of(GameDataManifest.read(layout.gameManifest()),
                    TerrainCoverage.parseMapDbc(layout.gameDataDir()
                            .resolve("dbc/Map.dbc")).keySet());
            checkedFor = set;
        }
        return checked;
    }

    static GameDataGaps of(GameDataManifest.Stored manifest,
                           Set<Integer> known) {
        TreeMap<Integer, Boolean> walkable = new TreeMap<>();
        Set<Integer> solid = new HashSet<>();
        for (GameDataManifest.FileEntry entry : manifest.files()) {
            if (entry.path.matches("maps/[0-9]{4,}_[0-9]{2}_[0-9]{2}\\.map")) {
                // Terrain: not one of these maps, whatever its number says.
                walkable.put(number(entry.path), true);
                solid.add(number(entry.path));
            } else if (entry.path.matches("vmaps/[0-9]{4,}\\.vmtree")) {
                solid.add(number(entry.path));
            } else if (entry.path.matches("mmaps/[0-9]{4,}\\.mmap")) {
                walkable.put(number(entry.path), true);
            }
        }
        Set<Integer> missing = new TreeSet<>();
        // A generation that looked for these maps itself lists what it found.
        if (manifest.entry(MmapSkips.OBJECT_MAPS_REL) == null) {
            for (int map : OBJECT_MAPS) {
                if (known.contains(map) && !(solid.contains(map) &&
                        walkable.containsKey(map))) {
                    missing.add(map);
                }
            }
        }
        return new GameDataGaps(missing, manifest.entry("vmaps/" +
                SolidObjects.DOORS) == null);
    }

    private static int number(String path) {
        int start = path.indexOf('/') + 1;
        int end = start;
        while (Character.isDigit(path.charAt(end))) {
            end++;
        }
        return Integer.parseInt(path.substring(start, end));
    }

    /** For the Game data screen; empty if nothing is missing. */
    public String text() {
        if (!any()) {
            return "";
        }
        StringBuilder out = new StringBuilder("The server runs with this " +
                "game data, but an earlier version of the app left out:");
        if (!dungeons.isEmpty()) {
            out.append("\n\u2022 Walls and movement maps of ")
                    .append(dungeons.size()).append(dungeons.size() == 1 ?
                            " dungeon or raid" : " dungeons and raids")
                    .append(". Creatures and bots there walk and see " +
                            "through walls. Map numbers: ")
                    .append(join(", ")).append('.');
        }
        if (doors) {
            out.append("\n\u2022 Doors, lifts and bridges. Creatures and " +
                    "bots walk and see through them.");
        }
        return out.append("\n\nTo complete it, import a complete set of " +
                "server data, or extract the original game folder again " +
                "with this version. Accounts and characters stay.")
                .toString();
    }

    public String diagnostics() {
        return "missing_dungeons=" + (dungeons.isEmpty() ? "none" :
                join(",")) + " doors_and_lifts=" +
                (doors ? "missing" : "present");
    }

    private String join(String between) {
        StringBuilder out = new StringBuilder();
        for (int map : dungeons) {
            out.append(out.length() == 0 ? "" : between).append(map);
        }
        return out.toString();
    }
}
