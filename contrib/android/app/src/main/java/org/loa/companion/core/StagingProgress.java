package org.loa.companion.core;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One progress line of the data helper (stage or verify --progress) or of the
 * database helper (import-world --progress; its files are parts of the dump).
 */
public final class StagingProgress {
    private static final Pattern LINE = Pattern.compile(
            "COMPANION_(?:DATA_PROGRESS " +
            "pass=(?=(?:source|existing|copy|staged|verify) )|" +
            "DB_PROGRESS pass=(?=world ))([a-z]+) " +
            "files=([0-9]{1,18})/([0-9]{1,18}) " +
            "bytes=([0-9]{1,18})/([0-9]{1,18})");

    public final String pass;
    public final long files;
    public final long totalFiles;
    public final long bytes;
    public final long totalBytes;

    private StagingProgress(Matcher line) {
        pass = line.group(1);
        files = Long.parseLong(line.group(2));
        totalFiles = Long.parseLong(line.group(3));
        bytes = Long.parseLong(line.group(4));
        totalBytes = Long.parseLong(line.group(5));
    }

    /** Null for anything that is not a complete progress line. */
    static StagingProgress parse(String text) {
        Matcher line = LINE.matcher(text);
        return line.matches() ? new StagingProgress(line) : null;
    }
}
