package org.loa.companion.core;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** What is said beside the extraction button, and why a run ended early. */
public final class ExtractionNote {
    public static final String STARTING =
            "Starting extraction in background...";
    public static final String RUNNING = "Extraction continues in the " +
            "background. You can keep using your phone.";
    /** The last report is written up to five seconds before the end. */
    private static final long REPORT_MILLIS = 10_000L;

    private ExtractionNote() {
    }

    /**
     * The next note; null: leave what is there, empty: remove it. Only the
     * two notes above are replaced, never an error or another answer.
     *
     * @param confirmed the service itself says that it runs
     */
    public static String next(String shown, String state,
                              boolean confirmed) {
        String now = shown == null ? "" : shown;
        boolean own = STARTING.equals(now) || RUNNING.equals(now);
        if (!own && !now.isEmpty()) {
            return null;
        }
        if (ExtractionAvailability.RUNNING.equals(state)) {
            return confirmed && !RUNNING.equals(now) ? RUNNING : null;
        }
        return own ? "" : null;
    }

    /**
     * Why the app was gone, from Android's own record. Nothing is claimed
     * without one.
     *
     * @param lastSeenMillis when the run reported last
     */
    public static String interruption(List<AppEnd> ends,
                                      long lastSeenMillis) {
        if (lastSeenMillis <= 0L) {
            return "The reason is not known.";
        }
        AppEnd end = AppEnd.after(ends, lastSeenMillis - REPORT_MILLIS);
        if (end == null) {
            return "Android has no record of the reason; the phone may have " +
                    "been switched off or restarted.";
        }
        return end.sentence() + " (" + new SimpleDateFormat("MMM d, HH:mm",
                Locale.US).format(new Date(end.atMillis)) + ").";
    }
}
