package org.loa.companion.core;

import java.util.Locale;
import java.util.regex.Pattern;

/** Pure visibility and availability state for on-phone game-data extraction. */
public final class ExtractionAvailability {
    public static final String QUEUED = "queued";
    public static final String AVAILABLE = "available";
    public static final String RUNNING = "running";
    public static final String PAUSED = "paused";
    public static final String FAILED = "failed";
    public static final String COMPLETED = "completed";
    public static final String INTERRUPTED = "Interrupted before completion";
    /** SIGKILL or SIGTERM: the app itself reports its own stops otherwise. */
    private static final Pattern TOOL_ENDED = Pattern.compile(
            "EXTRACTION_TOOL_FAILED stage=\\S+ rc=(137|143)");
    public static final String ACTION_NONE = "none";
    public static final String ACTION_RETRY = "retry";
    public static final String ACTION_CHOOSE_SOURCE = "choose_source";
    public static final String ACTION_REPAIR = "repair";

    public final String state;
    public final boolean actionEnabled;
    public final String statusText;
    public final String actionLabel;
    public final boolean notYetAvailable;
    public final boolean showProgress;
    public final boolean indeterminate;
    public final int progressPercent;
    public final boolean showCancel;
    public final boolean duplicateStartRejected;
    public final boolean showRetry;
    public final String failureReason;
    public final String action;
    public final boolean outputReady;
    public final boolean paused;
    public final boolean progressDetailAvailable;

    private ExtractionAvailability(String state, boolean actionEnabled,
                                   String statusText, String actionLabel,
                                   boolean notYetAvailable,
                                   boolean showProgress, boolean indeterminate,
                                   int progressPercent,
                                   boolean showCancel,
                                   boolean duplicateStartRejected,
                                   boolean showRetry, String failureReason,
                                   String action, boolean outputReady) {
        this.state = state;
        this.actionEnabled = actionEnabled;
        this.statusText = statusText;
        this.actionLabel = actionLabel;
        this.notYetAvailable = notYetAvailable;
        this.showProgress = showProgress;
        this.indeterminate = indeterminate;
        this.progressPercent = progressPercent;
        this.showCancel = showCancel;
        this.duplicateStartRejected = duplicateStartRejected;
        this.showRetry = showRetry;
        this.failureReason = failureReason;
        this.action = action == null ? ACTION_NONE : action;
        this.outputReady = outputReady;
        this.paused = PAUSED.equals(state);
        this.progressDetailAvailable = state != null && (RUNNING.equals(state) ||
                PAUSED.equals(state) || FAILED.equals(state) ||
                COMPLETED.equals(state));
    }

    public static ExtractionAvailability of(String rawState,
                                            boolean prerequisitesMet,
                                            String failureReason,
                                            int progressPercent) {
        String normalized = rawState == null ? "" :
                rawState.trim().toLowerCase(Locale.US);
        if (COMPLETED.equals(normalized)) {
            return new ExtractionAvailability(COMPLETED, false,
                    "Extraction complete; output validated and published.",
                    "Extraction complete", false, false, false, 0,
                    false, false, false, "", ACTION_NONE, true);
        }
        if (RUNNING.equals(normalized)) {
            boolean indeterminate = progressPercent < 0;
            int percent = indeterminate ? -1 :
                    Math.max(0, Math.min(100, progressPercent));
            // The percentage is on the bar and in the text below it.
            return new ExtractionAvailability(RUNNING, false,
                    "Extracting original files on phone...",
                    "Extraction running", false, true, indeterminate, percent,
                    true, true, false, "", ACTION_NONE, false);
        }
        if (PAUSED.equals(normalized)) {
            return new ExtractionAvailability(PAUSED, prerequisitesMet,
                    "Extraction paused. Completed stages and finished maps " +
                            "are saved; Resume rechecks saved work and " +
                            "reuses valid partial tiles before continuing.",
                    "Resume extraction", false, true, false,
                    Math.max(0, Math.min(100, progressPercent)), true, false,
                    false, "", ACTION_RETRY, false);
        }
        if (FAILED.equals(normalized)) {
            String reason = cleanReason(failureReason);
            if ("Cancelled".equalsIgnoreCase(reason)) {
                return new ExtractionAvailability(FAILED, true,
                        "Extraction cancelled. The private source copy and " +
                                "partial extraction output were removed; " +
                                "select the original folder again to start " +
                                "over.",
                        "Choose folder again", false, false, false, 0,
                        false, false, false, "Cancelled",
                        ACTION_CHOOSE_SOURCE, false);
            }
            if (ExtractionFinalization.isRetainedFailure(reason)) {
                return new ExtractionAvailability(FAILED,
                        prerequisitesMet,
                        "Final staging failed. Verified extracted files are " +
                                "saved on this device; Retry final staging " +
                                "retries only staging and verification.",
                        "Retry final staging", false, true, false,
                        Math.max(0, Math.min(100, progressPercent)), false,
                        false, true, reason, ACTION_RETRY, false);
            }
            if (reason.startsWith("EXTRACTION_THERMAL_HOT")) {
                return new ExtractionAvailability(FAILED,
                        prerequisitesMet,
                        "Phone is too warm for extraction. Let it cool, then " +
                                "retry; completed maps and verified units " +
                                "are saved.",
                        "Cool phone, then retry", false, false, false, 0,
                        false, false, true, reason, ACTION_RETRY, false);
            }
            if (interrupted(reason)) {
                String cause = !reason.startsWith(INTERRUPTED) ?
                        "The program that builds the game data was ended " +
                                "from outside the app, usually by Android " +
                                "to save memory or power. " :
                        reason.startsWith(INTERRUPTED + ": ") ?
                        reason.substring(INTERRUPTED.length() + 2) + " " : "";
                return new ExtractionAvailability(FAILED,
                        prerequisitesMet,
                        "Extraction interrupted before completion. " + cause +
                                "Completed " +
                                "stages and finished maps are saved; Resume " +
                                "rechecks them before continuing.",
                        prerequisitesMet ? "Resume extraction" :
                                "Select original folder to resume",
                        false, true, false,
                        Math.max(0, Math.min(100, progressPercent)), false,
                        false, true, reason, ACTION_RETRY, false);
            }
            SourceProblem problem = SourceProblem.in(reason);
            String detail = problem != null ? problem.text() :
                    reason.isEmpty() ? "unknown error" : reason;
            String action = failureAction(reason);
            String label;
            if (ACTION_CHOOSE_SOURCE.equals(action)) {
                label = "Choose folder again";
            } else if (ACTION_REPAIR.equals(action)) {
                label = "Repair the game files";
            } else if (storageFailure(reason)) {
                label = "Free space, then resume";
            } else {
                label = prerequisitesMet ? "Retry extraction" :
                        "Extract on phone";
            }
            boolean enabled = prerequisitesMet ||
                    ACTION_CHOOSE_SOURCE.equals(action) ||
                    ACTION_REPAIR.equals(action);
            return new ExtractionAvailability(FAILED, enabled,
                    "Extraction failed: " + detail, label,
                    false, false, false, 0, false, false, true, reason,
                    action, false);
        }
        if (AVAILABLE.equals(normalized)) {
            if (!prerequisitesMet) {
                return new ExtractionAvailability(AVAILABLE, false,
                        "Select original game-data files before extracting.",
                        "Extract game data on phone", false, false, false, 0,
                        false, false, false, "", ACTION_NONE, false);
            }
            return new ExtractionAvailability(AVAILABLE, true,
                    "Ready to extract original game-data files on phone.",
                    "Extract game data on phone", false, false, false, 0,
                    false, false, false, "", ACTION_NONE, false);
        }
        return new ExtractionAvailability(QUEUED, false,
                "On-phone DBC/maps/VMaps/MMaps extraction is not yet available " +
                        "in this build. Current preparation stages and verifies " +
                        "validated owner-selected files; native ARM64 extraction " +
                        "is queued without placeholders.",
                "Extract on phone (not yet available)", true, false, false, 0,
                false, false, false, "", ACTION_NONE, false);
    }

    private static boolean interrupted(String reason) {
        return reason.startsWith(INTERRUPTED) ||
                TOOL_ENDED.matcher(reason).matches();
    }

    /** The app or its extractor was ended from outside. */
    public boolean interrupted() {
        return FAILED.equals(state) && interrupted(failureReason);
    }

    public static ExtractionAvailability progress(
            ExtractionAvailability current, int nextPercent) {
        if (current == null || !RUNNING.equals(current.state)) {
            return current == null ? of(QUEUED, false, "", 0) : current;
        }
        if (current.progressPercent >= 0 && nextPercent >= 0 &&
                nextPercent < current.progressPercent) {
            return current;
        }
        return of(RUNNING, true, "", nextPercent);
    }

    public static ExtractionAvailability recover(String persistedState,
                                                 boolean prerequisitesMet) {
        return recover(persistedState, prerequisitesMet, 0);
    }

    public static ExtractionAvailability recover(String persistedState,
                                                 boolean prerequisitesMet,
                                                 int progressPercent) {
        String normalized = persistedState == null ? "" :
                persistedState.trim().toLowerCase(Locale.US);
        if (RUNNING.equals(normalized)) {
            int percent = Math.max(0, Math.min(100, progressPercent));
            return of(FAILED, prerequisitesMet,
                    INTERRUPTED + "; completed stages stay " +
                            "on this device and extraction can resume.",
                    percent);
        }
        if (PAUSED.equals(normalized)) {
            return of(PAUSED, prerequisitesMet, "",
                    Math.max(0, Math.min(100, progressPercent)));
        }
        return of(normalized, prerequisitesMet, "", progressPercent);
    }

    public static ExtractionAvailability complete(
            ExtractionAvailability current, boolean verified) {
        if (current == null) {
            return of(QUEUED, false, "", 0);
        }
        if (!RUNNING.equals(current.state) || !verified) {
            return current;
        }
        return of(COMPLETED, current.actionEnabled, "", 100);
    }

    private static boolean storageFailure(String reason) {
        String upper = reason.toUpperCase(Locale.US);
        return upper.contains("STORAGE_LOW") ||
                upper.contains("STORAGE_UNKNOWN") ||
                upper.contains("NO_SPACE");
    }

    private static String failureAction(String reason) {
        if (ExtractionFinalization.isRetainedFailure(reason)) {
            return ACTION_RETRY;
        }
        if (reason.startsWith(SourceProblem.DAMAGED)) {
            // The game folder, not the generated data that Repair is for.
            return ACTION_CHOOSE_SOURCE;
        }
        String upper = reason.toUpperCase(Locale.US);
        if (storageFailure(reason)) {
            return ACTION_RETRY;
        }
        if (upper.contains("SOURCE_CHANGED") ||
                upper.contains("SOURCE_MISSING") ||
                upper.contains("SOURCE_VALIDATION") ||
                upper.contains("SOURCE_UNVALIDATED") ||
                upper.contains("DIRECTORY_UNSAFE")) {
            return ACTION_CHOOSE_SOURCE;
        }
        if (upper.contains("SOURCE_INVALID") ||
                upper.contains("SOURCE_UNSAFE") ||
                upper.contains("CORRUPT") ||
                upper.contains("DAMAGED") ||
                upper.contains("WRONG_VERSION") ||
                upper.contains("ARCHIVE") ||
                upper.contains("TABLES_MISSING") ||
                upper.contains("DATA_VERIFY_FAILED") ||
                upper.contains("MANIFEST")) {
            return ACTION_REPAIR;
        }
        return ACTION_RETRY;
    }

    private static String cleanReason(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.length() > 240) {
            trimmed = trimmed.substring(0, 240);
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c >= 32 && c != 127) {
                out.append(c);
            }
        }
        return out.toString().trim();
    }
}
