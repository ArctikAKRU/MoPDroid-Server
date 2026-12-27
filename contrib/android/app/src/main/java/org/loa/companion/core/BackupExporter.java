package org.loa.companion.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Streams a verified offline backup tree into a portable ZIP archive. */
public final class BackupExporter {
    private static final int MAX_MANIFEST_BYTES = 8 * 1024 * 1024;
    private static final int MAX_MARKER_BYTES = 4096;

    static final class Entry {
        final boolean directory;
        final String sha256;
        final long size;

        Entry(boolean directory, String sha256, long size) {
            this.directory = directory;
            this.sha256 = sha256;
            this.size = size;
        }
    }

    private BackupExporter() {
    }

    public static void export(CompanionLayout layout, String name,
                              OutputStream destination) throws IOException {
        if (destination == null) {
            throw new IOException("EXPORT_OUTPUT_NULL");
        }
        BackupCatalog.Entry catalog = BackupCatalog.inspect(layout, name);
        if (!catalog.usable) {
            throw new IOException(catalog.reason.isEmpty() ?
                    "BACKUP_UNUSABLE" : catalog.reason);
        }
        Path backups = layout.dbBackupsDir().toAbsolutePath().normalize();
        Path dir = backups.resolve(name).normalize();
        if (!dir.startsWith(backups) || dir.equals(backups)) {
            throw new IOException("BACKUP_DIR");
        }
        byte[] manifestBytes = readBounded(dir.resolve("manifest.txt"),
                MAX_MANIFEST_BYTES);
        byte[] completionBytes = readBounded(
                dir.resolve(".loa-backup-complete"), MAX_MARKER_BYTES);
        if (manifestBytes == null || completionBytes == null) {
            throw new IOException("BACKUP_TAMPERED");
        }
        TreeMap<String, Entry> expected = parseManifest(
                new String(manifestBytes, StandardCharsets.UTF_8));
        verifyActualTree(dir, expected);
        ZipOutputStream zip = new ZipOutputStream(destination);
        try {
            putBytes(zip, "manifest.txt", manifestBytes);
            putBytes(zip, ".loa-backup-complete", completionBytes);
            for (java.util.Map.Entry<String, Entry> item : expected.entrySet()) {
                String rel = item.getKey();
                Entry entry = item.getValue();
                if (entry.directory) {
                    ZipEntry zipEntry = new ZipEntry(rel + "/");
                    zipEntry.setTime(0L);
                    zip.putNextEntry(zipEntry);
                    zip.closeEntry();
                    continue;
                }
                Path path = dir.resolve(rel);
                if (Files.isSymbolicLink(path) ||
                        !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("BACKUP_TAMPERED");
                }
                ZipEntry zipEntry = new ZipEntry(rel);
                zipEntry.setTime(0L);
                zip.putNextEntry(zipEntry);
                MessageDigest digest = sha256Digest();
                long total = 0;
                try (InputStream in = Files.newInputStream(path,
                        LinkOption.NOFOLLOW_LINKS)) {
                    byte[] buffer = new byte[65536];
                    for (;;) {
                        int n = in.read(buffer);
                        if (n < 0) {
                            break;
                        }
                        total += n;
                        if (total > entry.size) {
                            throw new IOException("BACKUP_TAMPERED");
                        }
                        digest.update(buffer, 0, n);
                        zip.write(buffer, 0, n);
                    }
                }
                zip.closeEntry();
                if (total != entry.size ||
                        !entry.sha256.equalsIgnoreCase(toHex(digest.digest()))) {
                    throw new IOException("BACKUP_TAMPERED");
                }
            }
            zip.finish();
        } finally {
            zip.flush();
        }
    }

    static TreeMap<String, Entry> parseManifest(String text)
            throws IOException {
        String[] lines = text.split("\n", -1);
        if (lines.length < 2 ||
                !"format=loa-backup-manifest/v1".equals(lines[0])) {
            throw new IOException("BACKUP_TAMPERED");
        }
        TreeMap<String, Entry> entries = new TreeMap<String, Entry>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty() && i == lines.length - 1) {
                continue;
            }
            String[] parts = line.split("\t", -1);
            if (parts.length != 5 || !validRelPath(parts[4]) ||
                    entries.containsKey(parts[4])) {
                throw new IOException("BACKUP_TAMPERED");
            }
            if ("d".equals(parts[0])) {
                if (!"-".equals(parts[1]) || !"0700".equals(parts[2]) ||
                        !"0".equals(parts[3])) {
                    throw new IOException("BACKUP_TAMPERED");
                }
                entries.put(parts[4], new Entry(true, "-", 0));
            } else if ("f".equals(parts[0])) {
                if (parts[1].length() != 64 || !"0600".equals(parts[2]) ||
                        !isHex(parts[1]) || !isDecimal(parts[3])) {
                    throw new IOException("BACKUP_TAMPERED");
                }
                long size;
                try {
                    size = Long.parseLong(parts[3]);
                } catch (NumberFormatException exc) {
                    throw new IOException("BACKUP_TAMPERED");
                }
                if (size < 0) {
                    throw new IOException("BACKUP_TAMPERED");
                }
                entries.put(parts[4], new Entry(false, parts[1], size));
            } else {
                throw new IOException("BACKUP_TAMPERED");
            }
        }
        if (entries.isEmpty()) {
            throw new IOException("BACKUP_TAMPERED");
        }
        return entries;
    }

    private static void verifyActualTree(Path dir,
                                         TreeMap<String, Entry> expected)
            throws IOException {
        Set<String> actualFiles = new TreeSet<String>();
        Set<String> actualDirs = new TreeSet<String>();
        walk(dir, "", actualDirs, actualFiles, 0);
        Set<String> expectedDirs = new TreeSet<String>();
        Set<String> expectedFiles = new TreeSet<String>();
        for (java.util.Map.Entry<String, Entry> item : expected.entrySet()) {
            if (item.getValue().directory) {
                expectedDirs.add(item.getKey());
            } else {
                expectedFiles.add(item.getKey());
            }
        }
        if (!actualDirs.equals(expectedDirs) ||
                !actualFiles.equals(expectedFiles)) {
            throw new IOException("BACKUP_TAMPERED");
        }
    }

    private static void walk(Path dir, String prefix, Set<String> dirs,
                             Set<String> files, int depth) throws IOException {
        if (depth > 64) {
            throw new IOException("BACKUP_TAMPERED");
        }
        List<String> names = new ArrayList<String>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path child : stream) {
                names.add(child.getFileName().toString());
            }
        }
        Collections.sort(names);
        for (String name : names) {
            Path child = dir.resolve(name);
            if (prefix.isEmpty() && ("manifest.txt".equals(name) ||
                    ".loa-backup-complete".equals(name))) {
                if (Files.isSymbolicLink(child) ||
                        !Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("BACKUP_TAMPERED");
                }
                if (!hasMode(child, "rw-------")) {
                    throw new IOException("BACKUP_PERMISSIONS");
                }
                continue;
            }
            String rel = prefix.isEmpty() ? name : prefix + "/" + name;
            if (Files.isSymbolicLink(child)) {
                throw new IOException("BACKUP_TAMPERED");
            }
            if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                if (!"db".equals(rel) && !"config".equals(rel) &&
                        !rel.startsWith("db/") && !rel.startsWith("config/")) {
                    throw new IOException("BACKUP_TAMPERED");
                }
                if (!hasMode(child, "rwx------")) {
                    throw new IOException("BACKUP_PERMISSIONS");
                }
                dirs.add(rel);
                walk(child, rel, dirs, files, depth + 1);
            } else if (Files.isRegularFile(child,
                    LinkOption.NOFOLLOW_LINKS)) {
                if (!hasMode(child, "rw-------")) {
                    throw new IOException("BACKUP_PERMISSIONS");
                }
                files.add(rel);
            } else {
                throw new IOException("BACKUP_TAMPERED");
            }
        }
    }

    private static void putBytes(ZipOutputStream zip, String name, byte[] data)
            throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(0L);
        zip.putNextEntry(entry);
        zip.write(data);
        zip.closeEntry();
    }

    private static boolean hasMode(Path path, String expected)
            throws IOException {
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(
                    path, LinkOption.NOFOLLOW_LINKS);
            return expected.equals(PosixFilePermissions.toString(perms));
        } catch (UnsupportedOperationException exc) {
            return false;
        }
    }

    static boolean validRelPath(String rel) {
        if (rel.isEmpty() || rel.charAt(0) == '/' ||
                rel.charAt(rel.length() - 1) == '/' ||
                rel.indexOf('\\') >= 0 || rel.indexOf('\t') >= 0 ||
                rel.indexOf('\n') >= 0 || rel.indexOf('\r') >= 0) {
            return false;
        }
        if (!"db".equals(rel) && !"config".equals(rel) &&
                !rel.startsWith("db/") && !rel.startsWith("config/")) {
            return false;
        }
        for (String part : rel.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHex(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') ||
                    (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDecimal(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static byte[] readBounded(Path path, int maxBytes)
            throws IOException {
        if (Files.isSymbolicLink(path) ||
                !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(path) > maxBytes) {
            return null;
        }
        try (InputStream in = Files.newInputStream(path,
                LinkOption.NOFOLLOW_LINKS)) {
            java.io.ByteArrayOutputStream out =
                    new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int total = 0;
            for (;;) {
                int n = in.read(buffer);
                if (n < 0) {
                    break;
                }
                total += n;
                if (total > maxBytes) {
                    return null;
                }
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static MessageDigest sha256Digest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception exc) {
            throw new IOException("SHA256_UNAVAILABLE");
        }
    }

    private static String toHex(byte[] data) {
        StringBuilder out = new StringBuilder(data.length * 2);
        for (byte b : data) {
            out.append(String.format("%02x", b & 0xff));
        }
        return out.toString();
    }
}
