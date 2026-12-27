package org.loa.companion.core;

/**
 * How this installation names itself. Several can be on one phone, for tests
 * next to the owner's own, so none may look like another.
 */
public final class AppIdentity {
    public static final String NAME = "MoPDroid Server";
    /** As in the manifest; tools/android_companion_apk.py checks it. */
    public static final String VERSION = "0.1.0-beta";

    private AppIdentity() {
    }

    public static String title() {
        return title(AppFlavor.BADGE);
    }

    /** With the port that game clients of this installation connect to. */
    public static String title(int authPort) {
        return title() + " \u00b7 port " + authPort;
    }

    static String title(String badge) {
        return badge.isEmpty() ? NAME : NAME + " " + badge;
    }
}
