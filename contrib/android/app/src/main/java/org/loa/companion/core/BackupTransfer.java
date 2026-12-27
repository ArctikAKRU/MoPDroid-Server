package org.loa.companion.core;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

/**
 * Brings the backup ZIP of another device to this one, in three steps that
 * each leave the live database alone until the last: unpack and check, prepare
 * with this installation's passwords and port, exchange. The other device's
 * configuration and passwords are checked but never written. What is unpacked
 * lies outside the ordinary backups, so none of their actions can use it.
 */
public final class BackupTransfer {
    public enum Stage { NONE, UNPACKED, READY }

    /** What lies ready; survives the end of the app. */
    public static final class State {
        static final State NONE = new State(Stage.NONE, 0L, 0L, 0L);
        public final Stage stage;
        public final long accounts;
        public final long characters;
        public final long botAccounts;

        State(Stage stage, long accounts, long characters, long botAccounts) {
            this.stage = stage;
            this.accounts = accounts;
            this.characters = characters;
            this.botAccounts = botAccounts;
        }

        public String summary() {
            return count(accounts, "account") + ", " +
                    count(characters, "character") + " and " +
                    count(botAccounts, "bot account");
        }

        private static String count(long value, String name) {
            return value + " " + name + (value == 1L ? "" : "s");
        }
    }

    private static final String MANIFEST = "manifest.txt";
    private static final String COMPLETE = ".loa-backup-complete";
    private static final int MAX_MANIFEST_BYTES = 8 * 1024 * 1024;
    private static final int MAX_MARKER_BYTES = 4096;
    private static final int MAX_ENTRIES = 100000;
    private static final int MAX_DEPTH = 16;
    /** Kept free for the database engine and the rest of the phone. */
    static final long RESERVE_BYTES = 256L * 1024L * 1024L;
    /** The files themselves are at fault; trying again cannot help. */
    private static final Set<String> USELESS = new HashSet<>(Arrays.asList(
            "TRANSFER_UNSAFE_FILE", "TRANSFER_ENGINE_VERSION",
            "TRANSFER_WORLD_UNFINISHED", "TRANSFER_DATABASE_UNUSABLE",
            "TRANSFER_CONTENT_UNEXPECTED", "TRANSFER_NEWER_VERSION",
            "TRANSFER_MISSING", "WORLD_IMPORT_STATE_INVALID"));

    private BackupTransfer() {
    }

    public static Path dir(CompanionLayout layout) {
        return layout.dbDir().resolve("incoming");
    }

    public static State state(CompanionLayout layout) {
        if (layout == null) {
            return State.NONE;
        }
        Path dir = dir(layout);
        if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir.resolve("db"),
                LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(
                dir.resolve("source"), LinkOption.NOFOLLOW_LINKS)) {
            return State.NONE;
        }
        Path ready = dir.resolve("ready");
        try {
            if (Files.isRegularFile(ready, LinkOption.NOFOLLOW_LINKS) &&
                    Files.size(ready) <= MAX_MARKER_BYTES) {
                List<String> lines = Files.readAllLines(ready,
                        StandardCharsets.UTF_8);
                if (lines.contains("format=loa-transfer-ready/v1")) {
                    return new State(Stage.READY, value(lines, "accounts"),
                            value(lines, "characters"),
                            value(lines, "bot_accounts"));
                }
            }
        } catch (IOException | RuntimeException exc) {
            // It can be prepared again.
        }
        return new State(Stage.UNPACKED, 0L, 0L, 0L);
    }

    private static long value(List<String> lines, String key) {
        for (String line : lines) {
            if (line.startsWith(key + "=")) {
                return Long.parseLong(line.substring(key.length() + 1));
            }
        }
        throw new NumberFormatException(key);
    }

    /** Removes what was unpacked; never follows a link. */
    public static void discard(CompanionLayout layout) throws IOException {
        Path dir = dir(layout);
        // First: a removal that is interrupted must not look complete.
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(dir.resolve("ready"));
            Files.deleteIfExists(dir.resolve("source"));
        }
        remove(dir);
    }

    private static void remove(Path path) throws IOException {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> entries =
                         Files.newDirectoryStream(path)) {
                for (Path entry : entries) {
                    remove(entry);
                }
            }
        }
        Files.deleteIfExists(path);
    }

    /** Replaces anything unpacked before. Nothing is left if it fails. */
    public static void unpack(CompanionLayout layout, InputStream input,
                              DatabasePackage.Listener listener)
            throws IOException {
        if (layout == null || input == null || listener == null) {
            throw new IOException("TRANSFER_ARGUMENT_NULL");
        }
        unpack(layout, input, listener, dir(layout).toFile());
    }

    /** @param disk asked for the free space, a test has one of its own */
    static void unpack(CompanionLayout layout, InputStream input,
                       DatabasePackage.Listener listener, File disk)
            throws IOException {
        layout.ensureLayout();
        discard(layout);
        boolean complete = false;
        try {
            FileModes.ensurePrivateDir(dir(layout));
            new Unpacker(dir(layout), listener, disk).run(input);
            complete = true;
        } catch (IOException exc) {
            throw named(exc);
        } finally {
            if (!complete) {
                try {
                    discard(layout);
                } catch (IOException ignored) {
                    // The next attempt removes it first.
                }
            }
        }
    }

    private static IOException named(IOException exc) {
        String message = String.valueOf(exc.getMessage());
        if (message.startsWith("TRANSFER_") ||
                message.equals("IMPORT_CANCELLED")) {
            return exc;
        }
        if (exc instanceof ZipException || exc instanceof EOFException) {
            return new IOException("TRANSFER_DAMAGED", exc);
        }
        return new IOException("TRANSFER_IO_FAILED", exc);
    }

    private static final class Unpacker {
        private final Path root;
        private final DatabasePackage.Listener listener;
        private final File disk;
        private final Map<String, BackupExporter.Entry> seen = new TreeMap<>();
        private Map<String, BackupExporter.Entry> expected;
        private byte[] manifest;
        private byte[] completion;
        private long unchecked;

        Unpacker(Path root, DatabasePackage.Listener listener, File disk) {
            this.root = root;
            this.listener = listener;
            this.disk = disk;
        }

        void run(InputStream input) throws IOException {
            Counter counter = new Counter(input);
            ZipInputStream zip = new ZipInputStream(new BufferedInputStream(
                    counter, 64 * 1024), StandardCharsets.UTF_8);
            requireSpace(0L);
            ZipEntry item;
            while ((item = next(zip)) != null) {
                String name = item.getName();
                if (MANIFEST.equals(name)) {
                    manifest = small(zip, manifest, MAX_MANIFEST_BYTES);
                    readManifest();
                } else if (COMPLETE.equals(name)) {
                    completion = small(zip, completion, MAX_MARKER_BYTES);
                } else if (name.endsWith("/")) {
                    directory(name.substring(0, name.length() - 1));
                } else {
                    file(zip, name, counter);
                }
                zip.closeEntry();
            }
            finish();
        }

        private static ZipEntry next(ZipInputStream zip) throws IOException {
            try {
                return zip.getNextEntry();
            } catch (IllegalArgumentException exc) {
                throw new IOException("TRANSFER_DAMAGED", exc);
            }
        }

        private void readManifest() throws IOException {
            if (manifest == null) {
                return;
            }
            try {
                expected = BackupExporter.parseManifest(new String(manifest,
                        StandardCharsets.UTF_8));
            } catch (IOException exc) {
                throw new IOException("TRANSFER_DAMAGED", exc);
            }
            long needed = 0L;
            for (Map.Entry<String, BackupExporter.Entry> item :
                    expected.entrySet()) {
                needed += item.getKey().startsWith("db/") &&
                        !seen.containsKey(item.getKey()) ?
                        item.getValue().size : 0L;
                if (needed < 0L) {
                    throw new IOException("TRANSFER_DAMAGED");
                }
            }
            requireSpace(needed);
        }

        private void requireSpace(long bytes) throws IOException {
            long free;
            try {
                free = ExtractionStorage.measuredSpace(disk);
            } catch (IOException exc) {
                throw new IOException("TRANSFER_STORAGE_UNKNOWN", exc);
            }
            if (free - RESERVE_BYTES < bytes) {
                throw new IOException("TRANSFER_STORAGE_LOW");
            }
        }

        private void requireName(String name) throws IOException {
            // A server database package or any other ZIP ends here.
            if (!BackupExporter.validRelPath(name) ||
                    name.split("/", -1).length > MAX_DEPTH ||
                    name.indexOf('\0') >= 0) {
                throw new IOException("TRANSFER_NOT_A_BACKUP");
            }
            if (seen.size() >= MAX_ENTRIES || (expected != null &&
                    !expected.containsKey(name))) {
                throw new IOException("TRANSFER_DAMAGED");
            }
        }

        private void directory(String name) throws IOException {
            requireName(name);
            BackupExporter.Entry before = seen.put(name,
                    new BackupExporter.Entry(true, "-", 0L));
            if (before != null && !before.directory) {
                throw new IOException("TRANSFER_DAMAGED");
            }
            if (before == null) {
                int slash = name.lastIndexOf('/');
                if (slash > 0) {
                    directory(name.substring(0, slash));
                }
                if (isData(name)) {
                    FileModes.ensurePrivateDir(root.resolve(name));
                }
            }
        }

        private static boolean isData(String name) {
            return name.equals("db") || name.startsWith("db/");
        }

        private void file(InputStream in, String name, Counter counter)
                throws IOException {
            requireName(name);
            int slash = name.lastIndexOf('/');
            if (slash < 0 || seen.containsKey(name)) {
                throw new IOException("TRANSFER_DAMAGED");
            }
            directory(name.substring(0, slash));
            long limit = expected == null ? Long.MAX_VALUE :
                    expected.get(name).size;
            MessageDigest digest = sha256();
            long size = 0L;
            // The other device's configuration and passwords are only read.
            try (OutputStream out = isData(name) ? Files.newOutputStream(
                    create(root.resolve(name)), StandardOpenOption.WRITE) :
                    null) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    listener.read(counter.count);
                    size += read;
                    if (size > limit) {
                        throw new IOException("TRANSFER_DAMAGED");
                    }
                    unchecked += read;
                    if (expected == null && unchecked > RESERVE_BYTES / 4) {
                        requireSpace(0L);
                        unchecked = 0L;
                    }
                    digest.update(buffer, 0, read);
                    if (out != null) {
                        out.write(buffer, 0, read);
                    }
                }
            }
            seen.put(name, new BackupExporter.Entry(false, hex(digest), size));
        }

        private static Path create(Path path) throws IOException {
            return Files.createFile(path, PosixFilePermissions.asFileAttribute(
                    FileModes.MODE_0600));
        }

        private void finish() throws IOException {
            if (manifest == null || completion == null) {
                throw new IOException(seen.isEmpty() ?
                        "TRANSFER_NOT_A_BACKUP" : "TRANSFER_DAMAGED");
            }
            String marker = new String(completion, StandardCharsets.UTF_8);
            MessageDigest digest = sha256();
            digest.update(manifest);
            String sha256 = hex(digest);
            if (!BackupCatalog.completionValid(marker, sha256)) {
                throw new IOException(marker.contains(sha256) ?
                        "TRANSFER_ENGINE_VERSION" : "TRANSFER_DAMAGED");
            }
            if (!expected.keySet().equals(seen.keySet())) {
                throw new IOException("TRANSFER_DAMAGED");
            }
            long bytes = 0L;
            for (Map.Entry<String, BackupExporter.Entry> item :
                    expected.entrySet()) {
                BackupExporter.Entry have = seen.get(item.getKey());
                BackupExporter.Entry want = item.getValue();
                if (have.directory != want.directory ||
                        have.size != want.size ||
                        !have.sha256.equalsIgnoreCase(want.sha256)) {
                    throw new IOException("TRANSFER_DAMAGED");
                }
                bytes += isData(item.getKey()) ? have.size : 0L;
            }
            for (String required : BackupCatalog.REQUIRED_FILES) {
                if (!expected.containsKey(required)) {
                    throw new IOException("TRANSFER_DAMAGED");
                }
            }
            FileModes.writeAtomic(root.resolve("source"),
                    "format=loa-transfer-source/v1\nmanifest_sha256=" +
                            sha256 + "\nbytes=" + bytes + "\n");
        }

        private static byte[] small(InputStream in, byte[] before, int limit)
                throws IOException {
            byte[] out = new byte[limit + 1];
            int size = 0;
            int read;
            while (size <= limit && (read = in.read(out, size,
                    out.length - size)) >= 0) {
                size += read;
            }
            if (before != null || size > limit) {
                throw new IOException("TRANSFER_DAMAGED");
            }
            return Arrays.copyOf(out, size);
        }

        private static MessageDigest sha256() throws IOException {
            try {
                return MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException exc) {
                throw new IOException("TRANSFER_IO_FAILED", exc);
            }
        }

        private static String hex(MessageDigest digest) {
            return String.format("%064x", new BigInteger(1, digest.digest()));
        }
    }

    private static final class Counter extends FilterInputStream {
        private long count;

        Counter(InputStream input) {
            super(input);
        }

        @Override
        public int read() throws IOException {
            int value = in.read();
            count += value < 0 ? 0 : 1;
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length)
                throws IOException {
            int read = in.read(bytes, offset, length);
            count += Math.max(0, read);
            return read;
        }
    }

    /**
     * Gives the unpacked database this installation's passwords and port, and
     * proves that the engine can use it. May be repeated.
     */
    public static State prepare(CompanionLayout layout, Path nativeLibDir,
                                int worldPort) throws IOException {
        HelperRunner.Result result = CompanionOperations.adoptTransfer(layout,
                nativeLibDir, dir(layout), worldPort);
        if (!result.ok() ||
                !result.stdout.contains("COMPANION_DB_TRANSFER_OK")) {
            String code = result.errorCode();
            if (USELESS.contains(code)) {
                discard(layout);
            }
            throw new IOException(code.isEmpty() ? "TRANSFER_FAILED " +
                    result.redactedSummary() : code);
        }
        State state = state(layout);
        if (state.stage != Stage.READY) {
            throw new IOException("TRANSFER_FAILED");
        }
        return state;
    }

    /**
     * Makes a backup of this device and then replaces its accounts and
     * characters. Returns the name of that backup.
     */
    public static String install(CompanionLayout layout, Path nativeLibDir,
                                 int worldPort, String backupName,
                                 Runnable exchanging) throws IOException {
        if (state(layout).stage != Stage.READY) {
            throw new IOException("TRANSFER_MISSING");
        }
        Path helper = nativeLibDir.resolve("libcompanion_backup.so");
        HelperRunner.Result saved = CompanionOperations.backup(helper, layout,
                backupName);
        if (!saved.ok() || !saved.stdout.contains("COMPANION_BACKUP_OK")) {
            String code = saved.errorCode();
            throw new IOException(code.isEmpty() ? "BACKUP_FAILED " +
                    saved.redactedSummary() : code);
        }
        exchanging.run();
        HelperRunner.Result result = CompanionOperations.installTransfer(
                helper, layout, dir(layout));
        if ("TRANSFER_STALE".equals(result.errorCode())) {
            // The port or the passwords have changed since it was prepared.
            prepare(layout, nativeLibDir, worldPort);
            result = CompanionOperations.installTransfer(helper, layout,
                    dir(layout));
        }
        if (!result.ok() || !result.stdout.contains("COMPANION_TRANSFER_OK")) {
            String code = result.errorCode();
            throw new IOException(code.isEmpty() ? "TRANSFER_FAILED " +
                    result.redactedSummary() : code);
        }
        return backupName;
    }
}
