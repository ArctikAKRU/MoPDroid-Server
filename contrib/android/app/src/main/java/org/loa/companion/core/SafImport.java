package org.loa.companion.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class SafImport {
    public static final String MIME_TYPE_DIRECTORY =
            "vnd.android.document/directory";

    public static final class ChangedException extends IOException {
        public ChangedException(String message) {
            super(message);
        }
    }

    public static boolean isSourceChanged(IOException exc) {
        Throwable current = exc;
        while (current != null) {
            if (current instanceof ChangedException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null) {
                String code = message.trim();
                if (code.startsWith("IMPORT_SOURCE_CHANGED") ||
                        code.startsWith("EXTRACTION_SOURCE_CHANGED")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }
    private static final long HEARTBEAT_MS = 15000L;
    private static final String MARKER_NAME = "game-import-source";
    private static final String ROOT_MARKER_NAME = "game-import-root";

    public static final class Limits {
        public static final Limits DEFAULT = new Limits(32, 1000000,
                128L * 1024L * 1024L * 1024L);
        public final int maxDepth;
        public final int maxFiles;
        public final long maxBytes;

        public Limits(int maxDepth, int maxFiles, long maxBytes) {
            if (maxDepth < 0 || maxFiles < 1 || maxBytes < 0) {
                throw new IllegalArgumentException("INVALID_LIMITS");
            }
            this.maxDepth = maxDepth;
            this.maxFiles = maxFiles;
            this.maxBytes = maxBytes;
        }
    }

    public static final class Doc {
        public final String id;
        public final String name;
        public final String mime;
        public final long size;
        public final long lastModified;

        public Doc(String id, String name, String mime, long size) {
            this(id, name, mime, size, -1L);
        }

        public Doc(String id, String name, String mime, long size,
                   long lastModified) {
            this.id = id;
            this.name = name;
            this.mime = mime;
            this.size = size;
            this.lastModified = lastModified;
        }
    }

    public interface TreeSource {
        List<Doc> children(String parentDocId) throws IOException;
        InputStream open(String docId) throws IOException;
    }

    public static final class Selection {
        public final String rel;
        public final String docId;
        public final long size;

        public Selection(String rel, String docId) {
            this(rel, docId, -1L);
        }

        public Selection(String rel, String docId, long size) {
            this.rel = rel;
            this.docId = docId;
            this.size = size;
        }
    }

    public static final class SnapshotEntry {
        public final String rel;
        public final String docId;
        public final String name;
        public final String mime;
        public final long size;
        public final long lastModified;
        public final boolean directory;

        SnapshotEntry(String rel, String docId, String name, String mime,
                      long size, long lastModified, boolean directory) {
            this.rel = rel;
            this.docId = docId;
            this.name = name;
            this.mime = mime;
            this.size = size;
            this.lastModified = lastModified;
            this.directory = directory;
        }

        boolean sameAs(SnapshotEntry other) {
            if (other == null || directory != other.directory ||
                    !rel.equals(other.rel) ||
                    !docId.equals(other.docId) ||
                    !name.equals(other.name)) {
                return false;
            }
            if (directory) {
                return true;
            }
            if (size != other.size) {
                return false;
            }
            if (lastModified > 0L && other.lastModified > 0L &&
                    lastModified != other.lastModified) {
                return false;
            }
            if (mime == null) {
                return other.mime == null;
            }
            return mime.equals(other.mime);
        }
    }

    public static final class Snapshot {
        private final Map<String, SnapshotEntry> byRel;
        private final Map<String, List<SnapshotEntry>> children;
        public final long files;
        public final long bytes;

        Snapshot(List<SnapshotEntry> entries, long files, long bytes) {
            Map<String, SnapshotEntry> all = new LinkedHashMap<>();
            Map<String, List<SnapshotEntry>> grouped = new LinkedHashMap<>();
            for (SnapshotEntry entry : entries) {
                all.put(entry.rel, entry);
                int cut = entry.rel.lastIndexOf('/');
                String parent = cut < 0 ? "" : entry.rel.substring(0, cut);
                List<SnapshotEntry> list = grouped.get(parent);
                if (list == null) {
                    list = new ArrayList<>();
                    grouped.put(parent, list);
                }
                list.add(entry);
            }
            for (List<SnapshotEntry> list : grouped.values()) {
                Collections.sort(list, (a, b) -> a.rel.compareTo(b.rel));
            }
            this.byRel = Collections.unmodifiableMap(all);
            this.children = Collections.unmodifiableMap(grouped);
            this.files = files;
            this.bytes = bytes;
        }

        boolean sizesKnown() {
            for (SnapshotEntry entry : byRel.values()) {
                if (!entry.directory && entry.size < 0L) {
                    return false;
                }
            }
            return true;
        }

        public boolean matches(Snapshot other) {
            if (other == null || files != other.files ||
                    bytes != other.bytes ||
                    byRel.size() != other.byRel.size()) {
                return false;
            }
            for (SnapshotEntry entry : byRel.values()) {
                if (!entry.sameAs(other.byRel.get(entry.rel))) {
                    return false;
                }
            }
            return true;
        }

        public SnapshotEntry entry(String rel) {
            return rel == null ? null : byRel.get(rel);
        }

        public Set<String> filePaths() {
            Set<String> out = new LinkedHashSet<>();
            for (SnapshotEntry entry : byRel.values()) {
                if (!entry.directory) {
                    out.add(entry.rel);
                }
            }
            return out;
        }

        public Set<String> directoryPaths() {
            Set<String> out = new LinkedHashSet<>();
            for (SnapshotEntry entry : byRel.values()) {
                if (entry.directory) {
                    out.add(entry.rel);
                }
            }
            return out;
        }

        List<SnapshotEntry> childEntries(String parentRel) {
            List<SnapshotEntry> list = children.get(parentRel);
            return list == null ? Collections.<SnapshotEntry>emptyList() :
                    list;
        }
    }

    public static final class Progress {
        public long files;
        /** Read from the source, including files that turn out unchanged. */
        public long bytes;
        public long skipped;
        long lastActivityMs;
    }

    public interface Listener {
        boolean isCancelled();
        void heartbeat() throws IOException;
        void progress(Progress progress);

        /**
         * Everything that will be copied or reused, known before the first
         * file. Bytes are -1 when the source does not report every size.
         * An exception here ends the copy before anything is written.
         */
        default void listed(long files, long bytes) throws IOException {
        }
    }

    public static final class Result {
        public final long files;
        public final long bytes;
        public final long skipped;
        public final boolean cancelled;

        Result(Progress progress, boolean cancelled) {
            this.files = progress.files;
            this.bytes = progress.bytes;
            this.skipped = progress.skipped;
            this.cancelled = cancelled;
        }
    }

    private SafImport() {
    }

    public static Path prepareRoot(Path importRoot, Path stateDir,
                                   String sourceId) throws IOException {
        if (importRoot == null || stateDir == null) {
            throw new IOException("IMPORT_ARGUMENT_NULL");
        }
        if (sourceId == null || sourceId.isEmpty() ||
                sourceId.length() > 4096 || sourceId.trim().isEmpty() ||
                sourceId.indexOf('\n') >= 0 || sourceId.indexOf('\r') >= 0 ||
                sourceId.indexOf('\0') >= 0) {
            throw new IOException("IMPORT_SOURCE_INVALID");
        }
        if (Files.isSymbolicLink(importRoot) ||
                (Files.exists(importRoot, LinkOption.NOFOLLOW_LINKS) &&
                 !Files.isDirectory(importRoot,
                         LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("IMPORT_DIR_UNSAFE");
        }
        Path marker = stateDir.resolve(MARKER_NAME);
        String previous = readSourceMarker(stateDir);
        if (!sourceId.equals(previous)) {
            deleteTree(importRoot);
            Files.createDirectories(importRoot);
            setPermissions(importRoot, "rwx------");
            writePrivateState(marker, sourceId + "\n");
        } else {
            Files.createDirectories(importRoot);
            setPermissions(importRoot, "rwx------");
        }
        return importRoot;
    }

    public static Result copyTree(TreeSource source, String rootDocId,
                                  Path targetRoot, Limits limits,
                                  Listener listener) throws IOException {
        if (source == null || rootDocId == null || targetRoot == null ||
                limits == null || listener == null) {
            throw new IOException("IMPORT_ARGUMENT_NULL");
        }
        Progress progress = new Progress();
        progress.lastActivityMs = System.currentTimeMillis();
        copyDirectory(source, rootDocId, targetRoot, 0, limits, progress,
                listener);
        return new Result(progress, listener.isCancelled());
    }

    public static Snapshot snapshotRoots(TreeSource source, String rootDocId,
                                         String[] requiredRoots, Limits limits,
                                         Listener listener)
            throws IOException {
        if (source == null || rootDocId == null || requiredRoots == null ||
                requiredRoots.length == 0 || limits == null ||
                listener == null) {
            throw new IOException("IMPORT_ARGUMENT_NULL");
        }
        List<Doc> docs = source.children(rootDocId);
        if (docs == null) {
            throw new IOException("IMPORT_QUERY_FAILED");
        }
        Map<String, Doc> byName = new LinkedHashMap<>();
        for (Doc doc : docs) {
            if (doc == null || doc.id == null) {
                throw new IOException("IMPORT_QUERY_FAILED");
            }
            String name = validateName(doc.name);
            String key = name.toLowerCase(Locale.ROOT);
            if (byName.containsKey(key)) {
                throw new IOException("IMPORT_DUPLICATE_NAME");
            }
            byName.put(key, doc);
        }
        Set<String> visited = new HashSet<>();
        visited.add(rootDocId);
        List<SnapshotEntry> entries = new ArrayList<>();
        long[] counts = new long[]{0L, 0L};
        for (String required : requiredRoots) {
            if (listener.isCancelled()) {
                throw new IOException("IMPORT_CANCELLED");
            }
            String name = validateName(required);
            Doc doc = byName.get(name.toLowerCase(Locale.ROOT));
            if (doc == null || !MIME_TYPE_DIRECTORY.equals(doc.mime)) {
                throw new IOException("GAME_DATA_ROOT_MISSING");
            }
            if (!doc.name.equals(name)) {
                throw new IOException("GAME_DATA_ROOT_CASE");
            }
            if (!visited.add(doc.id)) {
                throw new IOException("IMPORT_QUERY_CYCLE");
            }
            entries.add(new SnapshotEntry(name, doc.id, doc.name, doc.mime,
                    doc.size, doc.lastModified, true));
            walkSnapshot(source, doc.id, name, 1, limits, listener, entries,
                    visited, counts);
        }
        Collections.sort(entries, (a, b) -> a.rel.compareTo(b.rel));
        return new Snapshot(entries, counts[0], counts[1]);
    }

    private static void walkSnapshot(TreeSource source, String parentDocId,
                                     String parentRel, int depth,
                                     Limits limits, Listener listener,
                                     List<SnapshotEntry> out,
                                     Set<String> visited, long[] counts)
            throws IOException {
        if (depth > limits.maxDepth) {
            throw new IOException("IMPORT_DEPTH_LIMIT");
        }
        List<SnapshotEntry> entries = listSnapshotChildren(source,
                parentDocId, parentRel, listener);
        for (SnapshotEntry entry : entries) {
            if (entry.directory) {
                if (!visited.add(entry.docId)) {
                    throw new IOException("IMPORT_QUERY_CYCLE");
                }
                out.add(entry);
                walkSnapshot(source, entry.docId, entry.rel, depth + 1,
                        limits, listener, out, visited, counts);
            } else {
                if (counts[0] >= limits.maxFiles) {
                    throw new IOException("IMPORT_FILE_LIMIT");
                }
                counts[0]++;
                if (entry.size >= 0L) {
                    if (entry.size > limits.maxBytes - counts[1]) {
                        throw new IOException("IMPORT_SIZE_LIMIT");
                    }
                    counts[1] += entry.size;
                }
                out.add(entry);
            }
        }
    }

    private static List<SnapshotEntry> listSnapshotChildren(
            TreeSource source, String parentDocId, String parentRel,
            Listener listener) throws IOException {
        if (listener.isCancelled()) {
            throw new IOException("IMPORT_CANCELLED");
        }
        List<Doc> docs = source.children(parentDocId);
        if (docs == null) {
            throw new IOException("IMPORT_QUERY_FAILED");
        }
        List<SnapshotEntry> out = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Doc doc : docs) {
            if (doc == null || doc.id == null) {
                throw new IOException("IMPORT_QUERY_FAILED");
            }
            String name = validateName(doc.name);
            String key = name.toLowerCase(Locale.ROOT);
            if (!names.add(key)) {
                throw new IOException("IMPORT_DUPLICATE_NAME");
            }
            String rel = parentRel == null || parentRel.isEmpty() ? name :
                    parentRel + "/" + name;
            boolean directory = MIME_TYPE_DIRECTORY.equals(doc.mime);
            out.add(new SnapshotEntry(rel, doc.id, name, doc.mime, doc.size,
                    doc.lastModified, directory));
        }
        Collections.sort(out, (a, b) -> a.rel.compareTo(b.rel));
        return out;
    }

    private static void verifySnapshotListing(List<SnapshotEntry> actual,
                                              Snapshot expected,
                                              String parentRel)
            throws IOException {
        List<SnapshotEntry> wanted = expected.childEntries(parentRel);
        if (actual.size() != wanted.size()) {
            throw new ChangedException("IMPORT_SOURCE_CHANGED");
        }
        for (int i = 0; i < actual.size(); i++) {
            if (!actual.get(i).sameAs(wanted.get(i))) {
                throw new ChangedException("IMPORT_SOURCE_CHANGED");
            }
        }
    }

    private static void reconcileSnapshotTypes(Path normalizedRoot,
                                               Snapshot expected)
            throws IOException {
        for (SnapshotEntry entry : expected.byRel.values()) {
            Path path = normalizedRoot.resolve(entry.rel).toAbsolutePath()
                    .normalize();
            if (!path.startsWith(normalizedRoot) ||
                    path.equals(normalizedRoot)) {
                throw new IOException("IMPORT_PATH_INVALID");
            }
            if (Files.isSymbolicLink(path)) {
                throw new IOException("IMPORT_TARGET_SYMLINK");
            }
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            if (entry.directory) {
                if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(path,
                            LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("IMPORT_TARGET_CONFLICT");
                    }
                    Files.delete(path);
                }
            } else if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                deleteTree(path);
            } else if (!Files.isRegularFile(path,
                    LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("IMPORT_TARGET_CONFLICT");
            }
        }
    }

    public static Result copyRoots(TreeSource source, String rootDocId,
                                   String[] requiredRoots, Path targetRoot,
                                   Limits limits, Listener listener)
            throws IOException {
        if (source == null || rootDocId == null || requiredRoots == null ||
                requiredRoots.length == 0 || targetRoot == null ||
                limits == null || listener == null) {
            throw new IOException("IMPORT_ARGUMENT_NULL");
        }
        Path normalizedTarget = targetRoot.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(normalizedTarget) ||
                !Files.isDirectory(normalizedTarget,
                        LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("IMPORT_DIR_UNSAFE");
        }
        Progress progress = new Progress();
        progress.lastActivityMs = System.currentTimeMillis();
        if (listener.isCancelled()) {
            return new Result(progress, true);
        }
        Snapshot expected;
        try {
            expected = snapshotRoots(source, rootDocId, requiredRoots, limits,
                    listener);
        } catch (IOException exc) {
            if ("IMPORT_CANCELLED".equals(exc.getMessage())) {
                return new Result(progress, true);
            }
            throw exc;
        }
        List<Doc> docs = source.children(rootDocId);
        if (docs == null) {
            throw new IOException("IMPORT_QUERY_FAILED");
        }
        Map<String, Doc> byName = new LinkedHashMap<>();
        for (Doc doc : docs) {
            if (doc == null || doc.id == null) {
                throw new IOException("IMPORT_QUERY_FAILED");
            }
            String name = validateName(doc.name);
            String key = name.toLowerCase(Locale.ROOT);
            if (byName.containsKey(key)) {
                throw new IOException("IMPORT_DUPLICATE_NAME");
            }
            byName.put(key, doc);
        }
        List<Doc> rootDocs = new ArrayList<>();
        for (String required : requiredRoots) {
            if (listener.isCancelled()) {
                break;
            }
            String name = validateName(required);
            Doc doc = byName.get(name.toLowerCase(Locale.ROOT));
            if (doc == null || !MIME_TYPE_DIRECTORY.equals(doc.mime) ||
                    !doc.name.equals(name)) {
                throw new ChangedException("IMPORT_SOURCE_CHANGED");
            }
            SnapshotEntry wanted = expected.entry(name);
            SnapshotEntry observed = new SnapshotEntry(name, doc.id,
                    doc.name, doc.mime, doc.size, doc.lastModified, true);
            if (!observed.sameAs(wanted)) {
                throw new ChangedException("IMPORT_SOURCE_CHANGED");
            }
            rootDocs.add(doc);
        }
        if (listener.isCancelled()) {
            return new Result(progress, true);
        }
        reconcileSnapshotTypes(normalizedTarget, expected);
        listener.listed(expected.files,
                expected.sizesKnown() ? expected.bytes : -1L);
        for (int i = 0; i < requiredRoots.length; i++) {
            Doc doc = rootDocs.get(i);
            String name = validateName(requiredRoots[i]);
            Path child = normalizedTarget.resolve(name).toAbsolutePath()
                    .normalize();
            if (!child.startsWith(normalizedTarget) ||
                    child.equals(normalizedTarget)) {
                throw new IOException("IMPORT_PATH_INVALID");
            }
            if (Files.isSymbolicLink(child)) {
                throw new IOException("IMPORT_TARGET_SYMLINK");
            }
            if (Files.exists(child, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isDirectory(child,
                            LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("IMPORT_TARGET_CONFLICT");
            }
            Files.createDirectories(child);
            copyDirectoryExpected(source, doc.id, child, 1, limits, progress,
                    listener, expected, name);
        }
        if (listener.isCancelled()) {
            return new Result(progress, true);
        }
        Snapshot after;
        try {
            after = snapshotRoots(source, rootDocId, requiredRoots, limits,
                    listener);
        } catch (IOException exc) {
            if ("IMPORT_CANCELLED".equals(exc.getMessage())) {
                return new Result(progress, true);
            }
            throw exc;
        }
        if (!expected.matches(after)) {
            throw new ChangedException("IMPORT_SOURCE_CHANGED");
        }
        pruneSelection(normalizedTarget, expected.filePaths(),
                expected.directoryPaths());
        return new Result(progress, false);
    }

    public static Result copySelection(TreeSource source,
                                       List<Selection> selections,
                                       Path targetRoot, Limits limits,
                                       Listener listener) throws IOException {
        if (source == null || selections == null || targetRoot == null ||
                limits == null || listener == null) {
            throw new IOException("IMPORT_ARGUMENT_NULL");
        }
        Path normalizedRoot = targetRoot.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(normalizedRoot) ||
                !Files.isDirectory(normalizedRoot,
                        LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("IMPORT_DIR_UNSAFE");
        }
        Progress progress = new Progress();
        progress.lastActivityMs = System.currentTimeMillis();
        List<Path> targets = validateSelectionPaths(normalizedRoot,
                selections, limits);
        if (listener.isCancelled()) {
            return new Result(progress, true);
        }
        reconcileSelectionTypes(normalizedRoot, targets);
        long selectedBytes = 0L;
        for (Selection selection : selections) {
            selectedBytes = selection.size < 0L || selectedBytes < 0L ? -1L :
                    selectedBytes + selection.size;
        }
        listener.listed(selections.size(), selectedBytes);
        for (int i = 0; i < selections.size(); i++) {
            if (listener.isCancelled()) {
                break;
            }
            Selection selection = selections.get(i);
            Path target = targets.get(i);
            ensureSafeParent(normalizedRoot, target);
            if (Files.isSymbolicLink(target)) {
                throw new IOException("IMPORT_TARGET_SYMLINK");
            }
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isRegularFile(target,
                            LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("IMPORT_TARGET_CONFLICT");
            }
            if (progress.files + progress.skipped >= limits.maxFiles) {
                throw new IOException("IMPORT_FILE_LIMIT");
            }
            if (progress.bytes > limits.maxBytes) {
                throw new IOException("IMPORT_SIZE_LIMIT");
            }
            boolean copied = importFile(source, selection.docId, target,
                    limits, progress, listener, selection.size);
            if (copied) {
                progress.files++;
            } else {
                progress.skipped++;
            }
            long now = System.currentTimeMillis();
            if (now - progress.lastActivityMs > HEARTBEAT_MS) {
                progress.lastActivityMs = now;
                listener.heartbeat();
            }
            listener.progress(progress);
        }
        return new Result(progress, listener.isCancelled());
    }

    private static List<Path> validateSelectionPaths(Path normalizedRoot,
                                                     List<Selection> selections,
                                                     Limits limits)
            throws IOException {
        Set<String> seen = new LinkedHashSet<>();
        List<Path> targets = new ArrayList<>();
        for (Selection selection : selections) {
            if (selection == null || selection.rel == null ||
                    selection.rel.isEmpty() || selection.docId == null ||
                    selection.docId.isEmpty() || selection.size < -1L) {
                throw new IOException("IMPORT_PATH_INVALID");
            }
            String rel = selection.rel;
            if (rel.indexOf('\\') >= 0 || rel.startsWith("/") ||
                    rel.endsWith("/") || !seen.add(rel)) {
                throw new IOException("IMPORT_PATH_INVALID");
            }
            String[] parts = rel.split("/", -1);
            if (parts.length > limits.maxDepth + 1) {
                throw new IOException("IMPORT_DEPTH_LIMIT");
            }
            Path target = normalizedRoot;
            for (String part : parts) {
                validateName(part);
                target = target.resolve(part);
            }
            target = target.toAbsolutePath().normalize();
            if (!target.startsWith(normalizedRoot) ||
                    target.equals(normalizedRoot)) {
                throw new IOException("IMPORT_PATH_INVALID");
            }
            targets.add(target);
        }
        List<String> sorted = new ArrayList<>(seen);
        Collections.sort(sorted);
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i).startsWith(sorted.get(i - 1) + "/")) {
                throw new IOException("IMPORT_PATH_INVALID");
            }
        }
        return targets;
    }

    private static void reconcileSelectionTypes(Path normalizedRoot,
                                                List<Path> targets)
            throws IOException {
        for (Path target : targets) {
            Path parent = target.getParent();
            if (parent == null) {
                throw new IOException("IMPORT_TARGET_INVALID");
            }
            Path relative = normalizedRoot.relativize(parent);
            Path current = normalizedRoot;
            for (Path part : relative) {
                current = current.resolve(part.toString());
                if (Files.isSymbolicLink(current)) {
                    throw new IOException("IMPORT_TARGET_SYMLINK");
                }
                if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) &&
                        !Files.isDirectory(current,
                                LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(current,
                            LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("IMPORT_TARGET_CONFLICT");
                    }
                    Files.delete(current);
                }
            }
            if (Files.isSymbolicLink(target)) {
                throw new IOException("IMPORT_TARGET_SYMLINK");
            }
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                deleteTree(target);
            } else if (!Files.isRegularFile(target,
                    LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("IMPORT_TARGET_CONFLICT");
            }
        }
    }

    public static void pruneSelection(Path targetRoot, Set<String> keepRels)
            throws IOException {
        pruneSelection(targetRoot, keepRels, Collections.emptySet());
    }

    public static void pruneSelection(Path targetRoot, Set<String> keepRels,
                                      Set<String> keepDirs)
            throws IOException {
        if (targetRoot == null || keepRels == null || keepDirs == null) {
            throw new IOException("IMPORT_ARGUMENT_NULL");
        }
        Path normalizedRoot = targetRoot.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(normalizedRoot)) {
            throw new IOException("IMPORT_DIR_UNSAFE");
        }
        if (!Files.exists(normalizedRoot, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isDirectory(normalizedRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("IMPORT_DIR_UNSAFE");
        }
        Set<String> keep = new LinkedHashSet<>();
        for (String rel : keepRels) {
            if (rel == null || rel.isEmpty()) {
                throw new IOException("IMPORT_PATH_INVALID");
            }
            keep.add(rel);
        }
        Set<String> dirs = new LinkedHashSet<>();
        for (String rel : keepDirs) {
            if (rel == null || rel.isEmpty()) {
                throw new IOException("IMPORT_PATH_INVALID");
            }
            dirs.add(rel);
        }
        Files.walkFileTree(normalizedRoot, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file,
                                             BasicFileAttributes attrs)
                    throws IOException {
                if (attrs.isSymbolicLink() ||
                        Files.isSymbolicLink(file)) {
                    throw new IOException("IMPORT_TARGET_SYMLINK");
                }
                String rel = normalizedRoot.relativize(file).toString()
                        .replace('\\', '/');
                if (!keep.contains(rel)) {
                    Files.deleteIfExists(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir,
                                                      IOException exc)
                    throws IOException {
                if (exc != null) {
                    throw exc;
                }
                if (!dir.equals(normalizedRoot)) {
                    String rel = normalizedRoot.relativize(dir).toString()
                            .replace('\\', '/');
                    if (dirs.contains(rel)) {
                        return FileVisitResult.CONTINUE;
                    }
                    try {
                        Files.deleteIfExists(dir);
                    } catch (DirectoryNotEmptyException ignored) {
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file,
                                                   IOException exc)
                    throws IOException {
                throw exc;
            }
        });
    }

    private static void ensureSafeParent(Path normalizedRoot, Path target)
            throws IOException {
        Path parent = target.getParent();
        if (parent == null) {
            throw new IOException("IMPORT_TARGET_INVALID");
        }
        Path relative = normalizedRoot.relativize(parent);
        Path current = normalizedRoot;
        for (Path part : relative) {
            current = current.resolve(part.toString());
            if (Files.isSymbolicLink(current)) {
                throw new IOException("IMPORT_TARGET_SYMLINK");
            }
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isDirectory(current,
                            LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("IMPORT_TARGET_CONFLICT");
            }
            Files.createDirectories(current);
        }
    }

    public static String pendingRoot(Path stateDir) throws IOException {
        if (stateDir == null) {
            throw new IOException("IMPORT_ARGUMENT_NULL");
        }
        Path marker = stateDir.resolve(ROOT_MARKER_NAME);
        if (Files.isSymbolicLink(marker) ||
                (Files.exists(marker, LinkOption.NOFOLLOW_LINKS) &&
                 !Files.isRegularFile(marker,
                         LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("IMPORT_STATE_UNSAFE");
        }
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (Files.size(marker) > 4096) {
            throw new IOException("IMPORT_STATE_UNSAFE");
        }
        String value = new String(Files.readAllBytes(marker),
                StandardCharsets.UTF_8);
        if (!value.endsWith("\n") || value.length() > 4096 ||
                value.indexOf('\r') >= 0 || value.indexOf('\0') >= 0 ||
                value.indexOf('\n') != value.length() - 1) {
            throw new IOException("IMPORT_STATE_UNSAFE");
        }
        return value.substring(0, value.length() - 1);
    }

    public static void savePendingRoot(Path stateDir, String rootRel)
            throws IOException {
        if (stateDir == null || rootRel == null || rootRel.length() > 2048 ||
                rootRel.indexOf('\n') >= 0 || rootRel.indexOf('\r') >= 0 ||
                rootRel.indexOf('\0') >= 0) {
            throw new IOException("IMPORT_STATE_UNSAFE");
        }
        writePrivateState(stateDir.resolve(ROOT_MARKER_NAME), rootRel + "\n");
    }

    public static String pendingSource(Path stateDir) throws IOException {
        if (stateDir == null) {
            throw new IOException("IMPORT_ARGUMENT_NULL");
        }
        String source = readSourceMarker(stateDir);
        return source.isEmpty() ? null : source;
    }

    private static String readSourceMarker(Path stateDir) throws IOException {
        Path marker = stateDir.resolve(MARKER_NAME);
        if (Files.isSymbolicLink(marker) ||
                (Files.exists(marker, LinkOption.NOFOLLOW_LINKS) &&
                 !Files.isRegularFile(marker,
                         LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("IMPORT_STATE_UNSAFE");
        }
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }
        if (Files.size(marker) > 4096) {
            throw new IOException("IMPORT_STATE_UNSAFE");
        }
        String source = new String(Files.readAllBytes(marker),
                StandardCharsets.UTF_8).trim();
        if (source.isEmpty() || source.length() > 4096 ||
                source.indexOf('\n') >= 0 || source.indexOf('\r') >= 0 ||
                source.indexOf('\0') >= 0) {
            throw new IOException("IMPORT_STATE_UNSAFE");
        }
        return source;
    }

    public static void cleanup(Path importRoot, Path stateDir) {
        try {
            deleteTree(importRoot);
        } catch (IOException ignored) {
        }
        if (stateDir != null) {
            try {
                Files.deleteIfExists(stateDir.resolve(MARKER_NAME));
            } catch (IOException ignored) {
            }
            try {
                Files.deleteIfExists(stateDir.resolve(ROOT_MARKER_NAME));
            } catch (IOException ignored) {
            }
        }
    }

    private static void copyDirectory(TreeSource source, String parentDocId,
                                      Path targetDir, int depth, Limits limits,
                                      Progress progress, Listener listener)
            throws IOException {
        copyDirectoryExpected(source, parentDocId, targetDir, depth, limits,
                progress, listener, null, "");
    }

    private static void copyDirectoryExpected(TreeSource source,
                                              String parentDocId,
                                              Path targetDir, int depth,
                                              Limits limits, Progress progress,
                                              Listener listener,
                                              Snapshot expected,
                                              String parentRel)
            throws IOException {
        if (depth > limits.maxDepth) {
            throw new IOException("IMPORT_DEPTH_LIMIT");
        }
        if (listener.isCancelled()) {
            return;
        }
        List<SnapshotEntry> entries;
        try {
            entries = listSnapshotChildren(source, parentDocId, parentRel,
                    listener);
        } catch (IOException exc) {
            if ("IMPORT_CANCELLED".equals(exc.getMessage())) {
                return;
            }
            throw exc;
        }
        if (expected != null) {
            verifySnapshotListing(entries, expected, parentRel);
        }
        Path normalizedTarget = targetDir.toAbsolutePath().normalize();
        for (SnapshotEntry entry : entries) {
            if (listener.isCancelled()) {
                return;
            }
            Path child = targetDir.resolve(entry.name);
            Path normalizedChild = child.toAbsolutePath().normalize();
            if (!normalizedChild.startsWith(normalizedTarget) ||
                    normalizedChild.equals(normalizedTarget)) {
                throw new IOException("IMPORT_PATH_INVALID");
            }
            if (Files.isSymbolicLink(child)) {
                throw new IOException("IMPORT_TARGET_SYMLINK");
            }
            if (entry.directory) {
                if (Files.exists(child, LinkOption.NOFOLLOW_LINKS) &&
                        !Files.isDirectory(child,
                                LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("IMPORT_TARGET_CONFLICT");
                }
                Files.createDirectories(child);
                copyDirectoryExpected(source, entry.docId, child, depth + 1,
                        limits, progress, listener, expected, entry.rel);
            } else {
                if (progress.files + progress.skipped >= limits.maxFiles) {
                    throw new IOException("IMPORT_FILE_LIMIT");
                }
                if (progress.bytes > limits.maxBytes) {
                    throw new IOException("IMPORT_SIZE_LIMIT");
                }
                if (Files.exists(child, LinkOption.NOFOLLOW_LINKS) &&
                        !Files.isRegularFile(child,
                                LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("IMPORT_TARGET_CONFLICT");
                }
                long expectedSize = expected == null ? -1L : entry.size;
                boolean copied = importFile(source, entry.docId, child, limits,
                        progress, listener, expectedSize);
                if (copied) {
                    progress.files++;
                } else {
                    progress.skipped++;
                }
                long now = System.currentTimeMillis();
                if (now - progress.lastActivityMs > HEARTBEAT_MS) {
                    progress.lastActivityMs = now;
                    listener.heartbeat();
                }
                listener.progress(progress);
            }
        }
    }

    private static boolean importFile(TreeSource source, String docId,
                                      Path target, Limits limits,
                                      Progress progress, Listener listener,
                                      long expectedSize)
            throws IOException {
        Path parent = target.getParent();
        if (parent == null) {
            throw new IOException("IMPORT_TARGET_INVALID");
        }
        Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, ".loa-import-", ".tmp");
        boolean keep = false;
        try {
            setPermissions(tmp, "rw-------");
            MessageDigest digest = sha256Digest();
            long sourceBytes = 0;
            InputStream opened = source.open(docId);
            if (opened == null) {
                throw new IOException("IMPORT_OPEN_FAILED");
            }
            try (InputStream in = opened;
                 FileChannel channel = FileChannel.open(tmp,
                         StandardOpenOption.WRITE,
                         StandardOpenOption.TRUNCATE_EXISTING)) {
                byte[] buffer = new byte[1024 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (listener.isCancelled()) {
                        throw new IOException("IMPORT_CANCELLED");
                    }
                    if (read == 0) {
                        continue;
                    }
                    long now = System.currentTimeMillis();
                    if (now - progress.lastActivityMs > HEARTBEAT_MS) {
                        progress.lastActivityMs = now;
                        listener.heartbeat();
                    }
                    sourceBytes += read;
                    progress.bytes += read;
                    if (progress.bytes > limits.maxBytes) {
                        throw new IOException("IMPORT_SIZE_LIMIT");
                    }
                    digest.update(buffer, 0, read);
                    ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, read);
                    while (chunk.hasRemaining()) {
                        channel.write(chunk);
                    }
                }
                channel.force(true);
            }
            if (expectedSize >= 0L && sourceBytes != expectedSize) {
                throw new ChangedException("IMPORT_SOURCE_CHANGED");
            }
            byte[] sourceHash = digest.digest();
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
                    Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) &&
                    Files.size(target) == sourceBytes) {
                byte[] existingHash = hashFile(target);
                if (MessageDigest.isEqual(sourceHash, existingHash)) {
                    Files.deleteIfExists(tmp);
                    return false;
                }
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exc) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            keep = true;
            setPermissions(target, "rw-------");
            return true;
        } finally {
            if (!keep) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String validateName(String name) throws IOException {
        if (name == null || name.isEmpty() || name.length() > 255 ||
                ".".equals(name) || "..".equals(name) ||
                name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            throw new IOException("IMPORT_NAME_INVALID");
        }
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                throw new IOException("IMPORT_NAME_INVALID");
            }
        }
        return name;
    }

    private static MessageDigest sha256Digest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exc) {
            throw new IOException("SHA256_UNAVAILABLE", exc);
        }
    }

    private static byte[] hashFile(Path file) throws IOException {
        MessageDigest digest = sha256Digest();
        byte[] buffer = new byte[1024 * 1024];
        try (InputStream in = Files.newInputStream(file,
                StandardOpenOption.READ)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
        }
        return digest.digest();
    }

    private static void writePrivateState(Path path, String text)
            throws IOException {
        Path parent = path.getParent();
        if (parent == null) {
            throw new IOException("STATE_TARGET_INVALID");
        }
        Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, ".loa-state-", ".tmp");
        boolean moved = false;
        try {
            setPermissions(tmp, "rw-------");
            try (FileChannel channel = FileChannel.open(tmp,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(
                        text.getBytes(StandardCharsets.UTF_8));
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exc) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(root) ||
                !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file,
                                             BasicFileAttributes attrs)
                    throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir,
                                                      IOException exc)
                    throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void setPermissions(Path path, String mode) {
        try {
            Files.setPosixFilePermissions(path,
                    PosixFilePermissions.fromString(mode));
        } catch (UnsupportedOperationException ignored) {
        } catch (IOException ignored) {
        }
    }
}
