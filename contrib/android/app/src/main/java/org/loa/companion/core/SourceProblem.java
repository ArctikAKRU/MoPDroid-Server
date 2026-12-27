package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The part of the game folder that an extractor could not use. The programs
 * say it in one line, src/tools/SourceProblem.h:
 * SOURCE_PROBLEM v1 kind=K error=N archives=A,B file=F
 * The app keeps a short form of it in its own failure texts and makes the
 * sentence for the owner from that.
 */
public final class SourceProblem {
    /** Starts the failure text of a generation that met a bad game file. */
    public static final String DAMAGED = "EXTRACTION_SOURCE_DAMAGED";
    static final String LINE_START = "SOURCE_PROBLEM v1 ";
    /** Two archives, a file and a stage fit into a kept failure reason. */
    private static final int SHOWN_ARCHIVES = 2;
    private static final int SHOWN_FILE = 56;
    private static final String KIND = "kind=(archive_missing|" +
            "archive_unreadable|archive_damaged|file_missing|" +
            "file_unreadable|file_damaged|file_malformed|file_mismatch) " +
            "error=([0-9]{1,10}) archives=";
    private static final String ARCHIVE =
            "Data/(?:Cache/)?(?:[A-Za-z]{4}/)?[A-Za-z0-9-]{1,40}\\.MPQ";
    private static final String ARCHIVES =
            "((?:" + ARCHIVE + "(?:," + ARCHIVE + "){0,3})?)";
    private static final Pattern LINE = Pattern.compile("^" + LINE_START +
            KIND + ARCHIVES + " file=([ -~]{0,200})$");
    private static final Pattern SHORT = Pattern.compile(KIND + ARCHIVES +
            " file=\"([ !#-~]{0," + SHOWN_FILE + "})\"");

    private final String kind;
    private final String error;
    private final String[] archives;
    private final String file;

    private SourceProblem(Matcher match) {
        kind = match.group(1);
        error = match.group(2);
        archives = match.group(3).isEmpty() ? new String[0] :
                match.group(3).split(",");
        file = match.group(4);
    }

    /** The problem in a line of an extractor, or null. */
    static SourceProblem parse(String line) {
        Matcher match = line == null ? null : LINE.matcher(line);
        return match == null || !match.matches() ||
                match.group(3).isEmpty() && match.group(4).isEmpty() ? null :
                new SourceProblem(match);
    }

    /** The first problem that the output of a program names, or null. */
    static SourceProblem inLog(Path log) {
        try {
            if (log == null || !Files.isRegularFile(log,
                    LinkOption.NOFOLLOW_LINKS) || Files.size(log) >
                    ExtractionProcessExecutor.MAX_LOG_BYTES +
                            ExtractionProcessExecutor.MAX_KEPT_BYTES) {
                return null;
            }
            for (String line : new String(Files.readAllBytes(log),
                    StandardCharsets.ISO_8859_1).split("\n")) {
                SourceProblem found = line.startsWith(LINE_START) ?
                        parse(line) : null;
                if (found != null) {
                    return found;
                }
            }
        } catch (IOException exc) {
            // Only the name is lost, the failure itself is known.
        }
        return null;
    }

    /** The problem in a failure text of the app, or null. */
    public static SourceProblem in(String message) {
        Matcher match = message == null ? null : SHORT.matcher(message);
        return match == null || !match.find() ? null :
                new SourceProblem(match);
    }

    /** What the failure texts of the app hold. */
    String detail() {
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < Math.min(SHOWN_ARCHIVES, archives.length); i++) {
            names.append(i == 0 ? "" : ",").append(archives[i]);
        }
        String name = file.replace('"', '?');
        if (name.length() > SHOWN_FILE) {
            name = "..." + name.substring(name.length() - SHOWN_FILE + 3);
        }
        return "kind=" + kind + " error=" + error + " archives=" + names +
                " file=\"" + name + "\"";
    }

    /** What is wrong and what to do, for the owner. */
    public String text() {
        String from = String.join(" and ", archives);
        String replace = " Replace it with a sound copy from a complete " +
                "5.4.8 game folder, then choose the folder again.";
        String again = " Try again. If it repeats, copy the game folder " +
                "anew and choose it again.";
        switch (kind) {
            case "archive_missing":
                return "The game file " + from + " is missing." + replace;
            case "archive_damaged":
                return "The game file " + from + " is damaged or " +
                        "incomplete." + replace;
            case "archive_unreadable":
                return "The game file " + from + " cannot be read (error " +
                        error + ")." + again;
            case "file_damaged":
                return archives.length == 0 ? "The game data " + file +
                        " is damaged. Use a complete, sound 5.4.8 game " +
                        "folder." : "The game file " + from +
                        " is damaged (at " + file + ")." + replace;
            case "file_unreadable":
                return file + " cannot be read" + (from.isEmpty() ? "" :
                        " from " + from) + " (error " + error + ")." + again;
            case "file_missing":
                return archives.length == 0 ? file + " is missing in the " +
                        "game files. Which one should have it is not " +
                        "known. Use a complete 5.4.8 game folder." :
                        "The game file " + from + " is incomplete, " + file +
                        " is missing in it." + replace;
            case "file_mismatch":
                return "The game files do not fit together: " + file +
                        " in " + (from.isEmpty() ? "an update" : from) +
                        " is from different versions. Use a complete, " +
                        "unmodified 5.4.8 game folder.";
            default:
                return file + (from.isEmpty() ? "" : " in " + from) +
                        " is not what a 5.4.8 game folder has there. Use a " +
                        "complete, unmodified 5.4.8 game folder.";
        }
    }
}
