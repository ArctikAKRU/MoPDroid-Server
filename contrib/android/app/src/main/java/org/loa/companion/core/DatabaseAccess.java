package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How the database can be reached: what the running one says about itself, or
 * what its configuration says while it is stopped. Holds no login, because the
 * only one there is belongs to the server and works only inside this app.
 */
public final class DatabaseAccess {
    private static final Pattern TOLD = Pattern.compile(
            "COMPANION_DB_ACCESS version=([A-Za-z0-9.+:_-]{1,64}) " +
                    "networking=(on|off) port=([0-9]{1,5}) " +
                    "login=(mysql_native_password|other)");

    public final String version;
    public final boolean networking;
    public final int port;
    public final String login;

    private DatabaseAccess(String version, boolean networking, int port,
                           String login) {
        this.version = version;
        this.networking = networking;
        this.port = port;
        this.login = login;
    }

    public static DatabaseAccess parse(String stdout) throws IOException {
        Matcher told = TOLD.matcher(stdout == null ? "" : stdout.trim());
        if (!told.matches()) {
            throw new IOException("DATABASE_ACCESS_OUTPUT_INVALID");
        }
        return new DatabaseAccess(told.group(1), "on".equals(told.group(2)),
                Integer.parseInt(told.group(3)), told.group(4));
    }

    /** The private file is the only way in: no other app can connect. */
    public boolean privateOnly() {
        return !networking && port == 0;
    }

    public String engine() {
        int end = version.indexOf("-MariaDB");
        return end < 0 ? version : "MariaDB " + version.substring(0, end);
    }

    /** Whether the saved configuration turns the network off. */
    public static boolean configuredPrivate(CompanionLayout layout)
            throws IOException {
        Path file = layout.requireWithin(layout.configDir().resolve(
                "mariadb.cnf"));
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(file) > 65536) {
            throw new IOException("DATABASE_NOT_SET_UP");
        }
        boolean off = false;
        for (String line : Files.readAllLines(file,
                StandardCharsets.UTF_8)) {
            String text = line.trim().replace('_', '-');
            if (text.startsWith("skip-networking")) {
                off = text.equals("skip-networking");
            }
        }
        return off;
    }
}
