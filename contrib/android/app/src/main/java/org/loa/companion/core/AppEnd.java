package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Android ends an app without telling it, and its server with it. Nothing of
 * the app runs then, so the reason is read when it opens again: Android keeps
 * a record of each end, and a mark tells that a server was running.
 */
public final class AppEnd {
    private static final String MARK = "server-session.txt";
    private static final int MOST_SHOWN = 10;
    private static final String FORMAT = "format=loa-server-session/v1";
    /** In the order of ApplicationExitInfo.REASON_*, from 0. */
    private static final String[] REASONS = {
            "unknown", "exit_self", "signaled", "low_memory", "crash",
            "crash_native", "anr", "initialization_failure",
            "permission_change", "excessive_resource_usage",
            "user_requested", "user_stopped", "dependency_died", "other",
            "freezer", "package_state_change", "package_updated"};

    public final long atMillis;
    public final String reason;
    private final int status;
    private final int importance;
    private final long rssKb;
    private final String note;

    public AppEnd(long atMillis, int reason, int status, int importance,
                  long rssKb, String description) {
        this.atMillis = atMillis;
        this.reason = reason >= 0 && reason < REASONS.length ?
                REASONS[reason] : "reason_" + Math.abs((long) reason);
        this.status = status;
        this.importance = importance;
        this.rssKb = rssKb;
        // Android's own words; no paths and nothing long.
        String text = description == null ? "" :
                description.replaceAll("\\S*/\\S*", "")
                        .replaceAll("[^A-Za-z0-9 _.,:#()-]", " ")
                        .replaceAll(" +", " ").trim();
        this.note = text.length() > 80 ? text.substring(0, 80) : text;
    }

    public String code() {
        switch (reason) {
            case "low_memory":
                return "APP_ENDED_LOW_MEMORY";
            case "signaled":
                return "APP_ENDED_BY_SIGNAL";
            case "excessive_resource_usage":
                return "APP_ENDED_RESOURCES";
            case "user_requested":
            case "user_stopped":
                return "APP_ENDED_BY_USER";
            case "crash":
            case "crash_native":
            case "anr":
            case "initialization_failure":
                return "APP_ENDED_CRASH";
            case "package_state_change":
            case "package_updated":
                return "APP_ENDED_UPDATE";
            default:
                return "APP_ENDED_OTHER";
        }
    }

    /** Force stop and the like: nothing may start again by itself. */
    public boolean byOwner() {
        return "APP_ENDED_BY_USER".equals(code());
    }

    /** For the owner; without a full stop. */
    String sentence() {
        switch (reason) {
            case "low_memory":
                return "Android ended the app because memory ran low";
            case "excessive_resource_usage":
                return "Android ended the app because it used too much in " +
                        "the background";
            case "signaled":
                return "The app was killed by signal " + status;
            case "user_requested":
            case "user_stopped":
                return "The app was stopped by hand or by a cleaning " +
                        "function of the phone";
            case "crash":
            case "crash_native":
            case "anr":
            case "initialization_failure":
                return "The app crashed or did not respond";
            case "package_state_change":
            case "package_updated":
                return "The app was ended for an update";
            default:
                return "Android ended the app (" + reason + ")";
        }
    }

    public String line() {
        SimpleDateFormat format = new SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date(atMillis)) + " " + reason +
                " status=" + status + " importance=" + importance +
                " rss_mb=" + rssKb / 1024L +
                (note.isEmpty() ? "" : " (" + note + ")");
    }

    /** The first end after a server was started; that one took it along. */
    public static AppEnd after(List<AppEnd> ends, long startedMillis) {
        AppEnd first = null;
        for (AppEnd end : ends) {
            if (end.atMillis >= startedMillis && (first == null ||
                    end.atMillis < first.atMillis)) {
                first = end;
            }
        }
        return first;
    }

    /** From here on a server belongs to this app process. */
    public static void serverStarts(CompanionLayout layout, long now)
            throws IOException {
        layout.ensureLayout();
        Path mark = layout.stateDir().resolve(MARK);
        FileModes.writeAtomic(mark, FORMAT + "\nstarted=" + now + "\n");
    }

    /** Its end is known: stopped, or failed with a reason. */
    public static void serverEnded(CompanionLayout layout) throws IOException {
        Files.deleteIfExists(layout.stateDir().resolve(MARK));
    }

    /** When the server started whose end nobody saw; 0 if there is none. */
    public static long unfinished(CompanionLayout layout) {
        Path mark = layout.stateDir().resolve(MARK);
        try {
            if (Files.isRegularFile(mark, LinkOption.NOFOLLOW_LINKS) &&
                    Files.size(mark) <= 256) {
                List<String> lines = Files.readAllLines(mark,
                        StandardCharsets.UTF_8);
                if (lines.size() == 2 && FORMAT.equals(lines.get(0)) &&
                        lines.get(1).startsWith("started=")) {
                    return Math.max(0L, Long.parseLong(
                            lines.get(1).substring(8)));
                }
            }
        } catch (IOException | RuntimeException exc) {
            // Not readable: nothing is claimed.
        }
        return 0L;
    }

    /**
     * What to show for a server that is gone. A cause found while the app
     * still ran stays first.
     */
    public static FailureRecord loss(long startedMillis, List<AppEnd> ends,
                                     String loadingSteps, FailureRecord known,
                                     FailureRecord recorded, long now) {
        boolean current = known != null && known.hasFailure() &&
                known.recordedAtMillis() >= startedMillis;
        if (recorded.hasFailure()) {
            // It failed by itself and said why. Nothing ended it.
            return (current ? known : recorded).withOpen(true);
        }
        AppEnd end = after(ends, startedMillis);
        String step = lastStep(loadingSteps);
        String stage = "app_" + (end == null ? "end_not_recorded" :
                end.reason) + (step.isEmpty() ? "" : "_loading_" + step);
        FailureRecord loss = FailureRecord.create(
                end == null ? "SERVER_ENDED_UNSEEN" : end.code(),
                "[stage=" + (stage.length() > 70 ? stage.substring(0, 70) :
                        stage) + (end == null || end.status < 0 ||
                        end.status > 99999 ? "" : " numeric=" + end.status) +
                        "]", end == null ? now : end.atMillis);
        return (current ? known.followedBy(loss) : loss).withOpen(true);
    }

    /** What the server itself recorded before it ended with a failure. */
    public static FailureRecord recorded(String error, String detail,
                                         long now) {
        return FailureRecord.sanitizeCode(error).isEmpty() ?
                FailureRecord.empty() : FailureRecord.create(error,
                detail == null || detail.isEmpty() ? "" : "[" + detail + "]",
                now);
    }

    public static boolean isLoss(String code) {
        return code.startsWith("APP_ENDED_") ||
                code.startsWith("RESTART_") ||
                "SERVER_ENDED_UNSEEN".equals(code);
    }

    private static String lastStep(String loadingSteps) {
        String text = loadingSteps == null ? "" : loadingSteps.trim();
        String last = text.substring(text.lastIndexOf(' ') + 1);
        return last.matches("[a-z0-9_]{1,40}@[0-9]{1,6}") ?
                last.substring(0, last.indexOf('@')) : "";
    }

    /** The same facts for the Diagnostics screen and the copied text. */
    public static String report(FailureRecord failure, FailureRecord recorded,
                                List<AppEnd> ends, String loadingSteps,
                                String memoryMb) {
        StringBuilder out = new StringBuilder();
        if (recorded.hasFailure()) {
            out.append("server_recorded_failure=")
                    .append(recorded.diagnosticValue()).append('\n');
        }
        if (failure != null && failure.hasFailure()) {
            out.append("last_service_failure=")
                    .append(failure.diagnosticValue())
                    .append("\nlast_service_failure_time_utc=")
                    .append(failure.timestampUtc())
                    .append("\nlast_service_failure_history=")
                    .append(failure.historicalLabel()).append('\n');
        }
        if (loadingSteps != null && !loadingSteps.isEmpty()) {
            out.append("loading_steps_at_second=").append(loadingSteps)
                    .append('\n');
        }
        if (memoryMb != null && !memoryMb.isEmpty()) {
            out.append("last_memory_mb=").append(memoryMb).append('\n');
        }
        int shown = 0;
        for (AppEnd end : ends) {
            if (++shown > MOST_SHOWN) {
                break;
            }
            out.append("app_process_end=").append(end.line()).append('\n');
        }
        return out.toString();
    }
}
