package org.loa.companion.core;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;

/** Bounded free-space checks for resumable on-phone extraction. */
public final class ExtractionStorage {
    public static final long MIN_FREE_BYTES = 256L * 1024L * 1024L;
    /**
     * A complete generated set, rounded up. Measured on one: 39,213 files with
     * 6,252,452,645 bytes, at most 161 MB more in whole blocks. Nearly all of
     * it is maps, which are the same in every language.
     */
    public static final long GENERATED_SET_BYTES = 6_500_000_000L;
    private static final long BLOCK_BYTES = 4096L;

    private ExtractionStorage() {
    }

    public static long usableSpace(Path path) throws IOException {
        if (path == null) {
            throw new IOException("EXTRACTION_STORAGE_UNKNOWN");
        }
        try {
            Path target = path.toAbsolutePath().normalize();
            while (target != null &&
                    !Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                target = target.getParent();
            }
            if (target == null) {
                throw new IOException("EXTRACTION_STORAGE_UNKNOWN");
            }
            return target.toFile().getUsableSpace();
        } catch (RuntimeException exc) {
            throw new IOException("EXTRACTION_STORAGE_UNKNOWN", exc);
        }
    }

    /**
     * For a caller that has to tell a full disk from no answer, which File
     * both reports as 0: only a storage without any size has not answered.
     * Files.getFileStore would throw instead, but Android refuses it for
     * every path.
     */
    public static long measuredSpace(File folder) throws IOException {
        try {
            long free = folder.getUsableSpace();
            if (free > 0L || (free == 0L && folder.getTotalSpace() > 0L)) {
                return free;
            }
        } catch (RuntimeException exc) {
            throw new IOException("EXTRACTION_STORAGE_UNKNOWN", exc);
        }
        throw new IOException("EXTRACTION_STORAGE_UNKNOWN");
    }

    public static void requireFree(long usableBytes, String stage)
            throws IOException {
        if (usableBytes < MIN_FREE_BYTES) {
            String suffix = stage == null || stage.trim().isEmpty() ?
                    "" : " stage=" + stage.trim();
            throw new IOException("EXTRACTION_STORAGE_LOW" + suffix);
        }
    }

    public static void check(Path path, String stage) throws IOException {
        requireFree(usableSpace(path), stage);
    }

    public static void requireSpace(long usableBytes, long requiredBytes,
                                    String stage) throws IOException {
        if (requiredBytes < 0L) {
            throw new IOException("EXTRACTION_STORAGE_UNKNOWN");
        }
        if (requiredBytes > Long.MAX_VALUE - MIN_FREE_BYTES) {
            throw new IOException("EXTRACTION_STORAGE_LOW" + stageSuffix(stage));
        }
        long needed = requiredBytes + MIN_FREE_BYTES;
        if (usableBytes < needed) {
            throw new IOException("EXTRACTION_STORAGE_LOW" +
                    stageSuffix(stage) + " required=" + needed);
        }
    }

    /**
     * An import holds the set twice until it is published: the copy from the
     * chosen folder and the checked one. Unknown sizes are not refused.
     */
    public static void requireImport(long freeBytes, long setBytes,
                                     long copiedBytes) throws IOException {
        if (freeBytes < 0L || setBytes < 0L) {
            return;
        }
        long needed = setBytes + Math.max(0L, setBytes -
                Math.max(0L, copiedBytes)) + MIN_FREE_BYTES;
        if (freeBytes < needed) {
            throw new IOException("IMPORT_LOW_SPACE " +
                    figures(needed, freeBytes));
        }
    }

    /** ImportFeedback.report shows this part of a message. */
    static String figures(long needed, long free) {
        return ExtractionProgress.formatBytes(needed) + " needed, " +
                ExtractionProgress.formatBytes(free) + " free";
    }

    public static long treeBytes(Path root) throws IOException {
        if (root == null) {
            throw new IOException("EXTRACTION_STORAGE_UNKNOWN");
        }
        final Path start = root.toAbsolutePath().normalize();
        try {
            if (Files.isSymbolicLink(start)) {
                throw new IOException("EXTRACTION_STORAGE_UNSAFE");
            }
            if (!Files.exists(start, LinkOption.NOFOLLOW_LINKS)) {
                return 0L;
            }
            if (!Files.isDirectory(start, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("EXTRACTION_STORAGE_UNSAFE");
            }
            final long[] total = new long[]{0L};
            Files.walkFileTree(start, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(
                        Path dir, BasicFileAttributes attrs)
                        throws IOException {
                    if (attrs.isSymbolicLink() || Files.isSymbolicLink(dir)) {
                        throw new IOException("EXTRACTION_STORAGE_UNSAFE");
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file,
                                                 BasicFileAttributes attrs)
                        throws IOException {
                    if (attrs.isSymbolicLink() || Files.isSymbolicLink(file) ||
                            !attrs.isRegularFile()) {
                        throw new IOException("EXTRACTION_STORAGE_UNSAFE");
                    }
                    long size = attrs.size();
                    long rounded = 0L;
                    if (size > 0L) {
                        if (size > Long.MAX_VALUE - (BLOCK_BYTES - 1L)) {
                            throw new IOException(
                                    "EXTRACTION_STORAGE_UNKNOWN");
                        }
                        rounded = ((size + BLOCK_BYTES - 1L) /
                                BLOCK_BYTES) * BLOCK_BYTES;
                    }
                    if (total[0] > Long.MAX_VALUE - rounded) {
                        throw new IOException("EXTRACTION_STORAGE_UNKNOWN");
                    }
                    total[0] += rounded;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file,
                                                       IOException exc)
                        throws IOException {
                    throw exc;
                }
            });
            return total[0];
        } catch (IOException exc) {
            if (exc.getMessage() != null &&
                    exc.getMessage().startsWith("EXTRACTION_STORAGE_")) {
                throw exc;
            }
            throw new IOException("EXTRACTION_STORAGE_UNKNOWN", exc);
        } catch (RuntimeException exc) {
            throw new IOException("EXTRACTION_STORAGE_UNKNOWN", exc);
        }
    }

    private static String stageSuffix(String stage) {
        return stage == null || stage.trim().isEmpty() ?
                "" : " stage=" + stage.trim();
    }
}
