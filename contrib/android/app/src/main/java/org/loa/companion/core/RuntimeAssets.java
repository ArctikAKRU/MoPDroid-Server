package org.loa.companion.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

public final class RuntimeAssets {
    public static final String SCHEMA = "loa-android-runtime-stage/v1";
    public static final String ABI = "arm64-v8a";
    public static final String MANIFEST_NAME = "manifest.json";
    private static final String STATE_NAME = ".runtime-state";
    private static final String STATE_SCHEMA = "loa-runtime-assets-state/v1";
    private static final String TEMP_PREFIX = ".tmp-";
    private static final long HEARTBEAT_MS = 15000L;
    private static final int MAX_PATH_BYTES = 1024;
    private static final int MAX_COMPONENT_BYTES = 255;
    private static final Object EXTRACT_LOCK = new Object();

    private static final Set<String> RUNTIME_ROOTS = new TreeSet<>();
    private static final Set<String> REQUIRED_FILES = new TreeSet<>();
    private static final List<String> REQUIRED_PREFIXES = new ArrayList<>();
    private static final Set<String> REQUIRED_ARTIFACTS = new TreeSet<>();

    static {
        Collections.addAll(RUNTIME_ROOTS, "licenses", "modules", "share", "sql",
                "templates");
        Collections.addAll(REQUIRED_FILES,
                "licenses/COMPONENTS.txt",
                "share/mariadb/bootstrap.sql",
                "share/mariadb/english/errmsg.sys",
                "share/mariadb/mariadb_upgrade_info",
                "sql/base/auth.sql",
                "sql/base/characters.sql",
                "templates/authserver.conf.in",
                "templates/mariadb.cnf.in",
                "templates/playerbots.conf.in",
                "templates/post-init.sql.in",
                "templates/worldserver.conf.in");
        Collections.addAll(REQUIRED_PREFIXES,
                "modules/mod_playerbots/data/sql/playerbots/",
                "sql/updates/");
        Collections.addAll(REQUIRED_ARTIFACTS,
                "authserver", "companion_backend", "companion_backup",
                "companion_control", "companion_data", "companion_db",
                "companion_runtime", "mapextractor", "mariadb",
                "mariadb-admin", "mariadbd", "mmaps_generator",
                "my_print_defaults", "vmap4assembler", "vmap4extractor",
                "worldserver");
    }

    public static final class Limits {
        public static final Limits DEFAULT = new Limits(20000,
                2L * 1024L * 1024L * 1024L, 4L * 1024L * 1024L);
        public final int maxFiles;
        public final long maxBytes;
        public final long maxManifestBytes;

        public Limits(int maxFiles, long maxBytes, long maxManifestBytes) {
            if (maxFiles < 1 || maxBytes < 0 || maxManifestBytes < 1) {
                throw new IllegalArgumentException("INVALID_LIMITS");
            }
            this.maxFiles = maxFiles;
            this.maxBytes = maxBytes;
            this.maxManifestBytes = maxManifestBytes;
        }
    }

    public interface Source {
        List<String> listFiles() throws IOException;
        InputStream open(String path) throws IOException;
    }

    public static final class Progress {
        public long completed;
        public long written;
        public long skipped;
        public long copiedBytes;
        public long totalFiles;
        public long totalBytes;
    }

    public interface Listener {
        boolean isCancelled();
        void heartbeat() throws IOException;
        void progress(Progress progress);
    }

    public static final class Result {
        public final long totalFiles;
        public final long totalBytes;
        public final long completed;
        public final long written;
        public final long skipped;
        public final long copiedBytes;
        public final boolean cancelled;
        public final boolean reset;
        public final String manifestSha256;

        Result(Progress progress, boolean cancelled, boolean reset,
               String manifestSha256) {
            this.totalFiles = progress.totalFiles;
            this.totalBytes = progress.totalBytes;
            this.completed = progress.completed;
            this.written = progress.written;
            this.skipped = progress.skipped;
            this.copiedBytes = progress.copiedBytes;
            this.cancelled = cancelled;
            this.reset = reset;
            this.manifestSha256 = manifestSha256;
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

    private RuntimeAssets() {
    }

    public static Result extract(Source source, Path runtimeDir)
            throws IOException {
        return extract(source, runtimeDir, Limits.DEFAULT, null);
    }

    public static Result extract(Source source, Path runtimeDir, Limits limits,
                                 Listener listener) throws IOException {
        synchronized (EXTRACT_LOCK) {
            return extractLocked(source, runtimeDir, limits, listener);
        }
    }

    private static Result extractLocked(Source source, Path runtimeDir,
                                        Limits limits, Listener listener)
            throws IOException {
        if (source == null || runtimeDir == null || limits == null) {
            throw new IOException("RUNTIME_ARGUMENT_NULL");
        }
        Path root = runtimeDir.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(root)) {
            throw new IOException("RUNTIME_ROOT_SYMLINK");
        }
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("RUNTIME_ROOT_NOT_DIRECTORY");
        }

        byte[] manifestBytes = readBounded(source, MANIFEST_NAME,
                limits.maxManifestBytes);
        String manifestText;
        try {
            manifestText = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(manifestBytes)).toString();
        } catch (CharacterCodingException exc) {
            throw new IOException("MANIFEST_UTF8_INVALID", exc);
        }
        Object parsed;
        try {
            parsed = new JsonParser(manifestText).parse();
        } catch (IOException exc) {
            throw new IOException("MANIFEST_JSON_INVALID " + exc.getMessage(),
                    exc);
        }
        ParsedManifest manifest = validateManifest(parsed, limits);
        String manifestSha = sha256Hex(manifestBytes);

        List<String> listed = source.listFiles();
        if (listed == null) {
            throw new IOException("SOURCE_LIST_NULL");
        }
        Set<String> listedSet = new TreeSet<>();
        Set<String> listedFolded = new TreeSet<>();
        for (String path : listed) {
            if (path == null) {
                throw new IOException("SOURCE_PATH_NULL");
            }
            validateAssetPath(path);
            String folded = fold(path);
            if (!listedSet.add(path)) {
                throw new IOException("SOURCE_DUPLICATE " + path);
            }
            if (!listedFolded.add(folded)) {
                throw new IOException("SOURCE_CASE_COLLISION " + path);
            }
        }
        Set<String> expected = new TreeSet<>(manifest.runtimePaths);
        expected.add(MANIFEST_NAME);
        for (String path : expected) {
            if (!listedSet.contains(path)) {
                throw new IOException("SOURCE_MISSING " + path);
            }
        }
        for (String path : listedSet) {
            if (!expected.contains(path)) {
                throw new IOException("SOURCE_UNEXPECTED " + path);
            }
        }

        FileModes.ensurePrivateDir(root);
        String expectedState = STATE_SCHEMA + "\n" + manifestSha + "\n" +
                ABI + "\n";
        Path statePath = root.resolve(STATE_NAME);
        Path manifestPath = root.resolve(MANIFEST_NAME);
        boolean resume = expectedState.equals(readState(statePath));
        boolean reset = false;
        if (resume) {
            verifyExistingTree(root, manifest.runtimePaths, statePath,
                    manifestPath);
        } else {
            wipeSafeTree(root);
            reset = true;
            FileModes.ensurePrivateDir(root);
            FileModes.writeAtomic(statePath, expectedState);
        }

        Progress progress = new Progress();
        progress.totalFiles = manifest.entries.size();
        progress.totalBytes = manifest.runtimeBytes;
        long lastHeartbeat = System.currentTimeMillis();
        for (Entry entry : manifest.entries) {
            if (isCancelled(listener)) {
                return new Result(progress, true, reset, manifestSha);
            }
            Path target = resolveSafe(root, entry.path);
            Path parent = target.getParent();
            if (parent == null) {
                throw new IOException("RUNTIME_TARGET_INVALID " + entry.path);
            }
            ensureSafeDirChain(root, parent);
            boolean alreadyPresent = false;
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(target) ||
                        !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("RUNTIME_TARGET_UNSAFE " + entry.path);
                }
                alreadyPresent = Files.size(target) == entry.size &&
                        entry.sha256.equals(sha256File(target));
            }
            if (alreadyPresent) {
                rejectElfHeader(target, entry.path);
                progress.skipped++;
            } else {
                if (!copyEntry(source, entry, target, listener)) {
                    return new Result(progress, true, reset, manifestSha);
                }
                progress.written++;
                progress.copiedBytes += entry.size;
            }
            progress.completed++;
            long now = System.currentTimeMillis();
            if (listener != null) {
                listener.progress(progress);
                if (now - lastHeartbeat >= HEARTBEAT_MS) {
                    listener.heartbeat();
                    lastHeartbeat = now;
                }
            }
        }
        if (isCancelled(listener)) {
            return new Result(progress, true, reset, manifestSha);
        }
        FileModes.writeAtomic(manifestPath, manifestBytes);
        FileModes.fsyncDir(root);
        return new Result(progress, false, reset, manifestSha);
    }

    private static ParsedManifest validateManifest(Object parsed, Limits limits)
            throws IOException {
        Map<String, Object> root = asObject(parsed, "ROOT");
        requireString(root, "schema", SCHEMA, "MANIFEST_SCHEMA_INVALID");
        requireString(root, "abi", ABI, "MANIFEST_ABI_INVALID");
        Object cross = root.get("cross_build_only");
        if (!(cross instanceof Boolean) || !((Boolean) cross).booleanValue()) {
            throw new IOException("MANIFEST_CROSS_BUILD_LABEL_REQUIRED");
        }
        Map<String, Object> packaging = asObject(root.get("apk_packaging"),
                "APK_PACKAGING");
        String nativeDir = asString(packaging.get("native_libs_dir"),
                "NATIVE_LIBS_DIR");
        if (!("lib/" + ABI).equals(nativeDir)) {
            throw new IOException("MANIFEST_NATIVE_LIBS_DIR_INVALID");
        }
        Object extract = packaging.get("extract_native_libs");
        if (!(extract instanceof Boolean) || !((Boolean) extract).booleanValue()) {
            throw new IOException("MANIFEST_EXTRACT_NATIVE_LIBS_REQUIRED");
        }
        Map<String, Object> executables = asObject(
                packaging.get("executables"), "EXECUTABLES");

        List<Object> rawFiles = asList(root.get("files"), "FILES");
        if (rawFiles.isEmpty()) {
            throw new IOException("MANIFEST_NO_FILES");
        }
        if (rawFiles.size() > limits.maxFiles) {
            throw new IOException("MANIFEST_TOO_MANY_FILES");
        }
        Map<String, Entry> allEntries = new LinkedHashMap<>();
        Set<String> foldedPaths = new TreeSet<>();
        long declaredTotal = 0;
        for (Object item : rawFiles) {
            Map<String, Object> map = asObject(item, "FILE_ENTRY");
            if (map.size() != 3 || !map.containsKey("path") ||
                    !map.containsKey("size") || !map.containsKey("sha256")) {
                throw new IOException("MANIFEST_ENTRY_FIELDS_INVALID");
            }
            String path = asString(map.get("path"), "PATH");
            validateManifestPath(path, nativeDir);
            long size = asLong(map.get("size"), "SIZE");
            if (size < 0) {
                throw new IOException("MANIFEST_SIZE_NEGATIVE " + path);
            }
            String sha = asString(map.get("sha256"), "SHA256");
            if (!sha.matches("[0-9a-f]{64}")) {
                throw new IOException("MANIFEST_SHA256_INVALID " + path);
            }
            String folded = fold(path);
            if (allEntries.containsKey(path)) {
                throw new IOException("MANIFEST_DUPLICATE_PATH " + path);
            }
            if (!foldedPaths.add(folded)) {
                throw new IOException("MANIFEST_CASE_COLLISION " + path);
            }
            if (declaredTotal > Long.MAX_VALUE - size) {
                throw new IOException("MANIFEST_TOTAL_OVERFLOW");
            }
            declaredTotal += size;
            allEntries.put(path, new Entry(path, size, sha));
        }
        long fileCount = asLong(root.get("file_count"), "FILE_COUNT");
        if (fileCount != rawFiles.size()) {
            throw new IOException("MANIFEST_FILE_COUNT_MISMATCH");
        }
        long totalBytes = asLong(root.get("total_bytes"), "TOTAL_BYTES");
        if (totalBytes != declaredTotal) {
            throw new IOException("MANIFEST_TOTAL_BYTES_MISMATCH");
        }

        Map<String, Object> artifacts = asObject(root.get("artifacts"),
                "ARTIFACTS");
        if (!artifacts.keySet().equals(REQUIRED_ARTIFACTS)) {
            throw new IOException("MANIFEST_ARTIFACTS_INVALID");
        }
        Set<String> artifactPaths = new TreeSet<>();
        for (Map.Entry<String, Object> item : artifacts.entrySet()) {
            String name = item.getKey();
            Map<String, Object> info = asObject(item.getValue(), "ARTIFACT");
            String path = asString(info.get("path"), "ARTIFACT_PATH");
            Entry entry = allEntries.get(path);
            if (entry == null) {
                throw new IOException("MANIFEST_ARTIFACT_FILE_MISSING " + name);
            }
            String sha = asString(info.get("sha256"), "ARTIFACT_SHA256");
            if (!sha.matches("[0-9a-f]{64}")) {
                throw new IOException("MANIFEST_ARTIFACT_SHA256_INVALID " +
                        name);
            }
            long size = asLong(info.get("size"), "ARTIFACT_SIZE");
            if (!entry.sha256.equals(sha) || entry.size != size) {
                throw new IOException("MANIFEST_ARTIFACT_MISMATCH " + name);
            }
            if (!path.startsWith(nativeDir + "/") || !artifactPaths.add(path)) {
                throw new IOException("MANIFEST_ARTIFACT_PATH_INVALID " + name);
            }
            Map<String, Object> exe = asObject(executables.get(name),
                    "EXECUTABLE");
            if (!path.equals(asString(exe.get("apk_entry"),
                    "EXECUTABLE_ENTRY"))) {
                throw new IOException("MANIFEST_EXECUTABLE_ENTRY_INVALID " +
                        name);
            }
        }
        if (!executables.keySet().equals(REQUIRED_ARTIFACTS)) {
            throw new IOException("MANIFEST_EXECUTABLES_INVALID");
        }
        for (String path : allEntries.keySet()) {
            if (path.startsWith("lib/") && !artifactPaths.contains(path)) {
                throw new IOException("MANIFEST_UNREFERENCED_LIB " + path);
            }
        }

        List<Entry> runtimeEntries = new ArrayList<>();
        Set<String> runtimePaths = new TreeSet<>();
        long runtimeBytes = 0;
        for (Entry entry : allEntries.values()) {
            if (entry.path.startsWith("lib/")) {
                continue;
            }
            if (runtimeBytes > limits.maxBytes - entry.size) {
                throw new IOException("MANIFEST_RUNTIME_BYTES_LIMIT");
            }
            runtimeBytes += entry.size;
            runtimeEntries.add(entry);
            runtimePaths.add(entry.path);
        }
        Collections.sort(runtimeEntries, (a, b) ->
                a.path.compareTo(b.path));
        for (String required : REQUIRED_FILES) {
            if (!runtimePaths.contains(required)) {
                throw new IOException("MANIFEST_REQUIRED_FILE_MISSING " +
                        required);
            }
        }
        for (String prefix : REQUIRED_PREFIXES) {
            boolean found = false;
            for (String path : runtimePaths) {
                if (path.startsWith(prefix)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                throw new IOException("MANIFEST_REQUIRED_GROUP_MISSING " +
                        prefix);
            }
        }
        for (String rootName : RUNTIME_ROOTS) {
            boolean found = false;
            String prefix = rootName + "/";
            for (String path : runtimePaths) {
                if (path.startsWith(prefix)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                throw new IOException("MANIFEST_REQUIRED_ROOT_MISSING " +
                        rootName);
            }
        }
        return new ParsedManifest(runtimeEntries, runtimePaths, runtimeBytes);
    }

    private static final class ParsedManifest {
        final List<Entry> entries;
        final Set<String> runtimePaths;
        final long runtimeBytes;

        ParsedManifest(List<Entry> entries, Set<String> runtimePaths,
                       long runtimeBytes) {
            this.entries = entries;
            this.runtimePaths = runtimePaths;
            this.runtimeBytes = runtimeBytes;
        }
    }

    private static void requireString(Map<String, Object> map, String key,
                                      String expected, String error)
            throws IOException {
        String actual = asString(map.get(key), key);
        if (!expected.equals(actual)) {
            throw new IOException(error);
        }
    }

    private static Map<String, Object> asObject(Object value, String label)
            throws IOException {
        if (!(value instanceof Map)) {
            throw new IOException("MANIFEST_" + label + "_NOT_OBJECT");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) value;
        return map;
    }

    private static List<Object> asList(Object value, String label)
            throws IOException {
        if (!(value instanceof List)) {
            throw new IOException("MANIFEST_" + label + "_NOT_ARRAY");
        }
        @SuppressWarnings("unchecked")
        List<Object> list = (List<Object>) value;
        return list;
    }

    private static String asString(Object value, String label)
            throws IOException {
        if (!(value instanceof String)) {
            throw new IOException("MANIFEST_" + label + "_NOT_STRING");
        }
        return (String) value;
    }

    private static long asLong(Object value, String label) throws IOException {
        if (!(value instanceof Long)) {
            throw new IOException("MANIFEST_" + label + "_NOT_INTEGER");
        }
        return ((Long) value).longValue();
    }

    private static void validateManifestPath(String rel, String nativeDir)
            throws IOException {
        validatePath(rel);
        int slash = rel.indexOf('/');
        String first = slash < 0 ? rel : rel.substring(0, slash);
        if ("lib".equals(first)) {
            if (!rel.startsWith(nativeDir + "/")) {
                throw new IOException("MANIFEST_LIB_OUTSIDE_ABI " + rel);
            }
            String rest = rel.substring(nativeDir.length() + 1);
            if (rest.indexOf('/') >= 0 || rest.isEmpty()) {
                throw new IOException("MANIFEST_LIB_PATH_INVALID " + rel);
            }
            return;
        }
        if (!RUNTIME_ROOTS.contains(first)) {
            throw new IOException("MANIFEST_INVALID_ROOT " + rel);
        }
    }

    private static void validateAssetPath(String rel) throws IOException {
        validatePath(rel);
        if (MANIFEST_NAME.equals(rel)) {
            return;
        }
        int slash = rel.indexOf('/');
        String first = slash < 0 ? rel : rel.substring(0, slash);
        if (!RUNTIME_ROOTS.contains(first)) {
            throw new IOException("SOURCE_INVALID_ROOT " + rel);
        }
    }

    private static void validatePath(String rel) throws IOException {
        if (rel == null || rel.isEmpty()) {
            throw new IOException("INVALID_PATH empty");
        }
        for (int i = 0; i < rel.length(); i++) {
            char ch = rel.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                throw new IOException("INVALID_PATH control-character");
            }
        }
        if (rel.indexOf('\\') >= 0 || rel.startsWith("/") ||
                rel.endsWith("/")) {
            throw new IOException("INVALID_PATH " + rel);
        }
        if (rel.getBytes(StandardCharsets.UTF_8).length > MAX_PATH_BYTES) {
            throw new IOException("INVALID_PATH too-long");
        }
        String[] parts = rel.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new IOException("INVALID_PATH " + rel);
            }
            if (part.getBytes(StandardCharsets.UTF_8).length >
                    MAX_COMPONENT_BYTES) {
                throw new IOException("INVALID_PATH component-too-long");
            }
        }
    }

    private static String fold(String path) {
        String normalized = Normalizer.normalize(path, Normalizer.Form.NFC);
        return normalized.replace("\u00df", "ss").toLowerCase(Locale.ROOT);
    }

    private static byte[] readBounded(Source source, String path, long limit)
            throws IOException {
        InputStream in = source.open(path);
        if (in == null) {
            throw new IOException("SOURCE_OPEN_NULL " + path);
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            long total = 0;
            while (true) {
                int read = in.read(buffer);
                if (read < 0) {
                    break;
                }
                total += read;
                if (total > limit) {
                    throw new IOException("SOURCE_TOO_LARGE " + path);
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    private static String readState(Path statePath) throws IOException {
        if (Files.isSymbolicLink(statePath)) {
            throw new IOException("RUNTIME_STATE_SYMLINK");
        }
        if (!Files.exists(statePath, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (!Files.isRegularFile(statePath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("RUNTIME_STATE_UNSAFE");
        }
        if (Files.size(statePath) > 4096) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = Files.newInputStream(statePath,
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[512];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                out.write(buffer, 0, read);
                if (out.size() > 4096) {
                    return null;
                }
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void verifyExistingTree(Path root, Set<String> runtimePaths,
                                           Path statePath, Path manifestPath)
            throws IOException {
        final Set<String> expectedFiles = new TreeSet<>(runtimePaths);
        expectedFiles.add(MANIFEST_NAME);
        expectedFiles.add(STATE_NAME);
        final Set<String> expectedDirs = new TreeSet<>();
        for (String rel : expectedFiles) {
            int slash = rel.lastIndexOf('/');
            while (slash > 0) {
                String dir = rel.substring(0, slash);
                expectedDirs.add(dir);
                slash = dir.lastIndexOf('/');
            }
        }
        final List<Path> staleTemp = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir,
                    BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                    throw new IOException("RUNTIME_SYMLINK");
                }
                if (!dir.equals(root)) {
                    String rel = relative(root, dir);
                    if (!expectedDirs.contains(rel)) {
                        throw new IOException("RUNTIME_UNEXPECTED_DIR " + rel);
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file,
                    BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) {
                    throw new IOException("RUNTIME_SYMLINK");
                }
                if (!attrs.isRegularFile()) {
                    throw new IOException("RUNTIME_UNSAFE_FILE");
                }
                String rel = relative(root, file);
                if (!expectedFiles.contains(rel)) {
                    if (file.getFileName().toString().startsWith(TEMP_PREFIX)) {
                        staleTemp.add(file);
                    } else {
                        throw new IOException("RUNTIME_UNEXPECTED_FILE " + rel);
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
        for (Path stale : staleTemp) {
            Files.deleteIfExists(stale);
        }
        if (Files.isSymbolicLink(statePath) ||
                !Files.isRegularFile(statePath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("RUNTIME_STATE_UNSAFE");
        }
        if (Files.exists(manifestPath, LinkOption.NOFOLLOW_LINKS) &&
                (Files.isSymbolicLink(manifestPath) ||
                 !Files.isRegularFile(manifestPath,
                         LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("RUNTIME_MANIFEST_UNSAFE");
        }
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

    private static void wipeSafeTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(root) ||
                !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("RUNTIME_ROOT_UNSAFE");
        }
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir,
                    BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                    throw new IOException("RUNTIME_SYMLINK");
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file,
                    BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(file)) {
                    throw new IOException("RUNTIME_SYMLINK");
                }
                if (!attrs.isRegularFile()) {
                    throw new IOException("RUNTIME_UNSAFE_FILE");
                }
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir,
                    IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                if (!dir.equals(root)) {
                    Files.delete(dir);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static Path resolveSafe(Path root, String rel) throws IOException {
        validatePath(rel);
        Path current = root;
        for (String part : rel.split("/")) {
            current = current.resolve(part);
        }
        Path normalized = current.normalize();
        if (!normalized.startsWith(root) || normalized.equals(root)) {
            throw new IOException("RUNTIME_TARGET_ESCAPE " + rel);
        }
        return normalized;
    }

    private static void ensureSafeDirChain(Path root, Path dir)
            throws IOException {
        Path normalized = dir.toAbsolutePath().normalize();
        if (!normalized.startsWith(root)) {
            throw new IOException("RUNTIME_DIR_ESCAPE");
        }
        Path rel = root.relativize(normalized);
        Path current = root;
        for (Path part : rel) {
            current = current.resolve(part.toString());
            if (Files.isSymbolicLink(current)) {
                throw new IOException("RUNTIME_SYMLINK");
            }
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(current);
                FileModes.setMode(current, FileModes.MODE_0700);
            } else if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("RUNTIME_PARENT_UNSAFE");
            }
        }
    }

    private static boolean copyEntry(Source source, Entry entry, Path target,
                                     Listener listener) throws IOException {
        InputStream in = source.open(entry.path);
        if (in == null) {
            throw new IOException("SOURCE_OPEN_NULL " + entry.path);
        }
        Path parent = target.getParent();
        if (parent == null) {
            throw new IOException("RUNTIME_TARGET_INVALID " + entry.path);
        }
        Files.createDirectories(parent);
        if (Files.isSymbolicLink(parent)) {
            throw new IOException("RUNTIME_SYMLINK");
        }
        FileModes.requireNotSymlink(target);
        Path tmp = Files.createTempFile(parent, TEMP_PREFIX, ".tmp",
                PosixFilePermissions.asFileAttribute(FileModes.MODE_0600));
        boolean published = false;
        boolean cancelled = false;
        try {
            FileModes.setMode(tmp, FileModes.MODE_0600);
            MessageDigest digest = sha256Digest();
            long total = 0;
            long lastCheck = System.currentTimeMillis();
            byte[] head = new byte[4];
            int headLength = 0;
            byte[] buffer = new byte[1024 * 1024];
            try (InputStream stream = in;
                 FileChannel channel = FileChannel.open(tmp,
                         StandardOpenOption.WRITE,
                         StandardOpenOption.TRUNCATE_EXISTING)) {
                while (true) {
                    if (listener != null && listener.isCancelled()) {
                        cancelled = true;
                        break;
                    }
                    int read = stream.read(buffer);
                    if (read < 0) {
                        break;
                    }
                    total += read;
                    if (total > entry.size) {
                        throw new IOException("SOURCE_SIZE_MISMATCH " +
                                entry.path);
                    }
                    if (headLength < head.length) {
                        int copy = Math.min(head.length - headLength, read);
                        System.arraycopy(buffer, 0, head, headLength, copy);
                        headLength += copy;
                    }
                    digest.update(buffer, 0, read);
                    ByteBuffer out = ByteBuffer.wrap(buffer, 0, read);
                    while (out.hasRemaining()) {
                        channel.write(out);
                    }
                    long now = System.currentTimeMillis();
                    if (listener != null && now - lastCheck >= HEARTBEAT_MS) {
                        listener.heartbeat();
                        lastCheck = now;
                    }
                }
                if (!cancelled) {
                    channel.force(true);
                }
            }
            if (cancelled) {
                return false;
            }
            if (total != entry.size) {
                throw new IOException("SOURCE_SIZE_MISMATCH " + entry.path);
            }
            if (headLength == 4 && head[0] == 0x7f && head[1] == 'E' &&
                    head[2] == 'L' && head[3] == 'F') {
                throw new IOException("RUNTIME_ELF_REJECTED " + entry.path);
            }
            if (!entry.sha256.equals(toHex(digest.digest()))) {
                throw new IOException("SOURCE_HASH_MISMATCH " + entry.path);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exc) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            published = true;
            FileModes.setMode(target, FileModes.MODE_0600);
            FileModes.fsyncDir(parent);
            return true;
        } finally {
            if (!published) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // Best-effort temp cleanup; the original failure is more useful.
                }
            }
        }
    }

    private static boolean isCancelled(Listener listener) {
        return listener != null && listener.isCancelled();
    }

    private static void rejectElfHeader(Path path, String rel)
            throws IOException {
        byte[] head = new byte[4];
        int have = 0;
        try (InputStream in = Files.newInputStream(path,
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            while (have < head.length) {
                int read = in.read(head, have, head.length - have);
                if (read < 0) {
                    break;
                }
                have += read;
            }
        }
        if (have == 4 && head[0] == 0x7f && head[1] == 'E' &&
                head[2] == 'L' && head[3] == 'F') {
            throw new IOException("RUNTIME_ELF_REJECTED " + rel);
        }
    }

    private static String sha256File(Path path) throws IOException {
        MessageDigest digest = sha256Digest();
        ByteBuffer buffer = ByteBuffer.allocate(1024 * 1024);
        try (FileChannel channel = FileChannel.open(path,
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            while (true) {
                buffer.clear();
                int read = channel.read(buffer);
                if (read < 0) {
                    break;
                }
                digest.update(buffer.array(), 0, read);
            }
        }
        return toHex(digest.digest());
    }

    private static MessageDigest sha256Digest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exc) {
            throw new IOException("SHA256_UNAVAILABLE", exc);
        }
    }

    private static String sha256Hex(byte[] data) throws IOException {
        return toHex(sha256Digest().digest(data));
    }

    private static String toHex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >> 4) & 0xf, 16));
            out.append(Character.forDigit(b & 0xf, 16));
        }
        return out.toString();
    }

    private static final class JsonParser {
        private static final int MAX_DEPTH = 32;
        private static final int MAX_NODES = 100000;
        private static final int MAX_STRING = 8192;
        private final String text;
        private int pos;
        private int nodes;

        JsonParser(String text) {
            this.text = text;
        }

        Object parse() throws IOException {
            skipWhitespace();
            Object value = parseValue(0);
            skipWhitespace();
            if (pos != text.length()) {
                throw new IOException("TRAILING_DATA");
            }
            return value;
        }

        private Object parseValue(int depth) throws IOException {
            if (depth > MAX_DEPTH) {
                throw new IOException("TOO_DEEP");
            }
            if (++nodes > MAX_NODES) {
                throw new IOException("TOO_MANY_NODES");
            }
            skipWhitespace();
            if (pos >= text.length()) {
                throw new IOException("UNEXPECTED_EOF");
            }
            char ch = text.charAt(pos);
            if (ch == '{') {
                return parseObject(depth);
            }
            if (ch == '[') {
                return parseArray(depth);
            }
            if (ch == '"') {
                return parseString();
            }
            if (ch == '-' || (ch >= '0' && ch <= '9')) {
                return parseInteger();
            }
            if (text.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (text.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            if (text.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            throw new IOException("UNEXPECTED_TOKEN");
        }

        private Map<String, Object> parseObject(int depth) throws IOException {
            pos++;
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (pos < text.length() && text.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (pos >= text.length() || text.charAt(pos) != '"') {
                    throw new IOException("OBJECT_KEY_EXPECTED");
                }
                String key = parseString();
                skipWhitespace();
                if (pos >= text.length() || text.charAt(pos) != ':') {
                    throw new IOException("OBJECT_COLON_EXPECTED");
                }
                pos++;
                Object value = parseValue(depth + 1);
                if (map.containsKey(key)) {
                    throw new IOException("DUPLICATE_KEY");
                }
                map.put(key, value);
                skipWhitespace();
                if (pos >= text.length()) {
                    throw new IOException("UNEXPECTED_EOF");
                }
                char ch = text.charAt(pos++);
                if (ch == '}') {
                    return map;
                }
                if (ch != ',') {
                    throw new IOException("OBJECT_COMMA_EXPECTED");
                }
            }
        }

        private List<Object> parseArray(int depth) throws IOException {
            pos++;
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (pos < text.length() && text.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue(depth + 1));
                skipWhitespace();
                if (pos >= text.length()) {
                    throw new IOException("UNEXPECTED_EOF");
                }
                char ch = text.charAt(pos++);
                if (ch == ']') {
                    return list;
                }
                if (ch != ',') {
                    throw new IOException("ARRAY_COMMA_EXPECTED");
                }
            }
        }

        private String parseString() throws IOException {
            pos++;
            StringBuilder out = new StringBuilder();
            while (true) {
                if (pos >= text.length()) {
                    throw new IOException("STRING_UNTERMINATED");
                }
                char ch = text.charAt(pos++);
                if (ch == '"') {
                    return out.toString();
                }
                if (ch < 0x20) {
                    throw new IOException("STRING_CONTROL_CHARACTER");
                }
                if (ch != '\\') {
                    out.append(ch);
                    if (out.length() > MAX_STRING) {
                        throw new IOException("STRING_TOO_LONG");
                    }
                    continue;
                }
                if (pos >= text.length()) {
                    throw new IOException("STRING_ESCAPE_EOF");
                }
                char esc = text.charAt(pos++);
                switch (esc) {
                    case '"': out.append('"'); break;
                    case '\\': out.append('\\'); break;
                    case '/': out.append('/'); break;
                    case 'b': out.append('\b'); break;
                    case 'f': out.append('\f'); break;
                    case 'n': out.append('\n'); break;
                    case 'r': out.append('\r'); break;
                    case 't': out.append('\t'); break;
                    case 'u':
                        if (pos + 4 > text.length()) {
                            throw new IOException("STRING_UNICODE_EOF");
                        }
                        int value = 0;
                        for (int i = 0; i < 4; i++) {
                            int digit = Character.digit(
                                    text.charAt(pos++), 16);
                            if (digit < 0) {
                                throw new IOException(
                                        "STRING_UNICODE_INVALID");
                            }
                            value = (value << 4) | digit;
                        }
                        out.append((char) value);
                        break;
                    default:
                        throw new IOException("STRING_ESCAPE_INVALID");
                }
                if (out.length() > MAX_STRING) {
                    throw new IOException("STRING_TOO_LONG");
                }
            }
        }

        private Long parseInteger() throws IOException {
            int start = pos;
            if (text.charAt(pos) == '-') {
                pos++;
            }
            int digits = 0;
            while (pos < text.length()) {
                char ch = text.charAt(pos);
                if (ch < '0' || ch > '9') {
                    break;
                }
                pos++;
                digits++;
            }
            if (digits == 0) {
                throw new IOException("NUMBER_INVALID");
            }
            if (pos < text.length()) {
                char next = text.charAt(pos);
                if (next == '.' || next == 'e' || next == 'E') {
                    throw new IOException("NUMBER_NOT_INTEGER");
                }
            }
            String raw = text.substring(start, pos);
            if (raw.length() > 1 &&
                    (raw.equals("-0") || raw.startsWith("0") ||
                     raw.startsWith("-0"))) {
                throw new IOException("NUMBER_LEADING_ZERO");
            }
            try {
                return Long.valueOf(Long.parseLong(raw));
            } catch (NumberFormatException exc) {
                throw new IOException("NUMBER_OVERFLOW");
            }
        }

        private void skipWhitespace() {
            while (pos < text.length()) {
                char ch = text.charAt(pos);
                if (ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t') {
                    pos++;
                } else {
                    break;
                }
            }
        }
    }
}
