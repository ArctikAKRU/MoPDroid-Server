package org.loa.companion.core;

/** Isolated staging-QA identity constants; never used in production builds. */
public final class AppFlavor {
    public static final String ACTION_PREFIX =
            "org.loa.companion.stageqa23.action";
    public static final String EXTRA_PREFIX =
            "org.loa.companion.stageqa23.extra";

    /** Shown in the header, in Recents and in notifications. */
    public static final String BADGE = "Staging QA";

    public static final int NOTIFICATION_ID_COMPANION = 9231;
    public static final int NOTIFICATION_ID_GAME_SERVER = 9232;
    public static final int NOTIFICATION_ID_EXTRACTION = 9233;
    public static final int NOTIFICATION_ID_IMPORT = 9234;

    public static final String CHANNEL_ID_COMPANION =
            "stageqa23_companion_control";
    public static final String CHANNEL_ID_GAME_SERVER =
            "stageqa23_local_game_server";
    public static final String CHANNEL_ID_EXTRACTION =
            "stageqa23_game_data_extraction";
    public static final String CHANNEL_ID_IMPORT =
            "stageqa23_game_data_import";

    public static final int DEFAULT_AUTH_PORT = 3724;
    public static final int DEFAULT_WORLD_PORT = 8085;
    public static final int DEFAULT_CONTROL_PORT = 29153;

    private AppFlavor() {
    }
}
