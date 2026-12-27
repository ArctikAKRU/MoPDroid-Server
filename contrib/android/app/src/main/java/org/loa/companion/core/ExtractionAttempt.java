package org.loa.companion.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

final class ExtractionAttempt {
    static final String READY_SCHEMA = "loa-extraction-attempt-ready/v1";
    private static final String PARTIAL_SCHEMA =
            "loa-extraction-partial/v1";
    private static final long MAX_READY_BYTES = 64L * 1024L * 1024L;
    private static final long MAX_PARTIAL_BYTES = 4096L;

    interface FaultHook {
        void at(String point) throws IOException;
    }

    interface ReadyValidator {
        void validate(Ready ready) throws IOException;
    }

    static final class Unpromotable extends IOException {
        Unpromotable(String message) {
            super(message);
        }
    }

    static volatile FaultHook testFault;

    private final Path root;
    private final Path raw;
    private final Path out;
    private final Path old;

    private ExtractionAttempt(Path root) {
        this.root = root;
        this.raw = root.resolve("raw");
        this.out = root.resolve("out");
        this.old = root.resolve("old");
    }

    static final class Ready {
        final ExtractionAttempt attempt;
        final String key;
        final String signature;
        final int mapId;
        final Map<String, ExtractionState.FileRecord> files;

        Ready(ExtractionAttempt attempt, String key, String signature,
              int mapId, Map<String, ExtractionState.FileRecord> files) {
            this.attempt = attempt;
            this.key = key;
            this.signature = signature;
            this.mapId = mapId;
            this.files = Collections.unmodifiableMap(new TreeMap<>(files));
        }
    }

    static void fault(String point) throws IOException {
        FaultHook hook = testFault;
        if (hook != null) {
            hook.at(point);
        }
    }

    static ExtractionAttempt create(Path attemptsRoot, String label)
            throws IOException {
        if (label == null || !label.matches("[a-z0-9_]{1,32}")) {
            throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
        }
        ensurePrivateDir(attemptsRoot);
        SecureRandom random = new SecureRandom();
        for (int i = 0; i < 16; i++) {
            byte[] bytes = new byte[8];
            random.nextBytes(bytes);
            Path root = attemptsRoot.resolve(label + "-" + hex(bytes));
            try {
                Files.createDirectory(root);
            } catch (FileAlreadyExistsException exc) {
                continue;
            }
            try {
                FileModes.setMode(root, FileModes.MODE_0700);
                Path raw = root.resolve("raw");
                Path out = root.resolve("out");
                Files.createDirectory(raw);
                FileModes.setMode(raw, FileModes.MODE_0700);
                Files.createDirectory(out);
                FileModes.setMode(out, FileModes.MODE_0700);
                FileModes.fsyncDir(root);
                FileModes.fsyncDir(attemptsRoot);
                return new ExtractionAttempt(root);
            } catch (IOException exc) {
                deleteTreeQuietly(root);
                throw exc;
            }
        }
        throw new IOException("EXTRACTION_ATTEMPT_CREATE_FAILED");
    }

    Path root() {
        return root;
    }

    Path raw() throws IOException {
        ensurePrivateDir(raw);
        return raw;
    }

    Path out() throws IOException {
        ensurePrivateDir(out);
        return out;
    }

    Path old() {
        return old;
    }

    Path readyPath() {
        return root.resolve("ready");
    }

    Map<String, ExtractionState.FileRecord> collectOutputRecords()
            throws IOException {
        return collectTreeRecords(out, "");
    }

    void writeReady(String key, String signature, int mapId,
                    Map<String, ExtractionState.FileRecord> records)
            throws IOException {
        validateToken(key);
        validateToken(signature);
        if (mapId < -1 || records == null) {
            throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
        }
        Map<String, ExtractionState.FileRecord> actual =
                collectOutputRecords();
        if (!sameRecords(records, actual)) {
            throw new IOException("EXTRACTION_ATTEMPT_OUTPUT_MISMATCH");
        }
        syncTree(out);
        fault("before_ready:" + key);
        StringBuilder text = new StringBuilder();
        text.append(READY_SCHEMA).append('\n');
        text.append("key ").append(key).append('\n');
        text.append("signature ").append(signature).append('\n');
        text.append("map ").append(mapId).append('\n');
        text.append("count ").append(actual.size()).append('\n');
        for (ExtractionState.FileRecord record : actual.values()) {
            text.append("file ").append(encodeHex(record.path))
                    .append(' ').append(record.sha256)
                    .append(' ').append(record.size).append('\n');
        }
        Path ready = readyPath();
        FileModes.requireNotSymlink(ready);
        FileModes.writeAtomic(ready, text.toString()
                .getBytes(StandardCharsets.UTF_8));
        fault("after_ready:" + key);
    }

    void writePartial(String key, String signature, int mapId)
            throws IOException {
        validateToken(key);
        validateToken(signature);
        if (mapId < -1) {
            throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
        }
        String text = PARTIAL_SCHEMA + "\n" +
                "key " + key + "\n" +
                "signature " + signature + "\n" +
                "map " + mapId + "\n";
        Path partial = root.resolve("partial");
        FileModes.requireNotSymlink(partial);
        FileModes.writeAtomic(partial, text.getBytes(
                StandardCharsets.UTF_8));
    }

    private static boolean hasPartialMarker(Path root) {
        try {
            Path partial = root.resolve("partial");
            if (Files.isSymbolicLink(partial) ||
                    !Files.isRegularFile(partial,
                            LinkOption.NOFOLLOW_LINKS) ||
                    Files.size(partial) > MAX_PARTIAL_BYTES) {
                return false;
            }
            String text = new String(Files.readAllBytes(partial),
                    StandardCharsets.UTF_8);
            return text.startsWith(PARTIAL_SCHEMA + "\n");
        } catch (IOException | SecurityException exc) {
            return false;
        }
    }

    private static void validatePartial(Path root, String key,
                                        String signature, int mapId)
            throws IOException {
        ensurePrivateDir(root);
        Path partial = root.resolve("partial");
        if (Files.isSymbolicLink(partial) ||
                !Files.isRegularFile(partial,
                        LinkOption.NOFOLLOW_LINKS) ||
                Files.size(partial) > MAX_PARTIAL_BYTES) {
            throw new IOException("EXTRACTION_ATTEMPT_PARTIAL_INVALID");
        }
        if (Files.exists(root.resolve("ready"),
                LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_ATTEMPT_PARTIAL_INVALID");
        }
        List<String> lines = Files.readAllLines(partial,
                StandardCharsets.UTF_8);
        if (lines.size() != 4 || !PARTIAL_SCHEMA.equals(lines.get(0)) ||
                !lines.get(1).startsWith("key ") ||
                !lines.get(2).startsWith("signature ") ||
                !lines.get(3).startsWith("map ")) {
            throw new IOException("EXTRACTION_ATTEMPT_PARTIAL_INVALID");
        }
        String parsedKey = lines.get(1).substring(4);
        String parsedSignature = lines.get(2).substring(10);
        int parsedMap;
        try {
            parsedMap = Integer.parseInt(lines.get(3).substring(4));
        } catch (NumberFormatException exc) {
            throw new IOException("EXTRACTION_ATTEMPT_PARTIAL_INVALID",
                    exc);
        }
        validateToken(parsedKey);
        validateToken(parsedSignature);
        if (!key.equals(parsedKey) ||
                !signature.equals(parsedSignature) ||
                mapId != parsedMap) {
            throw new IOException("EXTRACTION_ATTEMPT_SIGNATURE_MISMATCH");
        }
        ensurePrivateDir(root.resolve("raw"));
        ensurePrivateDir(root.resolve("out"));
    }

    static ExtractionAttempt findPartial(Path attemptsRoot, String label,
                                         String key, String signature,
                                         int mapId) throws IOException {
        if (attemptsRoot == null || label == null || key == null ||
                signature == null || mapId < -1 ||
                !label.matches("[a-z0-9_]{1,32}")) {
            throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
        }
        if (!existsNoFollow(attemptsRoot)) {
            return null;
        }
        ensurePrivateDir(attemptsRoot);
        List<Path> children = new ArrayList<>();
        try (java.util.stream.Stream<Path> stream = Files.list(
                attemptsRoot)) {
            stream.forEach(children::add);
        }
        Collections.sort(children);
        String prefix = label + "-";
        ExtractionAttempt found = null;
        for (Path child : children) {
            String name = child.getFileName().toString();
            if (!name.startsWith(prefix) ||
                    !name.matches("[a-z0-9_]{1,32}-[0-9a-f]{16}")) {
                continue;
            }
            if (Files.isSymbolicLink(child)) {
                throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
            }
            if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
            }
            try {
                validatePartial(child, key, signature, mapId);
                if (found == null) {
                    found = new ExtractionAttempt(child);
                } else {
                    deleteTreeQuietly(child);
                }
            } catch (IOException exc) {
                if (exc.getMessage() != null &&
                        exc.getMessage().startsWith(
                                "EXTRACTION_ATTEMPT_UNSAFE")) {
                    throw exc;
                }
                deleteTreeQuietly(child);
            }
        }
        return found;
    }

    static Ready readReady(Path attemptRoot, String expectedKey,
                           String expectedSignature, int expectedMapId)
            throws IOException {
        if (expectedSignature == null) {
            throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
        }
        return readReady(attemptRoot, expectedKey, expectedSignature,
                expectedMapId, true);
    }

    static Ready readReady(Path attemptRoot, String expectedKey,
                           int expectedMapId) throws IOException {
        return readReady(attemptRoot, expectedKey, null, expectedMapId,
                false);
    }

    private static Ready readReady(Path attemptRoot, String expectedKey,
                                   String expectedSignature,
                                   int expectedMapId, boolean checkSignature)
            throws IOException {
        if (attemptRoot == null || expectedKey == null) {
            throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
        }
        ensurePrivateDir(attemptRoot);
        ExtractionAttempt attempt = new ExtractionAttempt(attemptRoot);
        Path out = attemptRoot.resolve("out");
        ensurePrivateDir(out);
        Path ready = attemptRoot.resolve("ready");
        if (Files.isSymbolicLink(ready) ||
                !Files.isRegularFile(ready, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_ATTEMPT_READY_MISSING");
        }
        if (Files.size(ready) > MAX_READY_BYTES) {
            throw new IOException("EXTRACTION_ATTEMPT_READY_UNSAFE");
        }
        List<String> lines = Files.readAllLines(ready,
                StandardCharsets.UTF_8);
        if (lines.isEmpty() || !READY_SCHEMA.equals(lines.get(0))) {
            throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID");
        }
        String key = null;
        String signature = null;
        Integer mapId = null;
        Integer count = null;
        Map<String, ExtractionState.FileRecord> files = new TreeMap<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.startsWith("key ")) {
                if (key != null) {
                    throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID");
                }
                key = line.substring(4);
            } else if (line.startsWith("signature ")) {
                if (signature != null) {
                    throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID");
                }
                signature = line.substring(10);
            } else if (line.startsWith("map ")) {
                if (mapId != null) {
                    throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID");
                }
                try {
                    mapId = Integer.parseInt(line.substring(4));
                } catch (NumberFormatException exc) {
                    throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID",
                            exc);
                }
            } else if (line.startsWith("count ")) {
                if (count != null) {
                    throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID");
                }
                try {
                    count = Integer.parseInt(line.substring(6));
                } catch (NumberFormatException exc) {
                    throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID",
                            exc);
                }
            } else if (line.startsWith("file ")) {
                String[] parts = line.split(" ");
                if (parts.length != 4) {
                    throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID");
                }
                String path = decodeHex(parts[1]);
                if (!validRelativePath(path) ||
                        !parts[2].matches("[0-9a-f]{64}")) {
                    throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID");
                }
                long size;
                try {
                    size = Long.parseLong(parts[3]);
                } catch (NumberFormatException exc) {
                    throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID",
                            exc);
                }
                if (size < 0 || files.put(path,
                        new ExtractionState.FileRecord(path, size,
                                parts[2])) != null) {
                    throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID");
                }
            } else {
                throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID");
            }
        }
        validateToken(key);
        validateToken(signature);
        if (mapId == null || count == null || mapId < -1 || count < 0 ||
                !key.equals(expectedKey) ||
                (checkSignature &&
                        !signature.equals(expectedSignature)) ||
                mapId != expectedMapId || files.size() != count) {
            throw new IOException("EXTRACTION_ATTEMPT_SIGNATURE_MISMATCH");
        }
        return new Ready(attempt, key, signature, mapId, files);
    }

    void promoteDirectories(ExtractionState state, Ready ready,
                            Path dataDir, String[] targetDirs)
            throws IOException {
        if (state == null || ready == null || dataDir == null ||
                targetDirs == null || targetDirs.length == 0) {
            throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
        }
        ensurePrivateDir(dataDir);
        ensurePrivateDir(out);
        state.remove(ready.key);
        fault("receipt_removed:" + ready.key);
        for (String dir : targetDirs) {
            if (dir == null || !dir.matches("[A-Za-z0-9_]{1,32}")) {
                throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
            }
            Path outDir = out.resolve(dir);
            Path target = dataDir.resolve(dir);
            Path oldDir = old.resolve(dir);
            boolean hasOut = existsNoFollow(outDir);
            boolean hasTarget = existsNoFollow(target);
            boolean hasOld = existsNoFollow(oldDir);
            if (hasOld) {
                requireRealDir(oldDir);
            }
            if (hasOut) {
                requireRealDir(outDir);
                verifyPrefix(ready, out, dir);
                if (hasOld) {
                    if (hasTarget) {
                        throw new IOException(
                                "EXTRACTION_ATTEMPT_CORRUPT_STATE");
                    }
                } else if (hasTarget) {
                    requireRealDir(target);
                    ensurePrivateDir(old);
                    atomicMove(target, oldDir);
                    FileModes.fsyncDir(dataDir);
                    FileModes.fsyncDir(old);
                    fault("old_moved:" + ready.key + ":" + dir);
                }
                atomicMove(outDir, target);
                FileModes.fsyncDir(out);
                FileModes.fsyncDir(dataDir);
                fault("promoted:" + ready.key + ":" + dir);
            } else {
                if (!hasTarget || !Files.isDirectory(target,
                        LinkOption.NOFOLLOW_LINKS) ||
                        Files.isSymbolicLink(target)) {
                    throw new IOException(
                            "EXTRACTION_ATTEMPT_CORRUPT_STATE");
                }
                verifyPrefix(ready, dataDir, dir);
            }
        }
        for (String dir : targetDirs) {
            verifyPrefix(ready, dataDir, dir);
        }
        fault("inventoried:" + ready.key);
        state.mark(ready.key, ready.signature, ready.files);
        fault("committed:" + ready.key);
    }

    void promoteFlat(ExtractionState state, Ready ready, Path dataDir,
                     String targetDir, boolean baseFile,
                     Path sidecarPath, byte[] sidecarBytes)
            throws IOException {
        if (state == null || ready == null || dataDir == null ||
                targetDir == null ||
                !targetDir.matches("[A-Za-z0-9_]{1,32}") ||
                ready.mapId < 0 || (sidecarPath == null) !=
                (sidecarBytes == null)) {
            throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
        }
        ensurePrivateDir(dataDir);
        ensurePrivateDir(out);
        Path targetPath = dataDir.resolve(targetDir);
        ensurePrivateDir(targetPath);
        Map<String, ExtractionState.FileRecord> manifest = ready.files;
        TreeMap<String, ExtractionState.FileRecord> ordered = new TreeMap<>();
        String leader = targetDir + "/";
        for (Map.Entry<String, ExtractionState.FileRecord> entry :
                manifest.entrySet()) {
            String rel = entry.getKey();
            if (!rel.startsWith(leader)) {
                throw new IOException(
                        "EXTRACTION_ATTEMPT_CORRUPT_STATE");
            }
            String name = rel.substring(leader.length());
            if (name.indexOf('/') >= 0 ||
                    !ownedFlatName(name, ready.mapId, baseFile)) {
                throw new IOException(
                        "EXTRACTION_ATTEMPT_CORRUPT_STATE");
            }
            ordered.put(rel, entry.getValue());
        }
        String baseName = String.format(Locale.US, "%04d.mmap",
                ready.mapId);
        for (Map.Entry<String, ExtractionState.FileRecord> entry :
                ordered.entrySet()) {
            String rel = entry.getKey();
            String name = rel.substring(leader.length());
            Path source = out.resolve(rel);
            Path target = targetPath.resolve(name);
            if (existsNoFollow(source)) {
                if (Files.isSymbolicLink(source) ||
                        !Files.isRegularFile(source,
                                LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
                }
                if (!matchesRecord(entry.getValue(), source)) {
                    throw new Unpromotable(
                            "EXTRACTION_ATTEMPT_TARGET_MISMATCH");
                }
            } else {
                if (!existsNoFollow(target)) {
                    throw new Unpromotable(
                            "EXTRACTION_ATTEMPT_CORRUPT_STATE");
                }
                if (Files.isSymbolicLink(target) ||
                        !Files.isRegularFile(target,
                                LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
                }
                if (!matchesRecord(entry.getValue(), target)) {
                    throw new Unpromotable(
                            "EXTRACTION_ATTEMPT_CORRUPT_STATE");
                }
            }
            if (existsNoFollow(target) &&
                    (Files.isSymbolicLink(target) ||
                            !Files.isRegularFile(target,
                                    LinkOption.NOFOLLOW_LINKS))) {
                throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
            }
        }
        state.remove(ready.key);
        fault("receipt_removed:" + ready.key);
        TreeMap<String, ExtractionState.FileRecord> stale = new TreeMap<>();
        try (java.util.stream.Stream<Path> stream =
                     Files.list(targetPath)) {
            List<Path> entries = new ArrayList<>();
            stream.forEach(entries::add);
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!ownedFlatName(name, ready.mapId, baseFile) ||
                        ordered.containsKey(leader + name)) {
                    continue;
                }
                if (Files.isSymbolicLink(entry) ||
                        !Files.isRegularFile(entry,
                                LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
                }
                stale.put(name, null);
            }
        }
        for (String name : stale.keySet()) {
            Files.delete(targetPath.resolve(name));
        }
        if (!stale.isEmpty()) {
            FileModes.fsyncDir(targetPath);
        }
        fault("flat_stale:" + ready.key);
        List<String> names = new ArrayList<>();
        for (String rel : ordered.keySet()) {
            String name = rel.substring(leader.length());
            if (!(baseFile && name.equals(baseName))) {
                names.add(name);
            }
        }
        if (baseFile && ordered.containsKey(leader + baseName)) {
            names.add(baseName);
        }
        for (String name : names) {
            String rel = leader + name;
            ExtractionState.FileRecord record = ordered.get(rel);
            Path source = out.resolve(rel);
            Path target = targetPath.resolve(name);
            if (existsNoFollow(source)) {
                if (Files.isSymbolicLink(source) ||
                        !Files.isRegularFile(source,
                                LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
                }
                if (!matchesRecord(record, source)) {
                    throw new Unpromotable(
                            "EXTRACTION_ATTEMPT_TARGET_MISMATCH");
                }
                if (existsNoFollow(target)) {
                    if (Files.isSymbolicLink(target) ||
                            !Files.isRegularFile(target,
                                    LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException(
                                "EXTRACTION_ATTEMPT_UNSAFE");
                    }
                    Files.delete(target);
                    FileModes.fsyncDir(targetPath);
                    fault("flat_between:" + ready.key + ":" + rel);
                }
                atomicMove(source, target);
                fault("flat_file:" + ready.key + ":" + rel);
            } else if (!existsNoFollow(target) ||
                    Files.isSymbolicLink(target) ||
                    !Files.isRegularFile(target,
                            LinkOption.NOFOLLOW_LINKS) ||
                    !matchesRecord(record, target)) {
                if (!existsNoFollow(target)) {
                    throw new Unpromotable(
                            "EXTRACTION_ATTEMPT_CORRUPT_STATE");
                }
                if (Files.isSymbolicLink(target) ||
                        !Files.isRegularFile(target,
                                LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
                }
                throw new Unpromotable(
                        "EXTRACTION_ATTEMPT_CORRUPT_STATE");
            }
        }
        TreeSet<String> targetOwned = new TreeSet<>();
        try (java.util.stream.Stream<Path> stream =
                     Files.list(targetPath)) {
            List<Path> entries = new ArrayList<>();
            stream.forEach(entries::add);
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!ownedFlatName(name, ready.mapId, baseFile)) {
                    continue;
                }
                if (Files.isSymbolicLink(entry) ||
                        !Files.isRegularFile(entry,
                                LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
                }
                targetOwned.add(name);
            }
        }
        TreeSet<String> manifestNames = new TreeSet<>();
        for (String rel : ordered.keySet()) {
            manifestNames.add(rel.substring(leader.length()));
        }
        if (!targetOwned.equals(manifestNames)) {
            throw new Unpromotable("EXTRACTION_ATTEMPT_TARGET_MISMATCH");
        }
        for (Map.Entry<String, ExtractionState.FileRecord> entry :
                ordered.entrySet()) {
            Path target = dataDir.resolve(entry.getKey());
            if (Files.isSymbolicLink(target) ||
                    !Files.isRegularFile(target,
                            LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
            }
            if (!matchesRecord(entry.getValue(), target)) {
                throw new Unpromotable(
                        "EXTRACTION_ATTEMPT_TARGET_MISMATCH");
            }
        }
        fault("promoted:" + ready.key + ":" + targetDir);
        if (sidecarPath != null) {
            ensurePrivateDir(sidecarPath.getParent());
            FileModes.writeAtomic(sidecarPath, sidecarBytes);
        }
        fault("inventoried:" + ready.key);
        state.mark(ready.key, ready.signature, ready.files);
        fault("committed:" + ready.key);
    }

    private static boolean ownedFlatName(String name, int mapId,
                                         boolean baseFile) {
        if (name == null) {
            return false;
        }
        String prefix = String.format(Locale.US, "%04d_", mapId);
        if (baseFile) {
            return name.equals(String.format(Locale.US,
                    "%04d.mmap", mapId)) ||
                    flatTileName(name, prefix, ".mmtile");
        }
        return flatTileName(name, prefix, ".map");
    }

    private static boolean flatTileName(String name, String prefix,
                                        String suffix) {
        if (!name.startsWith(prefix) || !name.endsWith(suffix) ||
                name.length() <= prefix.length() + suffix.length()) {
            return false;
        }
        String coordinates = name.substring(prefix.length(),
                name.length() - suffix.length());
        if (!coordinates.matches("[0-9]{2}_[0-9]{2}")) {
            return false;
        }
        int y = Integer.parseInt(coordinates.substring(0, 2));
        int x = Integer.parseInt(coordinates.substring(3, 5));
        return y < 64 && x < 64;
    }

    private static void syncTree(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(
                    Path dir, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                    throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(
                    Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                    throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
                }
                try (FileChannel channel = FileChannel.open(file,
                        StandardOpenOption.READ)) {
                    channel.force(true);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(
                    Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                FileModes.fsyncDir(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static boolean matchesRecord(ExtractionState.FileRecord record,
                                         Path file) throws IOException {
        return Files.size(file) == record.size &&
                sha256(file).equals(record.sha256);
    }

    void cleanupQuietly() {
        deleteTreeQuietly(root);
    }

    static void sweep(Path attemptsRoot, String label) throws IOException {
        if (attemptsRoot == null) {
            throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
        }
        if (!existsNoFollow(attemptsRoot)) {
            return;
        }
        ensurePrivateDir(attemptsRoot);
        List<Path> children = new ArrayList<>();
        try (java.util.stream.Stream<Path> stream = Files.list(attemptsRoot)) {
            stream.forEach(children::add);
        }
        String prefix = label == null ? "" : label + "-";
        for (Path child : children) {
            String name = child.getFileName().toString();
            if (!name.startsWith(prefix) ||
                    !name.matches("[a-z0-9_]{1,32}-[0-9a-f]{16}")) {
                continue;
            }
            if (Files.isSymbolicLink(child)) {
                throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
            }
            if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
            }
            deleteTreeQuietly(child);
        }
        FileModes.fsyncDir(attemptsRoot);
    }

    static Ready findReady(Path attemptsRoot, String label, String key,
                           String signature, int mapId) throws IOException {
        if (signature == null) {
            throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
        }
        return findReadyValidated(attemptsRoot, label, key, mapId,
                ready -> {
                    if (!signature.equals(ready.signature)) {
                        throw new IOException(
                                "EXTRACTION_ATTEMPT_SIGNATURE_MISMATCH");
                    }
                });
    }

    static Ready findReadyValidated(Path attemptsRoot, String label,
                                    String key, int mapId,
                                    ReadyValidator validator)
            throws IOException {
        if (attemptsRoot == null || label == null || key == null ||
                validator == null || !label.matches("[a-z0-9_]{1,32}")) {
            throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
        }
        if (!existsNoFollow(attemptsRoot)) {
            return null;
        }
        ensurePrivateDir(attemptsRoot);
        List<Path> children = new ArrayList<>();
        try (java.util.stream.Stream<Path> stream = Files.list(attemptsRoot)) {
            stream.forEach(children::add);
        }
        Collections.sort(children);
        String prefix = label + "-";
        Ready found = null;
        for (Path child : children) {
            String name = child.getFileName().toString();
            if (!name.startsWith(prefix) ||
                    !name.matches("[a-z0-9_]{1,32}-[0-9a-f]{16}")) {
                continue;
            }
            if (Files.isSymbolicLink(child)) {
                throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
            }
            if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
            }
            try {
                Ready ready = readReady(child, key, mapId);
                validator.validate(ready);
                if (found == null) {
                    found = ready;
                } else {
                    deleteTreeQuietly(child);
                }
            } catch (IOException exc) {
                if (exc.getMessage() != null &&
                        exc.getMessage().startsWith(
                                "EXTRACTION_ATTEMPT_UNSAFE")) {
                    throw exc;
                }
                if (!hasPartialMarker(child)) {
                    deleteTreeQuietly(child);
                }
            }
        }
        return found;
    }

    private static void verifyPrefix(Ready ready, Path baseDir,
                                     String prefix) throws IOException {
        Path target = baseDir.resolve(prefix);
        requireRealDir(target);
        Map<String, ExtractionState.FileRecord> actual =
                collectTreeRecords(target, prefix + "/");
        Map<String, ExtractionState.FileRecord> expected = new TreeMap<>();
        String leader = prefix + "/";
        for (Map.Entry<String, ExtractionState.FileRecord> entry :
                ready.files.entrySet()) {
            if (entry.getKey().startsWith(leader)) {
                expected.put(entry.getKey(), entry.getValue());
            }
        }
        if (!sameRecords(expected, actual)) {
            throw new IOException("EXTRACTION_ATTEMPT_TARGET_MISMATCH");
        }
    }

    private static Map<String, ExtractionState.FileRecord>
            collectTreeRecords(Path base, String prefix) throws IOException {
        requireRealDir(base);
        Map<String, ExtractionState.FileRecord> records = new TreeMap<>();
        Files.walkFileTree(base, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir,
                    BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() ||
                        !attrs.isDirectory()) {
                    throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file,
                    BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() ||
                        !attrs.isRegularFile()) {
                    throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
                }
                String rel = base.relativize(file).toString()
                        .replace(java.io.File.separatorChar, '/');
                if (!validRelativePath(rel)) {
                    throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
                }
                String path = prefix + rel;
                String sha = sha256(file);
                records.put(path, new ExtractionState.FileRecord(path,
                        attrs.size(), sha));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file,
                    IOException exc) throws IOException {
                throw exc;
            }
        });
        return records;
    }

    private static boolean sameRecords(
            Map<String, ExtractionState.FileRecord> expected,
            Map<String, ExtractionState.FileRecord> actual) {
        if (expected == null || actual == null ||
                expected.size() != actual.size()) {
            return false;
        }
        for (Map.Entry<String, ExtractionState.FileRecord> entry :
                expected.entrySet()) {
            ExtractionState.FileRecord left = entry.getValue();
            ExtractionState.FileRecord right = actual.get(entry.getKey());
            if (left == null || right == null ||
                    !left.path.equals(right.path) ||
                    left.size != right.size ||
                    !left.sha256.equals(right.sha256)) {
                return false;
            }
        }
        return true;
    }

    private static void validateToken(String token) throws IOException {
        if (token == null || token.isEmpty() || token.length() > 128) {
            throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                    (c >= '0' && c <= '9') || c == '_' || c == '-' ||
                    c == ':' || c == '.')) {
                throw new IOException("EXTRACTION_ATTEMPT_INVALID_ARGUMENT");
            }
        }
    }

    private static boolean validRelativePath(String path) {
        if (path == null || path.isEmpty() || path.startsWith("/") ||
                path.indexOf('\\') >= 0) {
            return false;
        }
        String[] parts = path.split("/");
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < 0x20 || c == 0x7f) {
                    return false;
                }
            }
        }
        return true;
    }

    private static void ensurePrivateDir(Path dir) throws IOException {
        if (Files.isSymbolicLink(dir) ||
                (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) &&
                        !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
        }
        FileModes.ensurePrivateDir(dir);
    }

    private static void requireRealDir(Path dir) throws IOException {
        if (Files.isSymbolicLink(dir) ||
                !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
        }
    }

    private static boolean existsNoFollow(Path path) {
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(path);
    }

    private static void atomicMove(Path source, Path target)
            throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exc) {
            throw new IOException("EXTRACTION_ATTEMPT_ATOMIC_MOVE_UNSUPPORTED",
                    exc);
        }
        FileModes.fsyncDir(source.getParent());
        FileModes.fsyncDir(target.getParent());
    }

    static void deleteTreeQuietly(Path root) {
        try {
            deleteTree(root);
        } catch (IOException ignored) {
            // Cleanup is best effort; the caller owns retry on later runs.
        }
    }

    static void deleteTree(Path root) throws IOException {
        if (root == null || !existsNoFollow(root)) {
            return;
        }
        if (Files.isSymbolicLink(root)) {
            throw new IOException("EXTRACTION_ATTEMPT_UNSAFE");
        }
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file,
                    BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir,
                    IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            try (InputStream input = Files.newInputStream(file)) {
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    if (read > 0) {
                        digest.update(buffer, 0, read);
                    }
                }
            }
            return hex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException exc) {
            throw new IOException("SHA256_UNAVAILABLE", exc);
        }
    }

    private static final char[] HEX =
            "0123456789abcdef".toCharArray();

    private static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            out[i * 2] = HEX[value >>> 4];
            out[i * 2 + 1] = HEX[value & 0x0f];
        }
        return new String(out);
    }

    private static String encodeHex(String text) {
        return hex(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeHex(String hex) throws IOException {
        if (hex == null || (hex.length() & 1) != 0) {
            throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID");
        }
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            int high = Character.digit(hex.charAt(i * 2), 16);
            int low = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (high < 0 || low < 0) {
                throw new IOException("EXTRACTION_ATTEMPT_READY_INVALID");
            }
            bytes[i] = (byte) ((high << 4) | low);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
