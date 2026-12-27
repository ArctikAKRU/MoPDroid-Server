package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The owner's wish that the server runs, kept on disk because Android can end
 * the app, and the server in it, at any moment. Start sets it; Stop and any
 * end that needs the owner remove it. Automatic restarts are counted here, so
 * that the end of the app does not grant new ones.
 */
public final class DesiredRun {
    /** Automatic restarts within one hour after the app was ended. */
    public static final int MAX_RESTARTS = 3;
    static final long WINDOW_MS = 60L * 60L * 1000L;
    private static final String FILE = "desired-run.txt";
    private static final String FORMAT = "format=loa-desired-run/v1";

    public final long sinceMillis;
    /** Failed starts since the server last ran for a while. */
    public final int failures;
    /** When the app started the server again by itself. */
    public final List<Long> restarts;

    private DesiredRun(long sinceMillis, int failures, List<Long> restarts) {
        this.sinceMillis = sinceMillis;
        this.failures = failures;
        this.restarts = Collections.unmodifiableList(restarts);
    }

    /** The owner starts the server: a new wish, nothing counted yet. */
    public static synchronized void begin(CompanionLayout layout, long now)
            throws IOException {
        save(layout, new DesiredRun(now, 0, new ArrayList<>()));
    }

    /** A server that runs and was not stopped is wanted, by whatever app. */
    public static synchronized void keep(CompanionLayout layout, long now)
            throws IOException {
        if (read(layout) == null &&
                !ServerLifecycle.manualStopRequested(layout)) {
            begin(layout, now);
        }
    }

    public static synchronized void clear(CompanionLayout layout)
            throws IOException {
        Files.deleteIfExists(path(layout));
    }

    /** Null without a wish, after a Stop, and if it cannot be trusted. */
    public static DesiredRun read(CompanionLayout layout) {
        Path file = path(layout);
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ||
                    Files.size(file) > 1024 ||
                    ServerLifecycle.manualStopRequested(layout)) {
                return null;
            }
            List<String> lines = Files.readAllLines(file,
                    StandardCharsets.US_ASCII);
            if (lines.size() != 4 || !FORMAT.equals(lines.get(0))) {
                return null;
            }
            List<Long> restarts = new ArrayList<>();
            String times = value(lines.get(3), "restarts=");
            for (String time : times.isEmpty() ? new String[0] :
                    times.split(",", -1)) {
                restarts.add(number(time));
            }
            return new DesiredRun(number(value(lines.get(1), "since=")),
                    (int) Math.min(1000L, number(value(lines.get(2),
                            "failures="))), restarts);
        } catch (IOException | RuntimeException exc) {
            return null;
        }
    }

    /**
     * True if the server may be started again by itself. It counts before
     * anything is tried: the try may end the app once more.
     */
    public static synchronized boolean allowRestart(CompanionLayout layout,
                                                    long now)
            throws IOException {
        DesiredRun wish = read(layout);
        if (wish == null) {
            return false;
        }
        List<Long> recent = wish.recent(now);
        if (recent.size() >= MAX_RESTARTS) {
            return false;
        }
        recent.add(now);
        save(layout, new DesiredRun(wish.sinceMillis, wish.failures, recent));
        return true;
    }

    /** One more start has failed; returns how many in a row. */
    public static synchronized int countFailure(CompanionLayout layout)
            throws IOException {
        DesiredRun wish = read(layout);
        if (wish == null) {
            return 0;
        }
        save(layout, new DesiredRun(wish.sinceMillis, wish.failures + 1,
                wish.restarts));
        return wish.failures + 1;
    }

    /** It has run for a while. The restarts of the last hour still count. */
    public static synchronized void stable(CompanionLayout layout)
            throws IOException {
        DesiredRun wish = read(layout);
        if (wish != null && wish.failures > 0) {
            save(layout, new DesiredRun(wish.sinceMillis, 0, wish.restarts));
        }
    }

    /** The app that was started last did so then, by a tap or by itself. */
    public long lastStartMillis() {
        long last = sinceMillis;
        for (long time : restarts) {
            last = Math.max(last, time);
        }
        return last;
    }

    /** A clock that was set back must not hide any. */
    public List<Long> recent(long now) {
        List<Long> recent = new ArrayList<>();
        for (long time : restarts) {
            if (now - time < WINDOW_MS) {
                recent.add(time);
            }
        }
        return recent;
    }

    public static String report(CompanionLayout layout, long now) {
        DesiredRun wish = read(layout);
        if (wish == null) {
            return "server_wanted=no\n";
        }
        StringBuilder out = new StringBuilder("server_wanted=yes since=")
                .append(FailureRecord.utc(wish.sinceMillis))
                .append("\nautomatic_restarts_last_hour=")
                .append(wish.recent(now).size()).append('/')
                .append(MAX_RESTARTS).append(" failed_starts=")
                .append(wish.failures).append('\n');
        for (long time : wish.restarts) {
            out.append("automatic_restart=").append(FailureRecord.utc(time))
                    .append('\n');
        }
        return out.toString();
    }

    private static void save(CompanionLayout layout, DesiredRun wish)
            throws IOException {
        layout.ensureLayout();
        StringBuilder times = new StringBuilder();
        for (long time : wish.restarts) {
            times.append(times.length() == 0 ? "" : ",").append(time);
        }
        Path file = path(layout);
        FileModes.requireNotSymlink(file);
        FileModes.writeAtomic(file, FORMAT + "\nsince=" + wish.sinceMillis +
                "\nfailures=" + wish.failures + "\nrestarts=" + times + "\n");
    }

    private static Path path(CompanionLayout layout) {
        return layout.stateDir().resolve(FILE);
    }

    private static String value(String line, String key) throws IOException {
        if (!line.startsWith(key)) {
            throw new IOException("DESIRED_RUN_INVALID");
        }
        return line.substring(key.length());
    }

    private static long number(String text) throws IOException {
        if (!text.matches("[0-9]{1,18}")) {
            throw new IOException("DESIRED_RUN_INVALID");
        }
        return Long.parseLong(text);
    }
}
