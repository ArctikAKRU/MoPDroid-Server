package org.loa.companion.core;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the import card shows, for game data and for the server database. Pure,
 * so every state can be checked without a device. Counters are live only: the
 * durable record must not carry them, because a stage whose count reaches its
 * total is skipped on resume.
 */
public final class ImportFeedback {
    private static final Pattern SPACE = Pattern.compile(
            "[0-9.]+ [KMG]B needed, [0-9.]+ [KMG]B free");

    public enum Tone { RUNNING, DONE, ATTENTION }

    public enum Action {
        NONE(""),
        CANCEL("Cancel import"),
        RESUME("Resume import"),
        CHOOSE_FOLDER("Choose folder again"),
        INIT_DATABASE("Initialize database"),
        WORLD_BUNDLED("Set up the server database"),
        WORLD_PACKAGE("Choose database package"),
        WORLD_CONTINUE("Continue import"),
        WORLD_RESTART("Start over with this package"),
        CHECK_TILES("Check movement maps"),
        EXPORT_CHOOSE("Choose the folder again"),
        TRANSFER_CHOOSE("Choose backup file"),
        TRANSFER_PREPARE("Continue"),
        TRANSFER_INSTALL("Replace this device's data"),
        EXTRACT("Extract game data on phone");

        public final String label;

        Action(String label) {
            this.label = label;
        }
    }

    /** No progress bar at all. */
    public static final int BAR_NONE = -2;
    /** Working, but the remaining amount is unknown. */
    public static final int BAR_BUSY = -1;

    private static final long ETA_MIN_MILLIS = 20000L;
    private static final int ETA_MIN_PERCENT = 2;
    private static final String START_NEXT =
            "Next: go to Home and start the server.";

    public static final String START_OVER = "Starting over removes only " +
            "the unfinished import. Accounts, characters and game data are " +
            "not changed.";

    private static final String PASS_SWITCH = "switch";
    private static final String PASS_UNPACK = "unpack";
    private static final String PASS_WORLD = "world";
    private static final String PASS_PREPARE = "prepare";
    private static final String PASS_BACKUP = "backup";
    private static final String PASS_EXCHANGE = "exchange";
    private static final int SAVING_PARTS = 4;

    /** Counters of the running copy; totals are negative while unknown. */
    public static final class Copy {
        public final long copiedFiles;
        public final long reusedFiles;
        /** Read so far; unchanged files are read as well to compare them. */
        public final long readBytes;
        public final long totalFiles;
        public final long totalBytes;
        public final long copyMillis;
        /** Part of the saving or database step, empty for other steps. */
        final String pass;
        /** Of readBytes, what an earlier attempt had done already. */
        private final long earlierBytes;

        public Copy(long copiedFiles, long reusedFiles, long readBytes,
                    long totalFiles, long totalBytes, long copyMillis) {
            this(copiedFiles, reusedFiles, readBytes, totalFiles, totalBytes,
                    copyMillis, "", 0L);
        }

        private Copy(long copiedFiles, long reusedFiles, long readBytes,
                     long totalFiles, long totalBytes, long copyMillis,
                     String pass, long earlierBytes) {
            this.pass = pass;
            this.earlierBytes = earlierBytes;
            this.copiedFiles = Math.max(0L, copiedFiles);
            this.reusedFiles = Math.max(0L, reusedFiles);
            this.readBytes = Math.max(0L, readBytes);
            this.totalFiles = totalFiles;
            this.totalBytes = totalBytes;
            this.copyMillis = Math.max(0L, copyMillis);
        }

        public static Copy saving(StagingProgress part, long passMillis) {
            return new Copy(part.files, 0L, part.bytes, part.totalFiles,
                    part.totalBytes, passMillis, part.pass, 0L);
        }

        /** Reading the database package; its size is negative if unknown. */
        public static Copy unpacking(long readBytes, long packageBytes,
                                     long passMillis) {
            return new Copy(0L, 0L, readBytes, packageBytes > 0L ? 1L : -1L,
                    packageBytes, passMillis, PASS_UNPACK, 0L);
        }

        /** From here on the database helper works and cannot be cancelled. */
        public static Copy startingDatabase() {
            return new Copy(0L, 0L, 0L, -1L, -1L, 0L, PASS_WORLD, 0L);
        }

        public static Copy database(StagingProgress part, long earlierBytes,
                                    long passMillis) {
            return new Copy(part.files, 0L, part.bytes, part.totalFiles,
                    part.totalBytes, passMillis, PASS_WORLD, earlierBytes);
        }

        /** From here on the new set goes live and nothing can be cancelled. */
        public static Copy switching() {
            return new Copy(0L, 0L, 0L, -1L, -1L, 0L, PASS_SWITCH, 0L);
        }

        /** Tiles of the installed game data; negative while it is read. */
        public static Copy tiles(int done, int total, long passMillis) {
            return new Copy(done, 0L, done, total, total, passMillis);
        }

        /** Bytes written and read back while game data is copied out. */
        public static Copy export(long done, long total, long passMillis) {
            return new Copy(0L, 0L, done, 1L, total, passMillis);
        }

        /** The backup of another device gets this device's passwords. */
        public static Copy preparingTransfer() {
            return new Copy(0L, 0L, 0L, -1L, -1L, 0L, PASS_PREPARE, 0L);
        }

        /** This device's own data is saved before it is replaced. */
        public static Copy savingDevice() {
            return new Copy(0L, 0L, 0L, -1L, -1L, 0L, PASS_BACKUP, 0L);
        }

        public static Copy exchangingDevice() {
            return new Copy(0L, 0L, 0L, -1L, -1L, 0L, PASS_EXCHANGE, 0L);
        }

        long doneFiles() {
            return copiedFiles + reusedFiles;
        }

        boolean allCopied() {
            return totalFiles >= 0L && doneFiles() >= totalFiles;
        }

        int percent() {
            if (totalFiles <= 0L || allCopied()) {
                return BAR_BUSY;
            }
            double done = totalBytes > 0L ?
                    (double) readBytes / totalBytes :
                    (double) doneFiles() / totalFiles;
            return (int) Math.max(0, Math.min(99, Math.floor(done * 100.0)));
        }

        /** Seconds left, measured on this copy only, or -1. */
        long etaSeconds() {
            long measured = readBytes - earlierBytes;
            if (totalBytes <= 0L || measured <= 0L ||
                    copyMillis < ETA_MIN_MILLIS ||
                    percent() < ETA_MIN_PERCENT || (double) measured /
                    totalBytes * 100.0 < ETA_MIN_PERCENT) {
                return -1L;
            }
            long left = totalBytes - readBytes;
            if (left <= 0L) {
                return -1L;
            }
            return (long) Math.ceil((double) left * copyMillis /
                    measured / 1000.0);
        }
    }

    public final Tone tone;
    public final String heading;
    public final String step;
    public final String detail;
    public final String time;
    public final String next;
    public final int percent;
    public final Action action;

    private ImportFeedback(Tone tone, String heading, String step,
                           String detail, String time, String next,
                           int percent, Action action) {
        this.tone = tone;
        this.heading = heading;
        this.step = step;
        this.detail = detail == null ? "" : detail;
        this.time = time;
        this.next = next;
        this.percent = percent;
        this.action = action;
    }

    public static ImportFeedback running(ImportProgress progress, Copy copy,
                                         boolean cancelling,
                                         long elapsedMillis, boolean kept) {
        String route = progress == null ? ImportProgress.ROUTE_DATA :
                progress.route;
        String stage = progress == null ? ImportProgress.STAGE_PREFLIGHT :
                progress.stage;
        boolean copying = ImportProgress.STAGE_COPY.equals(stage);
        String label = stageLabel(route, stage);
        String detail = "";
        int percent = BAR_BUSY;
        long eta = -1L;
        String saving = "";
        if (copying) {
            if (copy == null || copy.totalFiles < 0L) {
                label = "Listing the files in your folder";
            } else {
                detail = counts(copy);
                percent = copy.percent();
                eta = copy.etaSeconds();
                if (copy.allCopied()) {
                    label = "Checking that the folder did not change";
                }
            }
        } else if (copy != null &&
                ImportProgress.STAGE_MANIFEST.equals(stage)) {
            // The total comes from this session's copy; a resume has none.
            detail = copy.totalFiles < 0L ? String.format(Locale.US,
                    "%,d files checked", copy.doneFiles()) : counts(copy);
            percent = copy.percent();
            eta = copy.etaSeconds();
        } else if (copy != null && ImportProgress.STAGE_STAGE.equals(stage)) {
            saving = copy.pass;
            if (saving.isEmpty()) {
                // A resume checks the copied files once more before saving.
                detail = String.format(Locale.US, "%,d files checked",
                        copy.doneFiles());
            } else if (saving.equals(PASS_SWITCH)) {
                detail = "Switching to the new game data";
            } else {
                int part = savingPart(saving);
                detail = "Part " + part + " of " + SAVING_PARTS + ": " +
                        savingLabel(saving) + "\n" + counts(copy);
                // One bar for the whole step, so it never runs backwards.
                int done = copy.allCopied() || saving.equals("existing") ?
                        100 : Math.max(0, copy.percent());
                percent = Math.min(99, ((part - 1) * 100 + done) /
                        SAVING_PARTS);
                eta = copy.etaSeconds();
            }
        }
        String time = timeText(elapsedMillis, cancelling ? -1L : eta,
                saving.isEmpty() ? "step" : "part");
        boolean canCancel = copying ||
                ImportProgress.STAGE_PREFLIGHT.equals(stage) ||
                ImportProgress.STAGE_MANIFEST.equals(stage) ||
                (ImportProgress.STAGE_STAGE.equals(stage) && copy != null &&
                        !saving.equals(PASS_SWITCH));
        if (cancelling && canCancel) {
            return new ImportFeedback(Tone.RUNNING, "Stopping the import",
                    stepText(route, stage, label), detail, time,
                    "This can take a moment. Copied files are kept.",
                    percent, Action.NONE);
        }
        return new ImportFeedback(Tone.RUNNING, "Importing game data",
                stepText(route, stage, label), detail, time, leaving(kept),
                percent, canCancel ? Action.CANCEL : Action.NONE);
    }

    private static String leaving(boolean kept) {
        return kept ? "You can leave the app; the import goes on." :
                "Keep the app open until this finishes.";
    }

    private static String timeText(long elapsedMillis, long eta,
                                   String unit) {
        String time = "Running for " + ExtractionProgress.formatDuration(
                (int) Math.min(Integer.MAX_VALUE,
                        Math.max(0L, elapsedMillis) / 1000L));
        return eta < 0L ? time : time + (eta < 60L ?
                "\nLess than a minute" : "\nAbout " + minutes(eta)) +
                " left in this " + unit;
    }

    /** The server database package: unpacked first, then imported. */
    public static ImportFeedback database(Copy copy, boolean cancelling,
                                          long elapsedMillis, boolean kept) {
        boolean unpacking = copy == null || copy.pass.equals(PASS_UNPACK);
        String step = "Step 1 of 2: Unpacking the package";
        String detail = "";
        int percent = BAR_BUSY;
        long eta = -1L;
        if (copy != null) {
            percent = copy.percent();
            eta = copy.etaSeconds();
            if (copy.totalBytes > 0L) {
                detail = byteCounts(copy);
            } else if (copy.readBytes > 0L) {
                detail = ExtractionProgress.formatBytes(copy.readBytes);
            }
        }
        if (!unpacking) {
            step = "Step 2 of 2: " + (copy.totalFiles < 0L ?
                    "Starting the database" : copy.allCopied() ?
                    "Checking the result" : "Filling the database");
        }
        boolean stopping = cancelling && unpacking;
        return new ImportFeedback(Tone.RUNNING, stopping ?
                "Stopping the import" : "Importing the server database", step,
                detail, timeText(elapsedMillis, stopping ? -1L : eta, "step"),
                stopping ? "The database is not changed." : leaving(kept),
                percent, unpacking && !stopping ? Action.CANCEL :
                        Action.NONE);
    }

    /** Every byte is written and read back, so both are counted. */
    public static ImportFeedback export(Copy copy, boolean cancelling,
                                        long elapsedMillis, boolean kept) {
        boolean counted = copy != null && copy.totalBytes > 0L;
        return new ImportFeedback(Tone.RUNNING, cancelling ?
                "Stopping the copy" : "Copying the game data",
                counted ? "Copying and comparing each file" :
                        "Looking at the chosen folder",
                counted ? byteCounts(copy) : "", timeText(elapsedMillis,
                !counted || cancelling ? -1L : copy.etaSeconds(), "step"),
                (cancelling ? "" : leaving(kept) + " ") +
                        "The game data in this app is only read.",
                counted ? copy.percent() : BAR_BUSY,
                cancelling ? Action.NONE : Action.CANCEL);
    }

    public static ImportFeedback exported(GameDataExport.Result result) {
        return new ImportFeedback(Tone.DONE, "Game data copied", "",
                String.format(Locale.US, "%,d files, %s, in the folder " +
                                "\u201c%s\u201d. Each file was read again " +
                                "and is identical.", result.files,
                        ExtractionProgress.formatBytes(result.bytes),
                        result.folder), "",
                "In the other app choose this folder under Import existing " +
                        "server data. The copy has no accounts, characters " +
                        "or settings. It is made from your game files: keep " +
                        "it for yourself.", BAR_NONE, Action.NONE);
    }

    public static ImportFeedback exportStopped(boolean cancelled,
                                               String report) {
        return new ImportFeedback(Tone.ATTENTION, cancelled ?
                "The copy was cancelled" : "The game data was not copied",
                "", cancelled ? "" : report, "", "Choose the same folder " +
                        "again to continue; files that are already there " +
                        "are only compared. The game data in this app was " +
                        "not changed.", BAR_NONE, Action.EXPORT_CHOOSE);
    }

    /** Places without a movement map in the installed game data. */
    public static ImportFeedback tiles(Copy copy, boolean cancelling,
                                       long elapsedMillis, boolean kept) {
        boolean counted = copy != null && copy.totalFiles > 0L;
        boolean saving = counted && copy.allCopied();
        return new ImportFeedback(Tone.RUNNING, cancelling && !saving ?
                "Stopping the check" : "Checking movement maps",
                !counted ? "Step 1 of 2: Reading the installed game data" :
                        saving ? "Step 2 of 2: Saving the result" :
                                "Step 2 of 2: Checking places without a " +
                                        "movement map",
                !counted ? "" : String.format(Locale.US,
                        "%,d of %,d places", copy.doneFiles(),
                        copy.totalFiles),
                timeText(elapsedMillis, !counted || cancelling ? -1L :
                        copy.etaSeconds(), "step"),
                cancelling ? "The game data is not changed." :
                        leaving(kept), counted ? copy.percent() : BAR_BUSY,
                cancelling || saving ? Action.NONE : Action.CANCEL);
    }

    /**
     * Imported data, or data of an older app, came without the reasons. What
     * has just finished stays readable on the same card.
     */
    public static ImportFeedback tilesWaiting(int count,
                                              ImportFeedback finished) {
        String before = "";
        String after = "";
        if (finished != null) {
            before = finished.heading + "." + (finished.detail.isEmpty() ?
                    "" : "\n" + finished.detail) + "\n\n";
            after = finished.next.equals(START_NEXT) ||
                    finished.next.isEmpty() ? "" : "\n\n" + finished.next;
        }
        return new ImportFeedback(Tone.ATTENTION,
                "Movement maps need a check", "", before + places(count) +
                        " no movement map, and the app that made this game " +
                        "data did not save why. Usually there is nothing " +
                        "to walk on, such as open sea.", "",
                "Stop the server if it runs, then tap Check movement maps. " +
                        "The app looks only at these places; the finished " +
                        "game data stays. Until then Diagnostics shows " +
                        "Ready 6/7." + after,
                BAR_NONE, Action.CHECK_TILES);
    }

    public static ImportFeedback tilesDone(MmapReplay.Result result) {
        int all = result.explained + result.built;
        return new ImportFeedback(Tone.DONE, "Movement maps checked", "",
                all == 0 ? "Nothing was missing." :
                        (result.explained == 0 ? "" :
                                places(result.explained) +
                                        " nothing to walk on.") +
                                (result.built == 0 ? "" :
                                        (result.explained == 0 ? "" : " ") +
                                        String.format(Locale.US, "%,d",
                                                result.built) +
                                        " missing movement " +
                                        (result.built == 1 ? "map was" :
                                                "maps were") +
                                        " built again."), "", START_NEXT,
                BAR_NONE, Action.NONE);
    }

    public static ImportFeedback tilesStopped(boolean cancelled,
                                              String report) {
        return new ImportFeedback(Tone.ATTENTION, cancelled ?
                "The check of the movement maps was cancelled" :
                "The movement maps could not be checked", "", cancelled ?
                "" : report, "", "The installed game data works as before. " +
                        "Finished maps are not checked again.", BAR_NONE,
                Action.CHECK_TILES);
    }

    private static String places(int count) {
        return count == 1 ? "1 place of the game world has" :
                String.format(Locale.US,
                        "%,d places of the game world have", count);
    }

    /** A backup of another device: read and prepared, later exchanged. */
    public static ImportFeedback transfer(Copy copy, boolean cancelling,
                                          long elapsedMillis, boolean kept) {
        String pass = copy == null ? PASS_UNPACK : copy.pass;
        boolean unpacking = pass.equals(PASS_UNPACK);
        boolean replacing = pass.equals(PASS_BACKUP) ||
                pass.equals(PASS_EXCHANGE);
        String step = unpacking ?
                "Step 1 of 2: Unpacking and checking the backup" :
                pass.equals(PASS_PREPARE) ?
                        "Step 2 of 2: Preparing it for this device" :
                        pass.equals(PASS_BACKUP) ?
                                "Step 1 of 2: Making a backup of this device" :
                                "Step 2 of 2: Replacing accounts and " +
                                        "characters";
        String detail = "";
        int percent = BAR_BUSY;
        long eta = -1L;
        if (unpacking && copy != null) {
            percent = copy.percent();
            eta = copy.etaSeconds();
            detail = copy.totalBytes > 0L ? byteCounts(copy) :
                    ExtractionProgress.formatBytes(copy.readBytes);
        }
        boolean stopping = cancelling && unpacking;
        return new ImportFeedback(Tone.RUNNING, stopping ?
                "Stopping" : replacing ? "Moving the backup to this device" :
                "Reading the backup from the other device", step, detail,
                timeText(elapsedMillis, stopping ? -1L : eta, "step"),
                (replacing ? "" : "This device's data is not changed. ") +
                        (stopping ? "" : leaving(kept)), percent,
                unpacking && !stopping ? Action.CANCEL : Action.NONE);
    }

    /** Read and prepared, or stopped halfway by the end of the app. */
    public static ImportFeedback transferWaiting(BackupTransfer.State state) {
        boolean ready = state.stage == BackupTransfer.Stage.READY;
        return new ImportFeedback(Tone.ATTENTION, ready ?
                "The backup from the other device is ready" :
                "The backup from the other device is not ready yet", "",
                ready ? "It has " + state.summary() + "." : "", "",
                "Nothing has been replaced yet. " + (ready ?
                        "This device's own accounts and characters are " +
                                "saved as a backup first." :
                        "Tap Continue; the file is not needed again."),
                BAR_NONE, ready ? Action.TRANSFER_INSTALL :
                        Action.TRANSFER_PREPARE);
    }

    public static ImportFeedback transferDone(String backupName,
                                              boolean startNext) {
        return new ImportFeedback(Tone.DONE,
                "Accounts and characters are on this device now", "",
                "Log in with the names and passwords from the other " +
                        "device. What this device had before is saved as " +
                        backupName + ".", "", startNext ? START_NEXT :
                        "The setup card on Home shows what to do.",
                BAR_NONE, Action.NONE);
    }

    public static ImportFeedback transferStopped(boolean cancelled,
                                                 String report,
                                                 BackupTransfer.State state) {
        Action action = state.stage == BackupTransfer.Stage.READY ?
                Action.TRANSFER_INSTALL :
                state.stage == BackupTransfer.Stage.UNPACKED ?
                        Action.TRANSFER_PREPARE : Action.TRANSFER_CHOOSE;
        return new ImportFeedback(Tone.ATTENTION, cancelled ?
                "Reading the backup was cancelled" :
                "The backup was not moved to this device", "",
                cancelled ? "This device's data was not changed." : report,
                "", action == Action.TRANSFER_CHOOSE ? "" :
                        "The file is not needed again.", BAR_NONE, action);
    }

    public static ImportFeedback databaseImported(boolean gameDataReady) {
        return new ImportFeedback(Tone.DONE, "Server database imported", "",
                "", "", gameDataReady ? START_NEXT :
                        "Next: import or create the game data.", BAR_NONE,
                Action.NONE);
    }

    /** What the server database still needs, or NONE. */
    public static Action databaseStep(SetupState.Snapshot setup,
                                      BundledWorld bundled) {
        return setup == null || setup.worldBlocker.isEmpty() ? Action.NONE :
                setup.worldUnfinished != null ? Action.WORLD_CONTINUE :
                        bundled != null && bundled.fits(setup) ?
                                Action.WORLD_BUNDLED : Action.WORLD_PACKAGE;
    }

    public static ImportFeedback databaseStopped(boolean cancelled,
                                                 String code, String report,
                                                 SetupState.Snapshot setup,
                                                 BundledWorld bundled) {
        Action step = databaseStep(setup, bundled);
        // With this file the unfinished import can never be completed.
        if (!cancelled && step != Action.NONE &&
                WorldContent.INCOMPLETE.equals(setup.worldBlocker) &&
                (code.startsWith("WORLD_SQL_CHANGED") ||
                        code.startsWith("WORLD_IMPORT_INCOMPLETE"))) {
            step = Action.WORLD_RESTART;
        }
        String next = "";
        if (step == Action.WORLD_PACKAGE) {
            next = "The server cannot start without it. Choose the database " +
                    "package (.zip) again.";
        } else if (step == Action.WORLD_BUNDLED) {
            next = "The server cannot start without it. Everything needed " +
                    "is in the app; tap Set up the server database.";
        } else if (step == Action.WORLD_CONTINUE) {
            next = "Tap Continue import. No file has to be chosen again.";
        } else if (step == Action.WORLD_RESTART) {
            next = START_OVER;
        }
        return new ImportFeedback(Tone.ATTENTION, cancelled ?
                "Server database import cancelled" :
                "Server database import stopped", "", cancelled ?
                "The database was not changed." : report, "", next, BAR_NONE,
                step);
    }

    /** The setup card on Home offers these steps itself. */
    public boolean asksForDatabase() {
        return action == Action.WORLD_BUNDLED ||
                action == Action.WORLD_PACKAGE ||
                action == Action.WORLD_CONTINUE ||
                action == Action.WORLD_RESTART;
    }

    public static ImportFeedback refused(String reason) {
        return new ImportFeedback(Tone.ATTENTION, "Import did not start", "",
                reason, "", "", BAR_NONE, Action.NONE);
    }

    /** An import that ended early in this session. */
    public static ImportFeedback stopped(ImportProgress progress,
                                         boolean cancelled, String report,
                                         boolean resumable) {
        return ended(progress, cancelled ? "Import cancelled" :
                "Import stopped", cancelled ? "" : report, resumable);
    }

    private static ImportFeedback ended(ImportProgress progress,
                                        String heading, String report,
                                        boolean resumable) {
        boolean resume = resumable && (progress == null ||
                !ImportRunStore.OUTCOME_GRANT_REVOKED.equals(progress.code));
        return new ImportFeedback(Tone.ATTENTION, heading,
                progress == null ? "" : "Stopped at " + lowerFirst(stepText(
                        progress.route, progress.stage, stageLabel(
                                progress.route, progress.stage))),
                report, "", resume ?
                        "Tap Resume import. Copied files are kept, but " +
                                "each one is read again and checked." :
                        "Choose the folder again to import it.",
                BAR_NONE, resume ? Action.RESUME : Action.CHOOSE_FOLDER);
    }

    public static ImportFeedback completed(ImportProgress progress, Copy copy,
                                           Action databaseStep) {
        String detail = copy == null ? "" : String.format(Locale.US,
                "%,d files, %s", copy.doneFiles(),
                ExtractionProgress.formatBytes(copy.readBytes)) +
                reused(copy);
        if (progress != null &&
                ImportProgress.ROUTE_ORIGINAL.equals(progress.route)) {
            return new ImportFeedback(Tone.DONE,
                    "Original game files copied and checked", "", detail, "",
                    "Next: tap Extract game data on phone.", BAR_NONE,
                    Action.EXTRACT);
        }
        return new ImportFeedback(Tone.DONE, "Game data imported and checked",
                "", detail, "", databaseStep == Action.NONE ? START_NEXT :
                        databaseStep == Action.WORLD_PACKAGE ?
                        "Next: add the server database package (.zip)." :
                        "Next: finish the server database.", BAR_NONE,
                databaseStep);
    }

    public static ImportFeedback databasePending(String note,
                                                 boolean canInitialize) {
        return new ImportFeedback(Tone.ATTENTION,
                "Game data is imported, the database is not ready", "", note,
                "", canInitialize ? "Next: tap Initialize database." :
                        "The setup card on Home shows what to do.",
                BAR_NONE, canInitialize ? Action.INIT_DATABASE : Action.NONE);
    }

    /** Card for a saved run when the app opens again, or null for none. */
    public static ImportFeedback reopened(ImportProgress saved,
                                          SetupState.Snapshot setup,
                                          boolean resumable) {
        if (saved == null || setup == null || setup.gameDataValid ||
                ImportProgress.STATE_COMPLETED.equals(saved.state)) {
            return null;
        }
        if (ImportProgress.STATE_RUNNING.equals(saved.state)) {
            return ended(saved, "Import was interrupted", "", resumable);
        }
        return stopped(saved, ImportProgress.STATE_CANCELLED.equals(
                saved.state), report(saved.message, saved.updatedAtMillis),
                resumable);
    }

    /** Plain-language cause with its code, or the message as it is. */
    public static String report(String message, long atMillis) {
        String report = FailureHints.failureReport(
                FailureRecord.fromMessage(message, atMillis));
        if (report.isEmpty()) {
            return message;
        }
        Matcher space = SPACE.matcher(message);
        return space.find() ? report.replace("\nCode: ", "\n" +
                space.group() + "\nCode: ") : report;
    }

    /** Drops a next step that has been done meanwhile; null hides the card. */
    public ImportFeedback settled(SetupState.Snapshot setup) {
        if (setup == null) {
            return this;
        }
        if (action == Action.INIT_DATABASE && setup.dbValid) {
            return null;
        }
        if (asksForDatabase() && tone == Tone.ATTENTION) {
            return setup.worldBlocker.isEmpty() ? null : this;
        }
        if (asksForDatabase() &&
                !SetupState.needsWorldPackage(setup)) {
            return new ImportFeedback(tone, heading, step, detail, time,
                    START_NEXT, percent, Action.NONE);
        }
        return this;
    }

    /** One line for screens other than Game data. */
    public String shortLine() {
        String line = !step.isEmpty() ? step : !next.isEmpty() ? next :
                detail;
        return percent >= 0 ? line + ", " + percent + "%" : line;
    }

    private static int savingPart(String pass) {
        switch (pass) {
            case "copy":
                return 2;
            case "staged":
                return 3;
            case "verify":
                return 4;
            default:
                return 1;
        }
    }

    private static String savingLabel(String pass) {
        switch (pass) {
            case "existing":
                return "looking for files saved earlier";
            case "copy":
                return "saving the files";
            case "staged":
                return "checking the saved files";
            case "verify":
                return "final check";
            default:
                return "checking the files once more";
        }
    }

    private static String counts(Copy copy) {
        StringBuilder out = new StringBuilder(String.format(Locale.US,
                "%,d of %,d files", Math.min(copy.doneFiles(),
                        copy.totalFiles), copy.totalFiles));
        if (copy.totalBytes > 0L) {
            out.append("\n").append(byteCounts(copy));
        }
        return out.append(reused(copy)).toString();
    }

    private static String byteCounts(Copy copy) {
        return ExtractionProgress.formatBytes(Math.min(copy.readBytes,
                copy.totalBytes)) + " of " + ExtractionProgress.formatBytes(
                copy.totalBytes);
    }

    private static String reused(Copy copy) {
        return copy.reusedFiles == 0L ? "" : String.format(Locale.US,
                "\n%,d were already here", copy.reusedFiles);
    }

    private static String minutes(long seconds) {
        long minutes = (seconds + 59L) / 60L;
        return minutes < 60L ? minutes + " min" :
                minutes / 60L + " h " + minutes % 60L + " min";
    }

    private static String stepText(String route, String stage, String label) {
        int index = ImportProgress.stageIndex(route, stage);
        int last = ImportProgress.stagesFor(route).length - 1;
        return index < 0 || index >= last ? label :
                "Step " + (index + 1) + " of " + last + ": " + label;
    }

    private static String lowerFirst(String text) {
        return text.startsWith("Step ") ? "s" + text.substring(1) : text;
    }

    private static String stageLabel(String route, String stage) {
        boolean original = ImportProgress.ROUTE_ORIGINAL.equals(route);
        switch (stage) {
            case ImportProgress.STAGE_PREFLIGHT:
                return "Checking the folder";
            case ImportProgress.STAGE_COPY:
                return original ? "Copying the original game files" :
                        "Copying game data";
            case ImportProgress.STAGE_MANIFEST:
                return "Checking the copied files";
            case ImportProgress.STAGE_STAGE:
                return "Verifying and saving the game data";
            case ImportProgress.STAGE_CLEANUP:
                return "Removing temporary files";
            case ImportProgress.STAGE_DATABASE:
                return "Preparing the private database";
            case ImportProgress.STAGE_RECHECK:
                return "Checking that the folder did not change";
            case ImportProgress.STAGE_VERIFY:
                return "Checking the copied game files";
            case ImportProgress.STAGE_PERSIST:
                return "Saving the result";
            default:
                return "Finishing";
        }
    }
}
