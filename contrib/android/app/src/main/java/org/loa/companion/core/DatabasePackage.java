package org.loa.companion.core;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

public final class DatabasePackage {
    public static final long MAX_BYTES = 2L * 1024L * 1024L * 1024L;
    public static final String WORLD_SQL_NAME = "world-import.sql";
    private static final Set<String> ALLOWED = new HashSet<>(Arrays.asList(
            "world.sql", "auth.sql", "characters.sql", "playerbots.sql"));

    private static final String TEMP_PREFIX = ".world-sql.";
    private static final String TEMP_SUFFIX = ".tmp";

    /** Told the bytes read from the package so far; throwing stops. */
    public interface Listener {
        void read(long packageBytes) throws IOException;
    }

    private static final class CountingStream extends FilterInputStream {
        private long count;

        CountingStream(InputStream input) {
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

    private DatabasePackage() {
    }

    /**
     * Partial files of an earlier attempt that was killed, up to 2 GiB each.
     * The caller makes sure that no other import runs. A complete one stays
     * until the new one replaces it: an unfinished import can go on with it.
     */
    private static void removeLeftovers(Path dir) throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir,
                TEMP_PREFIX + "*" + TEMP_SUFFIX)) {
            for (Path entry : entries) {
                if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(entry);
                }
            }
        }
    }

    public static Path extractWorldSql(InputStream input, Path destDir,
                                       Listener listener)
            throws IOException {
        return extractWorldSql(input, destDir, listener, "");
    }

    /** With a checksum, any other world.sql is refused before it is kept. */
    static Path extractWorldSql(InputStream input, Path destDir,
                                Listener listener, String worldSha256)
            throws IOException {
        if (input == null || destDir == null) {
            throw new IOException("DB_PACKAGE_ARGUMENT_NULL");
        }
        Path dir = destDir.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(dir)) {
            throw new IOException("DB_PACKAGE_DIR_UNSAFE");
        }
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("DB_PACKAGE_DIR_UNSAFE");
        }
        FileModes.ensurePrivateDir(dir);
        Path target = dir.resolve(WORLD_SQL_NAME);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
                (Files.isSymbolicLink(target) ||
                        !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("DB_PACKAGE_DIR_UNSAFE");
        }
        Path temp = null;
        FileChannel worldOut = null;
        boolean published = false;
        try {
            removeLeftovers(dir);
            temp = Files.createTempFile(dir, TEMP_PREFIX, TEMP_SUFFIX,
                    PosixFilePermissions.asFileAttribute(
                            FileModes.MODE_0600));
            FileModes.setMode(temp, FileModes.MODE_0600);
            CountingStream counted = new CountingStream(input);
            ZipInputStream zip = new ZipInputStream(new BufferedInputStream(
                    counted, 64 * 1024), StandardCharsets.UTF_8);
            Set<String> seen = new HashSet<>();
            long total = 0;
            long worldBytes = 0;
            int entries = 0;
            byte[] buffer = new byte[64 * 1024];
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            while (true) {
                ZipEntry entry;
                try {
                    entry = zip.getNextEntry();
                } catch (ZipException exc) {
                    throw new IOException("DB_PACKAGE_READ_FAILED", exc);
                } catch (IllegalArgumentException exc) {
                    throw new IOException("DB_PACKAGE_ENTRY_INVALID", exc);
                }
                if (entry == null) {
                    break;
                }
                entries++;
                String name = entry.getName();
                if (name == null || name.isEmpty() || entry.isDirectory() ||
                        name.endsWith("/") || !ALLOWED.contains(name)) {
                    throw new IOException("DB_PACKAGE_ENTRY_INVALID");
                }
                if (!seen.add(name)) {
                    throw new IOException("DB_PACKAGE_DUPLICATE");
                }
                long declared = entry.getSize();
                if (declared > MAX_BYTES) {
                    throw new IOException("DB_PACKAGE_TOO_LARGE");
                }
                boolean isWorld = "world.sql".equals(name);
                if (isWorld) {
                    worldOut = FileChannel.open(temp,
                            StandardOpenOption.WRITE,
                            StandardOpenOption.TRUNCATE_EXISTING);
                    FileModes.setMode(temp, FileModes.MODE_0600);
                }
                long entryBytes = 0;
                while (true) {
                    if (listener != null) {
                        listener.read(counted.count);
                    }
                    int read;
                    try {
                        read = zip.read(buffer);
                    } catch (ZipException exc) {
                        throw new IOException("DB_PACKAGE_READ_FAILED", exc);
                    } catch (IOException exc) {
                        throw new IOException("DB_PACKAGE_READ_FAILED", exc);
                    }
                    if (read < 0) {
                        break;
                    }
                    entryBytes += read;
                    total += read;
                    if (entryBytes > MAX_BYTES || total > MAX_BYTES) {
                        throw new IOException("DB_PACKAGE_TOO_LARGE");
                    }
                    if (isWorld) {
                        digest.update(buffer, 0, read);
                        ByteBuffer data = ByteBuffer.wrap(buffer, 0, read);
                        while (data.hasRemaining()) {
                            try {
                                worldOut.write(data);
                            } catch (IOException exc) {
                                throw new IOException(
                                        "DB_PACKAGE_WRITE_FAILED", exc);
                            }
                        }
                    }
                }
                if (isWorld) {
                    worldBytes = entryBytes;
                    worldOut.force(true);
                    worldOut.close();
                    worldOut = null;
                }
                try {
                    zip.closeEntry();
                } catch (ZipException exc) {
                    throw new IOException("DB_PACKAGE_READ_FAILED", exc);
                } catch (IOException exc) {
                    throw new IOException("DB_PACKAGE_READ_FAILED", exc);
                }
            }
            if (entries == 0) {
                throw new IOException("DB_PACKAGE_EMPTY");
            }
            if (!seen.contains("world.sql")) {
                throw new IOException("DB_PACKAGE_WORLD_MISSING");
            }
            if (worldBytes == 0) {
                throw new IOException("DB_PACKAGE_WORLD_EMPTY");
            }
            if (!worldSha256.isEmpty() && !worldSha256.equals(String.format(
                    "%064x", new BigInteger(1, digest.digest())))) {
                throw new IOException("DB_PACKAGE_CHECKSUM");
            }
            FileModes.requireNotSymlink(target);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exc) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            published = true;
            FileModes.setMode(target, FileModes.MODE_0600);
            FileModes.fsyncDir(dir);
            return target;
        } catch (NoSuchAlgorithmException exc) {
            throw new IOException("DB_PACKAGE_IO_FAILED", exc);
        } catch (IOException exc) {
            String message = exc.getMessage();
            if (message != null && (message.startsWith("DB_PACKAGE_") ||
                    message.equals("IMPORT_CANCELLED"))) {
                throw exc;
            }
            throw new IOException("DB_PACKAGE_IO_FAILED", exc);
        } finally {
            if (worldOut != null) {
                try {
                    worldOut.close();
                } catch (IOException ignored) {
                }
            }
            if (!published && temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                }
            }
        }
    }
}
