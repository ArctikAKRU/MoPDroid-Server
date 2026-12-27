package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class AccountAdmin {
    private AccountAdmin() {
    }

    public static String normalizeUsername(String raw) throws IOException {
        if (raw == null) {
            throw new IOException("INVALID_ACCOUNT_USERNAME");
        }
        if (raw.length() < 1 || raw.length() > 16) {
            throw new IOException("INVALID_ACCOUNT_USERNAME");
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') ||
                    (c >= 'A' && c <= 'Z') ||
                    (c >= '0' && c <= '9') || c == '_';
            if (!ok) {
                throw new IOException("INVALID_ACCOUNT_USERNAME");
            }
        }
        return raw.toUpperCase(Locale.ROOT);
    }

    public static void validatePassword(String raw) throws IOException {
        // Original 18414 client/server limit: 1-16 single-line ASCII bytes
        // (MAX_ACCOUNT_STR/MAX_PASS_STR are 16). Spaces and symbols are kept
        // exactly; ASCII letters are case-insensitive in game login.
        if (raw == null || raw.length() < 1 || raw.length() > 16) {
            throw new IOException("INVALID_ACCOUNT_PASSWORD");
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                throw new IOException("INVALID_ACCOUNT_PASSWORD");
            }
        }
    }

    public static byte[] passwordStdin(String raw) throws IOException {
        validatePassword(raw);
        byte[] password = raw.getBytes(StandardCharsets.US_ASCII);
        byte[] wire = new byte[password.length + 1];
        System.arraycopy(password, 0, wire, 0, password.length);
        wire[password.length] = '\n';
        java.util.Arrays.fill(password, (byte) 0);
        return wire;
    }

    public static void wipe(byte[] value) {
        if (value != null) {
            java.util.Arrays.fill(value, (byte) 0);
        }
    }

    public static int parseAccountCount(String stdout) throws IOException {
        String line = stdout == null ? "" : stdout.trim();
        String prefix = "COMPANION_DB_ACCOUNT_COUNT count=";
        if (!line.startsWith(prefix) || line.indexOf('\n') >= 0) {
            throw new IOException("ACCOUNT_COUNT_OUTPUT_INVALID");
        }
        String raw = line.substring(prefix.length());
        if (raw.isEmpty() || raw.length() > 10) {
            throw new IOException("ACCOUNT_COUNT_OUTPUT_INVALID");
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') {
                throw new IOException("ACCOUNT_COUNT_OUTPUT_INVALID");
            }
        }
        try {
            int value = Integer.parseInt(raw);
            if (value < 0) {
                throw new IOException("ACCOUNT_COUNT_OUTPUT_INVALID");
            }
            return value;
        } catch (NumberFormatException exc) {
            throw new IOException("ACCOUNT_COUNT_OUTPUT_INVALID", exc);
        }
    }

    /**
     * What the helper read back from the database after the creation. A role
     * other than the one asked for is never shown as a success.
     */
    public static String createdSummary(String stdout, boolean gameMaster)
            throws IOException {
        String line = stdout == null ? "" : stdout.trim();
        String prefix = "COMPANION_DB_ACCOUNT_OK ";
        if (!line.startsWith(prefix)) {
            throw new IOException("ACCOUNT_OUTPUT_INVALID");
        }
        String[] parts = line.substring(prefix.length()).split(" ", -1);
        if (parts.length != (gameMaster ? 3 : 2) ||
                (gameMaster && !"role=gm".equals(parts[2])) ||
                !parts[0].startsWith("username=") ||
                !parts[1].startsWith("id=")) {
            throw new IOException("ACCOUNT_OUTPUT_INVALID");
        }
        String username = parts[0].substring("username=".length());
        String id = parts[1].substring("id=".length());
        if (username.length() < 1 || username.length() > 16) {
            throw new IOException("ACCOUNT_OUTPUT_INVALID");
        }
        for (int i = 0; i < username.length(); i++) {
            char c = username.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') ||
                    (c >= '0' && c <= '9') || c == '_';
            if (!ok) {
                throw new IOException("ACCOUNT_OUTPUT_INVALID");
            }
        }
        if (id.isEmpty() || id.length() > 10 || id.charAt(0) < '1' ||
                id.charAt(0) > '9') {
            throw new IOException("ACCOUNT_OUTPUT_INVALID");
        }
        for (int i = 1; i < id.length(); i++) {
            char c = id.charAt(i);
            if (c < '0' || c > '9') {
                throw new IOException("ACCOUNT_OUTPUT_INVALID");
            }
        }
        return "Account " + username + " created (id " + id + "). " +
                (gameMaster ? "Role: GM, with full administrator rights in " +
                        "the game." : "Role: player, without GM rights.");
    }
}
