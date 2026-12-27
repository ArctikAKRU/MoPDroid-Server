package org.loa.companion.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Read-only structural precheck and display ordering for offline backups. */
public final class BackupCatalog {
    public static final int MAX_DISPLAY = 20;
    private static final int MAX_MANIFEST_BYTES = 8 * 1024 * 1024;
    private static final int MAX_MARKER_BYTES = 4096;
    private static final Pattern NAME =
            Pattern.compile("[A-Za-z0-9._-]{1,64}");
    static final String[] REQUIRED_FILES = {
        "config/mariadb.cnf", "config/authserver.conf",
        "config/worldserver.conf", "config/playerbots.conf",
        "config/db-credentials", "db/.loa-init-complete",
        "db/mariadb_upgrade_info"
    };
    private static final Set<String> TOP_LEVEL = new HashSet<String>();
    static {
        TOP_LEVEL.add(".loa-backup-complete");
        TOP_LEVEL.add("config");
        TOP_LEVEL.add("db");
        TOP_LEVEL.add("manifest.txt");
    }

    public static final class Entry {
        public final String name;
        public final boolean usable;
        public final String reason;

        Entry(String name, boolean usable, String reason) {
            this.name = name;
            this.usable = usable;
            this.reason = usable ? "" : reason;
        }
    }

    private BackupCatalog() {
    }

    public static List<Entry> scan(CompanionLayout layout) throws IOException {
        List<String> names = CompanionOperations.listBackups(layout);
        List<Entry> entries = new ArrayList<Entry>();
        for (String name : names) {
            entries.add(inspect(layout, name));
        }
        sortNewestFirst(entries);
        return entries;
    }

    public static Entry inspect(CompanionLayout layout, String name) {
        if (layout == null || name == null || !NAME.matcher(name).matches() ||
                ".".equals(name) || "..".equals(name)) {
            return new Entry(String.valueOf(name), false, "BACKUP_DIR");
        }
        try {
            Path backups = layout.dbBackupsDir().toAbsolutePath().normalize();
            Path dir = backups.resolve(name).normalize();
            if (!dir.startsWith(backups) || dir.equals(backups)) {
                return new Entry(name, false, "BACKUP_DIR");
            }
            if (Files.isSymbolicLink(dir)) {
                return new Entry(name, false, "BACKUP_TAMPERED");
            }
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                return new Entry(name, false, "BACKUP_DIR");
            }
            if (!hasMode(dir, "rwx------")) {
                return new Entry(name, false, "BACKUP_PERMISSIONS");
            }
            List<String> top = new ArrayList<String>();
            try (java.util.stream.Stream<Path> entries = Files.list(dir)) {
                for (Path entry : (Iterable<Path>) entries::iterator) {
                    top.add(entry.getFileName().toString());
                }
            }
            Collections.sort(top);
            List<String> expectedTop = new ArrayList<String>(TOP_LEVEL);
            Collections.sort(expectedTop);
            if (!top.equals(expectedTop)) {
                return new Entry(name, false, "BACKUP_INCOMPLETE");
            }
            for (String fixed : new String[]{"manifest.txt",
                    ".loa-backup-complete"}) {
                Path path = dir.resolve(fixed);
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                        Files.isSymbolicLink(path)) {
                    return new Entry(name, false, "BACKUP_TAMPERED");
                }
                if (!hasMode(path, "rw-------")) {
                    return new Entry(name, false, "BACKUP_PERMISSIONS");
                }
            }
            Path manifestPath = dir.resolve("manifest.txt");
            byte[] manifestBytes = readBounded(manifestPath, MAX_MANIFEST_BYTES);
            if (manifestBytes == null) {
                return new Entry(name, false, "BACKUP_TAMPERED");
            }
            String manifest = new String(manifestBytes, StandardCharsets.UTF_8);
            if (!manifestValid(manifest)) {
                return new Entry(name, false, "BACKUP_TAMPERED");
            }
            Path completionPath = dir.resolve(".loa-backup-complete");
            byte[] completionBytes = readBounded(completionPath,
                    MAX_MARKER_BYTES);
            if (completionBytes == null) {
                return new Entry(name, false, "BACKUP_TAMPERED");
            }
            String completion = new String(completionBytes,
                    StandardCharsets.UTF_8);
            String manifestSha = sha256Hex(manifestBytes);
            if (!completionValid(completion, manifestSha)) {
                return new Entry(name, false, "BACKUP_TAMPERED");
            }
            for (String marker : new String[]{"db/.loa-init-complete",
                    "db/mariadb_upgrade_info"}) {
                Path path = dir.resolve(marker);
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                        Files.isSymbolicLink(path)) {
                    return new Entry(name, false, "BACKUP_INCOMPLETE");
                }
                if (!hasMode(path, "rw-------")) {
                    return new Entry(name, false, "BACKUP_PERMISSIONS");
                }
            }
            byte[] initBytes = readBounded(
                    dir.resolve("db/.loa-init-complete"), MAX_MARKER_BYTES);
            if (initBytes == null) {
                return new Entry(name, false, "BACKUP_TAMPERED");
            }
            String initText = new String(initBytes, StandardCharsets.UTF_8);
            if (!initText.contains("format=loa-db-init/v1") ||
                    !initText.contains("engine_version=11.8.10-MariaDB")) {
                return new Entry(name, false, "BACKUP_TAMPERED");
            }
            byte[] upgradeBytes = readBounded(
                    dir.resolve("db/mariadb_upgrade_info"), 1024);
            if (upgradeBytes == null) {
                return new Entry(name, false, "BACKUP_TAMPERED");
            }
            String upgrade = new String(upgradeBytes,
                    StandardCharsets.UTF_8).trim();
            if (!"11.8.10-MariaDB".equals(upgrade)) {
                return new Entry(name, false, "BACKUP_TAMPERED");
            }
            return new Entry(name, true, "");
        } catch (IOException | RuntimeException exc) {
            return new Entry(name, false, "BACKUP_TAMPERED");
        }
    }

    public static Entry latestUsable(List<Entry> entries) {
        if (entries == null) {
            return null;
        }
        List<Entry> sorted = new ArrayList<Entry>(entries);
        sortNewestFirst(sorted);
        for (Entry entry : sorted) {
            if (entry != null && entry.usable) {
                return entry;
            }
        }
        return null;
    }

    public static String format(List<Entry> entries) {
        if (entries == null || entries.isEmpty()) {
            return "No backups found";
        }
        List<Entry> sorted = new ArrayList<Entry>(entries);
        sortNewestFirst(sorted);
        Entry latest = latestUsable(sorted);
        StringBuilder out = new StringBuilder("Backups, newest first:");
        int shown = Math.min(sorted.size(), MAX_DISPLAY);
        for (int i = 0; i < shown; i++) {
            Entry entry = sorted.get(i);
            out.append("\n- ").append(entry.name);
            if (latest != null && latest.name.equals(entry.name)) {
                out.append(" (latest usable)");
            }
            if (!entry.usable) {
                out.append(" [unusable: ").append(entry.reason).append("]");
            }
        }
        int hidden = sorted.size() - shown;
        if (hidden > 0) {
            out.append("\n... ").append(hidden).append(" older hidden");
        }
        return out.toString();
    }

    private static void sortNewestFirst(List<Entry> entries) {
        Collections.sort(entries, new Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                return String.valueOf(b.name).compareTo(
                        String.valueOf(a.name));
            }
        });
    }

    private static boolean manifestValid(String manifest) {
        if (manifest == null || manifest.isEmpty() ||
                manifest.startsWith("\uFEFF")) {
            return false;
        }
        String[] lines = manifest.split("\n", -1);
        if (lines.length < 2 || !"format=loa-backup-manifest/v1".equals(
                lines[0])) {
            return false;
        }
        Set<String> seen = new HashSet<String>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty() && i == lines.length - 1) {
                continue;
            }
            if (line.indexOf('\r') >= 0) {
                return false;
            }
            String[] parts = line.split("\t", -1);
            if (parts.length != 5 || !validRelPath(parts[4])) {
                return false;
            }
            if (!seen.add(parts[4])) {
                return false;
            }
            if ("d".equals(parts[0])) {
                if (!"-".equals(parts[1]) || !"0700".equals(parts[2]) ||
                        !"0".equals(parts[3])) {
                    return false;
                }
            } else if ("f".equals(parts[0])) {
                if (parts[1].length() != 64 || !"0600".equals(parts[2]) ||
                        !isHex(parts[1]) || !isDecimal(parts[3])) {
                    return false;
                }
            } else {
                return false;
            }
        }
        for (String required : REQUIRED_FILES) {
            if (!seen.contains(required)) {
                return false;
            }
        }
        return true;
    }

    static boolean completionValid(String text, String expectedSha) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        String format = "";
        String engine = "";
        String sha = "";
        String[] lines = text.split("\n", -1);
        for (String line : lines) {
            if (line.isEmpty()) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                return false;
            }
            String key = line.substring(0, eq);
            String value = line.substring(eq + 1);
            if ("format".equals(key)) {
                format = value;
            } else if ("engine_version".equals(key)) {
                engine = value;
            } else if ("manifest_sha256".equals(key)) {
                sha = value;
            }
        }
        return "loa-db-backup/v1".equals(format) &&
                "11.8.10-MariaDB".equals(engine) &&
                expectedSha.equals(sha);
    }

    private static boolean validRelPath(String rel) {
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
        String[] parts = rel.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isHex(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean digit = (c >= '0' && c <= '9') ||
                    (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!digit) {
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

    private static boolean hasMode(Path path, String expected) throws IOException {
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(
                    path, LinkOption.NOFOLLOW_LINKS);
            return expected.equals(PosixFilePermissions.toString(perms));
        } catch (UnsupportedOperationException exc) {
            return false;
        }
    }

    private static byte[] readBounded(Path path, int maxBytes)
            throws IOException {
        if (Files.isSymbolicLink(path) ||
                !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (Files.size(path) > maxBytes) {
            return null;
        }
        try (InputStream in = Files.newInputStream(path,
                LinkOption.NOFOLLOW_LINKS)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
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

    private static String sha256Hex(byte[] data) {
        try {
            return toHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception exc) {
            throw new IllegalStateException("SHA256_UNAVAILABLE", exc);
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
