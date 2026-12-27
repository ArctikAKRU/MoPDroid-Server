package org.loa.companion.core;

/** Isolated first-run QA identity constants; never used in production builds. */
public final class AppFlavor {
    public static final String ACTION_PREFIX =
            "org.loa.companion.firstrun24.action";
    public static final String EXTRA_PREFIX =
            "org.loa.companion.firstrun24.extra";

    /** Shown in the header, in Recents and in notifications. */
    public static final String BADGE = "First run QA";

    public static final int NOTIFICATION_ID_COMPANION = 9241;
    public static final int NOTIFICATION_ID_GAME_SERVER = 9242;
    public static final int NOTIFICATION_ID_EXTRACTION = 9243;
    public static final int NOTIFICATION_ID_IMPORT = 9244;

    public static final String CHANNEL_ID_COMPANION =
            "firstrun24_companion_control";
    public static final String CHANNEL_ID_GAME_SERVER =
            "firstrun24_local_game_server";
    public static final String CHANNEL_ID_EXTRACTION =
            "firstrun24_game_data_extraction";
    public static final String CHANNEL_ID_IMPORT =
            "firstrun24_game_data_import";

    public static final int DEFAULT_AUTH_PORT = 3724;
    public static final int DEFAULT_WORLD_PORT = 8085;
    public static final int DEFAULT_CONTROL_PORT = 30153;

    private AppFlavor() {
    }
}
