package org.loa.companion.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Copies the installed game data, and nothing else, into a folder the owner
 * chooses, for another app or phone. Every file is compared with the
 * manifest when it is read and again after it was written. The installed
 * data is only read. The importing app compares with the same list.
 */
public final class GameDataExport {
    /** In the copied folder, next to dbc, maps, vmaps, mmaps and cameras. */
    static final String LIST = "game-data-manifest.json";
    /** There from the first to the last moment; the import refuses it. */
    static final String UNFINISHED = "COPY-NOT-FINISHED.txt";
    private static final long SPARE_BYTES = 128L * 1024L * 1024L;
    private static final int MAX_LIST_BYTES = 64 * 1024 * 1024;

    /** The chosen folder; ids are what children() gives. */
    public interface Target extends SafImport.TreeSource {
        String root();

        /** Creates it under exactly this name or fails. */
        String create(String parent, String name, boolean folder)
                throws IOException;

        OutputStream write(String file) throws IOException;

        void delete(String file) throws IOException;

        /** Free space where this file is, or -1 if that is unknown. */
        long freeBytes(String file);
    }

    public interface Listener {
        boolean cancelled();

        /** Bytes written plus bytes read back. */
        void progress(long done, long total);
    }

    public static final class Result {
        public final String folder;
        public final int files;
        public final long bytes;

        Result(String folder, int files, long bytes) {
            this.folder = folder;
            this.files = files;
            this.bytes = bytes;
        }
    }

    private static final class Meter {
        final Listener listener;
        final long total;
        long done;

        Meter(Listener listener, long total) {
            this.listener = listener;
            this.total = total;
        }

        void add(long bytes) throws IOException {
            done += bytes;
            if (listener.cancelled()) {
                throw new IOException("IMPORT_CANCELLED");
            }
            listener.progress(done, total);
        }
    }

    private GameDataExport() {
    }

    /** A copy that was interrupted goes on in the same chosen folder. */
    public static Result run(CompanionLayout layout, Target target,
                             Listener listener) throws IOException {
        layout.ensureLayout();
        try (ExtractionLock lease =
                     ExtractionLock.acquire(layout.extractionWorkDir())) {
            GameDataManifest.Stored manifest =
                    GameDataManifest.read(layout.gameManifest());
            if (!manifest.sha256.equals(
                    CompanionOperations.stagedMarkerDigest(layout))) {
                throw new IOException("GAME_DATA_MARKER_INVALID");
            }
            return copy(layout.gameDataDir(), manifest, target, listener);
        }
    }

    private static Result copy(Path data, GameDataManifest.Stored manifest,
                               Target target, Listener listener)
            throws IOException {
        String name = "MoPDroid game data " + manifest.locale + " " +
                manifest.sha256.substring(0, 8);
        String root = folder(target, target.root(),
                children(target, target.root()), name);
        Map<String, SafImport.Doc> top = children(target, root);
        SafImport.Doc list = top.remove(LIST);
        SafImport.Doc mark = top.remove(UNFINISHED);
        String unfinished = mark != null ? mark.id :
                target.create(root, UNFINISHED, false);
        write(target, unfinished, ("This copy is not complete. Choose the " +
                "same folder in the app again to continue.\n").getBytes(
                StandardCharsets.UTF_8));
        if (list != null) {
            target.delete(list.id);
        }

        // Folders first; what an earlier try copied is found on the way.
        TreeMap<String, String> folders = new TreeMap<>();
        Map<String, SafImport.Doc> present = new HashMap<>();
        for (String required : GameDataManifest.REQUIRED_ROOTS) {
            open(target, root, top, required, required, folders, present);
        }
        for (GameDataManifest.FileEntry entry : manifest.files()) {
            for (int slash = entry.path.indexOf('/'); slash >= 0;
                 slash = entry.path.indexOf('/', slash + 1)) {
                String rel = entry.path.substring(0, slash);
                if (!folders.containsKey(rel)) {
                    int last = rel.lastIndexOf('/');
                    folders.put(rel, target.create(
                            folders.get(rel.substring(0, last)),
                            rel.substring(last + 1), true));
                }
            }
        }
        if (!top.isEmpty()) {
            throw new IOException("EXPORT_UNEXPECTED_FILE " +
                    top.keySet().iterator().next());
        }
        long bytes = 0L;
        long missing = 0L;
        for (GameDataManifest.FileEntry entry : manifest.files()) {
            SafImport.Doc doc = present.get(entry.path);
            bytes += entry.size;
            if (doc == null || doc.size != entry.size) {
                missing += entry.size;
            }
        }
        for (String rel : present.keySet()) {
            if (manifest.entry(rel) == null) {
                throw new IOException("EXPORT_UNEXPECTED_FILE " + rel);
            }
        }
        long free = target.freeBytes(unfinished);
        if (free >= 0L && free < missing + SPARE_BYTES) {
            throw new IOException("EXPORT_STORAGE_LOW " +
                    ExtractionStorage.figures(missing + SPARE_BYTES, free));
        }
        Meter meter = new Meter(listener, bytes * 2L);
        for (GameDataManifest.FileEntry entry : manifest.files()) {
            SafImport.Doc doc = present.get(entry.path);
            if (doc != null && doc.size == entry.size) {
                if (matches(target, doc.id, entry, meter, 0)) {
                    meter.add(entry.size * 2L);
                    continue;
                }
            }
            if (doc != null) {
                target.delete(doc.id);
            }
            int last = entry.path.lastIndexOf('/');
            String file = target.create(
                    folders.get(entry.path.substring(0, last)),
                    entry.path.substring(last + 1), false);
            send(data.resolve(entry.path), entry, target, file, meter);
            if (!matches(target, file, entry, meter, 1)) {
                throw new IOException("EXPORT_VERIFY_FAILED " + entry.path);
            }
        }
        String written = target.create(root, LIST, false);
        write(target, written, (manifest.canonicalJson + "\n").getBytes(
                StandardCharsets.UTF_8));
        compare(GameDataManifest.parse(new String(text(target, written),
                StandardCharsets.UTF_8)), manifest);
        target.delete(unfinished);
        return new Result(name, manifest.fileCount, bytes);
    }

    private static void open(Target target, String parent,
                             Map<String, SafImport.Doc> siblings, String name,
                             String rel, Map<String, String> folders,
                             Map<String, SafImport.Doc> present)
            throws IOException {
        String id = folder(target, parent, siblings, name);
        siblings.remove(name);
        folders.put(rel, id);
        Map<String, SafImport.Doc> inside = children(target, id);
        for (SafImport.Doc doc : inside.values().toArray(
                new SafImport.Doc[0])) {
            if (SafImport.MIME_TYPE_DIRECTORY.equals(doc.mime)) {
                open(target, id, inside, doc.name, rel + "/" + doc.name,
                        folders, present);
            } else {
                present.put(rel + "/" + doc.name, doc);
            }
        }
    }

    private static String folder(Target target, String parent,
                                 Map<String, SafImport.Doc> siblings,
                                 String name) throws IOException {
        SafImport.Doc found = siblings.get(name);
        if (found == null) {
            return target.create(parent, name, true);
        }
        if (!SafImport.MIME_TYPE_DIRECTORY.equals(found.mime)) {
            throw new IOException("EXPORT_UNEXPECTED_FILE " + name);
        }
        return found.id;
    }

    private static Map<String, SafImport.Doc> children(
            SafImport.TreeSource source, String folder) throws IOException {
        List<SafImport.Doc> docs = source.children(folder);
        if (docs == null) {
            throw new IOException("IMPORT_QUERY_FAILED");
        }
        Map<String, SafImport.Doc> named = new TreeMap<>();
        for (SafImport.Doc doc : docs) {
            if (doc == null || doc.id == null || doc.name == null ||
                    named.put(doc.name, doc) != null) {
                throw new IOException("IMPORT_QUERY_FAILED");
            }
        }
        return named;
    }

    private static void write(Target target, String file, byte[] content)
            throws IOException {
        try (OutputStream out = target.write(file)) {
            out.write(content);
        }
    }

    private static void send(Path from, GameDataManifest.FileEntry entry,
                             Target target, String file, Meter meter)
            throws IOException {
        if (Files.isSymbolicLink(from) || !Files.isRegularFile(from,
                LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("GAME_DATA_UNSAFE " + entry.path);
        }
        MessageDigest digest = sha256();
        long size = 0L;
        try (InputStream in = Files.newInputStream(from,
                LinkOption.NOFOLLOW_LINKS);
             OutputStream out = target.write(file)) {
            byte[] buffer = new byte[256 * 1024];
            for (int read = in.read(buffer); read >= 0;
                 read = in.read(buffer)) {
                digest.update(buffer, 0, read);
                out.write(buffer, 0, read);
                size += read;
                meter.add(read);
            }
        }
        if (size != entry.size || !hex(digest).equals(entry.sha256)) {
            throw new IOException("GAME_DATA_HASH_MISMATCH " + entry.path);
        }
    }

    private static boolean matches(Target target, String file,
                                   GameDataManifest.FileEntry entry,
                                   Meter meter, int counted)
            throws IOException {
        MessageDigest digest = sha256();
        long size = 0L;
        try (InputStream in = target.open(file)) {
            byte[] buffer = new byte[256 * 1024];
            for (int read = in.read(buffer); read >= 0;
                 read = in.read(buffer)) {
                digest.update(buffer, 0, read);
                size += read;
                if (size > entry.size) {
                    break;
                }
                meter.add((long) read * counted);
            }
        }
        return size == entry.size && hex(digest).equals(entry.sha256);
    }

    /** Before an import: a copy that was never finished is refused. */
    public static void requireFinished(SafImport.TreeSource source,
                                       String root) throws IOException {
        if (children(source, root).containsKey(UNFINISHED)) {
            throw new IOException("IMPORT_COPY_NOT_FINISHED");
        }
    }

    /**
     * Keeps the list of the copy for the comparison after the import, when
     * the folder may be gone. A folder without a list leaves no file.
     */
    public static void keepList(SafImport.TreeSource source, String root,
                                Path kept) throws IOException {
        SafImport.Doc list = children(source, root).get(LIST);
        FileModes.requireNotSymlink(kept);
        if (list == null) {
            Files.deleteIfExists(kept);
        } else {
            FileModes.writeAtomic(kept, text(source, list.id));
        }
    }

    /** What arrived has to be what was sent, file by file. */
    public static void requireSame(Path kept,
                                   GameDataManifest.Result arrived)
            throws IOException {
        if (Files.exists(kept, LinkOption.NOFOLLOW_LINKS)) {
            compare(GameDataManifest.read(kept), GameDataManifest.parse(
                    arrived.canonicalJson));
        }
    }

    private static byte[] text(SafImport.TreeSource source, String file)
            throws IOException {
        java.io.ByteArrayOutputStream text =
                new java.io.ByteArrayOutputStream();
        try (InputStream in = source.open(file)) {
            byte[] buffer = new byte[64 * 1024];
            for (int read = in.read(buffer); read >= 0;
                 read = in.read(buffer)) {
                text.write(buffer, 0, read);
                if (text.size() > MAX_LIST_BYTES) {
                    throw new IOException("IMPORT_COPY_LIST_INVALID");
                }
            }
        }
        return text.toByteArray();
    }

    private static void compare(GameDataManifest.Stored sent,
                                GameDataManifest.Stored arrived)
            throws IOException {
        int same = 0;
        for (GameDataManifest.FileEntry entry : arrived.files()) {
            GameDataManifest.FileEntry wanted = sent.entry(entry.path);
            if (wanted == null || wanted.size != entry.size ||
                    !wanted.sha256.equals(entry.sha256)) {
                throw new IOException("IMPORT_SOURCE_CHANGED differs from " +
                        "the list in the folder: " + entry.path);
            }
            same++;
        }
        if (same != sent.fileCount) {
            throw new IOException("IMPORT_SOURCE_CHANGED files=" + same +
                    " listed=" + sent.fileCount);
        }
    }

    private static MessageDigest sha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exc) {
            throw new IOException("SHA256_UNAVAILABLE", exc);
        }
    }

    private static String hex(MessageDigest digest) {
        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest.digest()) {
            hex.append(String.format(Locale.US, "%02x", value));
        }
        return hex.toString();
    }
}
