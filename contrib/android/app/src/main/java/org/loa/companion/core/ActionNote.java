package org.loa.companion.core;

/** What is said about one action, beside its button or in the strip. */
public final class ActionNote {
    public enum Tone { BUSY, DONE, FAILED }

    private static final int MAX_LINES = 8;
    private static final int MAX_CHARS = 600;
    private static final int BRIEF_CHARS = 200;

    public final Tone tone;
    public final String text;

    private ActionNote(Tone tone, String text) {
        this.tone = tone;
        this.text = text;
    }

    public static ActionNote busy(String label) {
        return new ActionNote(Tone.BUSY, label + "\u2026");
    }

    /** Actions run one after another, so a tap can have to wait. */
    public static ActionNote waiting(String label) {
        return new ActionNote(Tone.BUSY,
                "Waiting for the current task to finish. Next: " + label);
    }

    /** Progress text from a service, shown as it is. */
    public static ActionNote progress(String text) {
        return new ActionNote(Tone.BUSY, clip(text, MAX_LINES, MAX_CHARS));
    }

    public static ActionNote done(String text) {
        return new ActionNote(Tone.DONE, clip(text, MAX_LINES, MAX_CHARS));
    }

    public static ActionNote problem(String text) {
        return new ActionNote(Tone.FAILED, clip(text, MAX_LINES, MAX_CHARS));
    }

    /** A failure stays until the action is repeated, so it carries a time. */
    public static ActionNote failed(String message, String clock,
                                    long atMillis) {
        return problem("Did not work (" + clock + ").\n" +
                ImportFeedback.report(message, atMillis));
    }

    /** For the strip, which must stay small next to the screen. */
    public String brief(String action) {
        return (action.isEmpty() ? "" : action + "\n") +
                clip(text, 3, BRIEF_CHARS);
    }

    private static String clip(String value, int maxLines, int maxChars) {
        String text = value == null ? "" : value.trim();
        int end = Math.min(text.length(), maxChars);
        int line = -1;
        for (int i = 0; i < maxLines; i++) {
            line = text.indexOf('\n', line + 1);
            if (line < 0) {
                break;
            }
        }
        if (line >= 0) {
            end = Math.min(end, line);
        }
        return end == text.length() ? text :
                text.substring(0, end).trim() + "\u2026";
    }
}
