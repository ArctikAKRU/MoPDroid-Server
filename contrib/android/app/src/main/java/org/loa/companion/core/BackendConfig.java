package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

public final class BackendConfig {
    public static final String FORMAT = "loa-backend-config/v1";

    private final Path layoutRoot;
    private final Map<String, String> values;

    private BackendConfig(Path layoutRoot, Map<String, String> values) {
        this.layoutRoot = layoutRoot;
        this.values = values;
    }

    public static BackendConfig create(CompanionLayout layout, Path nativeLibDir,
                                       CompanionSettings settings) throws IOException {
        if (layout == null || nativeLibDir == null || settings == null) {
            throw new IOException("CONFIG_ARGUMENT_NULL");
        }
        settings.validate();
        Path libs = nativeLibDir.toAbsolutePath().normalize();
        if (!libs.isAbsolute()) {
            throw new IOException("CONFIG_INVALID native lib dir");
        }
        Path socket = layout.socketPath();
        Map<String, String> values = new TreeMap<>();
        values.put("runtime", absolute(libs.resolve("libcompanion_runtime.so")));
        values.put("config_dir", absolute(layout.configDir()));
        values.put("db_data_dir", absolute(layout.dbDataDir()));
        values.put("run_dir", absolute(layout.runDir()));
        values.put("state_dir", absolute(layout.stateDir()));
        values.put("log_dir", absolute(layout.logsDir()));
        values.put("game_data_dir", absolute(layout.gameDataDir()));
        values.put("game_manifest", absolute(layout.gameManifest()));
        values.put("socket", absolute(socket));
        values.put("native_lib_dir", absolute(libs));
        values.put("mariadbd", absolute(libs.resolve("libmariadbd.so")));
        values.put("authserver", absolute(libs.resolve("libauthserver.so")));
        values.put("worldserver", absolute(libs.resolve("libworldserver.so")));
        values.put("mariadb_cli", absolute(libs.resolve("libmariadb_cli.so")));
        values.put("source_dir", absolute(layout.runtimeDir()));
        values.put("playerbots_dir",
                absolute(layout.runtimeDir().resolve("modules/mod_playerbots")));
        values.put("auth_port", Integer.toString(settings.authPort));
        values.put("world_port", Integer.toString(settings.worldPort));
        if (!settings.thisDeviceOnly()) {
            values.put("bind_address", settings.networkAddress());
        }
        values.put("startup_timeout", Integer.toString(settings.startupTimeout));
        values.put("shutdown_timeout", Integer.toString(settings.shutdownTimeout));
        values.put("restart_attempts", Integer.toString(settings.restartAttempts));
        values.put("restart_backoff", Integer.toString(settings.restartBackoff));
        values.put("idle_timeout", Integer.toString(settings.idleTimeout));
        values.put("battery_stop_percent",
                Integer.toString(settings.batteryStopPercent));
        values.put("battery_start_min_percent",
                Integer.toString(settings.batteryStartMinPercent));
        values.put("on_power_save", settings.onPowerSave);
        values.put("power_debounce", Integer.toString(settings.powerDebounce));
        values.put("power_state_max_age",
                Integer.toString(settings.powerStateMaxAge));
        values.put("power_state_file",
                absolute(layout.runDir().resolve("power-state")));
        values.put("activity_file", absolute(layout.runDir().resolve("activity")));
        BackendConfig config = new BackendConfig(layout.root(), values);
        config.validate();
        return config;
    }

    public Map<String, String> values() {
        return new TreeMap<>(values);
    }

    public String render() {
        StringBuilder out = new StringBuilder();
        out.append("format=").append(FORMAT).append('\n');
        for (Map.Entry<String, String> entry : values.entrySet()) {
            out.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
        }
        return out.toString();
    }

    public void write(Path path) throws IOException {
        validate();
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(layoutRoot)) {
            throw new IOException("CONFIG_OUTSIDE_LAYOUT");
        }
        Path parent = normalized.getParent();
        if (parent == null) {
            throw new IOException("CONFIG_INVALID");
        }
        FileModes.ensurePrivateDir(parent);
        Files.createDirectories(parent);
        if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS) &&
                Files.isSymbolicLink(normalized)) {
            throw new IOException("CONFIG_SYMLINK");
        }
        String rendered = render();
        try {
            if (Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS) &&
                    Files.size(normalized) <= 1024L * 1024L &&
                    rendered.equals(new String(Files.readAllBytes(normalized),
                            StandardCharsets.UTF_8))) {
                return;
            }
        } catch (IOException ignored) {
            // Fall through to an atomic rewrite when inspection is inconclusive.
        }
        FileModes.writeAtomic(normalized, rendered);
    }

    private void validate() throws IOException {
        if (values.isEmpty()) {
            throw new IOException("CONFIG_INVALID");
        }
        for (String key : new String[]{
                "runtime", "config_dir", "db_data_dir", "run_dir", "state_dir",
                "log_dir",
                "game_data_dir", "game_manifest", "socket", "native_lib_dir",
                "mariadbd",
                "authserver", "worldserver", "mariadb_cli", "source_dir",
                "playerbots_dir"}) {
            String value = values.get(key);
            if (value == null || !isSafePath(value)) {
                throw new IOException("CONFIG_INVALID " + key);
            }
        }
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (value == null || key.isEmpty() ||
                    !key.matches("[a-z0-9_]+") || !isSafeValue(value)) {
                throw new IOException("CONFIG_INVALID " + key);
            }
        }
        int auth = parseInt("auth_port", values.get("auth_port"), 1, 65535);
        int world = parseInt("world_port", values.get("world_port"), 1, 65535);
        if (values.containsKey("bind_address") && !LocalNetwork.problem(
                values.get("bind_address")).isEmpty()) {
            throw new IOException("CONFIG_INVALID bind_address");
        }
        parseInt("startup_timeout", values.get("startup_timeout"), 1, 3600);
        int shutdown = parseInt("shutdown_timeout",
                values.get("shutdown_timeout"), 1, 600);
        int attempts = parseInt("restart_attempts",
                values.get("restart_attempts"), 0, 20);
        int backoff = parseInt("restart_backoff",
                values.get("restart_backoff"), 1, 60);
        parseInt("idle_timeout", values.get("idle_timeout"), 0, 86400);
        parseInt("battery_stop_percent",
                values.get("battery_stop_percent"), 0, 100);
        parseInt("battery_start_min_percent",
                values.get("battery_start_min_percent"), 0, 100);
        parseInt("power_debounce", values.get("power_debounce"), 0, 600);
        parseInt("power_state_max_age",
                values.get("power_state_max_age"), 5, 3600);
        String powerSave = values.get("on_power_save");
        if (!"ignore".equals(powerSave) && !"stop".equals(powerSave)) {
            throw new IOException("CONFIG_INVALID on_power_save");
        }
        if (auth == world) {
            throw new IOException("CONFIG_INVALID ports");
        }
        int startup = parseInt("startup_timeout",
                values.get("startup_timeout"), 1, 3600);
        long budget = (long) startup * (attempts + 1) +
                (long) backoff * attempts;
        if (budget > 3270) {
            throw new IOException("CONFIG_INVALID start budget");
        }
        for (String key : new String[]{"power_state_file", "activity_file"}) {
            String value = values.get(key);
            if (value == null || !isSafePath(value)) {
                throw new IOException("CONFIG_INVALID " + key);
            }
            Path candidate = java.nio.file.Paths.get(value);
            Path runDir = java.nio.file.Paths.get(values.get("run_dir"));
            if (!candidate.normalize().startsWith(runDir.normalize())) {
                throw new IOException("CONFIG_INVALID " + key);
            }
        }
        if (shutdown < 1) {
            throw new IOException("CONFIG_INVALID shutdown_timeout");
        }
    }

    private static String absolute(Path path) {
        return path.toAbsolutePath().normalize().toString();
    }

    private static boolean isSafeValue(String value) {
        if (value.isEmpty() || value.length() > 4096) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\n' || ch == '\r' || ch == '\0') {
                return false;
            }
        }
        return true;
    }

    private static boolean isSafePath(String value) {
        if (!isSafeValue(value) || !value.startsWith("/")) {
            return false;
        }
        return !value.contains("/../") && !value.endsWith("/..");
    }

    private static int parseInt(String key, String value, int min, int max)
            throws IOException {
        if (value == null || value.isEmpty() || value.length() > 10) {
            throw new IOException("CONFIG_INVALID " + key);
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < '0' || ch > '9') {
                throw new IOException("CONFIG_INVALID " + key);
            }
        }
        int parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (NumberFormatException exc) {
            throw new IOException("CONFIG_INVALID " + key, exc);
        }
        if (parsed < min || parsed > max) {
            throw new IOException("CONFIG_INVALID " + key);
        }
        return parsed;
    }
}
