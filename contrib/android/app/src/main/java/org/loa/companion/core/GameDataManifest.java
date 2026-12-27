package org.loa.companion.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class GameDataManifest {
    public static final String SCHEMA = "loa-game-data-manifest/v1";
    public static final int BUILD = 18414;
    public static final String[] REQUIRED_ROOTS =
            {"dbc", "maps", "vmaps", "mmaps", "cameras"};
    private static final String[] COVERAGE_KEY_ORDER =
            {"cameras", "dbc", "maps", "mmaps", "vmaps"};
    private static final long MAX_PATH_BYTES = 4096;
    private static final int MAX_COMPONENT_BYTES = 255;
    private static final String PLACEHOLDER_SHA256 = sha256Hex(new byte[256]);
    private static final long MAX_MANIFEST_BYTES = 64L * 1024L * 1024L;

    public static final class ManifestException extends IOException {
        public ManifestException(String message) {
            super(message);
        }
    }

    public static final class Result {
        public final String canonicalJson;
        public final String sha256;
        public final String locale;
        public final int fileCount;
        private final Map<String, Integer> coverage;

        Result(String canonicalJson, String sha256, String locale,
               int fileCount, Map<String, Integer> coverage) {
            this.canonicalJson = canonicalJson;
            this.sha256 = sha256;
            this.locale = locale;
            this.fileCount = fileCount;
            this.coverage = new HashMap<>(coverage);
        }

        public int coverage(String root) {
            Integer count = coverage.get(root);
            return count == null ? 0 : count;
        }

        public Map<String, Integer> coverage() {
            return new HashMap<>(coverage);
        }

        public void write(Path path) throws IOException {
            FileModes.requireNotSymlink(path);
            FileModes.writeAtomic(path, canonicalJson + "\n");
        }
    }

    private static final class Entry {
        final String path;
        final long size;
        final String sha256;

        Entry(String path, long size, String sha256) {
            this.path = path;
            this.size = size;
            this.sha256 = sha256;
        }
    }

    public static final class FileEntry {
        public final String path;
        public final long size;
        public final String sha256;

        FileEntry(String path, long size, String sha256) {
            this.path = path;
            this.size = size;
            this.sha256 = sha256;
        }
    }

    public static final class Stored {
        public final String canonicalJson;
        public final String sha256;
        public final String locale;
        public final String generatorSource;
        public final int fileCount;
        private final List<FileEntry> files;
        private final Map<String, FileEntry> byPath;
        private final Map<String, Integer> coverage;

        Stored(String canonicalJson, String sha256, String locale,
               String generatorSource, List<FileEntry> files,
               Map<String, Integer> coverage) {
            this.canonicalJson = canonicalJson;
            this.sha256 = sha256;
            this.locale = locale;
            this.generatorSource = generatorSource;
            this.files = new ArrayList<>(files);
            this.byPath = new LinkedHashMap<>();
            for (FileEntry entry : files) {
                byPath.put(entry.path, entry);
            }
            this.coverage = new HashMap<>(coverage);
            this.fileCount = files.size();
        }

        public List<FileEntry> files() {
            return new ArrayList<>(files);
        }

        public FileEntry entry(String path) {
            return path == null ? null : byPath.get(path);
        }

        public int coverage(String root) {
            Integer count = coverage.get(root);
            return count == null ? 0 : count;
        }

        /** The same set with these files added or replaced. */
        Result with(List<FileEntry> changes) throws ManifestException {
            Map<String, FileEntry> all = new HashMap<>(byPath);
            for (FileEntry entry : changes) {
                validateRelPath(entry.path);
                if (entry.size <= 0 || !validSha256(entry.sha256)) {
                    throw new ManifestException("MANIFEST_FILES_INVALID");
                }
                all.put(entry.path, entry);
            }
            List<Entry> entries = new ArrayList<>(all.size());
            Map<String, Integer> counts = new HashMap<>();
            for (String rootName : REQUIRED_ROOTS) {
                counts.put(rootName, 0);
            }
            for (FileEntry entry : all.values()) {
                entries.add(new Entry(entry.path, entry.size, entry.sha256));
                String rootName = rootPart(entry.path);
                counts.put(rootName, counts.get(rootName) + 1);
            }
            Collections.sort(entries,
                    (a, b) -> compareCodePoints(a.path, b.path));
            String json = renderJson(entries, counts, locale,
                    generatorSource);
            return new Result(json, sha256Hex(json.getBytes(
                    StandardCharsets.UTF_8)), locale, entries.size(), counts);
        }

        public Result asResult() {
            return new Result(canonicalJson, sha256, locale, fileCount, coverage);
        }

        public String markerJson() {
            StringBuilder sb = new StringBuilder(256);
            sb.append("{\"build\":").append(BUILD)
                    .append(",\"files\":").append(fileCount)
                    .append(",\"locale\":").append(jsonString(locale))
                    .append(",\"manifest_sha256\":").append(jsonString(sha256))
                    .append(",\"schema\":\"loa-game-data-staged/v1\"}");
            return sb.toString();
        }
    }

    private GameDataManifest() {
    }

    public static Stored read(Path path) throws IOException {
        if (path == null) {
            throw new ManifestException("INVALID_PATH null");
        }
        FileModes.requireNotSymlink(path);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS) ||
                !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new ManifestException("MANIFEST_NOT_FILE");
        }
        long bytes = Files.size(path);
        if (bytes <= 0 || bytes > MAX_MANIFEST_BYTES) {
            throw new ManifestException("MANIFEST_SIZE_INVALID");
        }
        return parse(new String(Files.readAllBytes(path),
                StandardCharsets.UTF_8));
    }

    static Stored parse(String text) throws IOException {
        if (text.endsWith("\n")) {
            text = text.substring(0, text.length() - 1);
        }
        Object parsed = Json.parse(text, "MANIFEST_JSON_INVALID");
        Map<String, Object> root = object(parsed, "MANIFEST_JSON_INVALID");
        requireKeys(root, "MANIFEST_KEYS_INVALID", "schema", "build",
                "locale", "generator", "roots", "coverage", "files");
        String schema = string(root.get("schema"),
                "MANIFEST_SCHEMA_INVALID");
        if (!SCHEMA.equals(schema)) {
            throw new ManifestException("MANIFEST_SCHEMA_INVALID");
        }
        Long build = number(root.get("build"), "MANIFEST_BUILD_INVALID");
        if (build.longValue() != BUILD) {
            throw new ManifestException("MANIFEST_BUILD_INVALID");
        }
        String locale = string(root.get("locale"),
                "MANIFEST_LOCALE_INVALID");
        validateLocale(locale);
        Map<String, Object> generator = object(root.get("generator"),
                "MANIFEST_GENERATOR_INVALID");
        requireKeys(generator, "MANIFEST_GENERATOR_INVALID", "source");
        String generatorSource = string(generator.get("source"),
                "MANIFEST_GENERATOR_INVALID");
        if (generatorSource.trim().isEmpty()) {
            throw new ManifestException("MANIFEST_GENERATOR_INVALID");
        }
        List<?> roots = array(root.get("roots"),
                "MANIFEST_ROOTS_INVALID");
        if (roots.size() != REQUIRED_ROOTS.length) {
            throw new ManifestException("MANIFEST_ROOTS_INVALID");
        }
        for (int i = 0; i < REQUIRED_ROOTS.length; i++) {
            if (!REQUIRED_ROOTS[i].equals(
                    string(roots.get(i), "MANIFEST_ROOTS_INVALID"))) {
                throw new ManifestException("MANIFEST_ROOTS_INVALID");
            }
        }
        List<?> rawFiles = array(root.get("files"),
                "MANIFEST_FILES_INVALID");
        if (rawFiles.isEmpty()) {
            throw new ManifestException("MANIFEST_FILES_INVALID");
        }
        List<FileEntry> files = new ArrayList<>(rawFiles.size());
        Set<String> seen = new HashSet<>();
        Set<String> seenFolded = new HashSet<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String rootName : REQUIRED_ROOTS) {
            counts.put(rootName, 0);
        }
        String previous = null;
        for (Object item : rawFiles) {
            Map<String, Object> obj = object(item,
                    "MANIFEST_FILES_INVALID");
            requireKeys(obj, "MANIFEST_FILES_INVALID", "path", "size",
                    "sha256");
            String rel = string(obj.get("path"), "MANIFEST_FILES_INVALID");
            validateRelPath(rel);
            Long size = number(obj.get("size"),
                    "MANIFEST_FILES_INVALID");
            String sha = string(obj.get("sha256"),
                    "MANIFEST_FILES_INVALID");
            if (size.longValue() < 0 || !validSha256(sha)) {
                throw new ManifestException("MANIFEST_FILES_INVALID");
            }
            if (size.longValue() == 0 &&
                    !".dbc".equals(suffix(rel))) {
                throw new ManifestException("MANIFEST_FILES_INVALID");
            }
            String folded = fold(rel);
            if (!seen.add(rel) || !seenFolded.add(folded) ||
                    (previous != null &&
                            compareCodePoints(previous, rel) >= 0)) {
                throw new ManifestException("MANIFEST_FILES_INVALID");
            }
            previous = rel;
            String rootName = rootPart(rel);
            Integer current = counts.get(rootName);
            if (current == null) {
                throw new ManifestException("MANIFEST_FILES_INVALID");
            }
            counts.put(rootName, current + 1);
            files.add(new FileEntry(rel, size.longValue(), sha));
        }
        Map<String, Object> coverageObj = object(root.get("coverage"),
                "MANIFEST_COVERAGE_INVALID");
        requireKeys(coverageObj, "MANIFEST_COVERAGE_INVALID",
                REQUIRED_ROOTS);
        for (String rootName : REQUIRED_ROOTS) {
            Long covered = number(coverageObj.get(rootName),
                    "MANIFEST_COVERAGE_INVALID");
            Integer actual = counts.get(rootName);
            if (covered.longValue() < 0 ||
                    actual == null ||
                    covered.longValue() != actual.longValue()) {
                throw new ManifestException("MANIFEST_COVERAGE_INVALID");
            }
        }
        List<Entry> entries = new ArrayList<>(files.size());
        for (FileEntry entry : files) {
            entries.add(new Entry(entry.path, entry.size, entry.sha256));
        }
        String canonical = renderJson(entries, counts, locale,
                generatorSource);
        String digest = sha256Hex(canonical.getBytes(
                StandardCharsets.UTF_8));
        return new Stored(canonical, digest, locale, generatorSource,
                files, counts);
    }

    private static Map<String, Object> object(Object value, String error)
            throws ManifestException {
        if (!(value instanceof Map)) {
            throw new ManifestException(error);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> out = (Map<String, Object>) value;
        return out;
    }

    private static List<?> array(Object value, String error)
            throws ManifestException {
        if (!(value instanceof List)) {
            throw new ManifestException(error);
        }
        return (List<?>) value;
    }

    private static String string(Object value, String error)
            throws ManifestException {
        if (!(value instanceof String)) {
            throw new ManifestException(error);
        }
        return (String) value;
    }

    private static Long number(Object value, String error)
            throws ManifestException {
        if (!(value instanceof Long)) {
            throw new ManifestException(error);
        }
        return (Long) value;
    }

    private static void requireKeys(Map<String, Object> map, String error,
                                    String... keys)
            throws ManifestException {
        if (map.size() != keys.length) {
            throw new ManifestException(error);
        }
        for (String key : keys) {
            if (!map.containsKey(key)) {
                throw new ManifestException(error);
            }
        }
    }

    private static boolean validSha256(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (!((ch >= '0' && ch <= '9') ||
                    (ch >= 'a' && ch <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    /** The language folder below dbc, or the given one without any. */
    public static String localeOf(Path dataDir, String otherwise)
            throws IOException {
        String found = otherwise;
        Path tables = dataDir.resolve("dbc");
        if (Files.isDirectory(tables, LinkOption.NOFOLLOW_LINKS)) {
            try (java.nio.file.DirectoryStream<Path> all =
                         Files.newDirectoryStream(tables)) {
                for (Path path : all) {
                    String name = path.getFileName().toString();
                    if (name.matches("[a-z]{2}[A-Z]{2}") && Files.isDirectory(
                            path, LinkOption.NOFOLLOW_LINKS) &&
                            (found.equals(otherwise) ||
                                    name.compareTo(found) < 0)) {
                        found = name;
                    }
                }
            }
        }
        return found;
    }

    /** Called after each file; an exception ends the scan. */
    public interface Listener {
        void checked(long files, long bytes) throws IOException;
    }

    public static Result generate(Path dataDir, String locale,
                                  String generatorSource) throws IOException {
        return generate(dataDir, locale, generatorSource,
                (files, bytes) -> { });
    }

    public static Result generate(Path dataDir, String locale,
                                  String generatorSource, Listener listener)
            throws IOException {
        validateLocale(locale);
        if (generatorSource == null || generatorSource.trim().isEmpty()) {
            throw new ManifestException("INVALID_GENERATOR missing source");
        }
        if (dataDir == null) {
            throw new ManifestException("INVALID_PATH null");
        }
        Path root = dataDir.toAbsolutePath().normalize();
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(root) ||
                !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new ManifestException("NOT_DIRECTORY " + root);
        }
        List<Entry> files = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<String> seenFolded = new HashSet<>();
        long[] bytes = new long[1];
        for (String rootName : REQUIRED_ROOTS) {
            Path base = root.resolve(rootName);
            if (!Files.exists(base, LinkOption.NOFOLLOW_LINKS) ||
                    Files.isSymbolicLink(base) ||
                    !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
                throw new ManifestException("NOT_DIRECTORY " + rootName);
            }
            scanRoot(root, base, rootName, files, seen, seenFolded, bytes,
                    listener);
        }
        Collections.sort(files, (a, b) -> compareCodePoints(a.path, b.path));
        if (files.isEmpty()) {
            throw new ManifestException("EMPTY_MANIFEST");
        }
        Map<String, Integer> counts = new HashMap<>();
        for (String rootName : REQUIRED_ROOTS) {
            counts.put(rootName, 0);
        }
        for (Entry entry : files) {
            String rootName = rootPart(entry.path);
            Integer current = counts.get(rootName);
            if (current == null) {
                throw new ManifestException("INVALID_ROOT " + entry.path);
            }
            counts.put(rootName, current + 1);
        }
        String json = renderJson(files, counts, locale, generatorSource);
        String digest = sha256Hex(json.getBytes(StandardCharsets.UTF_8));
        return new Result(json, digest, locale, files.size(), counts);
    }

    private static void scanRoot(Path dataRoot, Path base, final String rootName,
                                 final List<Entry> files, final Set<String> seen,
                                 final Set<String> seenFolded,
                                 final long[] bytes,
                                 final Listener listener) throws IOException {
        Files.walkFileTree(base, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir,
                                                     BasicFileAttributes attrs)
                    throws IOException {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                    throw new ManifestException("SYMLINK_REJECTED " +
                            relative(dataRoot, dir));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                String rel = relative(dataRoot, file);
                validateRelPath(rel);
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) {
                    throw new ManifestException("SYMLINK_REJECTED " + rel);
                }
                if (!attrs.isRegularFile()) {
                    throw new ManifestException("UNSUPPORTED_FILE " + rel);
                }
                String folded = fold(rel);
                if (seen.contains(rel)) {
                    throw new ManifestException("DUPLICATE_PATH " + rel);
                }
                if (seenFolded.contains(folded)) {
                    throw new ManifestException("CASE_COLLISION " + rel);
                }
                seen.add(rel);
                seenFolded.add(folded);
                Entry entry = scanFile(file, rel);
                files.add(entry);
                bytes[0] += entry.size;
                listener.checked(files.size(), bytes[0]);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc)
                    throws IOException {
                throw new ManifestException("SCAN_FAILED " +
                        relative(dataRoot, file));
            }
        });
    }

    private static String relative(Path root, Path path) {
        Path rel = root.relativize(path);
        StringBuilder out = new StringBuilder();
        for (Path part : rel) {
            if (out.length() > 0) {
                out.append('/');
            }
            out.append(part.toString());
        }
        return out.toString();
    }

    private static Entry scanFile(Path file, String rel) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(file,
                BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink()) {
            throw new ManifestException("SYMLINK_REJECTED " + rel);
        }
        if (!attrs.isRegularFile()) {
            throw new ManifestException("UNSUPPORTED_FILE " + rel);
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exc) {
            throw new IOException("SHA256_UNAVAILABLE", exc);
        }
        long total = 0;
        try (FileChannel channel = FileChannel.open(file,
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.allocate(1024 * 1024);
            while (true) {
                buffer.clear();
                int read = channel.read(buffer);
                if (read < 0) {
                    break;
                }
                total += read;
                digest.update(buffer.array(), 0, read);
            }
            if (total != attrs.size()) {
                throw new ManifestException("SIZE_CHANGED " + rel);
            }
            String suffix = suffix(rel);
            if (total == 0) {
                if (!".dbc".equals(suffix)) {
                    throw new ManifestException("ZERO_SIZE " + rel);
                }
            } else {
                validateFormat(channel, rel, suffix, total);
            }
        }
        String hex = toHex(digest.digest());
        if (rel.startsWith("maps/0860_") && total == 256 &&
                PLACEHOLDER_SHA256.equals(hex)) {
            throw new ManifestException("PLACEHOLDER_MAP_REJECTED " + rel);
        }
        return new Entry(rel, total, hex);
    }

    static String formatError(Path file, String rel) {
        try {
            if (Files.isSymbolicLink(file) ||
                    !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                return "UNSAFE";
            }
            try (FileChannel channel = FileChannel.open(file,
                    StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                validateFormat(channel, rel, suffix(rel), Files.size(file));
                return "";
            }
        } catch (ManifestException exc) {
            String message = exc.getMessage();
            if (message == null || message.isEmpty()) {
                return "FORMAT";
            }
            int space = message.indexOf(' ');
            return space <= 0 ? message : message.substring(0, space);
        } catch (IOException exc) {
            return "READ_ERROR";
        }
    }

    private static void validateFormat(FileChannel channel, String rel,
                                       String suffix, long size)
            throws IOException {
        if (!".dbc".equals(suffix) && !".db2".equals(suffix)) {
            return;
        }
        channel.position(0);
        ByteBuffer header = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN);
        while (header.hasRemaining()) {
            int read = channel.read(header);
            if (read < 0) {
                break;
            }
        }
        byte[] bytes = header.array();
        int have = header.position();
        if (".dbc".equals(suffix)) {
            if (have < 20) {
                throw new ManifestException("SHORT_DBC_HEADER " + rel);
            }
            if (bytes[0] != 'W' || bytes[1] != 'D' ||
                    bytes[2] != 'B' || bytes[3] != 'C') {
                throw new ManifestException("BAD_DBC_MAGIC " + rel);
            }
            long count = u32(bytes, 4);
            long fields = u32(bytes, 8);
            long recordSize = u32(bytes, 12);
            long stringSize = u32(bytes, 16);
            if (fields == 0 || recordSize == 0) {
                throw new ManifestException("BAD_DBC_HEADER " + rel);
            }
            if (recordSize > 0 && count >
                    (Long.MAX_VALUE - 20L - stringSize) / recordSize) {
                throw new ManifestException("TRUNCATED_DBC " + rel);
            }
            long expected = 20L + count * recordSize + stringSize;
            checkExactSize(rel, size, expected, "DBC");
            return;
        }
        if (have < 32) {
            throw new ManifestException("SHORT_DB2_HEADER " + rel);
        }
        if (bytes[0] != 'W' || bytes[1] != 'D' ||
                bytes[2] != 'B' || bytes[3] != '2') {
            throw new ManifestException("BAD_DB2_MAGIC " + rel);
        }
        long count = u32(bytes, 4);
        long fields = u32(bytes, 8);
        long recordSize = u32(bytes, 12);
        long stringSize = u32(bytes, 16);
        long build = u32(bytes, 24);
        if (fields == 0 || recordSize == 0) {
            throw new ManifestException("BAD_DB2_HEADER " + rel);
        }
        long headerSize = 32;
        long indexSize = 0;
        if (build > 12880) {
            if (have < 48) {
                throw new ManifestException("SHORT_DB2_HEADER " + rel);
            }
            long minIndex = u32(bytes, 32);
            long maxIndex = u32(bytes, 36);
            headerSize = 48;
            if (maxIndex != 0) {
                if (maxIndex < minIndex) {
                    throw new ManifestException("BAD_DB2_HEADER " + rel);
                }
                long span = maxIndex - minIndex + 1;
                if (span > Long.MAX_VALUE / 6) {
                    throw new ManifestException("TRUNCATED_DB2 " + rel);
                }
                indexSize = span * 6;
            }
        }
        if (headerSize > Long.MAX_VALUE - indexSize) {
            throw new ManifestException("TRUNCATED_DB2 " + rel);
        }
        long fixed = headerSize + indexSize;
        if (recordSize > 0 && count >
                (Long.MAX_VALUE - fixed - stringSize) / recordSize) {
            throw new ManifestException("TRUNCATED_DB2 " + rel);
        }
        long expected = fixed + count * recordSize + stringSize;
        checkExactSize(rel, size, expected, "DB2");
    }

    private static void checkExactSize(String rel, long size, long expected,
                                       String kind) throws ManifestException {
        if (size < expected) {
            throw new ManifestException("TRUNCATED_" + kind + " " + rel);
        }
        if (size > expected) {
            throw new ManifestException("TRAILING_" + kind + " " + rel);
        }
    }

    private static long u32(byte[] bytes, int offset) {
        return ((long) bytes[offset] & 0xffL) |
                (((long) bytes[offset + 1] & 0xffL) << 8) |
                (((long) bytes[offset + 2] & 0xffL) << 16) |
                (((long) bytes[offset + 3] & 0xffL) << 24);
    }

    private static void validateLocale(String locale) throws ManifestException {
        if (locale == null || !locale.matches("[a-z]{2}[A-Z]{2}")) {
            throw new ManifestException("INVALID_LOCALE " + locale);
        }
    }

    private static void validateRelPath(String rel) throws ManifestException {
        if (rel == null || rel.isEmpty()) {
            throw new ManifestException("INVALID_PATH empty");
        }
        for (int i = 0; i < rel.length(); i++) {
            char ch = rel.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                throw new ManifestException("INVALID_PATH control-character " + rel);
            }
        }
        if (rel.indexOf('\\') >= 0 || rel.startsWith("/") || rel.endsWith("/")) {
            throw new ManifestException("INVALID_PATH " + rel);
        }
        byte[] encoded = rel.getBytes(StandardCharsets.UTF_8);
        if (encoded.length > MAX_PATH_BYTES) {
            throw new ManifestException("INVALID_PATH too-long " + rel);
        }
        String[] parts = rel.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new ManifestException("INVALID_PATH " + rel);
            }
            if (part.getBytes(StandardCharsets.UTF_8).length >
                    MAX_COMPONENT_BYTES) {
                throw new ManifestException("INVALID_PATH component-too-long " + rel);
            }
        }
        if (!isRequiredRoot(parts[0])) {
            throw new ManifestException("INVALID_ROOT " + rel);
        }
    }

    private static boolean isRequiredRoot(String root) {
        for (String allowed : REQUIRED_ROOTS) {
            if (allowed.equals(root)) {
                return true;
            }
        }
        return false;
    }

    private static String rootPart(String rel) {
        int slash = rel.indexOf('/');
        return slash < 0 ? rel : rel.substring(0, slash);
    }

    private static String suffix(String rel) {
        int slash = rel.lastIndexOf('/');
        int dot = rel.lastIndexOf('.');
        if (dot <= slash) {
            return "";
        }
        return rel.substring(dot).toLowerCase(Locale.ROOT);
    }

    private static String fold(String path) {
        String normalized = Normalizer.normalize(path, Normalizer.Form.NFC);
        return normalized.replace("\u00df", "ss").toLowerCase(Locale.ROOT);
    }

    private static int compareCodePoints(String a, String b) {
        int ia = 0;
        int ib = 0;
        while (ia < a.length() && ib < b.length()) {
            int ca = a.codePointAt(ia);
            int cb = b.codePointAt(ib);
            if (ca != cb) {
                return ca < cb ? -1 : 1;
            }
            ia += Character.charCount(ca);
            ib += Character.charCount(cb);
        }
        return Integer.compare(a.length() - ia, b.length() - ib);
    }

    private static String renderJson(List<Entry> files, Map<String, Integer> counts,
                                     String locale, String generatorSource) {
        StringBuilder sb = new StringBuilder(1024 + files.size() * 128);
        sb.append("{\"build\":").append(BUILD).append(",\"coverage\":{");
        for (int i = 0; i < COVERAGE_KEY_ORDER.length; i++) {
            String key = COVERAGE_KEY_ORDER[i];
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(key).append("\":").append(counts.get(key));
        }
        sb.append("},\"files\":[");
        for (int i = 0; i < files.size(); i++) {
            Entry entry = files.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"path\":").append(jsonString(entry.path))
                    .append(",\"sha256\":").append(jsonString(entry.sha256))
                    .append(",\"size\":").append(entry.size).append('}');
        }
        sb.append("],\"generator\":{\"source\":")
                .append(jsonString(generatorSource))
                .append("},\"locale\":").append(jsonString(locale))
                .append(",\"roots\":[\"dbc\",\"maps\",\"vmaps\",\"mmaps\",\"cameras\"]")
                .append(",\"schema\":").append(jsonString(SCHEMA)).append('}');
        return sb.toString();
    }

    private static String jsonString(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (ch < 0x20 || ch > 0x7e) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    static String sha256Hex(byte[] data) {
        try {
            return toHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 unavailable", exc);
        }
    }

    private static String toHex(byte[] digest) {
        char[] hex = new char[digest.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < digest.length; i++) {
            int value = digest[i] & 0xff;
            hex[i * 2] = digits[value >>> 4];
            hex[i * 2 + 1] = digits[value & 0x0f];
        }
        return new String(hex);
    }
}
