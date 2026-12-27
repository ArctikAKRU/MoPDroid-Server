package org.loa.companion.core;

import java.util.HashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class FailureHints {
    public static final String RECOVERY_CHECKING_MESSAGE =
            "The server stopped unexpectedly. Checking your data and " +
                    "restarting the server\u2026";
    public static final String RECOVERY_RESTARTING_MESSAGE =
            "The server stopped unexpectedly. Restarting the server\u2026";
    public static final String RECOVERY_TAP_MESSAGE =
            "The server stopped unexpectedly. Tap Recover server to restart it.";
    public static final String RECOVERY_INTERRUPTED_MESSAGE =
            "The server was cut off while it was starting or stopping. " +
                    "Tap Recover server to start it again. Do not clear app " +
                    "data.";
    private static final String GENERIC_FAILURE_MESSAGE =
            "The server reported a failure. Open Diagnostics for details.";
    private static final Pattern CODE =
            Pattern.compile("\\b[A-Z][A-Z0-9_]{3,}\\b");
    private static final HashMap<String, String> EXACT =
            new HashMap<String, String>();

    static {
        String data = "Select the complete game-data folder with Select " +
                "game-data folder, then verify staged data; avoid symlinks " +
                "and incomplete map tiles.";
        for (String code : new String[]{
                "GAME_DATA_MISSING", "MISSING_MAPS_DIR", "EMPTY_MAPS",
                "PLACEHOLDER_MAP", "UNKNOWN_PLACEHOLDER",
                "UNRESOLVED_PLACEHOLDER", "GAME_DATA_PLACEHOLDER",
                "MMAP_COVERAGE_SIDECAR_INVALID",
                "ZERO_MAP", "MAP_SCAN_FAILED",
                "MAP_STAT_FAILED", "MAP_SYMLINK", "GAME_DATA_UNSAFE",
                "GAME_DATA_SOURCE", "GAME_MANIFEST", "IMPORT_SOURCE_INVALID",
                "IMPORT_OPEN_FAILED", "IMPORT_QUERY_FAILED",
                "IMPORT_QUERY_COLUMNS"}) {
            EXACT.put(code, data);
        }
        EXACT.put("INCOMPLETE_TILE_COVERAGE", "Some places of the game " +
                "world have no movement map and no recorded reason. The " +
                "server can run meanwhile. Stop it and open Game data: " +
                "Check movement maps looks only at these places. If that " +
                "is not offered, import the complete game data again.");
        String replay = "The installed game data was not changed. Tap Check " +
                "movement maps again; if this repeats, save the diagnostics.";
        for (String code : new String[]{"MMAP_REPLAY_DIFFERS",
                "MMAP_REPLAY_JOURNAL_INVALID", "MMAP_REPLAY_UNSAFE",
                "EXTRACTION_SKIP_REPORT_INVALID",
                "EXTRACTION_SKIP_REPORT_MISSING"}) {
            EXACT.put(code, replay);
        }
        EXACT.put("EXTRACTION_VMAPS_INCOMPLETE", "Walls, buildings or " +
                "doors are missing in what was generated or could not be " +
                "checked, so it is not used. Finished maps are kept. " +
                "Generate again. If the same code returns, report it with " +
                "all its details: then this app may be at fault and not " +
                "your game folder.");
        EXACT.put("GAME_REPAIR_PENDING", "Finish the interrupted game-data " +
                "repair first: open Game data and choose Repair missing " +
                "items.");
        String manifest = "Staged data is incomplete or does not match its " +
                "manifest. Re-import the game-data folder, then verify staged " +
                "data again.";
        for (String code : new String[]{
                "MANIFEST_VERIFY_FAILED", "GAME_DATA_HASH_MISMATCH",
                "GAME_DATA_EXTRA_FILE", "GAME_DATA_MANIFEST_INVALID",
                "EMPTY_MANIFEST", "MANIFEST_FILE_COUNT_MISMATCH",
                "MANIFEST_TOTAL_BYTES_MISMATCH", "MANIFEST_NO_FILES",
                "MANIFEST_TOO_MANY_FILES", "MANIFEST_RUNTIME_BYTES_LIMIT",
                "MANIFEST_SCHEMA_INVALID", "MANIFEST_ABI_INVALID",
                "MANIFEST_NATIVE_LIBS_DIR_INVALID",
                "MANIFEST_ENTRY_FIELDS_INVALID",
                "MANIFEST_EXECUTABLES_INVALID",
                "MANIFEST_ARTIFACTS_INVALID"}) {
            EXACT.put(code, manifest);
        }
        EXACT.put("IMPORT_CANCELLED",
                "Import was cancelled; run Select game-data folder again " +
                        "when ready.");
        EXACT.put("RUNTIME_ASSET_CANCELLED",
                "Asset preparation was cancelled; run Prepare runtime assets " +
                        "again when ready.");
        String finalization = "Verified extracted game files are retained " +
                "on this device. Tap Retry final staging (or Resume " +
                "extraction) to retry only staging and verification; do not " +
                "clear app data or re-extract unless asked.";
        EXACT.put("DATA_STAGE_FAILED", finalization);
        EXACT.put("DATA_VERIFY_FAILED", finalization);
        EXACT.put("DATA_PUBLISH_FAILED", finalization);
        EXACT.put("FINALIZATION_RETAINED", finalization);
        EXACT.put("PUBLISH_STATE_AMBIGUOUS",
                "Two copies of the game data are present and neither matches " +
                        "the saved manifest. Nothing was deleted. Copy " +
                        "redacted diagnostics before importing or " +
                        "extracting again.");
        EXACT.put("DATA_PREFLIGHT_FAILED",
                "Staging preflight failed before extraction started. Free " +
                        "private storage, avoid unsafe or symlinked app data, " +
                        "then retry; no staged game data was replaced.");
        EXACT.put("INSUFFICIENT_SPACE",
                "Free internal storage space, then retry the operation.");
        EXACT.put("EXTRACTION_THERMAL_HOT",
                "Phone battery temperature is at or above 42.0 C. Let the " +
                        "phone cool, then retry or Resume extraction; " +
                        "completed maps and verified units are saved.");
        EXACT.put("EXTRACTION_SOURCE_VALIDATION_FAILED",
                "Select the original MoP 5.4.8 folder (client target " +
                        "18414, data chain 18273) again with Generate from " +
                        "MoP 5.4.8 folder. Keep Data and its MPQ files " +
                        "unchanged.");
        EXACT.put(SourceProblem.DAMAGED,
                "A game file is damaged or missing. Get a complete 5.4.8 " +
                        "game folder and choose it again with Generate from " +
                        "MoP 5.4.8 folder. The app does not change the " +
                        "game folder.");
        EXACT.put("EXTRACTION_SOURCE_UNVALIDATED",
                "The original game folder was not validated on this device. " +
                        "Select the folder again with Generate from MoP " +
                        "5.4.8 folder.");
        EXACT.put("EXTRACTION_SOURCE_CHANGED",
                "The copied game files changed after validation. Select " +
                        "the original folder again with Generate from MoP " +
                        "5.4.8 folder.");
        EXACT.put("EXTRACTION_SOURCE_UNREADABLE",
                "The private copy of the game files could not be read just " +
                        "now. Nothing was discarded. Retry; if it repeats, " +
                        "restart the phone and Resume.");
        EXACT.put("EXTRACTION_SOURCE_ROUTE_REQUIRED",
                "Use Generate from MoP 5.4.8 folder for original game " +
                        "archives, not Import existing server data.");
        EXACT.put("DB_ALREADY_INITIALIZED",
                "Database is already initialized; use Start server, or " +
                        "restore a backup after stopping the server.");
        String database = "Free internal storage, then retry Initialize " +
                "database; if it fails again, stop the server and copy " +
                "redacted diagnostics.";
        for (String code : new String[]{
                "DB_INIT_INCOMPLETE", "DB_INIT_MARKER_INVALID", "BOOTSTRAP_FAILED",
                "BOOTSTRAP_INCOMPLETE", "BOOTSTRAP_TIMEOUT",
                "POST_INIT_FAILED", "POST_INIT_TIMEOUT", "SQL_EXEC_FAILED",
                "SQL_QUERY_FAILED", "ROOT_QUERY_FAILED", "DB_PROBE_BAD_RESULT",
                "DB_READY_TIMEOUT", "DB_SOCKET", "DB_PASSWORD",
                "DB_ROOT_PASSWORD", "DB_USER"}) {
            EXACT.put(code, database);
        }
        for (String code : new String[]{
                "DB_ALREADY_RUNNING", "DB_INIT_LOCKED"}) {
            EXACT.put(code,
                    "The database is still busy with an earlier step, for " +
                            "example because the app was closed meanwhile. " +
                            "Nothing is lost. Wait a minute, then try again; " +
                            "if it stays like this, restart the phone.");
        }
        EXACT.put("PENDING_UPDATES",
                "Restart the server and wait for bundled database updates to " +
                        "finish, then refresh readiness.");
        EXACT.put("SCHEMA_NEWER_THAN_BINARY",
                "This database was updated by a newer companion build; " +
                        "install the newer APK before starting the server.");
        String engine = "Bundled database engine failed safety checks; " +
                "reinstall the matching companion APK and copy redacted " +
                "diagnostics.";
        for (String code : new String[]{
                "DB_ENGINE_UNSUPPORTED", "ENGINE_POLICY_FAILED",
                "ENGINE_PROBE_FAILED", "SUPPORTED_ENGINE", "SUBSTITUTE_ENGINE",
                "APP_USER_OVERPRIVILEGED", "ROOT_PASSWORDLESS_ALLOWED",
                "DB_UNSAFE_DATA_DIR"}) {
            EXACT.put(code, engine);
        }
        String ports = "Another app on this phone already uses the port " +
                "of this server, most likely another copy of this server " +
                "(earlier ones are named WoWee Server). Stop the " +
                "server in that app, then start this one again. Nothing was " +
                "changed or stopped. If both have to run at the same time, " +
                "choose other ports in Settings, Server configuration.";
        for (String code : new String[]{
                "AUTH_PORT_IN_USE", "WORLD_PORT_IN_USE", "PORT_IN_USE"}) {
            EXACT.put(code, ports);
        }
        EXACT.put("INVALID_PORT", "The auth or world port in the settings " +
                "is not valid. Stop the server, correct the ports in " +
                "Settings, then start the server again.");
        String loopback = "Only loopback listeners are allowed; stop the " +
                "server, end any other process using the port, then start " +
                "the server and refresh readiness.";
        for (String code : new String[]{
                "NON_LOOPBACK_BIND", "NON_LOOPBACK_LISTENER"}) {
            EXACT.put(code, loopback);
        }
        String busy = "Wait for the current start, stop, or backup operation " +
                "to finish, then refresh status.";
        for (String code : new String[]{
                "START_BUSY", "RECOVERY_BUSY", "OPERATION_BUSY", "CONTROL_BUSY",
                "STAGE_LOCKED", "RUNTIME_STARTING", "RUNTIME_STOPPING",
                "RUNTIME_ALREADY_RUNNING", "RUNTIME_ACTIVE",
                "BACKEND_READINESS_INVALID"}) {
            EXACT.put(code, busy);
        }
        String timeout = "The server did not become ready in time. Refresh " +
                "status, free internal storage, copy redacted diagnostics, " +
                "then retry.";
        for (String code : new String[]{
                "START_TIMEOUT", "WORLD_READY_TIMEOUT", "AUTH_READY_TIMEOUT",
                "SERVER_NOT_READY", "SERVICE_NOT_READY", "BACKEND_TIMEOUT",
                "STOP_TIMEOUT", "BACKEND_READINESS_FAILED"}) {
            EXACT.put(code, timeout);
        }
        EXACT.put("WORLD_LISTENER_START_TIMEOUT",
                "The world was still loading when the time ran out. Copy " +
                "redacted diagnostics before you try again; they name the " +
                "step it stopped at.");
        String exited = "Stop and start the server; if it fails again, copy " +
                "redacted diagnostics and include this code.";
        for (String code : new String[]{
                "AUTH_EXITED", "WORLD_EXITED", "DB_EXITED",
                "SERVER_EXITED_EARLY"}) {
            EXACT.put(code, "Part of the server ended by itself. Try once " +
                    "more with the button on Home; if it fails again, copy " +
                    "redacted diagnostics before any further try and " +
                    "include this code.");
        }
        for (String code : new String[]{
                "AUTH_LISTENER_REVOKED",
                "WORLD_LISTENER_REVOKED", "DB_UNAVAILABLE",
                "LISTENER_BIND_FAILED", "LISTENER_LISTEN_FAILED",
                "LISTENER_SOCKET_FAILED", "LISTENER_CHANNEL_FAILED",
                "SOCKET_TABLE_UNREADABLE", "RUNTIME_DEGRADED",
                "RUNTIME_FAILED", "LIFECYCLE_FAILED"}) {
            EXACT.put(code, exited);
        }
        String system = " Diagnostics shows what Android recorded, the last " +
                "loading step and the memory in use.";
        EXACT.put("APP_ENDED_LOW_MEMORY", "Android ended the app and its " +
                "server because the phone was short of memory. Close other " +
                "apps or set fewer bots, then tap Recover server." + system);
        EXACT.put("APP_ENDED_RESOURCES", "Android ended the app and its " +
                "server because of their power or memory use. Allow the app " +
                "to run without battery restrictions, then tap Recover " +
                "server." + system);
        EXACT.put("APP_ENDED_BY_USER", "The app was closed by Force stop or " +
                "in the phone's settings, and its server with it. Tap " +
                "Recover server.");
        EXACT.put("APP_ENDED_UPDATE", "The app was updated while its server " +
                "was running. Tap Recover server.");
        EXACT.put("APP_ENDED_CRASH", "The app crashed or stopped answering, " +
                "and its server ended with it." + system);
        for (String code : new String[]{"APP_ENDED_BY_SIGNAL",
                "APP_ENDED_OTHER", "RUNTIME_KILLED"}) {
            EXACT.put(code, "The phone's system ended the server from " +
                    "outside. The server did not report an error of its own." +
                    " If it happens when another app opens, see \"Keep the " +
                    "server running\" on Home." + system);
        }
        EXACT.put("RESTART_LIMIT", "The phone ended the server again and " +
                "again, so it is not started by itself any more. See " +
                "\"Keep the server running\" on Home, then tap Recover " +
                "server." + system);
        EXACT.put("RESTART_UNCLEAR", "The app was ended, and what is left " +
                "of its server could not be verified. Nothing was started " +
                "or stopped. Open the app and check the server card.");
        EXACT.put("RESTART_REFUSED", "The phone ended the server and did " +
                "not let this app start it again in the background. Open " +
                "the app and tap Recover server. The Battery setting " +
                "Unrestricted allows it.");
        EXACT.put("RESTART_STOPPED", "The server had stopped by itself " +
                "before this app was ended. It was not started again.");
        EXACT.put("RESTART_BY_OWNER", "This app was stopped by hand or by " +
                "a cleaning function of the phone, and the server with it. " +
                "It was not started again. Open the app and tap Recover " +
                "server.");
        EXACT.put("RESTART_CUT_OFF", "The app was ended while the server " +
                "was starting or stopping. Tap Recover server.");
        EXACT.put("SERVER_ENDED_UNSEEN", "The server ended without a reason " +
                "that the app or Android recorded. This also happens when " +
                "the phone restarts." + system);
        for (String code : new String[]{
                "SUPERVISOR_IDENTITY_DEAD", "SUPERVISOR_IDENTITY_MISMATCH",
                "SUPERVISOR_IDENTITY_ZOMBIE"}) {
            EXACT.put(code, RECOVERY_TAP_MESSAGE);
        }
        String identity = "The app could not verify the running server's process identity, so controls will not signal it. Recheck status; if this repeats, copy redacted diagnostics.";
        for (String code : new String[]{
                "SUPERVISOR_IDENTITY_MISSING", "SUPERVISOR_IDENTITY_MALFORMED",
                "SUPERVISOR_IDENTITY_UNREADABLE",
                "RUNTIME_TELEMETRY_STALE", "RUNTIME_STATE_STALE"}) {
            EXACT.put(code, identity);
        }
        String unverifiedState = "The app could not verify trustworthy runtime state or telemetry, so controls will not restart or signal it. Recheck status; if this repeats, copy redacted diagnostics.";
        for (String code : new String[]{
                "RUNTIME_TELEMETRY_UNAVAILABLE", "RUNTIME_TELEMETRY_INVALID",
                "RUNTIME_STATE_INVALID", "RECOVERY_NOT_SAFE",
                "RECOVERY_GENERATION_CHANGED", "RECOVERY_STOP_UNCONFIRMED",
                "RECOVERY_STOP_FAILED"}) {
            EXACT.put(code, unverifiedState);
        }
        EXACT.put("RECOVERY_MANUAL_STOP",
                "Automatic recovery is off because the server was stopped manually. Tap Start server when you want to run it again.");
        EXACT.put("RECOVERY_PENDING_ACTION",
                "The previous server stopped during launch or shutdown. Restart the device, then tap Recover server. Do not clear app data.");
        EXACT.put("RECOVERY_STATE_LOST",
                "The record of the last server run is missing, so the app cannot tell whether that run ended. Restart the device, then tap Start server. Do not clear app data.");
        EXACT.put("RECOVERY_BOOT_UNVERIFIED",
                "The app could not verify the device restart needed for recovery. Restart the device, then try again; do not clear app data.");
        EXACT.put("RUNTIME_STOP_PENDING",
                "The server is still stopping. Wait for it to finish, then recheck status before starting.");
        EXACT.put("STOP_UNVERIFIED",
                "Stop requested. Cleanup is unverified; restart the device before starting.");
        EXACT.put("RECOVERY_ORPHAN_UNVERIFIED",
                "A saved server process could not be verified. Recheck status and copy redacted diagnostics before retrying.");
        EXACT.put("RECOVERY_ORPHAN_ALIVE",
                "A previous server process did not exit during recovery. Recheck status before retrying.");
        EXACT.put("RECOVERY_DB_UNAVAILABLE",
                "The local database folder failed safety checks. Keep the app data intact and copy redacted diagnostics before retrying.");
        EXACT.put("RECOVERY_DB_IN_USE",
                "Another database process is still using the local server data. Wait for it to exit or restart the device; existing data was not changed.");
        EXACT.put("RECOVERY_LOCK_UNSAFE",
                "The runtime lock failed safety checks. Recheck status and copy redacted diagnostics before retrying.");
        EXACT.put("RECOVERY_LOCK_UNAVAILABLE",
                "The runtime lock could not be checked. Recheck status before retrying.");
        String socketUnsafe = "An unexpected object was found at the local database socket path. It was left untouched. Recheck status and copy redacted diagnostics; do not clear app data.";
        for (String code : new String[]{
                "SOCKET_TYPE_UNSAFE", "SOCKET_OWNER_UNSAFE",
                "SOCKET_PARENT_UNSAFE"}) {
            EXACT.put(code, socketUnsafe);
        }
        EXACT.put("SOCKET_ACCESS_DENIED",
                "The app could not verify the local database socket because access was denied. It was left untouched. Restart the device, then retry safely.");
        EXACT.put("SOCKET_STATE_AMBIGUOUS",
                "The local database socket state could not be verified, so it was left untouched. Restart the device, then retry safely; do not clear app data.");
        EXACT.put("SOCKET_CHANGED",
                "The local database socket changed during recovery checks and was left untouched. Recheck status, then retry safely.");
        EXACT.put("SOCKET_CLEANUP_FAILED",
                "The stale local database socket could not be cleaned up. Recheck status, then retry; do not clear app data.");
        EXACT.put("RUNTIME_LOCKED",
                "Another runtime operation is active. Wait for it to finish, then recheck status.");
        EXACT.put("PLAYERBOTS_CONFIG_FAILED",
                "Verify the game-data folder includes the playerbots " +
                        "configuration, then restart the server.");
        EXACT.put("BATTERY_START_REFUSED",
                "Charge the device or lower the battery thresholds in " +
                        "Settings, then start the server again.");
        EXACT.put("INVALID_BATTERY_LEVEL",
                "Check the battery thresholds in Settings and save them again.");
        EXACT.put("INVALID_ACCOUNT_USERNAME",
                "Enter a 1-16 character account name using letters, digits, " +
                        "or underscores (the original client limit); it is " +
                        "stored uppercase.");
        EXACT.put("INVALID_ACCOUNT_PASSWORD",
                "Enter a 1-16 character single-line printable ASCII password " +
                        "(spaces and symbols allowed; the original client " +
                        "limit). It is never logged or shown in diagnostics.");
        EXACT.put("ACCOUNT_EXISTS",
                "That account already exists; choose another account name or " +
                        "use the existing account. Its password and rights " +
                        "were not changed.");
        EXACT.put("DATABASE_ACCESS_FAILED",
                "The database did not answer. If the server is just " +
                        "starting or stopping, check again in a moment.");
        EXACT.put("DATABASE_ACCESS_OUTPUT_INVALID",
                "The database gave an unexpected answer. Copy redacted " +
                        "diagnostics.");
        EXACT.put("ACCOUNT_GM_UNSUPPORTED",
                "This database cannot give GM rights safely, so no account " +
                        "was created. Start the server once, let its " +
                        "database updates finish, then try again.");
        EXACT.put("ACCOUNT_GM_NOT_CREATED",
                "The GM rights could not be stored, so no account was " +
                        "created. Try again, or create the account without " +
                        "GM rights.");
        EXACT.put("ACCOUNT_ROLE_UNEXPECTED",
                "The account was created, but its rights are not the ones " +
                        "you chose. Do not use it; create one with another " +
                        "name.");
        EXACT.put("UNEXPECTED_ENDPOINT",
                "The server config names an address that is neither this " +
                "device nor the one chosen in the settings, or none that is " +
                "clear. Keep the server stopped and restore a verified " +
                "backup before retrying.");
        EXACT.put("UNEXPECTED_SERVER_PORT",
                "The generated server config port does not match the saved " +
                "settings. Stop the server, refresh status, and retry the " +
                "port change.");
        EXACT.put("PORT_SYNC_PENDING",
                "A change of ports or address was interrupted and has to be " +
                "finished first. " +
                "Keep the server stopped, reopen the app, and retry.");
        EXACT.put("PORT_SYNC_ROLLBACK_FAILED",
                "The port change could not be fully rolled back; keep the " +
                "server stopped and copy redacted diagnostics before retrying.");
        EXACT.put("SETTINGS_RECOVERED_RETRY",
                "Recovered the interrupted port change. Review Settings and " +
                "save again.");
        EXACT.put("REALMLIST_PORT_SYNC_FAILED",
                "The realm list could not be updated safely. Stop the server, " +
                "free local storage, and retry the port change.");
        EXACT.put("AUTH_SCHEMA_IMPORT_FAILED",
                "The bundled auth schema did not import into the fresh " +
                        "database. Free storage and retry Initialize database.");
        EXACT.put("SQL_IMPORT_TIMEOUT",
                "Database schema import timed out. Stop the server, free " +
                        "storage, and retry Initialize database.");
        EXACT.put("DB_NOT_INITIALIZED",
                "Initialize the database before importing the server " +
                        "database package.");
        EXACT.put(WorldContent.MISSING,
                "The server database has no content yet, so the world " +
                        "server has nothing to load. Finish it on Home " +
                        "first, then tap Start server.");
        EXACT.put(BundledWorld.STORAGE_LOW,
                "There is not enough free space to fill the server " +
                        "database. Free about 2 GB on the phone and try " +
                        "again. Nothing was changed.");
        EXACT.put("DB_PACKAGE_CHECKSUM",
                "The database content does not match its checksum, so it " +
                        "was not used. Try again; if this comes back, " +
                        "install the app again over the existing one.");
        EXACT.put(WorldContent.INCOMPLETE,
                "The server database import did not finish. Continue it on " +
                        "Home, then tap Start server.");
        EXACT.put("DB_PACKAGE_PICKER_UNAVAILABLE",
                "This device has no document picker available; copy the " +
                        "owner-supplied database package to the device or " +
                        "use another file manager.");
        EXACT.put("DB_PACKAGE_WORLD_MISSING",
                "The selected ZIP does not contain world.sql at its root. " +
                        "Select the owner-supplied database package without " +
                        "renaming or nesting its four SQL files.");
        EXACT.put("DB_PACKAGE_ENTRY_INVALID",
                "The selected ZIP contains an unexpected or unsafe entry. " +
                        "Use the owner-supplied package containing only " +
                        "auth.sql, characters.sql, playerbots.sql, and " +
                        "world.sql at the root.");
        EXACT.put("DB_PACKAGE_DUPLICATE",
                "The selected ZIP contains duplicate SQL entries. Use the " +
                        "owner-supplied database package unchanged.");
        EXACT.put("DB_PACKAGE_TOO_LARGE",
                "The selected database package is too large (limit 2 GiB " +
                        "uncompressed). Free storage and use the " +
                        "owner-supplied package.");
        EXACT.put("DB_PACKAGE_WORLD_EMPTY",
                "world.sql in the selected ZIP is empty. Use the " +
                        "owner-supplied database package unchanged.");
        EXACT.put("WORLD_ALREADY_POPULATED",
                "The world database already contains tables. World import " +
                        "only runs on a freshly initialized empty world " +
                        "database; existing data is never overwritten. Use " +
                        "a backup or restore path instead.");
        EXACT.put("WORLD_SQL_CHANGED",
                "This is not the package that was imported before. An " +
                        "unfinished import continues only with exactly the " +
                        "same package; you can also start over with this " +
                        "one. A finished server database is never replaced.");
        EXACT.put("WORLD_SQL_INVALID",
                "world.sql does not contain a recognizable schema dump. " +
                        "Use the owner-supplied database package unchanged.");
        EXACT.put("WORLD_SQL_UNSAFE",
                "world.sql failed local file safety checks. Re-extract the " +
                        "owner-supplied package into app-private storage " +
                        "with the server stopped.");
        EXACT.put("WORLD_SQL_IMPORT_FAILED",
                "The world SQL import failed and partial world tables were " +
                        "rolled back. Keep the server stopped, free storage, " +
                        "and retry the same owner-supplied package.");
        EXACT.put("WORLD_IMPORT_ROLLBACK_FAILED",
                "The world import failed and cleanup could not be verified. " +
                        "Keep the server stopped, copy redacted diagnostics, " +
                        "and restore a verified backup before retrying.");
        EXACT.put("WORLD_IMPORT_INCOMPLETE",
                "World SQL chunks finished but table verification did not " +
                        "match. Start over with the same package; if that " +
                        "fails too, copy redacted diagnostics or restore " +
                        "a verified backup.");
        EXACT.put("WORLD_IMPORT_COMPLETE_MISMATCH",
                "A completed world import marker no longer matches the " +
                        "world database. Keep the server stopped and restore " +
                        "a verified backup.");
        EXACT.put("WORLD_IMPORT_STATE_INVALID",
                "The interrupted world import state is invalid. Keep the " +
                        "server stopped, copy redacted diagnostics, and " +
                        "restore a verified backup.");
        EXACT.put("WORLD_IMPORT_LOCKED",
                "Another database action is already running. Wait for it " +
                        "to finish, then retry the database package import.");
        String account = "Start the server and wait for readiness so database " +
                "updates finish, then retry creating the game account and " +
                "copy redacted diagnostics if it fails again.";
        for (String code : new String[]{
                "DB_NOT_RUNNING", "DB_QUERY_FAILED", "ACCOUNT_INSERT_FAILED",
                "ACCOUNT_ID_QUERY_FAILED", "ACCOUNT_OUTPUT_INVALID",
                "ACCOUNT_ARGUMENT_NULL", "PASSWORD_INVALID",
                "PASSWORD_READ_FAILED"}) {
            EXACT.put(code, account);
        }
        String network = " Open Settings, Advanced, Realm Network Settings: " +
                "choose the address again, or This device only.";
        String moved = "The address of the server is no longer an address " +
                "of this phone, for example because the Wi-Fi changed. The " +
                "server was not started, and nothing was changed." + network;
        for (String code : new String[]{
                "LAN_ADDRESS_MISSING", "AUTH_LISTENER_ADDRESS_MISSING",
                "WORLD_LISTENER_ADDRESS_MISSING"}) {
            EXACT.put(code, moved);
        }
        EXACT.put("LAN_INTERFACE_REFUSED", "The address of the server " +
                "belongs to mobile data, a VPN or a connection the server " +
                "does not know, so it is not offered there." + network);
        EXACT.put("LAN_ADDRESS_AMBIGUOUS", "Two connections of this phone " +
                "have the same address, so it is not clear where the server " +
                "would be offered. Turn one of them off." + network);
        EXACT.put("LAN_ADDRESS_INVALID", "The address of the server is not " +
                "one of a private network." + network);
        EXACT.put("LAN_INTERFACES_UNREADABLE", "The network connections of " +
                "this phone could not be read, so the server is not offered " +
                "in the local network." + network);
        EXACT.put("REALMLIST_ADDRESS_SYNC_FAILED", "The realm list could " +
                "not be changed. The former address is kept. Keep the server " +
                "stopped, free storage and try again.");
        EXACT.put("REALMLIST_QUERY_FAILED", "The realm list could not be " +
                "read from the database. Nothing was changed. Try again, or " +
                "start the server first.");
        EXACT.put("SETTINGS_CHANGED_MEANWHILE", "The settings were changed " +
                "while the server was about to start, so it was not " +
                "started. Start it again.");
        EXACT.put("CONFIG_CHANGED_MEANWHILE", "The file was changed after " +
                "you opened it, so it was not saved. Copy your text, open " +
                "the file again and put your changes in.");
        EXACT.put("CONFIG_TOO_LARGE", "This file is larger than the server's " +
                "files ever are, so it is not edited here.");
        EXACT.put("CONFIG_WRITE_FAILED", "The file could not be written " +
                "completely. The former version is kept: open Earlier " +
                "versions and bring it back.");
        EXACT.put("RUNTIME_HOLD_LOST", "The server could no longer be kept " +
                "stopped, so nothing was changed. Try again.");
        EXACT.put("RUNTIME_NOT_STOPPED",
                "The local server is still running or shutting down. Wait until it stops or tap Stop safely, then try again; existing data was not changed.");
        EXACT.put("PREPARE_FAILED",
                "The previous server session could not be prepared for a safe start. Recheck status, copy redacted diagnostics, then retry.");
        EXACT.put("GAME_DATA_NOT_READY",
                "Import or extract the original game data and let staging " +
                        "and verification finish before starting the server.");
        EXACT.put("EXTRACTION_STORAGE_LOW",
                "Free app storage before continuing extraction. Completed " +
                        "stage receipts are kept so extraction can resume.");
        EXACT.put("EXTRACTION_STORAGE_UNKNOWN",
                "Free space could not be checked. Free app storage and retry " +
                        "extraction; completed stage receipts are kept.");
        EXACT.put("EXTRACTION_SOURCE_CHANGED",
                "Original game data changed during extraction. Re-import the " +
                        "original folder and extract again.");
        EXACT.put("IMPORT_SOURCE_CHANGED",
                "Game files changed while they were being copied. The " +
                        "partial private copy was removed; select the folder " +
                        "again and keep its files unchanged during the copy.");
        EXACT.put("EXTRACTION_RUNNING",
                "Wait for extraction to finish or cancel it before starting " +
                        "the server.");
        EXACT.put("IMPORT_RUNNING",
                "Wait for the running import to finish before starting the " +
                        "server.");
        EXACT.put("EXTRACTION_ALREADY_RUNNING",
                "Extraction is already running. Wait for it to finish or " +
                        "cancel it first.");
        EXACT.put("EXTRACTION_RUN_STALE",
                "Extraction state changed before this request arrived. " +
                        "Refresh status before trying again.");
        EXACT.put("EXTRACTION_CHILD_NOT_REAPED",
                "An extraction tool did not stop in time, so the run is " +
                        "blocked to protect staged data. Wait and retry; if it " +
                        "persists, close the app or restart the device.");
        EXACT.put("EXTRACTION_CHILD_BUSY",
                "An extraction tool or run is still active. Wait for it to " +
                        "finish, then refresh before starting or cancelling.");
        EXACT.put("EXTRACTION_CANCELLED",
                "Extraction was cancelled. The private source copy and " +
                        "partial extracted output were removed; select the " +
                        "original folder again to start over.");
        EXACT.put("EXTRACTION_STATUS_RECOVERY_REQUIRED",
                "Saved extraction status is unreadable and was preserved. " +
                        "Inspect storage or reset extraction after confirming " +
                        "no extraction is active.");
        EXACT.put("FOREGROUND_SERVICE_START_FAILED",
                "Android refused to start the extraction foreground service. " +
                        "Keep the app visible and retry the extraction.");
        EXACT.put("RUNTIME_STATE_UNKNOWN",
                "Refresh status & readiness and confirm there is no active " +
                        "server before backup or restore.");
        EXACT.put("BACKUP_EXISTS",
                "Choose a different backup name or keep the existing backup.");
        EXACT.put("BACKUP_INCOMPLETE",
                "Backup is incomplete or missing files; stop the server, " +
                "create a new Backup now, and keep existing backups " +
                "untouched.");
        EXACT.put("BACKUP_PERMISSIONS",
                "Backup file permissions are unsafe; keep app-private " +
                "storage intact, stop the server, and create a new Backup " +
                "now.");
        EXACT.put("EXPORT_STORAGE_LOW", "The chosen storage has too " +
                "little free space for a copy of the game data. Free some " +
                "space or choose another storage.");
        EXACT.put("EXPORT_UNEXPECTED_FILE", "The folder of the copy holds a " +
                "file that does not belong to it. Choose another folder.");
        EXACT.put("EXPORT_VERIFY_FAILED", "A copied file did not read back " +
                "the same. Choose the folder again; if this repeats, use " +
                "another storage.");
        EXACT.put("EXPORT_CREATE_FAILED", "The chosen storage did not accept " +
                "a file or folder under its name. Choose a folder in the " +
                "phone's own storage.");
        EXACT.put("IMPORT_LOW_SPACE", "The phone has too little free space " +
                "for this import. It needs the size of the game data twice; " +
                "half of it is free again at the end. Free some space and " +
                "choose the folder again.");
        EXACT.put("IMPORT_COPY_NOT_FINISHED", "This copy of the game data was " +
                "not finished. Finish it in the app that made it, then " +
                "choose it again.");
        EXACT.put("EXPORT_OPEN_FAILED",
                "Choose another export location, keep at least as much free " +
                "space as the latest backup, and retry Export latest backup.");
        EXACT.put("EXPORT_PICKER_UNAVAILABLE",
                "This device has no document picker available; copy backups " +
                "to a host instead of exporting from the app.");
        EXACT.put("TRANSFER_NOT_A_BACKUP",
                "This ZIP is not a backup of this app. On the other device " +
                "open Backups, tap Backup now and then Export latest " +
                "backup, and choose that file here.");
        String damaged = "The file is damaged or incomplete. Export the " +
                "backup on the other device again, copy it completely and " +
                "choose the new file.";
        for (String code : new String[]{"TRANSFER_DAMAGED",
                "TRANSFER_UNSAFE_FILE", "TRANSFER_CONTENT_UNEXPECTED",
                "TRANSFER_DATABASE_UNUSABLE"}) {
            EXACT.put(code, damaged);
        }
        EXACT.put("TRANSFER_STORAGE_LOW",
                "Not enough free storage to unpack this backup. Free some " +
                "space and choose the file again.");
        EXACT.put("TRANSFER_STORAGE_UNKNOWN",
                "This phone did not say how much storage is free, so " +
                "nothing was unpacked. Restart the phone and choose the " +
                "file again.");
        EXACT.put("TRANSFER_ENGINE_VERSION",
                "The backup was made with another version of the database. " +
                "Install the same app version on both devices, then make " +
                "and export a new backup.");
        EXACT.put("TRANSFER_NEWER_VERSION",
                "The backup comes from a newer version of this app. Update " +
                "the app on this device, then choose the file again.");
        EXACT.put("TRANSFER_WORLD_UNFINISHED",
                "The other device had not finished setting up its server " +
                "database. Finish it there, then make and export a new " +
                "backup.");
        EXACT.put("TRANSFER_OPEN_FAILED",
                "The file could not be opened. Copy it to this phone's " +
                "storage and choose it again.");
        characters();
        String backup = "Keep the backup untouched, stop the server, copy " +
                "redacted diagnostics, and retry from a verified backup.";
        for (String code : new String[]{
                "BACKUP_TAMPERED", "BACKUP_FAILED",
                "BACKUP_HELPER", "BACKUP_TIMEOUT", "BACKUP_DIR",
                "BACKUP_ARGUMENT_NULL", "BACKUP_RESIDUE", "RESTORE_FAILED",
                "RESTORE_JOURNAL_PRESENT", "RESTORE_JOURNAL_INVALID",
                "RESTORE_RECOVERY_FAILED", "RESTORE_ROLLBACK_FAILED",
                "RESTORE_RESIDUE"}) {
            EXACT.put(code, backup);
        }
        String control = "Use a paired client on the loopback control endpoint; " +
                "generate a fresh one-time pairing code if pairing expired.";
        for (String code : new String[]{
                "FORBIDDEN_ORIGIN", "INVALID_HOST", "UNAUTHORIZED",
                "PAIRING_INVALID", "PAIRING_RATE_LIMITED",
                "PAIR_CLI_BAD_CODE", "PAIR_CLI_BAD_EXPIRY",
                "CLIENT_NOT_FOUND", "CLIENT_REVOKED", "METHOD_NOT_ALLOWED",
                "PAYLOAD_TOO_LARGE"}) {
            EXACT.put(code, control);
        }
        String unsafe = "Configuration or storage paths are unsafe. Restart " +
                "the app, move app data back to private storage, avoid " +
                "symlinks, and copy redacted diagnostics.";
        for (String code : new String[]{
                "CONFIG_INVALID", "CONFIG_MISSING", "CONFIG_PERMISSIONS",
                "CONFIG_UNSAFE", "CONFIG_SYMLINK", "CONFIG_OUTSIDE_LAYOUT",
                "SETTINGS_INVALID", "SETTINGS_FORMAT_INVALID",
                "RUNTIME_STATE_UNSAFE", "RUNTIME_ROOT_UNSAFE",
                "RUNTIME_ROOT_SYMLINK", "STATE_UNSAFE", "STATE_CORRUPT",
                "UNSAFE_PATH", "SYMLINK_REJECTED", "OVERLAPPING_TREES"}) {
            EXACT.put(code, unsafe);
        }
    }

    private FailureHints() {
    }

    public static String recoveryMessage(boolean recovering,
                                         boolean dataCheck) {
        if (!recovering) {
            return RECOVERY_TAP_MESSAGE;
        }
        return dataCheck ? RECOVERY_CHECKING_MESSAGE :
                RECOVERY_RESTARTING_MESSAGE;
    }

    public static String startRetryNotice(int attempt, int maxAttempts,
                                          long seconds) {
        return "Retrying server start (" + attempt + "/" + maxAttempts +
                ") in " + seconds + "s";
    }

    public static String userMessage(String message) {
        if (message == null || message.trim().isEmpty()) {
            return "";
        }
        String hint = hintFromMessage(message);
        if (hint.isEmpty()) {
            return message.trim();
        }
        if (hint.startsWith("Copy redacted diagnostics and include code ")) {
            return GENERIC_FAILURE_MESSAGE;
        }
        return hint;
    }

    /** Plain-language cause, any different retry failure, then the codes. */
    public static String failureReport(FailureRecord record) {
        if (record == null || !record.hasFailure()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        String cause = userMessage(record.code());
        out.append(cause.isEmpty() ? GENERIC_FAILURE_MESSAGE : cause);
        if (record.hasRetry()) {
            String retry = userMessage(record.retryCode());
            if (!retry.isEmpty() && !retry.equals(cause)) {
                out.append("\nThe automatic retry also failed: ")
                        .append(retry);
            }
        }
        return out.append("\nCode: ").append(record.diagnosticValue())
                .toString();
    }

    public static String historicalMessage(String message) {
        String human = userMessage(message);
        if (human.isEmpty()) {
            return "";
        }
        if (RECOVERY_TAP_MESSAGE.equals(human) ||
                RECOVERY_CHECKING_MESSAGE.equals(human) ||
                RECOVERY_RESTARTING_MESSAGE.equals(human)) {
            return "The server stopped unexpectedly in an earlier run. " +
                    "Waiting for the current start to finish.";
        }
        return "Previous issue from an earlier run: " + human;
    }

    /** Characters: what the file, this server or the phone is missing. */
    private static void characters() {
        String same = " Nothing was changed.";
        EXACT.put("CHARACTER_FORMAT_UNKNOWN", "This is not a character " +
                "file. Choose a file this app has saved, or one a server " +
                "has written with its command .pdump." + same);
        EXACT.put("CHARACTER_VERSION_UNSUPPORTED", "The file comes from a " +
                "newer version of this app. Update the app, then choose the " +
                "file again." + same);
        for (String code : new String[]{"CHARACTER_STATEMENT_UNSUPPORTED",
                "CHARACTER_TABLE_UNSUPPORTED"}) {
            EXACT.put(code, "The file holds more than one character's data, " +
                    "such as other commands or tables. The app reads only a " +
                    "plain character file and refuses all others." + same);
        }
        EXACT.put("CHARACTER_FILE_INCOMPLETE", "The end of the file is " +
                "missing. Copy or save it again completely. A .pdump file " +
                "ends with an empty line: if a text editor has removed it, " +
                "add it again." + same);
        for (String code : new String[]{"CHARACTER_FILE_CHANGED",
                "CHARACTER_ROW_BROKEN", "CHARACTER_VALUE_INVALID",
                "CHARACTER_VALUE_MISSING", "CHARACTER_ROW_TWICE",
                "CHARACTER_OWNER_MISMATCH", "CHARACTER_ITEM_MISSING",
                "CHARACTER_PET_MISSING"}) {
            EXACT.put(code, "The file is damaged or was changed by hand. " +
                    "Save the character again and copy the file completely." +
                    same);
        }
        EXACT.put("CHARACTER_LAYOUT_UNSUPPORTED", "The file was written by a " +
                "server of another kind or game version. Only characters of " +
                "game version 5.4.8 with the same data layout can be " +
                "imported." + same);
        for (String code : new String[]{"CHARACTER_FILE_TOO_LARGE",
                "CHARACTER_LINE_TOO_LONG", "CHARACTER_TOO_MANY_ROWS"}) {
            EXACT.put(code, "The file is larger than any single character " +
                    "can be. Choose the file of one character." + same);
        }
        for (String code : new String[]{"CHARACTER_FILE_UNSAFE",
                "CHARACTER_SOURCE_CHANGED"}) {
            EXACT.put(code, "The app's own copy of the file is not the one " +
                    "that was shown. Choose the file again." + same);
        }
        EXACT.put("CHARACTER_PLAN_CHANGED", "This server's game data has " +
                "changed since the preview, so the result would be another. " +
                "Choose the file again and look at the new preview." + same);
        EXACT.put("CHARACTER_READ_FAILED", "The file could not be read. Copy " +
                "it to this phone's storage and choose it again." + same);
        EXACT.put("CHARACTER_CANCELLED", "Cancelled." + same);
        EXACT.put("CHARACTER_STORAGE_FAILED", "This phone could not store " +
                "the app's copy. Free some storage and try again." + same);
        EXACT.put("CHARACTER_SCHEMA_UNSUPPORTED", "The character database is " +
                "not ready. Start the server once and wait until it runs, " +
                "stop it, then try again. If it runs already, its tables " +
                "are not those of this app." + same);
        for (String code : new String[]{"CHARACTER_GAME_DATA_MISSING",
                "CHARACTER_GAME_TABLE_INVALID"}) {
            EXACT.put(code, "The game data that tells which items and spells " +
                    "exist is missing or damaged. Open Settings, Game data, " +
                    "Check game data." + same);
        }
        EXACT.put("CHARACTER_NAME_TAKEN", "Another character on this server " +
                "has this name. Choose another one." + same);
        EXACT.put("CHARACTER_NAME_RESERVED", "This server keeps this name " +
                "for itself. Choose another one." + same);
        EXACT.put("CHARACTER_NAME_INVALID", "A name has 2 to 12 letters of " +
                "one alphabet and no digits, spaces or signs, and never " +
                "three equal letters in a row." + same);
        EXACT.put("CHARACTER_ACCOUNT_MISSING", "This account no longer " +
                "exists. Choose the file again and then another account." +
                same);
        EXACT.put("CHARACTER_ACCOUNT_FULL", "This account has as many " +
                "characters as this server allows. Choose another account." +
                same);
        EXACT.put("CHARACTER_DEATH_KNIGHT_LIMIT", "This account has as many " +
                "death knights as this server allows. Choose another " +
                "account." + same);
        EXACT.put("CHARACTER_OTHER_FACTION", "On this kind of server one " +
                "account has either Alliance or Horde characters. Choose " +
                "another account." + same);
        EXACT.put("CHARACTER_LEVEL_TOO_HIGH", "The level of this character " +
                "is above the highest one of this server (MaxPlayerLevel in " +
                "worldserver.conf)." + same);
        EXACT.put("CHARACTER_RACE_CLASS_UNKNOWN", "This server does not have " +
                "this race with this class." + same);
        EXACT.put("CHARACTER_NUMBERS_EXHAUSTED", "This server has no free " +
                "numbers left for another character or its items." + same);
        EXACT.put("CHARACTER_IMPORT_FAILED", "The database could not store " +
                "the character and has taken everything back. Free some " +
                "storage and try again." + same);
        EXACT.put("CHARACTER_IMPORT_UNCERTAIN", "The end of the import was " +
                "not seen. The character is there completely or not at all. " +
                "Tap Check now before you import it again.");
        EXACT.put("CHARACTER_QUERY_FAILED", "The database did not answer as " +
                "expected." + same + " Restart the app and try again.");
        EXACT.put("CHARACTER_MISSING", "This character is no longer in this " +
                "account. Read the characters again.");
        for (String code : new String[]{"CHARACTER_EXPORT_DIFFERENT",
                "CHARACTER_EXPORT_GONE"}) {
            EXACT.put(code, "The prepared file is no longer there or is not " +
                    "what the database holds. Choose the character again. " +
                    "The character itself was not changed.");
        }
        EXACT.put("CHARACTER_SAVE_FAILED", "The file could not be written " +
                "completely to the chosen place. Free some storage there or " +
                "choose another place. The character itself was not changed.");
        EXACT.put("CHARACTER_SAVE_DIFFERENT", "What was saved did not read " +
                "back the same. Do not rely on this file: choose another " +
                "place. The character itself was not changed.");
        EXACT.put("CHARACTER_PICKER_UNAVAILABLE", "This phone has no app to " +
                "choose a file with. Install or enable the file manager of " +
                "Android." + same);
        for (String code : new String[]{"CHARACTER_HELPER_FAILED",
                "CHARACTER_OUTPUT_INVALID", "CHARACTER_INTERNAL"}) {
            EXACT.put(code, "The app's own part for characters did not " +
                    "answer as expected. Restart the app and try again; if " +
                    "this repeats, copy redacted diagnostics.");
        }
    }

    public static String hint(String code) {
        String clean = code == null ? "" : code.trim();
        if (!clean.matches("[A-Z0-9_]{1,64}")) {
            return "";
        }
        String exact = EXACT.get(clean);
        if (exact != null) {
            return exact;
        }
        String prefixed = prefixed(clean);
        if (!prefixed.isEmpty()) {
            return prefixed;
        }
        return "Copy redacted diagnostics and include code " + clean +
                " when reporting this failure.";
    }

    public static String hintFromMessage(String message) {
        if (message == null || message.isEmpty()) {
            return "";
        }
        Matcher matcher = CODE.matcher(message);
        String firstUnknown = "";
        while (matcher.find()) {
            String token = matcher.group();
            if ("EXTRACTION_SOURCE_VALIDATION_FAILED".equals(token) &&
                    message.startsWith(" status=" +
                            SourceValidation.LOW_SPACE, matcher.end())) {
                // Nothing is wrong with the folder.
                token = "INSUFFICIENT_SPACE";
            }
            SourceProblem problem = SourceProblem.DAMAGED.equals(token) ?
                    SourceProblem.in(message) : null;
            if (problem != null) {
                return problem.text();
            }
            String exact = EXACT.get(token);
            if (exact != null) {
                return exact;
            }
            String prefixed = prefixed(token);
            if (!prefixed.isEmpty()) {
                return prefixed;
            }
            if (firstUnknown.isEmpty()) {
                firstUnknown = token;
            }
        }
        return firstUnknown.isEmpty() ? "" : hint(firstUnknown);
    }

    private static String prefixed(String code) {
        if (code.startsWith("LISTENER_") ||
                code.startsWith("AUTH_LISTENER_") ||
                code.startsWith("WORLD_LISTENER_")) {
            return "It could not be proven that the server listens only at the " +
                    "address chosen in Settings. Stop the server, check " +
                    "ports and address, then start it again.";
        }
        if (code.startsWith("ASSET_") || code.startsWith("RUNTIME_ASSET_") ||
                code.startsWith("MANIFEST_")) {
            return "Bundled runtime assets are incomplete or unreadable; " +
                    "reinstall the matching companion APK and copy redacted " +
                    "diagnostics.";
        }
        if (code.startsWith("DB_PACKAGE_")) {
            return "Select the owner-supplied database package (.zip) with " +
                    "the server stopped and initialized database, keep " +
                    "enough private storage free, and retry the import.";
        }
        if (code.startsWith("WORLD_")) {
            return "Keep the server stopped, use the same owner-supplied " +
                    "database package for resume or retry, and restore a " +
                    "verified backup before a different import.";
        }
        if (code.startsWith("IMPORT_") || code.startsWith("GAME_DATA_")) {
            return "Re-select the complete game-data folder with Select " +
                    "game-data folder, then verify staged data again.";
        }
        if (code.startsWith("DB_") || code.startsWith("BOOTSTRAP_") ||
                code.startsWith("POST_INIT_")) {
            return "Stop the server, free internal storage, retry the " +
                    "database action, then copy redacted diagnostics if it " +
                    "fails again.";
        }
        if (code.startsWith("CONTROL_") || code.startsWith("CLIENT_") ||
                code.startsWith("PAIRING_")) {
            return "Use the loopback control endpoint with a valid paired " +
                    "client and a fresh pairing code if needed.";
        }
        if (code.startsWith("EXPORT_")) {
            return "Choose a writable export location with enough free space " +
                    "and retry Export latest backup; keep local backups " +
                    "until the archive is verified.";
        }
        if (code.startsWith("TRANSFER_")) {
            return "Stop the server, free internal storage and try again. " +
                    "Copy redacted diagnostics if it fails again.";
        }
        if (code.startsWith("BACKUP_") || code.startsWith("RESTORE_")) {
            return "Stop the server cleanly before backup or restore and keep " +
                    "existing backups untouched; copy redacted diagnostics if " +
                    "it fails again.";
        }
        if (code.startsWith("CONFIG_") || code.startsWith("SETTINGS_") ||
                code.startsWith("RUNTIME_") || code.startsWith("STATE_")) {
            return "Restart the app, check Settings and app-private storage, " +
                    "then refresh status and copy redacted diagnostics if it " +
                    "fails again.";
        }
        return "";
    }
}
