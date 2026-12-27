package org.loa.companion.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ControlHelper {
    public static final String LOOPBACK_HOST = "127.0.0.1";

    public static final class Pairing {
        public final String code;
        public final long expiresAt;

        Pairing(String code, long expiresAt) {
            this.code = code;
            this.expiresAt = expiresAt;
        }
    }

    private ControlHelper() {
    }

    public static List<String> serveArgv(Path controlHelper, Path controlDir,
                                         Path backendHelper, String host, int port,
                                         int readinessCacheSeconds,
                                         int idleTimeoutSeconds,
                                         int shutdownTimeoutSeconds)
            throws IOException {
        HelperRunner.requireExecutable(controlHelper, "CONTROL_HELPER");
        HelperRunner.requireExecutable(backendHelper, "BACKEND_HELPER");
        Path dir = requireAbsDir(controlDir, "CONTROL_DIR");
        if (!LOOPBACK_HOST.equals(host) && !"::1".equals(host)) {
            throw new IOException("NON_LOOPBACK_BIND");
        }
        if (port < 0 || port > 65535) {
            throw new IOException("INVALID_PORT");
        }
        if (readinessCacheSeconds < 0 ||
                !readOnlyRange(idleTimeoutSeconds, 0, 86400) ||
                !readOnlyRange(shutdownTimeoutSeconds, 1, 3600)) {
            throw new IOException("INVALID_CONTROL_OPTION");
        }
        List<String> argv = new ArrayList<>();
        argv.add(controlHelper.toAbsolutePath().normalize().toString());
        argv.add("serve");
        argv.add("--control-dir");
        argv.add(dir.toString());
        argv.add("--backend-helper");
        argv.add(backendHelper.toAbsolutePath().normalize().toString());
        argv.add("--host");
        argv.add(host);
        argv.add("--port");
        argv.add(Integer.toString(port));
        argv.add("--readiness-cache-seconds");
        argv.add(Integer.toString(readinessCacheSeconds));
        argv.add("--idle-timeout-seconds");
        argv.add(Integer.toString(idleTimeoutSeconds));
        argv.add("--shutdown-timeout");
        argv.add(Integer.toString(shutdownTimeoutSeconds));
        return argv;
    }

    public static Map<String, String> controlEnv() {
        Map<String, String> env = new LinkedHashMap<>(System.getenv());
        env.remove("COMPANION_BACKEND_CONFIG");
        env.remove("LD_PRELOAD");
        return env;
    }

    public static Pairing pair(Path controlHelper, Path controlDir, String scope,
                               String label, int ttlSeconds) throws IOException {
        HelperRunner.requireExecutable(controlHelper, "CONTROL_HELPER");
        Path dir = requireAbsDir(controlDir, "CONTROL_DIR");
        if (!"read".equals(scope) && !"control".equals(scope)) {
            throw new IOException("INVALID_SCOPE");
        }
        if (label == null || label.isEmpty() || label.length() > 64 ||
                containsControl(label)) {
            throw new IOException("INVALID_LABEL");
        }
        if (ttlSeconds < 10 || ttlSeconds > 600) {
            throw new IOException("INVALID_TTL");
        }
        List<String> argv = new ArrayList<>();
        argv.add(controlHelper.toAbsolutePath().normalize().toString());
        argv.add("pair");
        argv.add("--control-dir");
        argv.add(dir.toString());
        argv.add("--scope");
        argv.add(scope);
        argv.add("--label");
        argv.add(label);
        argv.add("--ttl");
        argv.add(Integer.toString(ttlSeconds));
        HelperRunner.Result result = HelperRunner.runProcess(
                argv, controlEnv(), java.time.Duration.ofSeconds(15));
        if (!result.ok()) {
            throw new IOException("PAIR_CLI_FAILED " + result.redactedSummary());
        }
        String code = "";
        long expires = 0;
        for (String line : result.stdout.split("\\r?\\n")) {
            if (line.startsWith("PAIRING_CODE=")) {
                code = line.substring("PAIRING_CODE=".length()).trim();
            } else if (line.startsWith("PAIRING_EXPIRES_AT=")) {
                String raw = line.substring("PAIRING_EXPIRES_AT=".length()).trim();
                try {
                    expires = Long.parseLong(raw);
                } catch (NumberFormatException exc) {
                    throw new IOException("PAIR_CLI_BAD_EXPIRY", exc);
                }
            }
        }
        if (code.isEmpty() || code.length() > 128 ||
                code.matches(".*[\\s\\x00-\\x1f\\x7f].*")) {
            throw new IOException("PAIR_CLI_BAD_CODE");
        }
        return new Pairing(code, expires);
    }

    public static boolean revoke(Path controlHelper, Path controlDir,
                                 String clientId) throws IOException {
        HelperRunner.requireExecutable(controlHelper, "CONTROL_HELPER");
        Path dir = requireAbsDir(controlDir, "CONTROL_DIR");
        if (clientId == null || !clientId.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IOException("INVALID_CLIENT_ID");
        }
        List<String> argv = new ArrayList<>();
        argv.add(controlHelper.toAbsolutePath().normalize().toString());
        argv.add("revoke");
        argv.add("--control-dir");
        argv.add(dir.toString());
        argv.add("--client-id");
        argv.add(clientId);
        HelperRunner.Result result = HelperRunner.runProcess(
                argv, controlEnv(), java.time.Duration.ofSeconds(15));
        if (result.ok() && result.stdout.contains("CLIENT_REVOKED")) {
            return true;
        }
        if (result.stdout.contains("CLIENT_NOT_FOUND")) {
            return false;
        }
        throw new IOException("REVOKE_CLI_FAILED " + result.redactedSummary());
    }

    private static Path requireAbsDir(Path path, String label) throws IOException {
        if (path == null) {
            throw new IOException(label + "_NULL");
        }
        Path absolute = path.toAbsolutePath().normalize();
        if (!absolute.isAbsolute() ||
                !Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(absolute)) {
            throw new IOException(label + "_MISSING");
        }
        return absolute;
    }

    private static boolean containsControl(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                return true;
            }
        }
        return false;
    }

    private static boolean readOnlyRange(int value, int min, int max) {
        return value >= min && value <= max;
    }
}
