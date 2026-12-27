package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;

/**
 * How the phone was doing while the server ran. When Android ends the app it
 * often names no reason; the last lines before that moment are then the only
 * evidence. Nothing in here controls anything.
 */
public final class PressureLog {
    public static final long EVERY_MS = 10000L;
    private static final int KEPT = 60;
    private static final int SHOWN = 12;
    private static final int MAX_BYTES = 64 * 1024;
    private static final int MAX_PROCESSES = 12;
    private static final String FILE = "pressure-log.txt";

    private final Deque<String> lines = new ArrayDeque<>();

    /** The lines from before the end of the app stay in front. */
    public PressureLog(CompanionLayout layout) {
        lines.addAll(read(layout));
    }

    public void add(CompanionLayout layout, long now, String sample)
            throws IOException {
        lines.addLast(FailureRecord.utc(now) + " " + clean(sample));
        while (lines.size() > KEPT) {
            lines.removeFirst();
        }
        Path file = layout.stateDir().resolve(FILE);
        FileModes.requireNotSymlink(file);
        Path next = layout.stateDir().resolve(FILE + ".next");
        // Not forced to the disk: it has to outlive the app, not the phone.
        Files.deleteIfExists(next);
        Files.write(next, (String.join("\n", lines) + "\n").getBytes(
                StandardCharsets.US_ASCII));
        FileModes.setMode(next, FileModes.MODE_0600);
        Files.move(next, file, StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
    }

    public static String report(CompanionLayout layout) {
        List<String> all = read(layout);
        StringBuilder out = new StringBuilder();
        for (String line : all.subList(Math.max(0, all.size() - SHOWN),
                all.size())) {
            out.append("pressure=").append(line).append('\n');
        }
        return out.toString();
    }

    private static List<String> read(CompanionLayout layout) {
        Path file = layout.stateDir().resolve(FILE);
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) &&
                    Files.size(file) <= MAX_BYTES) {
                List<String> found = new ArrayList<>();
                for (String line : Files.readAllLines(file,
                        StandardCharsets.ISO_8859_1)) {
                    found.add(clean(line));
                }
                return found.subList(Math.max(0, found.size() - KEPT),
                        found.size());
            }
        } catch (IOException | RuntimeException exc) {
            // Evidence only; without it nothing is claimed.
        }
        return Collections.emptyList();
    }

    /**
     * This app and the server programs in it as name:priority:megabytes.
     * A higher priority number is ended earlier by Android.
     */
    public static String processes(Path proc) {
        List<String> found = new ArrayList<>();
        try {
            Object own = Files.getAttribute(proc.resolve("self"), "unix:uid");
            try (DirectoryStream<Path> all = Files.newDirectoryStream(proc,
                    "[0-9]*")) {
                for (Path process : all) {
                    String line = process(process, own);
                    if (line != null) {
                        found.add(line);
                    }
                }
            }
        } catch (IOException | RuntimeException exc) {
            return "unreadable";
        }
        Collections.sort(found);
        return found.size() > MAX_PROCESSES ? String.join(",",
                found.subList(0, MAX_PROCESSES)) + ",+" +
                (found.size() - MAX_PROCESSES) : String.join(",", found);
    }

    private static String process(Path process, Object own) {
        try {
            if (!own.equals(Files.getAttribute(process, "unix:uid"))) {
                return null;
            }
            String name = "";
            long rss = 0L;
            for (String line : Files.readAllLines(process.resolve("status"),
                    StandardCharsets.ISO_8859_1)) {
                if (line.startsWith("Name:")) {
                    name = line.substring(5).trim();
                } else if (line.startsWith("VmRSS:")) {
                    rss = Long.parseLong(line.replaceAll("[^0-9]", ""));
                }
            }
            String priority = new String(Files.readAllBytes(process.resolve(
                    "oom_score_adj")), StandardCharsets.ISO_8859_1).trim();
            return name.replaceAll("[^A-Za-z0-9_.-]", "_") + ":" + priority +
                    ":" + rss / 1024L;
        } catch (IOException | RuntimeException exc) {
            // It has ended meanwhile.
            return null;
        }
    }

    private static String clean(String text) {
        String line = text.replaceAll("[^A-Za-z0-9 _.,:=+-]", "_");
        return line.length() > 600 ? line.substring(0, 600) : line;
    }
}
