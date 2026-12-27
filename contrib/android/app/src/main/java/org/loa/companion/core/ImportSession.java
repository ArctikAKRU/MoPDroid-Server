package org.loa.companion.core;

/**
 * The one import of this process: of game data, of the server database or of a
 * backup from another device; the check of the movement maps counts as well.
 * It belongs to no screen: when the screen that started it is gone, the import
 * goes on and the next screen shows and controls it. Times are
 * SystemClock.elapsedRealtime().
 */
public final class ImportSession {
    /** Called on the import's thread. */
    public interface Listener {
        void onImportEnded();
    }

    /** GAME_DATA includes the database that may follow in the same run. */
    private enum Work { GAME_DATA, DATABASE, TRANSFER, TILES, EXPORT }

    private static final ImportSession SHARED = new ImportSession();

    private boolean running;
    private Work work = Work.GAME_DATA;
    private boolean cancelled;
    private boolean kept;
    private boolean used;
    private boolean outcomeSeen = true;
    private boolean screenVisible;
    private long startedAt;
    private ImportProgress record;
    private ImportFeedback.Copy copy;
    private ImportFeedback.Copy check;
    private ImportFeedback outcome;
    private ImportFeedback tilesOffer;
    private Listener listener;

    ImportSession() {
    }

    public static ImportSession shared() {
        return SHARED;
    }

    /** False when an import is running already. */
    public synchronized boolean begin(long now) {
        return begin(now, Work.GAME_DATA);
    }

    public synchronized boolean beginDatabase(long now) {
        return begin(now, Work.DATABASE);
    }

    /** For a backup from another device. */
    public synchronized boolean beginTransfer(long now) {
        return begin(now, Work.TRANSFER);
    }

    /** For tiles without a movement map in the installed game data. */
    public synchronized boolean beginTiles(long now) {
        return begin(now, Work.TILES);
    }

    /** For a copy of the game data in a folder of the owner. */
    public synchronized boolean beginExport(long now) {
        return begin(now, Work.EXPORT);
    }

    private boolean begin(long now, Work kind) {
        if (running) {
            return false;
        }
        running = true;
        work = kind;
        used = true;
        cancelled = false;
        kept = false;
        outcomeSeen = true;
        startedAt = now;
        record = null;
        copy = null;
        check = null;
        outcome = null;
        return true;
    }

    /**
     * The game data is in place and the server database follows in the same
     * run. False when it must not: nothing runs, or Cancel was tapped.
     */
    public synchronized boolean continueWithDatabase(long now) {
        if (!running || work != Work.GAME_DATA || cancelled) {
            return false;
        }
        boolean keeper = kept;
        running = false;
        begin(now, Work.DATABASE);
        kept = keeper;
        return true;
    }

    public void end(ImportFeedback result) {
        Listener current;
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
            kept = false;
            outcome = result;
            outcomeSeen = result == null;
            current = listener;
        }
        if (current != null) {
            current.onImportEnded();
        }
    }

    public synchronized boolean running() {
        return running;
    }

    public synchronized boolean databaseRunning() {
        return running && work == Work.DATABASE;
    }

    /** What runs or was shown last concerns a backup of another device. */
    public synchronized boolean transfer() {
        return work == Work.TRANSFER;
    }

    public synchronized boolean exportRunning() {
        return running && work == Work.EXPORT;
    }

    public synchronized boolean tilesRunning() {
        return running && work == Work.TILES;
    }

    /** A database import that did not succeed, or null. */
    public synchronized ImportFeedback databaseFailure() {
        return !running && work == Work.DATABASE && outcome != null &&
                outcome.tone == ImportFeedback.Tone.ATTENTION ?
                outcome : null;
    }

    /** Tells one import from the next, for a late tap in a notification. */
    public synchronized long id() {
        return startedAt;
    }

    public synchronized void cancel() {
        cancelled = running;
    }

    public synchronized boolean cancelled() {
        return cancelled;
    }

    /** True while the foreground service keeps the process for this import. */
    public synchronized void keep(boolean value) {
        kept = value && running;
    }

    public synchronized boolean kept() {
        return kept;
    }

    public synchronized void record(ImportProgress value) {
        record = value;
    }

    public synchronized ImportProgress record() {
        return record;
    }

    public synchronized void copy(ImportFeedback.Copy value) {
        copy = value;
    }

    public synchronized ImportFeedback.Copy copy() {
        return copy;
    }

    /** Counters of the steps after the copy: checking and saving. */
    public synchronized void check(ImportFeedback.Copy value) {
        check = value;
    }

    /** What to show now, or null for nothing. */
    public synchronized ImportFeedback view(long now) {
        if (!running) {
            return outcome;
        }
        if (work == Work.EXPORT) {
            return ImportFeedback.export(copy, cancelled, now - startedAt,
                    kept);
        }
        if (work == Work.TILES) {
            return ImportFeedback.tiles(copy, cancelled, now - startedAt,
                    kept);
        }
        if (work == Work.TRANSFER) {
            return ImportFeedback.transfer(copy, cancelled, now - startedAt,
                    kept);
        }
        if (work == Work.DATABASE) {
            return ImportFeedback.database(copy, cancelled, now - startedAt,
                    kept);
        }
        boolean later = record != null &&
                (ImportProgress.STAGE_MANIFEST.equals(record.stage) ||
                        ImportProgress.STAGE_STAGE.equals(record.stage));
        return ImportFeedback.running(record, later ? check : copy, cancelled,
                now - startedAt, kept);
    }

    /** A refusal must not replace what a running import shows. */
    public synchronized void refuse(String reason) {
        if (!running) {
            work = Work.GAME_DATA;
            outcome = ImportFeedback.refused(reason);
        }
    }

    /** For a new generation; it does not replace the database's result. */
    public synchronized void clearGameDataOutcome() {
        if (!running && work != Work.DATABASE && work != Work.TRANSFER) {
            outcome = null;
        }
    }

    public synchronized boolean settle(SetupState.Snapshot setup) {
        if (outcome != null) {
            outcome = outcome.settled(setup);
            return true;
        }
        return running || used;
    }

    /** An import of an earlier process, found when the app opens. */
    public synchronized void reopen(ImportProgress saved,
                                    ImportFeedback found) {
        if (!running && !used && found != null) {
            outcome = found;
            record = saved;
        }
    }

    /** A backup of another device that an earlier process left ready. */
    public synchronized void reopenTransfer(BackupTransfer.State state) {
        if (!running && !used && outcome == null &&
                state.stage != BackupTransfer.Stage.NONE) {
            work = Work.TRANSFER;
            outcome = ImportFeedback.transferWaiting(state);
        }
    }

    /**
     * How many installed tiles have neither a movement map nor a reason,
     * counted again after each import and each time the app opens. The check
     * is offered as soon as nothing else is left to do.
     */
    public synchronized void reopenTiles(int count) {
        if (running) {
            return;
        }
        if (outcome != null && outcome == tilesOffer) {
            if (count <= 0) {
                outcome = null;
            }
            return;
        }
        if (count > 0 && (outcome == null || (work != Work.TRANSFER &&
                outcome.tone == ImportFeedback.Tone.DONE &&
                outcome.action == ImportFeedback.Action.NONE))) {
            work = Work.TILES;
            tilesOffer = ImportFeedback.tilesWaiting(count, outcome);
            outcome = tilesOffer;
        }
    }

    /** It was discarded; its card has nothing left to offer. */
    public synchronized void forgetTransfer() {
        if (!running && work == Work.TRANSFER) {
            outcome = null;
            outcomeSeen = true;
        }
    }

    public synchronized boolean outcomeSeen() {
        return outcomeSeen;
    }

    public synchronized void outcomeShown() {
        outcomeSeen = true;
    }

    public synchronized void screenVisible(boolean value) {
        screenVisible = value;
    }

    public synchronized boolean screenVisible() {
        return screenVisible;
    }

    public synchronized void listen(Listener value) {
        listener = value;
    }

    /** A closing screen must not disconnect the one that replaced it. */
    public synchronized void unlisten(Listener value) {
        if (listener == value) {
            listener = null;
            screenVisible = false;
        }
    }
}
