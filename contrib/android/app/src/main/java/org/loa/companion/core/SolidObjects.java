package org.loa.companion.core;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.PushbackInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Compares the finished solid objects with what they were made from: the
 * extractor's own list of placed objects, the maps the client has without
 * terrain, and the table of doors, lifts and other movable objects. The
 * tools say nothing when one of their files is missing.
 */
final class SolidObjects {
    static final String LIST = "dir_bin";
    static final String DOOR_LIST = "temp_gameobject_models";
    static final String DOORS = "GameObjectModels.dtree";
    static final String DOOR_TABLE = "dbc/GameObjectDisplayInfo.dbc";
    private static final String MAGIC = "VMAP_4.3";
    private static final String RAW_MAGIC = "VMAP043";
    private static final int MOD_WORLDSPAWN = 2;
    private static final int MOD_HAS_BOUND = 4;
    private static final int MAX_NAME = 500;
    /** The extractor counts the objects from 1. */
    private static final int MAX_OBJECTS = 1 << 26;
    private static final int MAX_TABLE_BYTES = 64 * 1024 * 1024;

    final int maps;
    final int tiles;
    final int models;
    /** Rows of the table that name a model file. */
    final int doorsNamed;
    /** Of these, the ones players cannot walk through. */
    final int doorsSolid;

    private SolidObjects(int maps, int tiles, int models, int doorsNamed,
                         int doorsSolid) {
        this.maps = maps;
        this.tiles = tiles;
        this.models = models;
        this.doorsNamed = doorsNamed;
        this.doorsSolid = doorsSolid;
    }

    String summary() {
        return "maps=" + maps + " tiles=" + tiles + " models=" + models +
                " doors_named=" + doorsNamed + " doors_solid=" + doorsSolid;
    }

    /**
     * objectMaps: the maps that the client has, but without any terrain.
     * Each of them consists of one large object, so it must have a tree.
     */
    static SolidObjects verify(Path raw, Path vmaps, Path doorTable,
                               Collection<Integer> objectMaps)
            throws IOException {
        Map<Integer, Map<Integer, Integer>> placed = new TreeMap<>();
        Set<String> models = new HashSet<>();
        Set<Integer> whole = new TreeSet<>();
        readPlaced(raw.resolve(LIST), placed, models, whole);
        Set<Integer> missing = new TreeSet<>(objectMaps);
        missing.removeAll(whole);
        if (!missing.isEmpty()) {
            throw incomplete("maps_without_object=" + missing);
        }
        int tiles = 0;
        for (Map.Entry<Integer, Map<Integer, Integer>> map :
                placed.entrySet()) {
            String tree = String.format(Locale.US, "%04d.vmtree",
                    map.getKey());
            requireMagic(vmaps.resolve(tree), 0);
            for (Map.Entry<Integer, Integer> tile :
                    map.getValue().entrySet()) {
                String name = String.format(Locale.US,
                        "%04d_%02d_%02d.vmtile", map.getKey(),
                        tile.getKey() >> 16, tile.getKey() & 0xff);
                if (requireMagic(vmaps.resolve(name), 4) !=
                        tile.getValue()) {
                    throw incomplete("objects_in=" + name);
                }
                tiles++;
            }
        }
        int named = readDoorTable(doorTable).size();
        int solid = verifyDoors(raw, vmaps, doorTable, models);
        for (String model : models) {
            // Java cannot name a file with other than plain characters
            // reliably; the tile above has counted the object anyway.
            if (model.matches("\\p{ASCII}+")) {
                requireMagic(model(vmaps, model + ".vmo"), 0);
            }
        }
        return new SolidObjects(placed.size(), tiles, models.size(), named,
                solid);
    }

    private static int verifyDoors(Path raw, Path vmaps, Path doorTable,
                                   Set<String> models) throws IOException {
        Set<Integer> named = readDoorTable(doorTable);
        Map<Integer, String> listed = readDoors(raw.resolve(DOOR_LIST),
                RAW_MAGIC, 0);
        Map<Integer, String> solid = readDoors(vmaps.resolve(DOORS), MAGIC,
                24);
        if (!named.containsAll(listed.keySet())) {
            throw incomplete("door_list");
        }
        // The client names some files that it does not have, and models
        // without a solid part. All of them at once is a failure.
        if (!named.isEmpty() && solid.isEmpty()) {
            throw incomplete("doors=0 named=" + named.size());
        }
        for (Map.Entry<Integer, String> door : solid.entrySet()) {
            if (!door.getValue().equals(listed.get(door.getKey()))) {
                throw incomplete("door=" + door.getKey());
            }
            models.add(door.getValue());
        }
        return solid.size();
    }

    private static void readPlaced(Path list,
                                   Map<Integer, Map<Integer, Integer>> placed,
                                   Set<String> models, Set<Integer> whole)
            throws IOException {
        int current = -1;
        BitSet seen = new BitSet();
        try (ListReader in = new ListReader(list, "placed_list")) {
            while (in.next()) {
                // Map, tile, kind, set of names and number, then place, turn
                // and size.
                ByteBuffer head = in.take(22 + 28);
                int map = head.getInt(0);
                int x = head.getInt(4);
                int y = head.getInt(8);
                int flags = head.getInt(12);
                int object = head.getInt(18);
                in.about("map=%d tile=%d_%d object=%d", map, x, y, object);
                if (map < 0) {
                    throw in.rejected("map_number", map);
                }
                if (object < 0 || object >= MAX_OBJECTS) {
                    throw in.rejected("object_number", object);
                }
                if ((flags & MOD_WORLDSPAWN) == 0 &&
                        (x < 0 || x >= 64 || y < 0 || y >= 64)) {
                    throw in.rejected("tile", flags);
                }
                if ((flags & MOD_HAS_BOUND) != 0) {
                    in.take(24);
                }
                String name = in.name();
                Map<Integer, Integer> tiles = placed.computeIfAbsent(map,
                        key -> new HashMap<>());
                if (map != current) {
                    current = map;
                    seen.clear();
                }
                // An object that reaches into several tiles is listed for
                // each. Should the client use its number for another model
                // too, only the first one on a map counts and is converted.
                if (!seen.get(object)) {
                    seen.set(object);
                    models.add(name);
                }
                if ((flags & MOD_WORLDSPAWN) != 0) {
                    whole.add(map);
                } else {
                    tiles.merge(x << 16 | y, 1, Integer::sum);
                }
            }
        }
    }

    private static Map<Integer, String> readDoors(Path list, String magic,
                                                  int boundBytes)
            throws IOException {
        Map<Integer, String> doors = new HashMap<>();
        try (ListReader in = new ListReader(list,
                list.getFileName().toString())) {
            in.start(magic);
            while (in.next()) {
                int id = in.take(5).getInt(0);
                in.about("door=%d", id);
                String name = in.name();
                in.take(boundBytes);
                doors.put(id, name);
            }
            return doors;
        }
    }

    /** The numbers in the table that name a model the extractor reads. */
    private static Set<Integer> readDoorTable(Path table)
            throws IOException {
        if (Files.isSymbolicLink(table) || !Files.isRegularFile(table,
                LinkOption.NOFOLLOW_LINKS) ||
                Files.size(table) > MAX_TABLE_BYTES) {
            throw incomplete("door_table");
        }
        ByteBuffer data = ByteBuffer.wrap(Files.readAllBytes(table))
                .order(ByteOrder.LITTLE_ENDIAN);
        Set<Integer> named = new HashSet<>();
        if (data.capacity() < 20 || data.getInt(0) != 0x43424457) {
            throw incomplete("door_table");
        }
        long rows = data.getInt(4) & 0xffffffffL;
        long width = data.getInt(12) & 0xffffffffL;
        long strings = 20L + rows * width;
        long limit = strings + (data.getInt(16) & 0xffffffffL);
        if (width < 8 || width > 1024 || limit > data.capacity()) {
            throw incomplete("door_table");
        }
        for (int row = 0; row < rows; row++) {
            int at = (int) (20L + row * width);
            long start = strings + (data.getInt(at + 4) & 0xffffffffL);
            int end = (int) Math.min(start, limit);
            while (end < limit && data.get(end) != 0) {
                end++;
            }
            if (end >= limit) {
                throw incomplete("door_table");
            }
            String name = new String(data.array(), (int) start,
                    end - (int) start, StandardCharsets.ISO_8859_1)
                    .toLowerCase(Locale.ROOT);
            // As the extractor reads it: any kind of file except .mdl.
            int kind = name.lastIndexOf('.');
            if (name.length() >= 4 && kind > name.lastIndexOf('\\') &&
                    !name.endsWith(".mdl")) {
                named.add(data.getInt(at));
            }
        }
        return named;
    }

    /** Checks the start of a finished file; returns the number after it. */
    private static int requireMagic(Path file, int more) throws IOException {
        try (ListReader in = new ListReader(file,
                file.getFileName().toString())) {
            in.start(MAGIC);
            return more == 0 ? 0 : in.take(more).getInt(0);
        }
    }

    /**
     * Reads what the tools have written. A failure says whether the file is
     * missing, ends too early or holds something that cannot be right, and
     * where: the files themselves are gone when somebody looks at the report.
     */
    private static final class ListReader implements Closeable {
        private final String what;
        private final long bytes;
        private final PushbackInputStream in;
        private final byte[] room = new byte[MAX_NAME];
        private long at;
        private long entry;
        private long entryAt;
        private String format = "";
        private Object[] values = {};

        ListReader(Path file, String what) throws IOException {
            this.what = what;
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                throw incomplete(what + "=missing");
            }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw incomplete(what + "=not_a_file");
            }
            bytes = Files.size(file);
            in = new PushbackInputStream(new BufferedInputStream(
                    Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS),
                    1 << 16));
        }

        /** The first bytes; a shorter word ends with its closing zero. */
        void start(String magic) throws IOException {
            byte[] head = new byte[8];
            take(head.length).get(head);
            if (!Arrays.equals(head, Arrays.copyOf(magic.getBytes(
                    StandardCharsets.US_ASCII), head.length))) {
                throw incomplete(what + "=wrong_start bytes=" + bytes);
            }
        }

        /** Whether another entry begins here. */
        boolean next() throws IOException {
            int first = in.read();
            if (first < 0) {
                return false;
            }
            in.unread(first);
            entry++;
            entryAt = at;
            about("");
            return true;
        }

        /** What the entry is about, once that is known. */
        void about(String format, Object... values) {
            this.format = format;
            this.values = values;
        }

        ByteBuffer take(int count) throws IOException {
            int have = 0;
            while (have < count) {
                int more = in.read(room, have, count - have);
                if (more < 0) {
                    throw incomplete(what + "=cut_off needs=" +
                            (count - have) + where());
                }
                have += more;
            }
            at += count;
            return ByteBuffer.wrap(room, 0, count)
                    .order(ByteOrder.LITTLE_ENDIAN);
        }

        String name() throws IOException {
            int length = take(4).getInt(0);
            if (length <= 0 || length > MAX_NAME) {
                throw rejected("name_length", length);
            }
            take(length);
            String name = new String(room, 0, length,
                    StandardCharsets.ISO_8859_1);
            int zero = name.indexOf(0);
            if (zero >= 0) {
                throw incomplete(what + "=rejected rule=name_zero_byte" +
                        " value=" + zero + " of=" + length + where() +
                        " name=" + name.substring(0, Math.min(zero, 60))
                        .replaceAll("[^!-~]", "?"));
            }
            return name;
        }

        IOException rejected(String rule, long value) {
            return incomplete(what + "=rejected rule=" + rule + " value=" +
                    value + where());
        }

        private String where() {
            return (entry == 0 ? "" : " entry=" + entry + " entry_at=" +
                    entryAt) + " bytes=" + bytes + (format.isEmpty() ? "" :
                    " " + String.format(Locale.US, format, values));
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    private static Path model(Path vmaps, String name) throws IOException {
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            throw incomplete("model_name");
        }
        return vmaps.resolve(name);
    }

    private static IOException incomplete(String what) {
        return new IOException("EXTRACTION_VMAPS_INCOMPLETE " + what);
    }
}
