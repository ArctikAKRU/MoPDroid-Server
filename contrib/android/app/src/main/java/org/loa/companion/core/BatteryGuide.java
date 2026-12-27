package org.loa.companion.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Advice before hours of work in the background. It is optional: the app only
 * opens Android's own page and never changes or demands anything.
 */
public final class BatteryGuide {
    public enum Mode { UNRESTRICTED, OPTIMIZED, RESTRICTED }

    public static final String TITLE = "Keep this app running";
    public static final String OPEN = "Open app settings";
    public static final String CONTINUE = "Continue";
    public static final String CONTINUE_ANYWAY = "Continue anyway";
    public static final String KEEP_TITLE = "Keep the server running";
    /** No promise: the last word on ending an app is always the phone's. */
    public static final String WHILE_PLAYING = "While you play: a large " +
            "game or a Windows container needs much memory. The phone, or " +
            "its cleaning or game function, may then end this app and the " +
            "server with it. No app can rule that out. What helps: choose " +
            "Unrestricted under Battery, allow auto-start if your phone has " +
            "that switch, leave this app out of cleaning and game-boost " +
            "functions, and set fewer bots.";
    private static final String FILE = "battery-guide.txt";
    private static final String TEXT = "format=loa-battery-guide/v1\nseen=1\n";

    private BatteryGuide() {
    }

    public static Mode mode(boolean exempt, boolean restricted) {
        return restricted ? Mode.RESTRICTED : exempt ? Mode.UNRESTRICTED :
                Mode.OPTIMIZED;
    }

    /**
     * In front of an import and of an extraction: until the owner went on
     * once, and again when a run was interrupted or cannot last.
     */
    public static boolean offer(Mode mode, boolean seen, boolean interrupted) {
        return mode == Mode.RESTRICTED ||
                mode == Mode.OPTIMIZED && (!seen || interrupted);
    }

    public static String status(Mode mode) {
        switch (mode) {
            case UNRESTRICTED:
                return "Now: unrestricted. Android lets this app work in " +
                        "the background.";
            case RESTRICTED:
                return "Now: restricted. Android stops this app in the " +
                        "background, so extraction and the server will be " +
                        "interrupted.";
            default:
                return "Now: optimized. Android may end this app while it " +
                        "works in the background.";
        }
    }

    public static String advice() {
        return "Recommended: tap Battery there and choose Unrestricted, or " +
                "allow background use. The names differ between " +
                "manufacturers, and some phones have another switch such as " +
                "auto-start. It costs more battery while the app works; you " +
                "can change it back at any time.";
    }

    /**
     * For Home: what helps the server to last while a game is in front.
     * Empty when there is nothing to do.
     */
    public static String keepRunning(Mode mode, DesiredRun wish, boolean lost,
                                     long now) {
        List<Long> restarts = wish == null ? Collections.emptyList() :
                wish.recent(now);
        if (mode == Mode.UNRESTRICTED && restarts.isEmpty() && !lost) {
            return "";
        }
        String text = restarts.isEmpty() ? "" : "The phone ended this app " +
                (restarts.size() == 1 ? "once" : restarts.size() + " times") +
                " within the last hour. The server was started again by " +
                "itself, last at " + new SimpleDateFormat("HH:mm", Locale.US)
                .format(new Date(restarts.get(restarts.size() - 1))) +
                ". The game client loses its connection each time.\n\n";
        return text + status(mode) + "\n\n" + WHILE_PLAYING;
    }

    /** The same for both routes; the current state stands above it. */
    public static String beforeSetup() {
        return "Preparing the server takes a while, and you will use other " +
                "apps meanwhile. If battery use is restricted, the phone may " +
                "end this app in the background. That interrupts the setup. " +
                "Later it disconnects you from your server when you switch " +
                "to the game.\n\nRecommended, for this app only: Battery, " +
                "then Unrestricted or \"Allow background activity\". It " +
                "costs more battery while the app works; you can change it " +
                "back at any time. Finished work is kept if the app is " +
                "ended anyway, and work still pauses when the phone gets " +
                "too hot.";
    }

    public static String manualSteps() {
        return "By hand: the phone's Settings, Apps, " + AppIdentity.title() +
                ", Battery. The names differ between manufacturers.";
    }

    public static boolean seen(CompanionLayout layout) {
        return Files.isRegularFile(layout.stateDir().resolve(FILE),
                LinkOption.NOFOLLOW_LINKS);
    }

    public static void saveSeen(CompanionLayout layout) throws IOException {
        layout.ensureLayout();
        Path file = layout.stateDir().resolve(FILE);
        FileModes.requireNotSymlink(file);
        FileModes.writeAtomic(file, TEXT);
    }
}
