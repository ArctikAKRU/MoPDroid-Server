package org.loa.companion.core;

/** Isolated QA-flavor identity constants; never used in production builds. */
public final class AppFlavor {
    public static final String ACTION_PREFIX = "org.loa.companion.qa.action";
    public static final String EXTRA_PREFIX = "org.loa.companion.qa.extra";

    /** Shown in the header, in Recents and in notifications. */
    public static final String BADGE = "QA";

    public static final int NOTIFICATION_ID_COMPANION = 9001;
    public static final int NOTIFICATION_ID_GAME_SERVER = 9002;
    public static final int NOTIFICATION_ID_EXTRACTION = 9003;
    public static final int NOTIFICATION_ID_IMPORT = 9004;

    public static final String CHANNEL_ID_COMPANION = "qa_companion_control";
    public static final String CHANNEL_ID_GAME_SERVER = "qa_local_game_server";
    public static final String CHANNEL_ID_EXTRACTION = "qa_game_data_extraction";
    public static final String CHANNEL_ID_IMPORT = "qa_game_data_import";

    public static final int DEFAULT_AUTH_PORT = 3724;
    public static final int DEFAULT_WORLD_PORT = 8085;
    public static final int DEFAULT_CONTROL_PORT = 28153;

    private AppFlavor() {
    }
}
