package org.loa.companion.core;

/** Isolated identity constants for a clean QA import; never used in production builds. */
public final class AppFlavor {
    public static final String ACTION_PREFIX =
            "org.loa.companion.reuse24.action";
    public static final String EXTRA_PREFIX =
            "org.loa.companion.reuse24.extra";

    /** Shown in the header, in Recents and in notifications. */
    public static final String BADGE = "Import QA";

    public static final int NOTIFICATION_ID_COMPANION = 9251;
    public static final int NOTIFICATION_ID_GAME_SERVER = 9252;
    public static final int NOTIFICATION_ID_EXTRACTION = 9253;
    public static final int NOTIFICATION_ID_IMPORT = 9254;

    public static final String CHANNEL_ID_COMPANION =
            "reuse24_companion_control";
    public static final String CHANNEL_ID_GAME_SERVER =
            "reuse24_local_game_server";
    public static final String CHANNEL_ID_EXTRACTION =
            "reuse24_game_data_extraction";
    public static final String CHANNEL_ID_IMPORT =
            "reuse24_game_data_import";

    public static final int DEFAULT_AUTH_PORT = 3724;
    public static final int DEFAULT_WORLD_PORT = 8085;
    public static final int DEFAULT_CONTROL_PORT = 31153;

    private AppFlavor() {
    }
}
