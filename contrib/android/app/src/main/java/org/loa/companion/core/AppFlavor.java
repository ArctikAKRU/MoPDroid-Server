package org.loa.companion.core;

/** Production application identity constants shared by Android components. */
public final class AppFlavor {
    public static final String ACTION_PREFIX = "org.loa.companion.action";
    public static final String EXTRA_PREFIX = "org.loa.companion.extra";

    /** Shown in the header, in Recents and in notifications. */
    public static final String BADGE = "";

    public static final int NOTIFICATION_ID_COMPANION = 1;
    public static final int NOTIFICATION_ID_GAME_SERVER = 3724;
    public static final int NOTIFICATION_ID_EXTRACTION = 18414;
    public static final int NOTIFICATION_ID_IMPORT = 18415;

    public static final String CHANNEL_ID_COMPANION = "companion_control";
    public static final String CHANNEL_ID_GAME_SERVER = "local_game_server";
    public static final String CHANNEL_ID_EXTRACTION = "game_data_extraction";
    public static final String CHANNEL_ID_IMPORT = "game_data_import";

    public static final int DEFAULT_AUTH_PORT = 3724;
    public static final int DEFAULT_WORLD_PORT = 8085;
    public static final int DEFAULT_CONTROL_PORT = 49152;

    private AppFlavor() {
    }
}
