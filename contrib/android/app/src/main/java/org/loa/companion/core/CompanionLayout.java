package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

public final class CompanionLayout {
    public static final int MAX_SOCKET_PATH_BYTES = 100;

    private final Path root;

    public CompanionLayout(Path filesDir) throws IOException {
        if (filesDir == null) {
            throw new IOException("FILES_DIR_NULL");
        }
        Path normalized = filesDir.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(normalized)) {
            throw new IOException("FILES_DIR_SYMLINK");
        }
        if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("FILES_DIR_NOT_DIRECTORY");
        }
        this.root = normalized;
    }

    public Path root() {
        return root;
    }

    public Path runtimeDir() {
        return root.resolve("runtime");
    }

    public Path dbDir() {
        return root.resolve("db");
    }

    public Path dbDataDir() {
        return dbDir().resolve("data");
    }

    public Path dbTmpDir() {
        return dbDir().resolve("tmp");
    }

    public Path dbBackupsDir() {
        return dbDir().resolve("backups");
    }

    public Path runDir() {
        return root.resolve("run");
    }

    public Path logsDir() {
        return root.resolve("logs");
    }

    public Path gameDataDir() {
        return root.resolve("game-data");
    }

    /** Unpublished staging sibling; the native helper derives the same name. */
    public Path gameDataStagingDir() {
        return root.resolve("game-data.next");
    }

    /** Previously published set, present only during or after an interrupted publish. */
    public Path gameDataPreviousDir() {
        return root.resolve("game-data.previous");
    }

    public Path gameImportDir() {
        return root.resolve("game-import");
    }

    public Path extractionOutputDir() {
        return root.resolve("extraction-output");
    }

    public Path extractionWorkDir() {
        return root.resolve("extraction-work");
    }

    /** The list that came with an exported copy, until it is imported. */
    public Path gameImportList() {
        return stateDir().resolve("game-import-list.json");
    }

    /** For settling tiles without a movement map; holds its own journal. */
    public Path mmapReplayDir() {
        return root.resolve("mmap-replay");
    }

    public Path gameRepairWorkDir() {
        return root.resolve("game-repair-work");
    }

    public Path gameRepairQuarantineDir() {
        return root.resolve("game-repair-quarantine");
    }

    public Path gameRepairSourceDir() {
        return root.resolve("game-repair-source");
    }

    public Path gameRepairSourceStateDir() {
        return stateDir().resolve("game-repair-source");
    }

    public Path gameRepairJournal() {
        return stateDir().resolve("game-data-repair.conf");
    }

    public Path extractionStatusFile() {
        return stateDir().resolve("extraction-status.txt");
    }

    public Path extractionProgressFile() {
        return stateDir().resolve(ExtractionProgress.FILE_NAME);
    }

    public Path importProgressFile() {
        return stateDir().resolve(ImportProgress.FILE_NAME);
    }

    public Path extractionSourceFile() {
        return stateDir().resolve("extraction-source.txt");
    }

    public Path configDir() {
        return root.resolve("config");
    }

    public Path stateDir() {
        return root.resolve("state");
    }

    public Path controlDir() {
        return root.resolve("control");
    }

    public Path backendConfig() {
        return configDir().resolve("backend.conf");
    }

    public Path settingsFile() {
        return stateDir().resolve("settings.conf");
    }

    public Path gameManifest() {
        return configDir().resolve("game-data-manifest.json");
    }

    /** Manifest of the set being staged; never read as published state. */
    public Path gameManifestNext() {
        return configDir().resolve("game-data-manifest.next.json");
    }

    /** Written by the native helper only while a publication is in flight. */
    public Path gameManifestPending() {
        return configDir().resolve("game-data-manifest.pending.json");
    }

    public Path socketPath() throws IOException {
        Path socket = runDir().resolve("db.sock");
        if (socket.toString().getBytes(StandardCharsets.UTF_8).length >
                MAX_SOCKET_PATH_BYTES) {
            throw new IOException("SOCKET_PATH_TOO_LONG");
        }
        return socket;
    }

    public void ensureLayout() throws IOException {
        FileModes.requireNotSymlink(root);
        Files.createDirectories(root);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("FILES_DIR_NOT_DIRECTORY");
        }
        String[] names = {
            "runtime", "db", "db/data", "db/tmp", "db/backups", "run",
            "logs", "game-data", "game-import", "extraction-output",
            "extraction-work", "config", "state", "control"
        };
        for (String name : names) {
            Path path = root.resolve(name);
            FileModes.ensurePrivateDir(path);
        }
        socketPath();
    }

    public Path requireWithin(Path path) throws IOException {
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(root)) {
            throw new IOException("PATH_OUTSIDE_LAYOUT");
        }
        return normalized;
    }
}
