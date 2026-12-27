package org.loa.companion.core;

/** Isolated identity constants of the beta for the owner; never used in production builds. */
public final class AppFlavor {
    public static final String ACTION_PREFIX =
            "org.loa.companion.preview25.action";
    public static final String EXTRA_PREFIX =
            "org.loa.companion.preview25.extra";

    /** Shown in the header, in Recents and in notifications. */
    public static final String BADGE = "Beta";

    public static final int NOTIFICATION_ID_COMPANION = 9261;
    public static final int NOTIFICATION_ID_GAME_SERVER = 9262;
    public static final int NOTIFICATION_ID_EXTRACTION = 9263;
    public static final int NOTIFICATION_ID_IMPORT = 9264;

    public static final String CHANNEL_ID_COMPANION =
            "preview25_companion_control";
    public static final String CHANNEL_ID_GAME_SERVER =
            "preview25_local_game_server";
    public static final String CHANNEL_ID_EXTRACTION =
            "preview25_game_data_extraction";
    public static final String CHANNEL_ID_IMPORT =
            "preview25_game_data_import";

    public static final int DEFAULT_AUTH_PORT = 3724;
    public static final int DEFAULT_WORLD_PORT = 8085;
    public static final int DEFAULT_CONTROL_PORT = 32153;

    private AppFlavor() {
    }
}
