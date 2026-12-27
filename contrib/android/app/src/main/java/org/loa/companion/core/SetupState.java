package org.loa.companion.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Durable setup/onboarding state and offline installation detection.
 *
 * The persisted record only stores user-level choices (onboarding progress and
 * the selected route). Whether an installation exists is derived every time
 * from durable app-private artifacts, never from runtime health, sockets or
 * PIDs, so stopped and offline installs stay recognized after process death,
 * reboot and app updates.
 */
public final class SetupState {
    public static final String FORMAT = "loa-setup-state/v1";
    public static final String FILE_NAME = "setup-state.conf";
    public static final String QUARANTINE_FILE_NAME = "setup-state.quarantine";

    public static final String KIND_OK = "ok";
    public static final String KIND_MISSING = "missing";
    public static final String KIND_CORRUPT = "corrupt";
    public static final String KIND_NEWER = "newer";
    public static final String KIND_UNSAFE = "unsafe";
    public static final String KIND_IO_ERROR = "io_error";

    public static final String OUTCOME_RESET = "reset";
    public static final String OUTCOME_ALREADY_VALID = "already_valid";
    public static final String OUTCOME_MISSING = "missing";

    private static final int QUARANTINE_SLOTS = 3;
    private static final String FORMAT_FAMILY = "loa-setup-state/v";
    private static final Object STATE_LOCK = new Object();

    public static final String ONBOARDING_PENDING = "pending";
    public static final String ONBOARDING_COMPLETE = "complete";
    public static final String ONBOARDING_SKIPPED = "skipped";

    public static final String ROUTE_NONE = "none";
    public static final String ROUTE_IMPORT = "import";
    public static final String ROUTE_EXTRACT = "extract";

    public static final String PHASE_NEW = "new";
    public static final String PHASE_INCOMPLETE = "incomplete";
    public static final String PHASE_READY = "ready";
    public static final String PHASE_REPAIR = "repair";

    public static final String REPAIR_DB_PATH_UNSAFE = "DB_PATH_UNSAFE";
    public static final String REPAIR_DB_MARKER_INVALID = "DB_MARKER_INVALID";
    public static final String REPAIR_DB_CONFIG_MISSING = "DB_CONFIG_MISSING";
    public static final String REPAIR_DB_DATA_INCOMPLETE = "DB_DATA_INCOMPLETE";
    public static final String REPAIR_DB_INIT_INCOMPLETE = "DB_INIT_INCOMPLETE";
    public static final String REPAIR_GAME_PENDING = "GAME_DATA_PENDING_INTERRUPTED";
    public static final String REPAIR_GAME_MANIFEST_INVALID = "GAME_DATA_MANIFEST_INVALID";
    public static final String REPAIR_GAME_MARKER_INVALID = "GAME_DATA_MARKER_INVALID";
    public static final String REPAIR_GAME_NOT_STAGED = "GAME_DATA_NOT_STAGED";
    public static final String REPAIR_GAME_MANIFEST_MISSING = "GAME_DATA_MANIFEST_MISSING";
    public static final String REPAIR_GAME_CONTENT_MISSING = "GAME_DATA_CONTENT_MISSING";
    public static final String REPAIR_GAME_INCOMPLETE = "GAME_DATA_INCOMPLETE";
    public static final String REPAIR_GAME_REPAIR_PENDING = "GAME_DATA_REPAIR_PENDING";
    public static final String REPAIR_GAME_REPAIR_INVALID = "GAME_DATA_REPAIR_INVALID";

    private static final long MAX_STATE_BYTES = 4096L;
    private static final long MAX_MARKER_BYTES = 4096L;
    private static final long MAX_MANIFEST_BYTES = 64L * 1024L * 1024L;

    public static final class Persisted {
        public final String onboarding;
        public final String route;

        Persisted(String onboarding, String route) {
            this.onboarding = onboarding;
            this.route = route;
        }
    }

    public static final class Snapshot {
        public final String phase;
        public final String onboarding;
        public final String route;
        public final boolean onboardingDone;
        public final boolean showOnboarding;
        public final boolean existingInstall;
        public final boolean setupComplete;
        public final boolean repairRequired;
        public final String repairCode;
        public final boolean stateError;
        public final String stateErrorCode;
        public final String stateKind;
        public final boolean dbValid;
        public final boolean dbEvidence;
        public final boolean gameDataValid;
        public final boolean gameDataEvidence;
        public final boolean pendingManifest;
        /** WorldContent code, or empty. */
        public final String worldBlocker;
        /** Set when that import can go on without the package, or null. */
        public final WorldContent.Unfinished worldUnfinished;
        /** Checksum of the file an unfinished import needs, or empty. */
        public final String worldDigest;

        Snapshot(String phase, Persisted state, boolean stateError,
                 String stateErrorCode, String stateKind, boolean dbValid,
                 boolean dbEvidence, boolean gameDataValid,
                 boolean gameDataEvidence, boolean pendingManifest,
                 String repairCode, String worldBlocker,
                 WorldContent.Unfinished worldUnfinished,
                 String worldDigest) {
            this.phase = phase;
            this.onboarding = state.onboarding;
            this.route = state.route;
            this.onboardingDone = !ONBOARDING_PENDING.equals(state.onboarding);
            this.existingInstall = PHASE_READY.equals(phase);
            this.setupComplete = dbValid && gameDataValid &&
                    worldBlocker.isEmpty();
            this.repairRequired = !repairCode.isEmpty();
            this.repairCode = repairCode;
            this.stateError = stateError;
            this.stateErrorCode = stateErrorCode == null ? "" :
                    stateErrorCode;
            this.stateKind = stateKind == null ? KIND_MISSING : stateKind;
            this.dbValid = dbValid;
            this.dbEvidence = dbEvidence;
            this.gameDataValid = gameDataValid;
            this.gameDataEvidence = gameDataEvidence;
            this.pendingManifest = pendingManifest;
            this.worldBlocker = worldBlocker;
            this.worldUnfinished = worldUnfinished;
            this.worldDigest = worldDigest;
            this.showOnboarding = !existingInstall && !onboardingDone;
        }
    }

    public static boolean showHomeSetupCard(Snapshot snapshot) {
        return snapshot != null &&
                (snapshot.showOnboarding || snapshot.repairRequired ||
                        snapshot.stateError || needsWorldPackage(snapshot));
    }

    /** Everything else is ready; only the server database has no content yet. */
    public static boolean needsWorldPackage(Snapshot snapshot) {
        return snapshot != null && !snapshot.repairRequired &&
                !snapshot.stateError && snapshot.dbValid &&
                snapshot.gameDataValid && !snapshot.worldBlocker.isEmpty();
    }

    public static boolean showSettingsSetupRow(Snapshot snapshot) {
        return snapshot != null &&
                (!snapshot.setupComplete || snapshot.repairRequired ||
                        snapshot.stateError);
    }

    public static boolean showInitDatabaseAction(Snapshot snapshot) {
        return snapshot != null && !snapshot.stateError &&
                !snapshot.dbValid && !snapshot.dbEvidence;
    }

    private SetupState() {
    }

    public static Path statePath(CompanionLayout layout) throws IOException {
        if (layout == null) {
            throw new IOException("SETUP_LAYOUT_NULL");
        }
        return layout.stateDir().resolve(FILE_NAME);
    }

    public static Persisted defaults() {
        return new Persisted(ONBOARDING_PENDING, ROUTE_NONE);
    }

    public static Persisted load(CompanionLayout layout) throws IOException {
        ReadResult result = readState(layout);
        if (KIND_MISSING.equals(result.kind)) {
            return defaults();
        }
        if (KIND_OK.equals(result.kind)) {
            return result.state;
        }
        throw new IOException(result.code);
    }

    public static void save(CompanionLayout layout, Persisted state)
            throws IOException {
        synchronized (STATE_LOCK) {
            if (layout == null) {
                throw new IOException("SETUP_LAYOUT_NULL");
            }
            if (state == null) {
                throw new IOException("SETUP_STATE_NULL");
            }
            if (!validOnboarding(state.onboarding) ||
                    !validRoute(state.route)) {
                throw new IOException("SETUP_STATE_INVALID");
            }
            if (Files.isSymbolicLink(statePath(layout))) {
                throw new IOException("SYMLINK_REJECTED");
            }
            ReadResult existing = readState(layout);
            if (!KIND_MISSING.equals(existing.kind) &&
                    !KIND_OK.equals(existing.kind)) {
                throw new IOException("SETUP_STATE_CONFLICT");
            }
            writeValidated(layout, state);
        }
    }

    private static void writeValidated(CompanionLayout layout,
                                       Persisted state) throws IOException {
        layout.ensureLayout();
        Path path = statePath(layout);
        FileModes.writeAtomic(path,
                "format=" + FORMAT + "\n" +
                "onboarding=" + state.onboarding + "\n" +
                "route=" + state.route + "\n");
    }

    public static Persisted markOnboardingSkipped(CompanionLayout layout,
                                                  String route)
            throws IOException {
        synchronized (STATE_LOCK) {
            Persisted current = load(layout);
            Persisted next = new Persisted(ONBOARDING_SKIPPED,
                    validRoute(route) ? route : current.route);
            save(layout, next);
            return next;
        }
    }

    public static Persisted markOnboardingComplete(CompanionLayout layout,
                                                   String route)
            throws IOException {
        synchronized (STATE_LOCK) {
            Persisted current = load(layout);
            Persisted next = new Persisted(ONBOARDING_COMPLETE,
                    validRoute(route) ? route : current.route);
            save(layout, next);
            return next;
        }
    }

    public static Persisted setRoute(CompanionLayout layout, String route)
            throws IOException {
        synchronized (STATE_LOCK) {
            if (!validRoute(route)) {
                throw new IOException("SETUP_ROUTE_INVALID");
            }
            Persisted current = load(layout);
            Persisted next = new Persisted(current.onboarding, route);
            save(layout, next);
            return next;
        }
    }

    public static final class RepairResult {
        public final String outcome;
        public final Persisted state;

        RepairResult(String outcome, Persisted state) {
            this.outcome = outcome;
            this.state = state;
        }
    }

    private static final class ReadResult {
        final String kind;
        final Persisted state;
        final byte[] raw;
        final String code;

        ReadResult(String kind, Persisted state, byte[] raw, String code) {
            this.kind = kind;
            this.state = state;
            this.raw = raw;
            this.code = code;
        }
    }

    private static boolean isNewerFormat(String value) {
        if (value == null || !value.startsWith(FORMAT_FAMILY)) {
            return false;
        }
        String suffix = value.substring(FORMAT_FAMILY.length());
        if (suffix.isEmpty()) {
            return false;
        }
        for (int i = 0; i < suffix.length(); i++) {
            char c = suffix.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        if (suffix.charAt(0) == '0') {
            return false;
        }
        if (suffix.length() == 1 && suffix.charAt(0) <= '1') {
            return false;
        }
        return true;
    }

    private static String quarantineName(int slot) {
        return slot == 0 ? QUARANTINE_FILE_NAME :
                QUARANTINE_FILE_NAME + "." + (slot + 1);
    }

    private static ReadResult readState(CompanionLayout layout)
            throws IOException {
        Path path = statePath(layout);
        Path parent = path.getParent();
        if (Files.isSymbolicLink(path)) {
            return new ReadResult(KIND_UNSAFE, null, null,
                    "SYMLINK_REJECTED");
        }
        if (parent != null) {
            BasicFileAttributes parentAttrs;
            try {
                parentAttrs = Files.readAttributes(parent,
                        BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException exc) {
                return new ReadResult(KIND_MISSING, defaults(), null, "");
            } catch (IOException exc) {
                return new ReadResult(KIND_IO_ERROR, null, null,
                        "SETUP_STATE_READ_FAILED");
            }
            if (parentAttrs.isSymbolicLink() ||
                    !parentAttrs.isDirectory()) {
                return new ReadResult(KIND_UNSAFE, null, null,
                        "SETUP_STATE_UNSAFE");
            }
        }
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(path, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException exc) {
            return new ReadResult(KIND_MISSING, defaults(), null, "");
        } catch (IOException exc) {
            return new ReadResult(KIND_IO_ERROR, null, null,
                    "SETUP_STATE_READ_FAILED");
        }
        if (attrs.isSymbolicLink()) {
            return new ReadResult(KIND_UNSAFE, null, null,
                    "SYMLINK_REJECTED");
        }
        if (!attrs.isRegularFile()) {
            return new ReadResult(KIND_UNSAFE, null, null,
                    "SETUP_STATE_UNSAFE");
        }
        byte[] raw;
        try {
            raw = readBounded(path, MAX_STATE_BYTES);
        } catch (IOException exc) {
            return new ReadResult(KIND_IO_ERROR, null, null,
                    "SETUP_STATE_READ_FAILED");
        }
        if (raw == null) {
            return new ReadResult(KIND_UNSAFE, null, null,
                    "SETUP_STATE_UNSAFE");
        }
        return parseState(raw);
    }

    private static ReadResult parseState(byte[] raw) {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException exc) {
            return corrupt(raw, "SETUP_STATE_INVALID");
        }
        List<String[]> entries = new ArrayList<>();
        boolean malformed = false;
        for (String line : text.split("\n", -1)) {
            if (line.isEmpty()) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                malformed = true;
                continue;
            }
            entries.add(new String[]{
                    line.substring(0, eq).trim(),
                    line.substring(eq + 1).trim()});
        }
        int formatCount = 0;
        String formatValue = "";
        boolean duplicate = false;
        Set<String> keys = new HashSet<>();
        for (String[] entry : entries) {
            if (!keys.add(entry[0])) {
                duplicate = true;
            }
            if ("format".equals(entry[0])) {
                formatCount++;
                if (formatCount == 1) {
                    formatValue = entry[1];
                }
            }
        }
        if (!malformed && formatCount == 1 && !duplicate &&
                isNewerFormat(formatValue)) {
            return new ReadResult(KIND_NEWER, null, raw,
                    "SETUP_STATE_FORMAT_INVALID");
        }
        if (malformed || duplicate || formatCount != 1 ||
                entries.size() != 3) {
            String code = formatCount > 0 && !FORMAT.equals(formatValue) ?
                    "SETUP_STATE_FORMAT_INVALID" : "SETUP_STATE_INVALID";
            return corrupt(raw, code);
        }
        if (!FORMAT.equals(formatValue)) {
            return corrupt(raw, "SETUP_STATE_FORMAT_INVALID");
        }
        String onboarding = "";
        String route = "";
        boolean unknownKey = false;
        for (String[] entry : entries) {
            if ("format".equals(entry[0])) {
                continue;
            } else if ("onboarding".equals(entry[0])) {
                onboarding = entry[1];
            } else if ("route".equals(entry[0])) {
                route = entry[1];
            } else {
                unknownKey = true;
            }
        }
        if (unknownKey || !validOnboarding(onboarding) ||
                !validRoute(route)) {
            return corrupt(raw, "SETUP_STATE_INVALID");
        }
        return new ReadResult(KIND_OK, new Persisted(onboarding, route), raw,
                "");
    }

    private static ReadResult corrupt(byte[] raw, String code) {
        return new ReadResult(KIND_CORRUPT, null, raw, code);
    }

    private static byte[] readBounded(Path path, long max)
            throws IOException {
        byte[] data = new byte[(int) Math.min(max + 1L, 65537L)];
        int total = 0;
        try (InputStream in = Files.newInputStream(path,
                LinkOption.NOFOLLOW_LINKS)) {
            while (total < data.length) {
                int read = in.read(data, total, data.length - total);
                if (read < 0) {
                    break;
                }
                total += read;
            }
        }
        if (total > max) {
            return null;
        }
        return Arrays.copyOf(data, total);
    }

    /**
     * Explicit repair for a proven-corrupt setup preference record only.
     * Preserves the original bytes in one of a bounded set of quarantine
     * copies, leaves database, game data and account artifacts untouched, and
     * refuses unsafe paths, read failures and newer-format records written by
     * another version. Valid state and a missing record are returned
     * unchanged without queuing a copy.
     */
    public static RepairResult repairCorruptState(CompanionLayout layout)
            throws IOException {
        synchronized (STATE_LOCK) {
            if (layout == null) {
                throw new IOException("SETUP_LAYOUT_NULL");
            }
            ReadResult result = readState(layout);
            if (KIND_MISSING.equals(result.kind)) {
                return new RepairResult(OUTCOME_MISSING, defaults());
            }
            if (KIND_OK.equals(result.kind)) {
                return new RepairResult(OUTCOME_ALREADY_VALID,
                        result.state);
            }
            if (KIND_NEWER.equals(result.kind)) {
                throw new IOException("SETUP_STATE_FOREIGN_FORMAT");
            }
            if (KIND_UNSAFE.equals(result.kind)) {
                throw new IOException("SETUP_STATE_REPAIR_UNSAFE");
            }
            if (KIND_IO_ERROR.equals(result.kind)) {
                throw new IOException("SETUP_STATE_READ_FAILED");
            }
            byte[] raw = result.raw;
            if (raw == null || raw.length > MAX_STATE_BYTES) {
                throw new IOException("SETUP_STATE_REPAIR_UNSAFE");
            }
            layout.ensureLayout();
            Path stateDir = layout.stateDir();
            if (Files.isSymbolicLink(stateDir) ||
                    !Files.isDirectory(stateDir, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("SETUP_STATE_QUARANTINE_UNSAFE");
            }
            int target = -1;
            for (int slot = 0; slot < QUARANTINE_SLOTS; slot++) {
                Path candidate = stateDir.resolve(quarantineName(slot));
                if (Files.isSymbolicLink(candidate) ||
                        (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) &&
                                !Files.isRegularFile(candidate,
                                        LinkOption.NOFOLLOW_LINKS))) {
                    throw new IOException("SETUP_STATE_QUARANTINE_UNSAFE");
                }
                if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    if (target < 0) {
                        target = slot;
                    }
                    continue;
                }
                byte[] existing;
                try {
                    existing = readBounded(candidate, MAX_STATE_BYTES);
                } catch (IOException exc) {
                    continue;
                }
                if (existing != null && Arrays.equals(existing, raw)) {
                    target = slot;
                    break;
                }
            }
            if (target < 0) {
                throw new IOException("SETUP_STATE_QUARANTINE_CONFLICT");
            }
            Path quarantine = stateDir.resolve(quarantineName(target));
            if (!Files.exists(quarantine, LinkOption.NOFOLLOW_LINKS)) {
                FileModes.writeAtomic(quarantine, raw);
                byte[] verify;
                try {
                    verify = Files.readAllBytes(quarantine);
                } catch (IOException exc) {
                    throw new IOException("SETUP_STATE_QUARANTINE_FAILED",
                            exc);
                }
                if (!Arrays.equals(raw, verify)) {
                    throw new IOException("SETUP_STATE_QUARANTINE_FAILED");
                }
            }
            ReadResult confirm = readState(layout);
            if (!KIND_CORRUPT.equals(confirm.kind) ||
                    confirm.raw == null ||
                    !Arrays.equals(confirm.raw, raw)) {
                throw new IOException("SETUP_STATE_CHANGED");
            }
            Persisted reset = defaults();
            try {
                writeValidated(layout, reset);
            } catch (IOException exc) {
                throw new IOException("SETUP_STATE_RESET_UNVERIFIED", exc);
            }
            return new RepairResult(OUTCOME_RESET, reset);
        }
    }

    public static Snapshot evaluate(CompanionLayout layout) throws IOException {
        if (layout == null) {
            throw new IOException("SETUP_LAYOUT_NULL");
        }
        ReadResult loaded = readState(layout);
        boolean stateError = !KIND_OK.equals(loaded.kind) &&
                !KIND_MISSING.equals(loaded.kind);
        String stateKind = loaded.kind;
        String stateErrorCode = stateError ? loaded.code : "";
        Persisted persisted = KIND_OK.equals(loaded.kind) ?
                loaded.state : defaults();
        DbCheck db = checkDatabase(layout);
        GameCheck game = checkGameData(layout);
        String worldBlocker = db.valid ?
                WorldContent.startBlocker(layout) : "";
        String phase;
        String repairCode = "";
        if (db.valid && game.valid && worldBlocker.isEmpty()) {
            phase = PHASE_READY;
        } else if (!db.repairCode.isEmpty() || !game.repairCode.isEmpty()) {
            phase = PHASE_REPAIR;
            repairCode = !db.repairCode.isEmpty() ? db.repairCode
                    : game.repairCode;
        } else if (db.valid || db.evidence || game.valid || game.evidence) {
            phase = PHASE_INCOMPLETE;
        } else {
            phase = PHASE_NEW;
        }
        return new Snapshot(phase, persisted, stateError, stateErrorCode,
                stateKind, db.valid, db.evidence, game.valid, game.evidence,
                game.pendingManifest, repairCode, worldBlocker,
                WorldContent.INCOMPLETE.equals(worldBlocker) ?
                        WorldContent.unfinishedImport(layout) : null,
                worldBlocker.isEmpty() ? "" :
                        WorldContent.unfinishedDigest(layout));
    }

    private static final class DbCheck {
        boolean valid;
        boolean evidence;
        String repairCode = "";
    }

    private static final class GameCheck {
        boolean valid;
        boolean evidence;
        boolean pendingManifest;
        String repairCode = "";
    }

    private static DbCheck checkDatabase(CompanionLayout layout) {
        DbCheck out = new DbCheck();
        Path data = layout.dbDataDir();
        Path marker = data.resolve(".loa-init-complete");
        Path config = layout.configDir();
        Path mariadbCnf = config.resolve("mariadb.cnf");
        Path authConf = config.resolve("authserver.conf");
        Path worldConf = config.resolve("worldserver.conf");
        Path credentials = config.resolve("db-credentials");

        boolean dataEntry = pathIsUnsafe(data) || directoryHasEntry(data);
        boolean configEvidence = existsNoFollow(mariadbCnf) ||
                existsNoFollow(authConf) || existsNoFollow(worldConf) ||
                existsNoFollow(credentials);
        out.evidence = dataEntry || configEvidence;

        if (pathIsUnsafe(data)) {
            out.repairCode = REPAIR_DB_PATH_UNSAFE;
            return out;
        }
        boolean markerPresent = existsNoFollow(marker);
        boolean markerValid = false;
        String markerError = "";
        if (markerPresent) {
            if (!regularFileWithin(marker, MAX_MARKER_BYTES)) {
                markerError = REPAIR_DB_MARKER_INVALID;
            } else {
                String text = readText(marker, MAX_MARKER_BYTES);
                markerValid = text != null &&
                        text.contains("format=loa-db-init/v1") &&
                        text.contains("engine_version=11.8.10-MariaDB");
                if (!markerValid) {
                    markerError = REPAIR_DB_MARKER_INVALID;
                }
            }
        }
        boolean configValid = regularFileWithin(mariadbCnf, 1024L * 1024L) &&
                regularFileWithin(authConf, 4L * 1024L * 1024L) &&
                regularFileWithin(worldConf, 4L * 1024L * 1024L) &&
                regularFileWithin(credentials, MAX_MARKER_BYTES);
        boolean mysqlDir = Files.isDirectory(data.resolve("mysql"),
                LinkOption.NOFOLLOW_LINKS);
        boolean legacyContent = regularFileWithin(
                data.resolve("mariadb_upgrade_info"), MAX_MARKER_BYTES) ||
                existsNoFollow(data.resolve("ibdata1")) ||
                existsNoFollow(data.resolve("aria_log_control"));

        if (markerValid) {
            if (!configValid) {
                out.repairCode = REPAIR_DB_CONFIG_MISSING;
            } else if (!mysqlDir || !directoryHasEntry(data)) {
                out.repairCode = REPAIR_DB_DATA_INCOMPLETE;
            } else {
                out.valid = true;
            }
            return out;
        }
        if (!markerError.isEmpty()) {
            out.repairCode = markerError;
            return out;
        }
        if (configValid && mysqlDir && legacyContent) {
            out.valid = true;
            return out;
        }
        if (out.evidence) {
            out.repairCode = REPAIR_DB_INIT_INCOMPLETE;
        }
        return out;
    }

    private static GameCheck checkGameData(CompanionLayout layout) {
        GameCheck out = new GameCheck();
        Path manifest = layout.gameManifest();
        Path pending = layout.gameManifestPending();
        Path marker = layout.gameDataDir().resolve(
                ".loa-game-data-staged.json");
        Path dataDir = layout.gameDataDir();

        boolean manifestPresent = existsNoFollow(manifest);
        boolean pendingPresent = existsNoFollow(pending);
        out.pendingManifest = pendingPresent;
        boolean markerPresent = existsNoFollow(marker);
        boolean dataEntry = pathIsUnsafe(dataDir) ||
                directoryHasEntry(dataDir);
        boolean journalPresent = existsNoFollow(layout.gameRepairJournal());
        boolean workspaceEntry = directoryHasEntry(
                layout.extractionWorkDir()) ||
                directoryHasEntry(layout.extractionOutputDir()) ||
                directoryHasEntry(layout.gameImportDir()) ||
                existsNoFollow(layout.extractionStatusFile()) ||
                existsNoFollow(layout.extractionProgressFile()) ||
                existsNoFollow(layout.extractionSourceFile());
        boolean damagedEntry = manifestPresent || pendingPresent ||
                markerPresent || journalPresent || dataEntry;
        out.evidence = damagedEntry || workspaceEntry;

        if (journalPresent) {
            String text = regularFileWithin(layout.gameRepairJournal(),
                    MAX_MARKER_BYTES) ?
                    readText(layout.gameRepairJournal(), MAX_MARKER_BYTES) :
                    null;
            if (text == null ||
                    !text.contains("format=loa-game-data-repair/v1")) {
                out.repairCode = REPAIR_GAME_REPAIR_INVALID;
            } else {
                out.repairCode = REPAIR_GAME_REPAIR_PENDING;
            }
            return out;
        }
        if (pendingPresent) {
            out.repairCode = REPAIR_GAME_PENDING;
            return out;
        }
        boolean manifestValid = false;
        String manifestText = null;
        if (manifestPresent) {
            if (!regularFileWithin(manifest, MAX_MANIFEST_BYTES)) {
                out.repairCode = REPAIR_GAME_MANIFEST_INVALID;
                return out;
            }
            String text = readText(manifest, MAX_MANIFEST_BYTES);
            manifestText = text;
            manifestValid = text != null &&
                    text.contains("\"schema\":\"loa-game-data-manifest/v1\"") &&
                    text.contains("\"build\":18414");
            if (!manifestValid) {
                out.repairCode = REPAIR_GAME_MANIFEST_INVALID;
                return out;
            }
        }
        boolean markerValid = false;
        if (markerPresent) {
            if (!regularFileWithin(marker, MAX_MARKER_BYTES)) {
                out.repairCode = REPAIR_GAME_MARKER_INVALID;
                return out;
            }
            String text = readText(marker, MAX_MARKER_BYTES);
            markerValid = text != null &&
                    text.contains("\"schema\":\"loa-game-data-staged/v1\"") &&
                    text.contains("\"build\":18414");
            if (!markerValid) {
                out.repairCode = REPAIR_GAME_MARKER_INVALID;
                return out;
            }
        }
        if (manifestValid && !markerValid) {
            out.repairCode = REPAIR_GAME_NOT_STAGED;
            return out;
        }
        if (markerValid && !manifestValid) {
            out.repairCode = REPAIR_GAME_MANIFEST_MISSING;
            return out;
        }
        if (manifestValid && markerValid) {
            if (!markerNamesManifest(layout, manifestText)) {
                // Two halves of different sets are not a usable set.
                out.repairCode = REPAIR_GAME_NOT_STAGED;
                return out;
            }
            if (pathIsUnsafe(dataDir)) {
                out.repairCode = REPAIR_GAME_CONTENT_MISSING;
                return out;
            }
            for (String root : GameDataManifest.REQUIRED_ROOTS) {
                Path rootDir = dataDir.resolve(root);
                if (!Files.isDirectory(rootDir, LinkOption.NOFOLLOW_LINKS) ||
                        Files.isSymbolicLink(rootDir)) {
                    out.repairCode = REPAIR_GAME_CONTENT_MISSING;
                    return out;
                }
            }
            if (!directoryHasEntry(dataDir)) {
                out.repairCode = REPAIR_GAME_CONTENT_MISSING;
                return out;
            }
            out.valid = true;
            return out;
        }
        if (damagedEntry) {
            out.repairCode = REPAIR_GAME_INCOMPLETE;
        }
        return out;
    }

    private static boolean markerNamesManifest(CompanionLayout layout,
                                               String manifestText) {
        String digest = CompanionOperations.stagedMarkerDigest(layout);
        if (digest.isEmpty()) {
            return false;
        }
        String canonical = manifestText.endsWith("\n") ?
                manifestText.substring(0, manifestText.length() - 1) :
                manifestText;
        if (digest.equals(GameDataManifest.sha256Hex(
                canonical.getBytes(StandardCharsets.UTF_8)))) {
            return true;
        }
        try {
            // Published in a non-canonical layout: compare the parsed digest.
            return digest.equals(GameDataManifest.read(
                    layout.gameManifest()).sha256);
        } catch (IOException | RuntimeException exc) {
            return false;
        }
    }

    private static boolean validOnboarding(String value) {
        return ONBOARDING_PENDING.equals(value) ||
                ONBOARDING_COMPLETE.equals(value) ||
                ONBOARDING_SKIPPED.equals(value);
    }

    private static boolean validRoute(String value) {
        return ROUTE_NONE.equals(value) || ROUTE_IMPORT.equals(value) ||
                ROUTE_EXTRACT.equals(value);
    }

    private static boolean existsNoFollow(Path path) {
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean pathIsUnsafe(Path path) {
        if (Files.isSymbolicLink(path)) {
            return true;
        }
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean regularFileWithin(Path path, long maxBytes) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(path) ||
                !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            return Files.size(path) <= maxBytes;
        } catch (IOException exc) {
            return false;
        }
    }

    private static boolean directoryHasEntry(Path path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(path) ||
                !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        List<Path> entries = new ArrayList<>();
        try (java.util.stream.Stream<Path> stream = Files.list(path)) {
            for (Path entry : (Iterable<Path>) stream::iterator) {
                entries.add(entry);
                break;
            }
        } catch (IOException exc) {
            return false;
        }
        return !entries.isEmpty();
    }

    private static String readText(Path path, long maxBytes) {
        try {
            if (Files.size(path) > maxBytes) {
                return null;
            }
            return new String(Files.readAllBytes(path),
                    StandardCharsets.UTF_8);
        } catch (IOException exc) {
            return null;
        }
    }
}
