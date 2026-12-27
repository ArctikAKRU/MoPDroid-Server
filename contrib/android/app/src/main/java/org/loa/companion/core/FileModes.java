package org.loa.companion.core;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

final class FileModes {
    static final Set<PosixFilePermission> MODE_0600 =
            PosixFilePermissions.fromString("rw-------");
    static final Set<PosixFilePermission> MODE_0700 =
            PosixFilePermissions.fromString("rwx------");

    private FileModes() {
    }

    static void requireNotSymlink(Path path) throws IOException {
        if (Files.isSymbolicLink(path)) {
            throw new IOException("SYMLINK_REJECTED " + path);
        }
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("UNSAFE_FILE_TYPE " + path);
        }
    }

    static void setMode(Path path, Set<PosixFilePermission> mode) throws IOException {
        try {
            Files.setPosixFilePermissions(path, mode);
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX test hosts cannot enforce modes; callers never weaken checks.
        }
    }

    static void ensurePrivateDir(Path path) throws IOException {
        requireNotSymlink(path);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(path);
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("NOT_DIRECTORY " + path);
        }
        setMode(path, MODE_0700);
    }

    static void writeAtomic(Path path, String text) throws IOException {
        writeAtomic(path, text.getBytes(StandardCharsets.UTF_8));
    }

    static void writeAtomic(Path path, byte[] data) throws IOException {
        Path parent = path.getParent();
        if (parent == null) {
            throw new IOException("NO_PARENT " + path);
        }
        Files.createDirectories(parent);
        requireNotSymlink(path);
        Path tmp = Files.createTempFile(parent, ".tmp-", ".tmp",
                PosixFilePermissions.asFileAttribute(MODE_0600));
        boolean published = false;
        try {
            setMode(tmp, MODE_0600);
            try (FileChannel channel = FileChannel.open(tmp,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                java.nio.ByteBuffer left = java.nio.ByteBuffer.wrap(data);
                while (left.hasRemaining()) {
                    // A full disk takes a part first and only then fails.
                    channel.write(left);
                }
                channel.force(true);
            }
            try {
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
                published = true;
            } catch (AtomicMoveNotSupportedException exc) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
                published = true;
            }
            setMode(path, MODE_0600);
            fsyncDir(parent);
        } finally {
            if (!published) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // Best-effort cleanup; original failure is more useful.
                }
            }
        }
    }

    static void fsyncDir(Path dir) {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Directory fsync is best-effort across filesystems.
        }
    }
}
