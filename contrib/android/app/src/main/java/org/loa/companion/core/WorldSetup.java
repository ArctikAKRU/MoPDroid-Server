package org.loa.companion.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Fills the empty world database, in the same way for the content inside the
 * app and for the owner's package. The caller has made sure that no server
 * runs; the database helper refuses to replace a world database with content.
 */
public final class WorldSetup {
    /** Provides the unpacked world.sql in the database's own directory. */
    public interface SqlFile {
        Path get(CompanionLayout layout) throws IOException;
    }

    /** The file an interrupted import or a refused package left. */
    public static final SqlFile UNPACKED = WorldContent::unpackedSql;

    private WorldSetup() {
    }

    /** The app's own content; alive is told that the work goes on. */
    public static SqlFile bundled(BundledWorld world, ImportSession session,
                                  Runnable alive) {
        return layout -> world.unpack(layout, unpacking(session,
                world.archiveBytes, alive));
    }

    /** Shows the bytes read; a tap on Cancel ends the unpacking. */
    public static DatabasePackage.Listener unpacking(ImportSession session,
                                                     long packageBytes,
                                                     Runnable alive) {
        final long started = System.nanoTime();
        return read -> {
            if (session.cancelled()) {
                throw new IOException("IMPORT_CANCELLED");
            }
            alive.run();
            session.copy(ImportFeedback.Copy.unpacking(read, packageBytes,
                    millisSince(started)));
        };
    }

    /** Returns the line for the log; throws with the helper's code. */
    public static String fill(CompanionLayout layout, Path nativeLibDir,
                              SqlFile file, boolean startOver,
                              ImportSession session, Runnable alive)
            throws IOException {
        if (!CompanionOperations.hasCompletedDbInit(layout)) {
            throw new IOException("DB_NOT_INITIALIZED");
        }
        try {
            WorldContent.removeUnneededSql(layout);
            Path sql = file.get(layout);
            if (session.cancelled()) {
                throw new IOException("IMPORT_CANCELLED");
            }
            session.copy(ImportFeedback.Copy.startingDatabase());
            HelperRunner.Result result =
                    CompanionOperations.importWorldDatabase(
                            nativeLibDir.resolve("libcompanion_db.so"),
                            layout, nativeLibDir, sql, startOver,
                            new HelperMeter(session, alive));
            if (!result.ok() ||
                    !result.stdout.contains("COMPANION_DB_WORLD_IMPORT_OK")) {
                String code = result.errorCode();
                throw new IOException(!code.isEmpty() ? code :
                        "WORLD_SQL_IMPORT_FAILED " +
                                result.redactedSummary());
            }
            Files.deleteIfExists(sql);
            return result.stdout.contains(
                    "COMPANION_DB_WORLD_IMPORT_RESUME ") ?
                    "Server world database import resumed and completed" :
                    "Server world database imported";
        } catch (IOException | RuntimeException exc) {
            WorldContent.removeUnneededSql(layout);
            throw exc;
        }
    }

    /** Ends the session with what the card shows then. */
    public static void end(CompanionLayout layout, ImportSession session,
                           BundledWorld bundled, Exception failure,
                           String message) {
        SetupState.Snapshot setup = null;
        try {
            setup = SetupState.evaluate(layout);
        } catch (IOException | RuntimeException ignored) {
            // The result is shown without the advice that depends on it.
        }
        session.end(failure == null ? ImportFeedback.databaseImported(
                setup != null && setup.gameDataValid) :
                ImportFeedback.databaseStopped(
                        ImportRunStore.OUTCOME_CANCELLED.equals(
                                ImportRunStore.classify(failure)), message,
                        ImportFeedback.report(message,
                                System.currentTimeMillis()), setup, bundled));
    }

    private static long millisSince(long started) {
        return (System.nanoTime() - started) / 1_000_000L;
    }

    /**
     * Shows the helper's counts. It never stops the helper: what is imported
     * so far would stay, and the next try would have to wait for the database
     * to end.
     */
    private static final class HelperMeter implements HelperRunner.Monitor {
        private final ImportSession session;
        private final Runnable alive;
        private long earlierBytes = -1L;
        private long started;

        HelperMeter(ImportSession session, Runnable alive) {
            this.session = session;
            this.alive = alive;
        }

        /** An exception here would end the helper. */
        @Override
        public void check() {
        }

        @Override
        public void progress(StagingProgress part) {
            if (earlierBytes < 0L) {
                earlierBytes = part.bytes;
                started = System.nanoTime();
            }
            session.copy(ImportFeedback.Copy.database(part, earlierBytes,
                    millisSince(started)));
            alive.run();
        }
    }
}
