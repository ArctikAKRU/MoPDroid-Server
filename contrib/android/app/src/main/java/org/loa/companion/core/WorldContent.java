package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Tells whether the private world database holds content. Database setup only
 * creates it empty; until it is filled, from the app's own content or from the
 * owner's server database package, the world server exits at once. Reads file names only, so it works while the database
 * engine is stopped.
 */
public final class WorldContent {
    public static final String MISSING = "WORLD_CONTENT_MISSING";
    public static final String INCOMPLETE = "WORLD_CONTENT_INCOMPLETE";
    private static final long MAX_JOURNAL_BYTES = 64L * 1024L;

    /** An interrupted import that can go on without the package. */
    public static final class Unfinished {
        public final int doneParts;
        public final int parts;

        private Unfinished(int doneParts, int parts) {
            this.doneParts = doneParts;
            this.parts = parts;
        }
    }

    private WorldContent() {
    }

    public static Path unpackedSql(CompanionLayout layout) {
        return layout.dbTmpDir().resolve(DatabasePackage.WORLD_SQL_NAME);
    }

    /**
     * Null unless the unpacked file of the unfinished import is still there.
     * Only its size is compared here; the helper compares its checksum.
     */
    public static Unfinished unfinishedImport(CompanionLayout layout) {
        if (layout == null) {
            return null;
        }
        Path state = layout.dbDataDir().resolve(".loa-world-import");
        String journal = readJournal(state.resolve("state"));
        Path sql = unpackedSql(layout);
        try {
            int parts = Integer.parseInt(value(journal, "chunks"));
            if (!"in_progress".equals(value(journal, "state")) || parts < 1 ||
                    !Files.isRegularFile(sql, LinkOption.NOFOLLOW_LINKS) ||
                    Files.size(sql) != Long.parseLong(
                            value(journal, "sql_size"))) {
                return null;
            }
            int done = 0;
            while (done < parts && Files.isRegularFile(state.resolve(
                    "chunk_" + done + ".done"), LinkOption.NOFOLLOW_LINKS)) {
                done++;
            }
            return new Unfinished(done, parts);
        } catch (IOException | NumberFormatException exc) {
            return null;
        }
    }

    /** Checksum of the file an unfinished import began with, or empty. */
    public static String unfinishedDigest(CompanionLayout layout) {
        if (layout == null) {
            return "";
        }
        String journal = readJournal(layout.dbDataDir().resolve(
                ".loa-world-import/state"));
        return "in_progress".equals(value(journal, "state")) ?
                value(journal, "sql_sha256") : "";
    }

    /**
     * Removes the unpacked file, up to 2 GiB, once nothing can use it. Never
     * throws, so it cannot hide why an import failed.
     */
    public static void removeUnneededSql(CompanionLayout layout) {
        Path sql = unpackedSql(layout);
        try {
            if (!INCOMPLETE.equals(startBlocker(layout)) &&
                    Files.isRegularFile(sql, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(sql);
            }
        } catch (IOException | RuntimeException ignored) {
            // It only takes space; the next package replaces it.
        }
    }

    /** Failure code that blocks a start, or empty when nothing is known to. */
    public static String startBlocker(CompanionLayout layout) {
        if (layout == null) {
            return "";
        }
        Path data = layout.dbDataDir();
        if ("in_progress".equals(value(readJournal(
                data.resolve(".loa-world-import/state")), "state"))) {
            return INCOMPLETE;
        }
        Path world = data.resolve("world");
        if (!Files.isDirectory(world, LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }
        try (DirectoryStream<Path> tables =
                     Files.newDirectoryStream(world, "*.frm")) {
            return tables.iterator().hasNext() ? "" : MISSING;
        } catch (IOException | RuntimeException exc) {
            return "";
        }
    }

    private static String readJournal(Path journal) {
        try {
            if (!Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS) ||
                    Files.size(journal) > MAX_JOURNAL_BYTES) {
                return "";
            }
            return "\n" + new String(Files.readAllBytes(journal),
                    StandardCharsets.UTF_8);
        } catch (IOException exc) {
            return "";
        }
    }

    private static String value(String journal, String key) {
        String start = "\n" + key + "=";
        int from = journal.indexOf(start);
        int to = from < 0 ? -1 : journal.indexOf('\n',
                from + start.length());
        return to < 0 ? "" : journal.substring(from + start.length(), to);
    }
}
