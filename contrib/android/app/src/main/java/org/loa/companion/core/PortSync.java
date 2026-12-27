package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Changes the game ports and the address they are offered at as one thing: in
 * the settings, the server's own files, the helper's file and the realm list.
 * What was cut off is taken back or finished; the settings decide which.
 */
public final class PortSync {
    /**
     * For the server's files: each byte is one character and comes back as it
     * was, whatever encoding the owner's comments have.
     */
    static final Charset EVERY_BYTE = StandardCharsets.ISO_8859_1;

    private static final String FORMAT = "loa-port-sync/v1";
    private static final String JOURNAL = "port-sync.journal";
    private static final String BACKUP_DIR = "port-backups";

    public interface RealmUpdater {
        void setWorldPort(int oldPort, int newPort) throws IOException;

        /** Port and address in one step; it may have been done already. */
        default void setAddress(int oldPort, int newPort, String address)
                throws IOException {
            throw new IOException("REALMLIST_ADDRESS_UNSUPPORTED");
        }
    }

    public interface SettingsWriter {
        void save(CompanionSettings settings) throws IOException;
    }

    private PortSync() {
    }

    public static boolean hasPending(CompanionLayout layout)
            throws IOException {
        if (layout == null) {
            throw new IOException("PORT_SYNC_ARGUMENT_NULL");
        }
        layout.ensureLayout();
        return Files.exists(journalPath(layout), LinkOption.NOFOLLOW_LINKS);
    }

    public static void apply(CompanionLayout layout, CompanionSettings before,
                             CompanionSettings after, Path nativeLibDir,
                             RealmUpdater updater, SettingsWriter writer)
            throws IOException {
        synchronized (ConfigFiles.WRITERS) {
            applyLocked(layout, before, after, nativeLibDir, updater, writer);
        }
    }

    /**
     * Offers a stopped server at the address of {@code after}. Corrects files
     * and realm list as well if only those were wrong.
     */
    public static void moveTo(CompanionLayout layout, CompanionSettings after,
                              Path nativeLibDir, RealmUpdater updater,
                              StoppedHold hold) throws IOException {
        if (hold == null) {
            throw new IOException("PORT_SYNC_ARGUMENT_NULL");
        }
        synchronized (ConfigFiles.WRITERS) {
            hold.verify();
            CompanionSettings before = CompanionSettings.load(layout);
            adoptRestoredLocked(layout, before, nativeLibDir, updater);
            applyLocked(layout, before, after, nativeLibDir, updater,
                    settings -> settings.save(layout.settingsFile()));
            if (before.networkAddress().equals(after.networkAddress())) {
                updater.setAddress(after.worldPort, after.worldPort,
                        after.networkAddress());
            }
        }
    }

    private static void applyLocked(CompanionLayout layout,
                                    CompanionSettings before,
                                    CompanionSettings after,
                                    Path nativeLibDir, RealmUpdater updater,
                                    SettingsWriter writer)
            throws IOException {
        if (layout == null || before == null || after == null ||
                nativeLibDir == null || updater == null || writer == null) {
            throw new IOException("PORT_SYNC_ARGUMENT_NULL");
        }
        before.validate();
        after.validate();
        layout.ensureLayout();
        if (!Files.notExists(layout.socketPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("RUNTIME_NOT_STOPPED");
        }
        if (Files.exists(journalPath(layout), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("PORT_SYNC_PENDING");
        }
        BackendConfig newBackend = BackendConfig.create(layout, nativeLibDir,
                after);
        Path auth = authConfig(layout);
        Path world = worldConfig(layout);
        Path backend = layout.backendConfig();
        boolean portsChanged = before.authPort != after.authPort ||
                before.worldPort != after.worldPort;
        String formerAddress = before.networkAddress();
        String address = after.networkAddress();
        boolean dbInit = CompanionOperations.hasCompletedDbInit(layout);
        if (!portsChanged && address.equals(formerAddress)) {
            writeSimple(layout, before, after, newBackend, backend, writer);
            return;
        }
        boolean hasAuth = Files.exists(auth, LinkOption.NOFOLLOW_LINKS);
        boolean hasWorld = Files.exists(world, LinkOption.NOFOLLOW_LINKS);
        if (!dbInit) {
            if (hasAuth || hasWorld) {
                throw new IOException("CONFIG_UNEXPECTED");
            }
            writeSimple(layout, before, after, newBackend, backend, writer);
            return;
        }
        requireConfig(auth);
        requireConfig(world);
        String authText = readConfig(auth);
        String worldText = readConfig(world);
        int authCurrent = configPort(authText, "RealmServerPort",
                before.authPort, after.authPort, formerAddress, address);
        int worldCurrent = configPort(worldText, "WorldServerPort",
                before.worldPort, after.worldPort, formerAddress, address);
        if (!bindAddress(authText).equals(bindAddress(worldText))) {
            throw new IOException("UNEXPECTED_ENDPOINT");
        }
        if ((authCurrent == before.authPort) !=
                (worldCurrent == before.worldPort)) {
            throw new IOException("UNEXPECTED_SERVER_PORT");
        }
        boolean backendExists = Files.exists(backend, LinkOption.NOFOLLOW_LINKS);
        String backendText = backendExists ? readConfig(backend) : null;
        Path backups = layout.stateDir().resolve(BACKUP_DIR);
        FileModes.ensurePrivateDir(backups);
        writeBackup(backups.resolve("authserver.conf.bak"), authText);
        writeBackup(backups.resolve("worldserver.conf.bak"), worldText);
        if (backendExists) {
            writeBackup(backups.resolve("backend.conf.bak"), backendText);
        } else {
            Files.deleteIfExists(backups.resolve("backend.conf.bak"));
        }
        Path journal = journalPath(layout);
        FileModes.requireNotSymlink(journal);
        FileModes.writeAtomic(journal, renderJournal(before, after));

        String newAuth = replaceEndpoint(authText, "RealmServerPort",
                after.authPort, address);
        String newWorld = replaceEndpoint(worldText, "WorldServerPort",
                after.worldPort, address);
        try {
            if (!newAuth.equals(authText)) {
                writeConfig(auth, newAuth);
            }
            if (!newWorld.equals(worldText)) {
                writeConfig(world, newWorld);
            }
            newBackend.write(backend);
            updateRealm(updater, before.worldPort, formerAddress,
                    after.worldPort, address);
            writer.save(after);
            Files.deleteIfExists(journal);
        } catch (IOException | RuntimeException exc) {
            String rollbackFailure = rollback(layout, before, after, auth,
                    world, backend, authText, worldText, backendText,
                    backendExists, updater, writer);
            if (rollbackFailure == null) {
                Files.deleteIfExists(journal);
                throw exc;
            }
            IOException failure = new IOException(
                    "PORT_SYNC_ROLLBACK_FAILED " + safeMessage(exc));
            failure.addSuppressed(new IOException(rollbackFailure));
            throw failure;
        }
    }

    private static void updateRealm(RealmUpdater updater, int oldPort,
                                    String oldAddress, int newPort,
                                    String newAddress) throws IOException {
        if (!newAddress.equals(oldAddress) || (oldPort != newPort &&
                !LocalNetwork.THIS_DEVICE.equals(newAddress))) {
            updater.setAddress(oldPort, newPort, newAddress);
        } else if (oldPort != newPort) {
            updater.setWorldPort(oldPort, newPort);
        }
    }

    /**
     * The ports of a server without saved settings, or null before there is
     * one. A change that was interrupted has not saved its settings, so the
     * former ports still count.
     */
    static int[] unsavedPorts(CompanionLayout layout) throws IOException {
        Path journal = journalPath(layout);
        if (Files.notExists(journal, LinkOption.NOFOLLOW_LINKS)) {
            return configuredPorts(layout);
        }
        Map<String, String> fields = readJournal(journal);
        return new int[]{parseStoredPort(fields.get("old_auth")),
                parseStoredPort(fields.get("old_world"))};
    }

    /** The ports in the server's own files, or null before they exist. */
    static int[] configuredPorts(CompanionLayout layout) throws IOException {
        Path auth = authConfig(layout);
        Path world = worldConfig(layout);
        if (Files.notExists(auth, LinkOption.NOFOLLOW_LINKS) ||
                Files.notExists(world, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        requireConfig(auth);
        requireConfig(world);
        return new int[]{
                configPort(readConfig(auth), "RealmServerPort", -1, -1),
                configPort(readConfig(world), "WorldServerPort", -1, -1)};
    }

    /**
     * A restored backup brings the ports and the address it was made with; the
     * server refuses to start when they differ from the settings. Gives the
     * server's files and the realm those of the settings. False if they had
     * them.
     */
    public static boolean adoptRestored(CompanionLayout layout,
                                        CompanionSettings settings,
                                        Path nativeLibDir,
                                        RealmUpdater updater)
            throws IOException {
        synchronized (ConfigFiles.WRITERS) {
            return adoptRestoredLocked(layout, settings, nativeLibDir,
                    updater);
        }
    }

    private static boolean adoptRestoredLocked(CompanionLayout layout,
                                               CompanionSettings settings,
                                               Path nativeLibDir,
                                               RealmUpdater updater)
            throws IOException {
        if (layout == null || settings == null) {
            throw new IOException("PORT_SYNC_ARGUMENT_NULL");
        }
        // A start reads them first; the owner may have changed them since.
        if (Files.exists(layout.settingsFile(), LinkOption.NOFOLLOW_LINKS) &&
                !CompanionSettings.load(layout.settingsFile()).toMap().equals(
                        settings.toMap())) {
            throw new IOException("SETTINGS_CHANGED_MEANWHILE");
        }
        int[] ports = configuredPorts(layout);
        if (ports == null) {
            throw new IOException("CONFIG_MISSING");
        }
        int auth = ports[0];
        int world = ports[1];
        String address = bindAddress(readConfig(authConfig(layout)));
        if (!address.equals(bindAddress(readConfig(worldConfig(layout))))) {
            throw new IOException("UNEXPECTED_ENDPOINT");
        }
        if (auth == settings.authPort && world == settings.worldPort &&
                address.equals(settings.networkAddress())) {
            return false;
        }
        // The settings file is right already, so nothing is saved.
        apply(layout, settings.withGamePorts(auth, world).withNetwork(
                LocalNetwork.THIS_DEVICE.equals(address) ?
                        CompanionSettings.MODE_LOCAL :
                        CompanionSettings.MODE_CUSTOM, address), settings,
                nativeLibDir, updater, saved -> { });
        return true;
    }

    public static void recover(CompanionLayout layout,
                               CompanionSettings currentSettings,
                               Path nativeLibDir, RealmUpdater updater)
            throws IOException {
        synchronized (ConfigFiles.WRITERS) {
            recoverLocked(layout, currentSettings, nativeLibDir, updater);
        }
    }

    private static void recoverLocked(CompanionLayout layout,
                                      CompanionSettings currentSettings,
                                      Path nativeLibDir, RealmUpdater updater)
            throws IOException {
        if (layout == null || currentSettings == null ||
                nativeLibDir == null || updater == null) {
            throw new IOException("PORT_SYNC_ARGUMENT_NULL");
        }
        currentSettings.validate();
        layout.ensureLayout();
        if (!Files.notExists(layout.socketPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("RUNTIME_NOT_STOPPED");
        }
        Path journal = journalPath(layout);
        if (!Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Map<String, String> fields = readJournal(journal);
        int oldAuth = parseStoredPort(fields.get("old_auth"));
        int oldWorld = parseStoredPort(fields.get("old_world"));
        int newAuth = parseStoredPort(fields.get("new_auth"));
        int newWorld = parseStoredPort(fields.get("new_world"));
        String oldAddress = storedAddress(fields.get("old_address"));
        String newAddress = storedAddress(fields.get("new_address"));
        String address = currentSettings.networkAddress();
        boolean settingsOld = currentSettings.authPort == oldAuth &&
                currentSettings.worldPort == oldWorld &&
                address.equals(oldAddress);
        boolean settingsNew = currentSettings.authPort == newAuth &&
                currentSettings.worldPort == newWorld &&
                address.equals(newAddress);
        if (!settingsOld && !settingsNew) {
            throw new IOException("PORT_SYNC_JOURNAL_CONFLICT");
        }
        Path auth = authConfig(layout);
        Path world = worldConfig(layout);
        Path backend = layout.backendConfig();
        requireConfig(auth);
        requireConfig(world);
        if (settingsOld) {
            Path backups = layout.stateDir().resolve(BACKUP_DIR);
            Path authBackup = backups.resolve("authserver.conf.bak");
            Path worldBackup = backups.resolve("worldserver.conf.bak");
            if (!isRegular(authBackup) || !isRegular(worldBackup)) {
                throw new IOException("PORT_SYNC_BACKUP_MISSING");
            }
            String backupAuth = readConfig(authBackup);
            String backupWorld = readConfig(worldBackup);
            configPort(backupAuth, "RealmServerPort", oldAuth, oldAuth,
                    oldAddress);
            configPort(backupWorld, "WorldServerPort", oldWorld, oldWorld,
                    oldAddress);
            writeConfig(auth, backupAuth);
            writeConfig(world, backupWorld);
            Path backendBackup = backups.resolve("backend.conf.bak");
            if (isRegular(backendBackup)) {
                writeConfig(backend, readConfig(backendBackup));
            } else {
                BackendConfig.create(layout, nativeLibDir, currentSettings)
                        .write(backend);
            }
            updateRealm(updater, newWorld, newAddress, oldWorld, oldAddress);
            Files.deleteIfExists(journal);
            return;
        }
        String authText = readConfig(auth);
        String worldText = readConfig(world);
        configPort(authText, "RealmServerPort", oldAuth, newAuth,
                oldAddress, newAddress);
        configPort(worldText, "WorldServerPort", oldWorld, newWorld,
                oldAddress, newAddress);
        writeConfig(auth, replaceEndpoint(authText,
                "RealmServerPort", newAuth, newAddress));
        writeConfig(world, replaceEndpoint(worldText,
                "WorldServerPort", newWorld, newAddress));
        BackendConfig.create(layout, nativeLibDir, currentSettings)
                .write(backend);
        updateRealm(updater, oldWorld, oldAddress, newWorld, newAddress);
        Files.deleteIfExists(journal);
    }

    private static void writeSimple(CompanionLayout layout,
                                    CompanionSettings before,
                                    CompanionSettings after,
                                    BackendConfig newBackend, Path backend,
                                    SettingsWriter writer) throws IOException {
        boolean exists = Files.exists(backend, LinkOption.NOFOLLOW_LINKS);
        String oldText = exists ? readConfig(backend) : null;
        try {
            newBackend.write(backend);
            writer.save(after);
        } catch (IOException | RuntimeException exc) {
            try {
                if (exists) {
                    writeConfig(backend, oldText);
                } else {
                    Files.deleteIfExists(backend);
                }
                writer.save(before);
            } catch (IOException rollbackExc) {
                IOException failure = new IOException(
                        "PORT_SYNC_ROLLBACK_FAILED " + safeMessage(exc));
                failure.addSuppressed(rollbackExc);
                throw failure;
            }
            throw exc;
        }
    }

    private static String rollback(CompanionLayout layout,
                                   CompanionSettings before,
                                   CompanionSettings after, Path auth,
                                   Path world, Path backend, String authText,
                                   String worldText, String backendText,
                                   boolean backendExists,
                                   RealmUpdater updater,
                                   SettingsWriter writer) {
        try {
            writeConfig(auth, authText);
            writeConfig(world, worldText);
            if (backendExists) {
                writeConfig(backend, backendText);
            } else {
                Files.deleteIfExists(backend);
            }
        } catch (IOException exc) {
            return "files: " + safeMessage(exc);
        }
        try {
            updateRealm(updater, after.worldPort, after.networkAddress(),
                    before.worldPort, before.networkAddress());
        } catch (IOException exc) {
            return "realmlist: " + safeMessage(exc);
        }
        try {
            writer.save(before);
        } catch (IOException exc) {
            return "settings: " + safeMessage(exc);
        }
        return null;
    }

    private static Path journalPath(CompanionLayout layout) throws IOException {
        return layout.stateDir().resolve(JOURNAL);
    }

    private static Path authConfig(CompanionLayout layout) {
        return layout.configDir().resolve("authserver.conf");
    }

    private static Path worldConfig(CompanionLayout layout) {
        return layout.configDir().resolve("worldserver.conf");
    }

    private static void writeBackup(Path path, String text) throws IOException {
        writeConfig(path, text);
    }

    private static boolean isRegular(Path path) {
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(path);
    }

    private static void requireConfig(Path path) throws IOException {
        FileModes.requireNotSymlink(path);
        if (!isRegular(path)) {
            throw new IOException("CONFIG_MISSING");
        }
    }

    private static String readConfig(Path path) throws IOException {
        if (!isRegular(path)) {
            throw new IOException("CONFIG_UNSAFE");
        }
        byte[] bytes = Files.readAllBytes(path);
        if (bytes.length > 4 * 1024 * 1024) {
            throw new IOException("CONFIG_INVALID");
        }
        return new String(bytes, EVERY_BYTE);
    }

    private static void writeConfig(Path path, String text)
            throws IOException {
        FileModes.writeAtomic(path, text.getBytes(EVERY_BYTE));
    }

    /** The one address of a server file; anything unusual is refused. */
    private static String bindAddress(String text) throws IOException {
        String bind = null;
        for (String line : text.split("\n", -1)) {
            String trimmed = line.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0 ||
                    !"BindIP".equals(trimmed.substring(0, eq).trim())) {
                continue;
            }
            String raw = trimmed.substring(eq + 1).trim();
            if (bind != null || raw.length() < 2 || !raw.startsWith("\"") ||
                    !raw.endsWith("\"")) {
                throw new IOException("UNEXPECTED_ENDPOINT");
            }
            bind = raw.substring(1, raw.length() - 1);
        }
        if (!LocalNetwork.allowed(bind)) {
            throw new IOException("UNEXPECTED_ENDPOINT");
        }
        return bind;
    }

    /**
     * The port must be one of the two, unless both are negative, and the
     * address one of those named, if any is.
     */
    private static int configPort(String text, String key, int first,
                                  int second, String... addresses)
            throws IOException {
        Integer value = null;
        int count = 0;
        for (String line : text.split("\n", -1)) {
            String trimmed = line.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = trimmed.substring(0, eq).trim();
            String raw = trimmed.substring(eq + 1).trim();
            if (key.equals(name)) {
                count++;
                if (value != null) {
                    throw new IOException("CONFIG_DUPLICATE " + key);
                }
                value = parsePortValue(raw);
                if (first >= 0 && value != first && value != second) {
                    throw new IOException("UNEXPECTED_SERVER_PORT");
                }
            }
        }
        String bind = bindAddress(text);
        if (count != 1 || value == null || (addresses.length > 0 &&
                !Arrays.asList(addresses).contains(bind))) {
            throw new IOException("UNEXPECTED_ENDPOINT");
        }
        return value;
    }

    /** For a text that has been checked; all other lines stay as they are. */
    private static String replaceEndpoint(String text, String key, int port,
                                          String address) throws IOException {
        String[] lines = text.split("\n", -1);
        boolean replaced = false;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = trimmed.substring(0, eq).trim();
            boolean isPort = key.equals(name);
            if (isPort || "BindIP".equals(name)) {
                // Only the value: the spacing around it is the owner's.
                String line = lines[i];
                String former = trimmed.substring(eq + 1).trim();
                int at = line.indexOf(former, line.indexOf('=') + 1);
                lines[i] = line.substring(0, at) + (isPort ?
                        Integer.toString(port) : "\"" + address + "\"") +
                        line.substring(at + former.length());
                replaced |= isPort;
            }
        }
        if (!replaced) {
            throw new IOException("CONFIG_KEY_MISSING " + key);
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                out.append('\n');
            }
            out.append(lines[i]);
        }
        return out.toString();
    }

    private static int parsePortValue(String raw) throws IOException {
        if (raw.isEmpty() || raw.length() > 5) {
            throw new IOException("UNEXPECTED_SERVER_PORT");
        }
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch < '0' || ch > '9') {
                throw new IOException("UNEXPECTED_SERVER_PORT");
            }
        }
        int value = Integer.parseInt(raw);
        if (value < 1 || value > 65535) {
            throw new IOException("UNEXPECTED_SERVER_PORT");
        }
        return value;
    }

    private static String renderJournal(CompanionSettings before,
                                        CompanionSettings after) {
        boolean local = LocalNetwork.THIS_DEVICE.equals(
                before.networkAddress()) && LocalNetwork.THIS_DEVICE.equals(
                after.networkAddress());
        return "format=" + FORMAT + "\n" +
                "old_auth=" + before.authPort + "\n" +
                "old_world=" + before.worldPort + "\n" +
                "new_auth=" + after.authPort + "\n" +
                "new_world=" + after.worldPort + "\n" + (local ? "" :
                "old_address=" + before.networkAddress() + "\n" +
                "new_address=" + after.networkAddress() + "\n");
    }

    private static Map<String, String> readJournal(Path path)
            throws IOException {
        FileModes.requireNotSymlink(path);
        if (!isRegular(path) || Files.size(path) > 1024) {
            throw new IOException("PORT_SYNC_JOURNAL_INVALID");
        }
        Map<String, String> values = new LinkedHashMap<>();
        String text = new String(Files.readAllBytes(path),
                StandardCharsets.UTF_8);
        for (String raw : text.split("\n", -1)) {
            if (raw.isEmpty()) {
                continue;
            }
            int eq = raw.indexOf('=');
            if (eq <= 0) {
                throw new IOException("PORT_SYNC_JOURNAL_INVALID");
            }
            String key = raw.substring(0, eq);
            String value = raw.substring(eq + 1);
            if (values.put(key, value) != null) {
                throw new IOException("PORT_SYNC_JOURNAL_INVALID");
            }
        }
        if (!FORMAT.equals(values.get("format")) ||
                values.size() != (values.containsKey("old_address") &&
                        values.containsKey("new_address") ? 7 : 5) ||
                !values.containsKey("old_auth") ||
                !values.containsKey("old_world") ||
                !values.containsKey("new_auth") ||
                !values.containsKey("new_world")) {
            throw new IOException("PORT_SYNC_JOURNAL_INVALID");
        }
        return values;
    }

    /** Not named while the server was and stays on this device only. */
    private static String storedAddress(String raw) throws IOException {
        if (raw != null && !LocalNetwork.allowed(raw)) {
            throw new IOException("PORT_SYNC_JOURNAL_INVALID");
        }
        return raw == null ? LocalNetwork.THIS_DEVICE : raw;
    }

    private static int parseStoredPort(String raw) throws IOException {
        if (raw == null) {
            throw new IOException("PORT_SYNC_JOURNAL_INVALID");
        }
        return parsePortValue(raw);
    }

    private static String safeMessage(Exception exc) {
        String message = exc.getMessage();
        return message == null ? exc.getClass().getSimpleName() : message;
    }
}
