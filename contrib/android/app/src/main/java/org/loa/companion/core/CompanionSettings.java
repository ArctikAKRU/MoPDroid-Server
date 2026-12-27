package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class CompanionSettings {
    private static final String FORMAT = "loa-companion-settings/v1";

    /**
     * What an unchanged game client expects at 127.0.0.1. Every flavor
     * begins with it; some earlier ones did not.
     */
    public static final int STANDARD_AUTH_PORT =
            AppFlavor.DEFAULT_AUTH_PORT;
    public static final int STANDARD_WORLD_PORT =
            AppFlavor.DEFAULT_WORLD_PORT;

    /** This device only, the detected address, or one typed in. */
    public static final String MODE_LOCAL = "local";
    public static final String MODE_LAN = "lan";
    public static final String MODE_CUSTOM = "custom";

    public int authPort = AppFlavor.DEFAULT_AUTH_PORT;
    public int worldPort = AppFlavor.DEFAULT_WORLD_PORT;
    public int controlPort = AppFlavor.DEFAULT_CONTROL_PORT;
    public int startupTimeout = 120;
    public int shutdownTimeout = 30;
    public int restartAttempts = 2;
    public int restartBackoff = 2;
    public int idleTimeout = 0;
    public int batteryStopPercent = 0;
    public int batteryStartMinPercent = 0;
    public String onPowerSave = "ignore";
    public int powerDebounce = 30;
    public int powerStateMaxAge = 120;
    public int playerbotsBots = 50;
    /** Who can reach the server; only the owner changes it. */
    private String networkMode = MODE_LOCAL;
    /** Where both game ports listen and what the realm list says. */
    private String networkAddress = LocalNetwork.THIS_DEVICE;

    public static CompanionSettings defaults() {
        return new CompanionSettings();
    }

    public void validate() throws IOException {
        requireRange("auth_port", authPort, 1, 65535);
        requireRange("world_port", worldPort, 1, 65535);
        requireRange("control_port", controlPort, 1024, 65535);
        if (authPort == worldPort) {
            throw new IOException("CONFIG_INVALID auth_port equals world_port");
        }
        if (controlPort == authPort || controlPort == worldPort) {
            throw new IOException("CONFIG_INVALID control_port conflicts with game port");
        }
        requireRange("startup_timeout", startupTimeout, 1, 3600);
        requireRange("shutdown_timeout", shutdownTimeout, 1, 600);
        requireRange("restart_attempts", restartAttempts, 0, 20);
        requireRange("restart_backoff", restartBackoff, 1, 60);
        requireRange("idle_timeout", idleTimeout, 0, 86400);
        requireRange("battery_stop_percent", batteryStopPercent, 0, 100);
        requireRange("battery_start_min_percent", batteryStartMinPercent, 0, 100);
        if (!"ignore".equals(onPowerSave) && !"stop".equals(onPowerSave)) {
            throw new IOException("CONFIG_INVALID on_power_save");
        }
        requireRange("power_debounce", powerDebounce, 0, 600);
        requireRange("power_state_max_age", powerStateMaxAge, 5, 3600);
        requireRange("playerbots_bots", playerbotsBots, 0, 1000);
        if (MODE_LOCAL.equals(networkMode) ?
                !LocalNetwork.THIS_DEVICE.equals(networkAddress) :
                (!MODE_LAN.equals(networkMode) &&
                        !MODE_CUSTOM.equals(networkMode)) ||
                        !LocalNetwork.problem(networkAddress).isEmpty()) {
            throw new IOException("CONFIG_INVALID network_address");
        }
        long startBudget = (long) startupTimeout * (restartAttempts + 1) +
                (long) restartBackoff * restartAttempts;
        if (startBudget > 3270) {
            throw new IOException("CONFIG_INVALID start budget too long");
        }
    }

    /** The address for the game client; it knows the standard port itself. */
    public static String address(int authPort) {
        return address(LocalNetwork.THIS_DEVICE, authPort);
    }

    private static String address(String host, int authPort) {
        return authPort == STANDARD_AUTH_PORT ? host : host + ":" + authPort;
    }

    /** What to put into the game client for this server. */
    public String realmlist() {
        return address(networkAddress, authPort);
    }

    public String networkMode() {
        return networkMode;
    }

    public String networkAddress() {
        return networkAddress;
    }

    public boolean thisDeviceOnly() {
        return MODE_LOCAL.equals(networkMode);
    }

    /** These settings offered elsewhere; the address counts unless local. */
    public CompanionSettings withNetwork(String mode, String address)
            throws IOException {
        CompanionSettings copy = withGamePorts(authPort, worldPort);
        copy.networkMode = mode;
        copy.networkAddress = MODE_LOCAL.equals(mode) ?
                LocalNetwork.THIS_DEVICE : address;
        copy.validate();
        return copy;
    }

    public boolean standardPorts() {
        return authPort == STANDARD_AUTH_PORT &&
                worldPort == STANDARD_WORLD_PORT;
    }

    /** These settings with other game ports. */
    public CompanionSettings withGamePorts(int auth, int world)
            throws IOException {
        CompanionSettings copy = new CompanionSettings();
        for (Map.Entry<String, String> entry : toMap().entrySet()) {
            copy.set(entry.getKey(), entry.getValue());
        }
        copy.authPort = auth;
        copy.worldPort = world;
        while (copy.controlPort == auth || copy.controlPort == world) {
            copy.controlPort = copy.controlPort == 65535 ? 1024 :
                    copy.controlPort + 1;
        }
        return copy;
    }

    public String diagnosticsSummary() throws IOException {
        validate();
        return "auth_port=" + authPort +
                ";world_port=" + worldPort +
                ";control_port=" + controlPort +
                ";startup_timeout=" + startupTimeout +
                ";shutdown_timeout=" + shutdownTimeout +
                ";restart_attempts=" + restartAttempts +
                ";restart_backoff=" + restartBackoff +
                ";idle_timeout=" + idleTimeout +
                ";battery_stop_percent=" + batteryStopPercent +
                ";battery_start_min_percent=" + batteryStartMinPercent +
                ";on_power_save=" + onPowerSave +
                ";power_debounce=" + powerDebounce +
                ";power_state_max_age=" + powerStateMaxAge +
                ";playerbots_bots=" + playerbotsBots +
                // Not the address: the text is made to be passed on.
                ";network_mode=" + networkMode;
    }

    public static boolean backendChanged(CompanionSettings before,
                                         CompanionSettings after)
            throws IOException {
        if (before == null || after == null) {
            throw new IOException("SETTINGS_ARGUMENT_NULL");
        }
        before.validate();
        after.validate();
        return !before.toMap().equals(after.toMap());
    }

    /**
     * How long the backend may take for one start. Has to be the same as
     * wait_seconds() in companion_start_budget.hpp: all attempts, up to 25
     * minutes more while the world is loading, and the time to stop again.
     */
    public int startBudgetSeconds() throws IOException {
        validate();
        int attempts = startupTimeout * (restartAttempts + 1) +
                restartBackoff * restartAttempts;
        int loading = Math.max(0, Math.min(1500, 3270 - attempts));
        return attempts + loading + 3 * shutdownTimeout + 30;
    }

    /**
     * The settings of this installation. While none are saved, a server that
     * is set up already keeps the ports it was set up with, even if a newer
     * app would choose others for a new one.
     */
    public static CompanionSettings load(CompanionLayout layout)
            throws IOException {
        CompanionSettings settings = load(layout.settingsFile());
        if (Files.exists(layout.settingsFile(), LinkOption.NOFOLLOW_LINKS)) {
            return settings;
        }
        int[] ports;
        try {
            ports = PortSync.unsavedPorts(layout);
        } catch (IOException exc) {
            // The start reports damaged files; a restore replaces them.
            return settings;
        }
        return ports == null || (ports[0] == settings.authPort &&
                ports[1] == settings.worldPort) ? settings :
                settings.withGamePorts(ports[0], ports[1]);
    }

    public static CompanionSettings load(Path path) throws IOException {
        CompanionSettings settings = defaults();
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return settings;
        }
        FileModes.requireNotSymlink(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("SETTINGS_NOT_REGULAR");
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String raw : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                throw new IOException("SETTINGS_INVALID");
            }
            String key = line.substring(0, eq).trim();
            String value = line.substring(eq + 1).trim();
            if (values.put(key, value) != null) {
                throw new IOException("SETTINGS_DUPLICATE " + key);
            }
        }
        if (values.containsKey("format") && !FORMAT.equals(values.remove("format"))) {
            throw new IOException("SETTINGS_FORMAT_INVALID");
        }
        boolean hasPlayerbots = values.containsKey("playerbots_bots");
        for (Map.Entry<String, String> entry : values.entrySet()) {
            settings.set(entry.getKey(), entry.getValue());
        }
        if (!hasPlayerbots) {
            settings.playerbotsBots = 0;
        }
        settings.validate();
        return settings;
    }

    public void save(Path path) throws IOException {
        validate();
        List<String> keys = new ArrayList<>(toMap().keySet());
        Collections.sort(keys);
        StringBuilder out = new StringBuilder();
        out.append("format=").append(FORMAT).append('\n');
        Map<String, String> values = toMap();
        for (String key : keys) {
            out.append(key).append('=').append(values.get(key)).append('\n');
        }
        FileModes.writeAtomic(path, out.toString());
    }

    public Map<String, String> toMap() {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("auth_port", Integer.toString(authPort));
        values.put("world_port", Integer.toString(worldPort));
        values.put("control_port", Integer.toString(controlPort));
        values.put("startup_timeout", Integer.toString(startupTimeout));
        values.put("shutdown_timeout", Integer.toString(shutdownTimeout));
        values.put("restart_attempts", Integer.toString(restartAttempts));
        values.put("restart_backoff", Integer.toString(restartBackoff));
        values.put("idle_timeout", Integer.toString(idleTimeout));
        values.put("battery_stop_percent", Integer.toString(batteryStopPercent));
        values.put("battery_start_min_percent",
                Integer.toString(batteryStartMinPercent));
        values.put("on_power_save", onPowerSave);
        values.put("power_debounce", Integer.toString(powerDebounce));
        values.put("power_state_max_age", Integer.toString(powerStateMaxAge));
        values.put("playerbots_bots", Integer.toString(playerbotsBots));
        // Written only by choice: without it the file is as it always was.
        if (!thisDeviceOnly()) {
            values.put("network_mode", networkMode);
            values.put("network_address", networkAddress);
        }
        return values;
    }

    private void set(String key, String value) throws IOException {
        switch (key) {
            case "auth_port": authPort = parseInt(key, value); break;
            case "world_port": worldPort = parseInt(key, value); break;
            case "control_port": controlPort = parseInt(key, value); break;
            case "startup_timeout": startupTimeout = parseInt(key, value); break;
            case "shutdown_timeout": shutdownTimeout = parseInt(key, value); break;
            case "restart_attempts": restartAttempts = parseInt(key, value); break;
            case "restart_backoff": restartBackoff = parseInt(key, value); break;
            case "idle_timeout": idleTimeout = parseInt(key, value); break;
            case "battery_stop_percent":
                batteryStopPercent = parseInt(key, value);
                break;
            case "battery_start_min_percent":
                batteryStartMinPercent = parseInt(key, value);
                break;
            case "on_power_save": onPowerSave = value; break;
            case "power_debounce": powerDebounce = parseInt(key, value); break;
            case "power_state_max_age":
                powerStateMaxAge = parseInt(key, value);
                break;
            case "playerbots_bots":
                playerbotsBots = parseInt(key, value);
                break;
            case "network_mode": networkMode = value; break;
            case "network_address": networkAddress = value; break;
            default:
                throw new IOException("SETTINGS_UNKNOWN_KEY " + key);
        }
    }

    private static int parseInt(String key, String value) throws IOException {
        if (value.isEmpty() || value.length() > 10) {
            throw new IOException("SETTINGS_INVALID " + key);
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < '0' || ch > '9') {
                throw new IOException("SETTINGS_INVALID " + key);
            }
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exc) {
            throw new IOException("SETTINGS_INVALID " + key, exc);
        }
    }

    private static void requireRange(String name, int value, int min, int max)
            throws IOException {
        if (value < min || value > max) {
            throw new IOException("CONFIG_INVALID " + name);
        }
    }
}
