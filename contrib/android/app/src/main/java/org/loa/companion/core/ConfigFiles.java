package org.loa.companion.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * The two files the game server reads, as plain text for the owner. Every byte
 * the owner did not change stays as it is. Lines the app keeps itself, such as
 * ports, addresses and the database login, can be seen but not changed; the
 * login is not even shown. Messages name lines and keys, never values.
 */
public final class ConfigFiles {
    public enum Kind {
        AUTH("authserver.conf", "Login server"),
        WORLD("worldserver.conf", "Game world");

        public final String fileName;
        public final String title;

        Kind(String fileName, String title) {
            this.fileName = fileName;
            this.title = title;
        }
    }

    /** What the editor works on. */
    public static final class Opened {
        public final Kind kind;
        public final String text;
        /** Of the file as it was read; a save is refused if it changed. */
        public final String sha256;

        Opened(Kind kind, String text, String sha256) {
            this.kind = kind;
            this.text = text;
            this.sha256 = sha256;
        }
    }

    public static final class Version {
        public final Kind kind;
        public final String name;
        public final long millis;

        Version(Kind kind, String name, long millis) {
            this.kind = kind;
            this.name = name;
            this.millis = millis;
        }
    }

    /** Refused, with what the owner has to change. */
    public static final class Problem extends IOException {
        private static final long serialVersionUID = 1L;
        /** From 1; 0 if it is not about one line. */
        public final int line;

        Problem(int line, String message) {
            super(message);
            this.line = line;
        }
    }

    /** One writer at a time inside the app; the helper keeps others out. */
    static final Object WRITERS = new Object();
    public static final String HIDDEN = "\"(kept by the app)\"";
    static final int MAX_BYTES = 1024 * 1024;
    static final int KEPT_VERSIONS = 10;
    private static final String HISTORY = "config-history";
    private static final String STAMP = "yyyyMMdd-HHmmss-SSS";
    /** Names in lower case. Everything named ...DatabaseInfo is a login. */
    private static final Set<String> MANAGED = new HashSet<>(Arrays.asList(
            "bindip", "realmserverport", "worldserverport", "realmid",
            "pidfile", "logsdir", "datadir", "sourcedirectory",
            "mysqlexecutable", "ra.enable", "ra.ip", "ra.port",
            "soap.enabled", "soap.ip", "soap.port"));

    private ConfigFiles() {
    }

    public static boolean available(CompanionLayout layout, Kind kind) {
        return Files.isRegularFile(path(layout, kind),
                LinkOption.NOFOLLOW_LINKS);
    }

    public static Opened open(CompanionLayout layout, Kind kind)
            throws IOException {
        byte[] bytes = read(path(layout, kind));
        Text text = new Text(bytes);
        StringBuilder shown = new StringBuilder(text.body.length());
        for (String line : lines(text.body)) {
            shown.append(shown(line)).append('\n');
        }
        shown.setLength(shown.length() - 1);
        return new Opened(kind, shown.toString(), sha256(bytes));
    }

    /** False if there was nothing to change. */
    public static boolean save(CompanionLayout layout, Opened opened,
                               String edited, StoppedHold hold)
            throws IOException {
        if (layout == null || opened == null || edited == null ||
                hold == null) {
            throw new IOException("CONFIG_ARGUMENT_NULL");
        }
        synchronized (WRITERS) {
            byte[] before = current(layout, opened);
            Text text = new Text(before);
            return replace(layout, opened.kind, before, text.encode(
                    merge(text.body, edited, false)), hold);
        }
    }

    /**
     * Brings an earlier version back, with the lines of the app as they are
     * now: ports or addresses may have been changed in the settings since.
     */
    public static boolean restore(CompanionLayout layout, Opened opened,
                                  Version version, StoppedHold hold)
            throws IOException {
        if (layout == null || opened == null || version == null ||
                hold == null || opened.kind != version.kind) {
            throw new IOException("CONFIG_ARGUMENT_NULL");
        }
        synchronized (WRITERS) {
            byte[] before = current(layout, opened);
            Text earlier = new Text(read(history(layout).resolve(
                    checkedName(version))));
            return replace(layout, opened.kind, before, earlier.encode(
                    merge(new Text(before).body, earlier.body, true)), hold);
        }
    }

    /** Newest first. */
    public static List<Version> versions(CompanionLayout layout, Kind kind)
            throws IOException {
        List<Version> found = new ArrayList<>();
        Path dir = history(layout);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return found;
        }
        String prefix = kind.fileName + ".";
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (name.startsWith(prefix) && Files.isRegularFile(entry,
                        LinkOption.NOFOLLOW_LINKS)) {
                    long millis = stamp(name.substring(prefix.length()));
                    if (millis > 0L) {
                        found.add(new Version(kind, name, millis));
                    }
                }
            }
        }
        Collections.sort(found, (a, b) -> b.name.compareTo(a.name));
        return found;
    }

    private static byte[] current(CompanionLayout layout, Opened opened)
            throws IOException {
        // Finishing it would put the file back that was there before.
        if (PortSync.hasPending(layout)) {
            throw new IOException("PORT_SYNC_PENDING");
        }
        byte[] bytes = read(path(layout, opened.kind));
        if (!sha256(bytes).equals(opened.sha256)) {
            throw new IOException("CONFIG_CHANGED_MEANWHILE");
        }
        return bytes;
    }

    private static boolean replace(CompanionLayout layout, Kind kind,
                                   byte[] before, byte[] after,
                                   StoppedHold hold) throws IOException {
        if (Arrays.equals(before, after)) {
            return false;
        }
        if (after.length > MAX_BYTES) {
            throw new IOException("CONFIG_TOO_LARGE");
        }
        Path file = path(layout, kind);
        Set<PosixFilePermission> mode = Files.getPosixFilePermissions(file,
                LinkOption.NOFOLLOW_LINKS);
        Path dir = history(layout);
        FileModes.ensurePrivateDir(dir);
        List<Version> kept = versions(layout, kind);
        long now = System.currentTimeMillis();
        if (!kept.isEmpty()) {
            now = Math.max(now, kept.get(0).millis + 1L);
        }
        FileModes.writeAtomic(dir.resolve(kind.fileName + "." +
                format().format(new Date(now))), before);
        hold.verify();
        FileModes.writeAtomic(file, after);
        if (!mode.equals(FileModes.MODE_0600)) {
            Files.setPosixFilePermissions(file, mode);
        }
        if (!Arrays.equals(read(file), after)) {
            throw new IOException("CONFIG_WRITE_FAILED");
        }
        for (int i = KEPT_VERSIONS - 1; i < kept.size(); i++) {
            Files.deleteIfExists(dir.resolve(kept.get(i).name));
        }
        sweep(file.getParent());
        sweep(dir);
        return true;
    }

    /** Halves of writes that were cut off; they hold the login as well. */
    private static void sweep(Path dir) {
        long limit = System.currentTimeMillis() - 3600000L;
        try (DirectoryStream<Path> halves = Files.newDirectoryStream(dir,
                ".tmp-*.tmp")) {
            for (Path half : halves) {
                if (Files.getLastModifiedTime(half, LinkOption.NOFOLLOW_LINKS)
                        .toMillis() < limit) {
                    Files.deleteIfExists(half);
                }
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException exc) {
            // Tried again after the next change.
        }
    }

    /**
     * The edited text with the lines of the app as they are in {@code now}.
     * The server reads the first section only, but the app checks the whole
     * file: a second section, or a name used twice, would tell them different
     * things. The server refuses most of this as well, only much later.
     */
    private static String merge(String now, String edited, boolean replace)
            throws IOException {
        Map<String, String> kept = new LinkedHashMap<>();
        String section = "";
        for (String line : lines(now)) {
            String name = name(line);
            if (managed(name) && !kept.containsKey(name)) {
                kept.put(name, line);
            } else if (section.isEmpty() && line.trim().startsWith("[")) {
                section = line.trim();
            }
        }
        StringBuilder out = new StringBuilder(edited.length() + 256);
        Set<String> seen = new HashSet<>();
        boolean started = false;
        int number = 0;
        for (String line : lines(edited)) {
            number++;
            String text = line.trim();
            for (int i = 0; i < line.length(); i++) {
                if (line.charAt(i) < ' ' && line.charAt(i) != '\t' &&
                        line.charAt(i) != '\r') {
                    throw new Problem(number, "Line " + number + " contains " +
                            "a character that is not text.");
                }
            }
            if (text.startsWith("[")) {
                if (started || !text.equals(section)) {
                    throw new Problem(number, "Line " + number + ": the file " +
                            "has exactly one section, " + section + ".");
                }
                started = true;
            } else if (!text.isEmpty() && text.charAt(0) != '#' &&
                    text.charAt(0) != ';') {
                String name = name(line);
                if (name.isEmpty()) {
                    throw new Problem(number, "Line " + number + " is no " +
                            "setting. Write name = value, or # in front of " +
                            "a comment.");
                }
                if (!started) {
                    throw new Problem(number, "Line " + number + " stands " +
                            "before the section " + section + ".");
                }
                if (!seen.add(name)) {
                    throw new Problem(number, "Line " + number + ": " +
                            label(line) + " is there twice.");
                }
                if (managed(name)) {
                    String own = kept.get(name);
                    if (own == null ? !replace :
                            !replace && !line.equals(shown(own))) {
                        throw new Problem(number, "Line " + number + ": " +
                                label(line) + " is kept by the app. Undo " +
                                "that change; " + where(name));
                    }
                    line = own == null ? line : own;
                }
            }
            out.append(line).append('\n');
        }
        if (!started) {
            throw new Problem(0, "The section " + section + " is missing.");
        }
        for (Map.Entry<String, String> entry : kept.entrySet()) {
            if (!seen.contains(entry.getKey())) {
                throw new Problem(0, label(entry.getValue()) + " is missing. " +
                        "The app keeps this line; put it back.");
            }
        }
        out.setLength(out.length() - 1);
        return out.toString();
    }

    private static String where(String name) {
        if (name.endsWith("port") && !name.startsWith("ra.") &&
                !name.startsWith("soap.")) {
            return "the ports are in Settings, Server.";
        }
        return "bindip".equals(name) ? "the address is in Settings, " +
                "Advanced, Realm Network Settings." :
                "the server only starts with it.";
    }

    private static String[] lines(String text) {
        return text.split("\n", -1);
    }

    /** In lower case, or empty for anything that is no setting. */
    private static String name(String line) {
        String text = line.trim();
        int eq = text.indexOf('=');
        return eq <= 0 || text.charAt(0) == '#' || text.charAt(0) == ';' ||
                text.charAt(0) == '[' ? "" :
                text.substring(0, eq).trim().toLowerCase(Locale.ROOT);
    }

    /** As it is written, without its value. */
    private static String label(String line) {
        String text = line.trim();
        String name = text.substring(0, text.indexOf('=')).trim();
        return name.length() > 60 ? name.substring(0, 60) + "\u2026" : name;
    }

    private static boolean managed(String name) {
        return MANAGED.contains(name) || name.endsWith("databaseinfo");
    }

    private static String shown(String line) {
        if (!name(line).endsWith("databaseinfo")) {
            return line;
        }
        int eq = line.indexOf('=');
        return line.substring(0, eq + 1) + " " + HIDDEN +
                (line.endsWith("\r") ? "\r" : "");
    }

    private static Path path(CompanionLayout layout, Kind kind) {
        return layout.configDir().resolve(kind.fileName);
    }

    private static Path history(CompanionLayout layout) {
        return layout.stateDir().resolve(HISTORY);
    }

    private static String checkedName(Version version) throws IOException {
        String prefix = version.kind.fileName + ".";
        if (!version.name.startsWith(prefix) ||
                stamp(version.name.substring(prefix.length())) <= 0L) {
            throw new IOException("CONFIG_VERSION_INVALID");
        }
        return version.name;
    }

    private static SimpleDateFormat format() {
        SimpleDateFormat format = new SimpleDateFormat(STAMP, Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        format.setLenient(false);
        return format;
    }

    private static long stamp(String text) {
        if (!text.matches("[0-9]{8}-[0-9]{6}-[0-9]{3}")) {
            return 0L;
        }
        try {
            return format().parse(text).getTime();
        } catch (java.text.ParseException exc) {
            return 0L;
        }
    }

    private static byte[] read(Path file) throws IOException {
        FileModes.requireNotSymlink(file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("CONFIG_MISSING");
        }
        try (SeekableByteChannel channel = Files.newByteChannel(file,
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() > MAX_BYTES) {
                throw new IOException("CONFIG_TOO_LARGE");
            }
            ByteBuffer buffer = ByteBuffer.allocate((int) channel.size());
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) {
                continue;
            }
            return Arrays.copyOf(buffer.array(), buffer.position());
        }
    }

    private static String sha256(byte[] bytes) throws IOException {
        try {
            StringBuilder out = new StringBuilder(64);
            for (byte value : MessageDigest.getInstance("SHA-256")
                    .digest(bytes)) {
                out.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException exc) {
            throw new IOException("SHA256_UNAVAILABLE", exc);
        }
    }

    /**
     * The text of a file with a way back to the same bytes. A file that is not
     * UTF-8 is read byte by byte. Line ends are only taken off if all of them
     * are the same; otherwise the odd ones stay visible in the text.
     */
    private static final class Text {
        final String body;
        private final Charset charset;
        private final boolean windows;

        Text(byte[] bytes) {
            String decoded;
            Charset used = StandardCharsets.UTF_8;
            try {
                decoded = used.newDecoder().decode(ByteBuffer.wrap(bytes))
                        .toString();
            } catch (CharacterCodingException exc) {
                used = StandardCharsets.ISO_8859_1;
                decoded = new String(bytes, used);
            }
            charset = used;
            String bare = decoded.replace("\r\n", "\n");
            windows = bare.length() < decoded.length() &&
                    bare.indexOf('\r') < 0 &&
                    bare.replace("\n", "\r\n").equals(decoded);
            body = windows ? bare : decoded;
        }

        byte[] encode(String text) throws IOException {
            String full = windows ? text.replace("\n", "\r\n") : text;
            ByteBuffer out;
            try {
                out = charset.newEncoder().encode(CharBuffer.wrap(full));
            } catch (CharacterCodingException exc) {
                throw new Problem(0, "The text contains a character this " +
                        "file cannot hold.");
            }
            return Arrays.copyOf(out.array(), out.limit());
        }
    }
}
