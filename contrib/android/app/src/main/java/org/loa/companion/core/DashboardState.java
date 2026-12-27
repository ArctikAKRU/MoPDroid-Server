package org.loa.companion.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Pure reducer for the MoPDroid Server dashboard. Every value carries its source. */
public final class DashboardState {
    public static final String COVERAGE_VERIFIED = "VERIFIED";
    public static final String COVERAGE_INCOMPLETE = "INCOMPLETE";
    public static final String COVERAGE_UNCHECKED = "UNCHECKED";

    public static final String PROCESS_STOPPED = "STOPPED";
    public static final String PROCESS_STARTING = "STARTING";
    public static final String PROCESS_RUNNING = "RUNNING";
    public static final String PROCESS_STOPPING = "STOPPING";
    public static final String PROCESS_DEGRADED = "DEGRADED";
    public static final String PROCESS_FAILED = "FAILED";
    public static final String PROCESS_UNKNOWN = "UNKNOWN";
    public static final String PROCESS_UNVERIFIED = "UNVERIFIED";

    public static final String READINESS_READY = "READY";
    public static final String READINESS_NOT_READY = "NOT_READY";
    public static final String READINESS_UNKNOWN = "UNKNOWN";

    public static final String TONE_HEALTHY = "healthy";
    public static final String TONE_GOLD = "gold";
    public static final String TONE_MUTED = "muted";

    public static final String ACTION_START = "start";
    public static final String ACTION_STOP = "stop";
    public static final String ACTION_RECHECK = "recheck";
    public static final String ACTION_RECOVER = "recover";
    public static final String ACTION_BUSY = "busy";

    public static final long DEFAULT_STALE_MILLIS = 30000L;

    public static final class Input {
        public boolean statusOk;
        public boolean readinessOk;
        public boolean readinessKnown;
        public boolean readinessPending;
        public boolean metricsOk;
        public String runtimeState = "";
        public String databaseState = "";
        public String authState = "";
        public String worldState = "";
        /** What the world server loads right now, as "item_set_names". */
        public String worldLoading = "";
        public boolean authReady;
        public boolean worldReady;
        public String lastError = "";
        public String identity = "";
        public boolean identityVerified;
        public boolean recoverySafe;
        public String failureClass = "";
        public String telemetryState = "";
        public long heartbeatAgeSeconds = -1L;
        public String sessionId = "";
        public String persistedState = "";
        public boolean checking;
        public boolean recoveryRunning;
        public boolean recoveryDataCheck;
        public List<StatusSummary.Item> readiness =
                new ArrayList<StatusSummary.Item>();
        public Long uptimeSeconds;
        public Long memoryKb;
        public String memorySource = "";
        public Long playersOnline;
        public Long activeBots;
        public String coverage = COVERAGE_UNCHECKED;
        public int configuredBots;
        public boolean temperatureSupported;
        public double temperatureC;
        public String temperatureSource = "";
        public boolean temperatureFromBattery;
        public long observedWallMillis;
        public long observedElapsedRealtime;
        public long nowWallMillis;
        public long staleAfterMillis = DEFAULT_STALE_MILLIS;
        public boolean uptimeCached;
        public long uptimeCacheAgeSeconds = -1L;
        public boolean memoryCached;
        public long memoryCacheAgeSeconds = -1L;
        public boolean playersCached;
        public long playersCacheAgeSeconds = -1L;
        public boolean botsCached;
        public long botsCacheAgeSeconds = -1L;
    }

    public static final class Service {
        public final String label;
        public final String stateText;
        public final boolean healthy;

        Service(String label, String stateText, boolean healthy) {
            this.label = label;
            this.stateText = stateText;
            this.healthy = healthy;
        }
    }

    public static final class Reading {
        public final boolean available;
        public final String value;
        public final String unit;
        public final String detail;
        public final boolean stale;
        public final long ageSeconds;

        Reading(boolean available, String value, String unit, String detail,
                boolean stale, long ageSeconds) {
            this.available = available;
            this.value = value == null ? "" : value;
            this.unit = unit == null ? "" : unit;
            this.detail = detail == null ? "" : detail;
            this.stale = stale;
            this.ageSeconds = ageSeconds;
        }
    }

    public final String process;
    public final String persistedState;
    public final boolean confirmedLost;
    public final String readiness;
    public final String coverage;
    public final String statusLabel;
    public final String statusTone;
    public final String readinessText;
    public final String coverageText;
    public final String uptimeText;
    public final boolean uptimeAvailable;
    public final boolean stale;
    public final boolean statusStale;
    public final boolean readingsStale;
    public final boolean observedExpired;
    public final long staleAgeSeconds;
    public final String lastError;
    public final boolean lastErrorHistorical;
    public final String recoveryMessage;
    public final Service database;
    public final Service authentication;
    public final Service worldServer;
    public final Reading memory;
    public final Reading temperature;
    public final Reading players;
    public final Reading activeBots;
    public final int configuredBots;
    public final String actionKind;
    public final String actionLabel;
    public final boolean actionEnabled;
    public final String actionNote;
    /** The loading step of the world server as a sentence, or empty. */
    public final String loadingNote;
    public final boolean checking;
    public final boolean identityVerified;
    public final String identity;
    public final String sessionId;
    public final String failureClass;

    private final Input snapshot;
    private final long uptimeBaseSeconds;
    private final long observedElapsedRealtime;
    private final boolean uptimeTicks;

    public DashboardState(Input input) {
        Input in = input == null ? new Input() : input;
        snapshot = copyInput(in);
        String rawState = normalize(in.runtimeState);
        String identityText = normalize(in.identity);
        identity = identityText;
        sessionId = normalize(in.sessionId);
        identityVerified = in.identityVerified;
        failureClass = normalize(in.failureClass);
        persistedState = normalize(in.persistedState);
        confirmedLost = in.statusOk && ServerLifecycle.isConfirmedLost(
                failureClass, in.recoverySafe, identityText, in.identityVerified);
        boolean recoverablePersisted =
                ServerLifecycle.isRecoverablePersistedState(persistedState);
        boolean pendingPersisted =
                ServerLifecycle.isPendingPersistedState(persistedState);
        boolean recoverAction = confirmedLost &&
                (recoverablePersisted || pendingPersisted);
        checking = in.checking && !in.statusOk;
        String resolvedProcess = processOf(rawState, in.statusOk);
        boolean identityUnverified = in.statusOk && !rawState.isEmpty() &&
                !"stopped".equals(rawState) && !identityText.isEmpty() &&
                !"verified".equals(identityText) &&
                !"none".equals(identityText) &&
                !"stopped".equals(identityText);
        boolean telemetryStale = "telemetry_stale".equals(failureClass) ||
                "telemetry_unverified".equals(failureClass) ||
                "data_invalid".equals(failureClass);
        if (PROCESS_UNKNOWN.equals(resolvedProcess) && checking) {
            process = PROCESS_UNKNOWN;
        } else if (in.statusOk && (identityUnverified || telemetryStale ||
                "identity_lost".equals(failureClass) ||
                "identity_unverified".equals(failureClass))) {
            process = PROCESS_UNVERIFIED;
        } else {
            process = resolvedProcess;
        }
        coverage = coverageOf(in.coverage);
        readiness = readinessOf(process, in.readinessOk, rawState,
                in.lastError, in.readiness);
        boolean recovering = in.recoveryRunning;
        boolean startupPhase = PROCESS_STARTING.equals(process) ||
                PROCESS_STOPPING.equals(process);
        boolean verifiedRunning = PROCESS_RUNNING.equals(process) &&
                in.identityVerified && "none".equals(failureClass);
        String cleanedError = cleanError(in.lastError);
        lastErrorHistorical = !cleanedError.isEmpty() && startupPhase &&
                !recovering;
        lastError = recovering || verifiedRunning ? "" : cleanedError;
        if (recovering) {
            recoveryMessage = FailureHints.recoveryMessage(true,
                    in.recoveryDataCheck);
        } else if (confirmedLost && recoverAction) {
            recoveryMessage = pendingPersisted && !recoverablePersisted ?
                    FailureHints.RECOVERY_INTERRUPTED_MESSAGE :
                    FailureHints.RECOVERY_TAP_MESSAGE;
        } else {
            recoveryMessage = "";
        }

        long ageMillis = in.observedWallMillis <= 0L ? -1L :
                in.nowWallMillis - in.observedWallMillis;
        observedExpired = in.observedElapsedRealtime <= 0L ||
                in.observedWallMillis <= 0L || ageMillis < 0L ||
                in.staleAfterMillis <= 0L ||
                ageMillis > in.staleAfterMillis;
        statusStale = !in.statusOk || observedExpired;
        readingsStale = !in.metricsOk || observedExpired;
        stale = statusStale || readingsStale;
        staleAgeSeconds = ageMillis < 0L ? -1L : ageMillis / 1000L;

        boolean online = PROCESS_RUNNING.equals(process) ||
                PROCESS_DEGRADED.equals(process);
        boolean processLive = online || PROCESS_STARTING.equals(process) ||
                PROCESS_STOPPING.equals(process);
        boolean ready = READINESS_READY.equals(readiness);
        if (recovering) {
            statusLabel = in.recoveryDataCheck ? "Checking data" :
                    "Restarting server";
            statusTone = TONE_GOLD;
        } else if (PROCESS_UNVERIFIED.equals(process)) {
            statusLabel = "Unverified";
            statusTone = TONE_GOLD;
        } else if (checking) {
            statusLabel = "Checking status";
            statusTone = TONE_MUTED;
        } else if (PROCESS_STOPPED.equals(process)) {
            statusLabel = "Stopped";
            statusTone = TONE_MUTED;
        } else if (PROCESS_STARTING.equals(process)) {
            statusLabel = "Starting";
            statusTone = TONE_GOLD;
        } else if (PROCESS_STOPPING.equals(process)) {
            statusLabel = "Stopping";
            statusTone = TONE_GOLD;
        } else if (PROCESS_DEGRADED.equals(process)) {
            statusLabel = "Degraded";
            statusTone = TONE_GOLD;
        } else if (PROCESS_FAILED.equals(process)) {
            statusLabel = "Failed";
            statusTone = TONE_GOLD;
        } else if (PROCESS_UNKNOWN.equals(process)) {
            statusLabel = "Unknown";
            statusTone = TONE_MUTED;
        } else if (online && !ready && !in.readinessKnown) {
            statusLabel = in.readinessPending ?
                    "Running, verifying readiness" :
                    "Running, readiness unknown";
            statusTone = TONE_MUTED;
        } else if (!online || !ready) {
            statusLabel = "Running, not ready";
            statusTone = TONE_GOLD;
        } else if (stale) {
            statusLabel = "Online, data stale";
            statusTone = TONE_GOLD;
        } else if (COVERAGE_VERIFIED.equals(coverage)) {
            statusLabel = "Online";
            statusTone = TONE_HEALTHY;
        } else if (COVERAGE_INCOMPLETE.equals(coverage)) {
            statusLabel = "Online, map data incomplete";
            statusTone = TONE_GOLD;
        } else {
            statusLabel = "Online, map data unchecked";
            statusTone = TONE_GOLD;
        }

        readinessText = READINESS_READY.equals(readiness) ? "Ready" :
                READINESS_NOT_READY.equals(readiness) ? "Not ready" :
                        in.readinessPending ? "Checking" : "Unknown";
        coverageText = COVERAGE_VERIFIED.equals(coverage) ? "Game data verified" :
                COVERAGE_INCOMPLETE.equals(coverage) ?
                        "Game data incomplete" : "Game data unchecked";

        boolean cacheProcess = PROCESS_UNVERIFIED.equals(process) ||
                PROCESS_UNKNOWN.equals(process);
        boolean baseAvailable = (online || cacheProcess) &&
                in.uptimeSeconds != null && in.uptimeSeconds >= 0L &&
                ((online && in.metricsOk) || in.uptimeCached);
        uptimeAvailable = baseAvailable;
        uptimeBaseSeconds = baseAvailable ? in.uptimeSeconds : -1L;
        observedElapsedRealtime = in.observedElapsedRealtime;
        uptimeTicks = baseAvailable && !statusStale && !readingsStale &&
                !in.uptimeCached && in.observedElapsedRealtime > 0L;
        uptimeText = baseAvailable ? formatUptime(uptimeBaseSeconds) :
                "--:--:--";

        database = service("Database", in.statusOk, in.databaseState, null);
        authentication = service("Authentication", in.statusOk, in.authState,
                in.authReady);
        String loading = loadingText(in.worldLoading);
        Service world = service("World server", in.statusOk, in.worldState,
                in.worldReady);
        boolean worldLoads = "Starting".equals(world.stateText) &&
                !loading.isEmpty();
        worldServer = worldLoads ?
                new Service(world.label, loading, false) : world;
        loadingNote = !worldLoads ? "" : loading + "\u2026 The first start " +
                "can take several minutes. You can leave the app.";

        long ageSeconds = staleAgeSeconds < 0L ? 0L : staleAgeSeconds;
        boolean statusFresh = in.statusOk && !observedExpired &&
                !PROCESS_UNVERIFIED.equals(process);
        boolean anyCache = in.uptimeCached || in.memoryCached ||
                in.playersCached || in.botsCached;
        boolean measuredMemory =
                ((processLive && in.metricsOk) ||
                        (in.memoryCached && (processLive || cacheProcess))) &&
                in.memoryKb != null &&
                ("pss".equals(in.memorySource) || "rss".equals(in.memorySource));
        boolean memoryStale = stale || in.memoryCached || !statusFresh;
        long memoryAge = in.memoryCached ?
                Math.max(0L, in.memoryCacheAgeSeconds) : ageSeconds;
        if (measuredMemory) {
            memory = memoryReading(in.memoryKb, in.memorySource, memoryStale,
                    memoryAge, in.memoryCached);
        } else {
            memory = new Reading(false, "\u2014", "", "Unavailable", stale,
                    ageSeconds);
        }
        if (in.temperatureSupported && !Double.isNaN(in.temperatureC) &&
                !Double.isInfinite(in.temperatureC)) {
            String source = in.temperatureSource == null ||
                    in.temperatureSource.trim().isEmpty() ?
                    (in.temperatureFromBattery ? "Battery sensor" :
                            "Device sensor") : in.temperatureSource.trim();
            temperature = new Reading(true,
                    String.format(Locale.US, "%.1f", in.temperatureC),
                    "\u00b0C", source, stale, ageSeconds);
        } else {
            temperature = new Reading(false, "Unsupported", "", "No readable sensor",
                    false, 0L);
        }
        boolean playersMeasured =
                ((online && in.metricsOk) ||
                        (in.playersCached && (online || cacheProcess))) &&
                in.playersOnline != null && in.playersOnline >= 0L;
        long playersAge = in.playersCached ?
                Math.max(0L, in.playersCacheAgeSeconds) : ageSeconds;
        boolean playersStale = stale || in.playersCached || !statusFresh;
        if (playersMeasured) {
            long count = in.playersOnline;
            String detail = "Online characters" +
                    cacheSuffix(in.playersCached, playersAge);
            players = new Reading(true, Long.toString(count),
                    count == 1L ? "player" : "players", detail,
                    playersStale, playersAge);
        } else {
            players = new Reading(false, "\u2014", "", "Unavailable", stale,
                    ageSeconds);
        }
        configuredBots = in.configuredBots < 0 ? 0 : in.configuredBots;
        boolean botsMeasured =
                ((online && in.metricsOk) ||
                        (in.botsCached && (online || cacheProcess))) &&
                in.activeBots != null && in.activeBots >= 0L;
        String target = "Configured target: " + configuredBots;
        long botsAge = in.botsCached ?
                Math.max(0L, in.botsCacheAgeSeconds) : ageSeconds;
        boolean botsStale = stale || in.botsCached || !statusFresh;
        if (botsMeasured) {
            long count = in.activeBots;
            activeBots = new Reading(true, Long.toString(count),
                    count == 1L ? "bot" : "bots",
                    target + cacheSuffix(in.botsCached, botsAge),
                    botsStale, botsAge);
        } else {
            activeBots = new Reading(false, "\u2014", "", target, stale,
                    ageSeconds);
        }

        if (recovering) {
            actionKind = ACTION_BUSY;
            actionLabel = in.recoveryDataCheck ?
                    "Recovering\u2026" : "Restarting\u2026";
            actionEnabled = false;
            actionNote = recoveryMessage;
        } else if (checking) {
            actionKind = ACTION_BUSY;
            actionLabel = "Checking status...";
            actionEnabled = false;
            actionNote = "Checking the local server state before enabling controls.";
        } else if (recoverAction) {
            actionKind = ACTION_RECOVER;
            actionLabel = "Recover server";
            actionEnabled = true;
            actionNote = recoveryMessage;
        } else if (PROCESS_UNVERIFIED.equals(process)) {
            actionKind = ACTION_RECHECK;
            actionLabel = "Recheck status";
            actionEnabled = true;
            actionNote = "Process state is unverified; recheck before starting or stopping to avoid duplicate or stale actions.";
        } else if (PROCESS_UNKNOWN.equals(process)) {
            actionKind = ACTION_RECHECK;
            actionLabel = "Recheck status";
            actionEnabled = true;
            actionNote = "Process state is unknown; recheck before starting to avoid duplicates.";
        } else if (statusStale &&
                (PROCESS_STOPPED.equals(process) ||
                        PROCESS_FAILED.equals(process))) {
            actionKind = ACTION_RECHECK;
            actionLabel = "Recheck status";
            actionEnabled = true;
            actionNote = "Status is out of date; recheck before starting to avoid duplicate processes.";
        } else if (PROCESS_STOPPED.equals(process)) {
            actionKind = ACTION_START;
            actionLabel = "Start server";
            actionEnabled = true;
            actionNote = "Starts the local server in the background.";
        } else if (PROCESS_STARTING.equals(process)) {
            actionKind = ACTION_BUSY;
            actionLabel = "Starting server...";
            actionEnabled = false;
            actionNote = loadingNote.isEmpty() ?
                    "Preparing services. Keep the app installed and wait for readiness." :
                    loadingNote;
        } else if (PROCESS_STOPPING.equals(process)) {
            actionKind = ACTION_BUSY;
            actionLabel = "Stopping safely...";
            actionEnabled = false;
            actionNote = "Waiting for the database and game services to stop.";
        } else if (PROCESS_FAILED.equals(process)) {
            actionKind = ACTION_START;
            actionLabel = "Retry start";
            actionEnabled = true;
            actionNote = "The last run failed. Check the issue below before retrying.";
        } else {
            actionKind = ACTION_STOP;
            actionLabel = "Stop server safely";
            actionEnabled = true;
            actionNote = "Stops the server gracefully; unsaved progress is preserved.";
        }
    }

    public DashboardState atElapsedRealtime(long nowElapsedRealtimeMillis) {
        Input next = copyInput(snapshot);
        if (next.observedElapsedRealtime > 0L &&
                nowElapsedRealtimeMillis >= next.observedElapsedRealtime) {
            long delta = nowElapsedRealtimeMillis -
                    next.observedElapsedRealtime;
            if (next.observedWallMillis > Long.MAX_VALUE - delta) {
                next.nowWallMillis = Long.MAX_VALUE;
            } else {
                next.nowWallMillis = next.observedWallMillis + delta;
            }
        } else if (nowElapsedRealtimeMillis < next.observedElapsedRealtime) {
            next.nowWallMillis = next.observedWallMillis;
        }
        return new DashboardState(next);
    }

    public long ageMillisAtElapsedRealtime(long nowElapsedRealtimeMillis) {
        if (observedElapsedRealtime <= 0L ||
                nowElapsedRealtimeMillis < observedElapsedRealtime) {
            return -1L;
        }
        return nowElapsedRealtimeMillis - observedElapsedRealtime;
    }

    public long uptimeSecondsAt(long elapsedRealtimeMillis) {
        if (uptimeBaseSeconds < 0L) {
            return -1L;
        }
        if (!uptimeTicks || elapsedRealtimeMillis < observedElapsedRealtime) {
            return uptimeBaseSeconds;
        }
        return uptimeBaseSeconds +
                (elapsedRealtimeMillis - observedElapsedRealtime) / 1000L;
    }

    public String uptimeTextAt(long elapsedRealtimeMillis) {
        long seconds = uptimeSecondsAt(elapsedRealtimeMillis);
        return seconds < 0L ? "--:--:--" : formatUptime(seconds);
    }

    public static String formatUptime(long seconds) {
        if (seconds < 0L) {
            return "--:--:--";
        }
        long hours = seconds / 3600L;
        long minutes = (seconds % 3600L) / 60L;
        long secs = seconds % 60L;
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, secs);
    }

    /**
     * Note on the age of what is shown; empty while it is fresh. A full check
     * can take longer than readings count as fresh. While one runs, and not
     * for ages, that is no fault; the last update is named either way.
     */
    public static String ageNote(boolean expired, long ageSeconds,
                                 boolean checking) {
        if (!expired) {
            return "";
        }
        return (checking && ageSeconds >= 0L && ageSeconds < 180L ?
                "Checking again" : "Stale") + " \u00b7 last update " +
                formatAge(ageSeconds);
    }

    public static String formatAge(long seconds) {
        if (seconds < 0L) {
            return "never";
        }
        if (seconds < 60L) {
            return seconds + "s ago";
        }
        long minutes = seconds / 60L;
        if (minutes < 60L) {
            return minutes + "m ago";
        }
        return (minutes / 60L) + "h ago";
    }

    public static String coverageFor(boolean manifestPresent,
                                     String evaluatedCoverage) {
        if (!manifestPresent) {
            return COVERAGE_UNCHECKED;
        }
        if (COVERAGE_VERIFIED.equals(evaluatedCoverage)) {
            return COVERAGE_VERIFIED;
        }
        if (COVERAGE_INCOMPLETE.equals(evaluatedCoverage)) {
            return COVERAGE_INCOMPLETE;
        }
        return COVERAGE_UNCHECKED;
    }

    public static String coverageFromReadiness(boolean manifestPresent,
                                               boolean readinessOk,
                                               List<StatusSummary.Item> items) {
        if (!manifestPresent) {
            return COVERAGE_UNCHECKED;
        }
        if (!readinessOk || items == null) {
            return null;
        }
        String[] dataItems = {"manifest_complete", "no_placeholder_tiles",
                "mmap_coverage"};
        boolean incomplete = false;
        boolean allPresent = true;
        for (String id : dataItems) {
            StatusSummary.Item found = null;
            for (StatusSummary.Item item : items) {
                if (item != null && id.equals(item.id)) {
                    found = item;
                    break;
                }
            }
            if (found == null) {
                allPresent = false;
                continue;
            }
            if ("fail".equals(found.status)) {
                incomplete = true;
            } else if (!"pass".equals(found.status)) {
                allPresent = false;
            }
        }
        if (incomplete) {
            return COVERAGE_INCOMPLETE;
        }
        return allPresent ? COVERAGE_VERIFIED : null;
    }

    private static Input copyInput(Input source) {
        Input copy = new Input();
        copy.statusOk = source.statusOk;
        copy.readinessOk = source.readinessOk;
        copy.readinessKnown = source.readinessKnown;
        copy.readinessPending = source.readinessPending;
        copy.metricsOk = source.metricsOk;
        copy.runtimeState = source.runtimeState;
        copy.databaseState = source.databaseState;
        copy.authState = source.authState;
        copy.worldState = source.worldState;
        copy.worldLoading = source.worldLoading;
        copy.authReady = source.authReady;
        copy.worldReady = source.worldReady;
        copy.lastError = source.lastError;
        copy.readiness = new ArrayList<StatusSummary.Item>();
        if (source.readiness != null) {
            copy.readiness.addAll(source.readiness);
        }
        copy.uptimeSeconds = source.uptimeSeconds;
        copy.memoryKb = source.memoryKb;
        copy.memorySource = source.memorySource;
        copy.playersOnline = source.playersOnline;
        copy.activeBots = source.activeBots;
        copy.coverage = source.coverage;
        copy.configuredBots = source.configuredBots;
        copy.temperatureSupported = source.temperatureSupported;
        copy.temperatureC = source.temperatureC;
        copy.temperatureSource = source.temperatureSource;
        copy.temperatureFromBattery = source.temperatureFromBattery;
        copy.lastError = source.lastError;
        copy.identity = source.identity;
        copy.identityVerified = source.identityVerified;
        copy.recoverySafe = source.recoverySafe;
        copy.failureClass = source.failureClass;
        copy.telemetryState = source.telemetryState;
        copy.heartbeatAgeSeconds = source.heartbeatAgeSeconds;
        copy.sessionId = source.sessionId;
        copy.persistedState = source.persistedState;
        copy.checking = source.checking;
        copy.recoveryRunning = source.recoveryRunning;
        copy.recoveryDataCheck = source.recoveryDataCheck;
        copy.observedWallMillis = source.observedWallMillis;
        copy.observedElapsedRealtime = source.observedElapsedRealtime;
        copy.nowWallMillis = source.nowWallMillis;
        copy.staleAfterMillis = source.staleAfterMillis;
        copy.uptimeCached = source.uptimeCached;
        copy.uptimeCacheAgeSeconds = source.uptimeCacheAgeSeconds;
        copy.memoryCached = source.memoryCached;
        copy.memoryCacheAgeSeconds = source.memoryCacheAgeSeconds;
        copy.playersCached = source.playersCached;
        copy.playersCacheAgeSeconds = source.playersCacheAgeSeconds;
        copy.botsCached = source.botsCached;
        copy.botsCacheAgeSeconds = source.botsCacheAgeSeconds;
        return copy;
    }

    /**
     * The state to show while the service works on a tap: until the server
     * reports by itself, the last one read would contradict the button.
     */
    public String statusWhile(boolean pending, boolean start) {
        if (!pending) {
            return statusLabel;
        }
        if (start) {
            return PROCESS_STOPPED.equals(process) ||
                    PROCESS_UNKNOWN.equals(process) ||
                    PROCESS_FAILED.equals(process) ? "Starting" : statusLabel;
        }
        return PROCESS_STOPPED.equals(process) ? statusLabel : "Stopping";
    }

    /** One of the three servers; stopped ones have their turn later. */
    public static String serviceWhile(Service service, boolean pending,
                                      boolean start) {
        return pending && start && "Stopped".equals(service.stateText) ?
                "Waiting to start" : service.stateText;
    }

    private static String normalize(String value) {
        if (value == null) {
            return "";
        }
        return value.trim().toLowerCase(Locale.US);
    }

    private static String coverageOf(String value) {
        String normalized = value == null ? "" : value.trim().toUpperCase(Locale.US);
        if (COVERAGE_VERIFIED.equals(normalized)) {
            return COVERAGE_VERIFIED;
        }
        if (COVERAGE_INCOMPLETE.equals(normalized)) {
            return COVERAGE_INCOMPLETE;
        }
        return COVERAGE_UNCHECKED;
    }

    private static String processOf(String raw, boolean statusOk) {
        if (!statusOk || raw.isEmpty()) {
            return PROCESS_UNKNOWN;
        }
        if ("stopped".equals(raw)) {
            return PROCESS_STOPPED;
        }
        if ("starting".equals(raw)) {
            return PROCESS_STARTING;
        }
        if ("stopping".equals(raw)) {
            return PROCESS_STOPPING;
        }
        if ("running".equals(raw)) {
            return PROCESS_RUNNING;
        }
        if ("degraded".equals(raw)) {
            return PROCESS_DEGRADED;
        }
        if ("failed".equals(raw) || "error".equals(raw)) {
            return PROCESS_FAILED;
        }
        return PROCESS_UNKNOWN;
    }

    private static String readinessOf(String process, boolean readinessOk,
                                      String rawState, String lastError,
                                      List<StatusSummary.Item> items) {
        if (!readinessOk || PROCESS_UNVERIFIED.equals(process)) {
            return READINESS_UNKNOWN;
        }
        StatusSummary summary = StatusSummary.evaluate(rawState, lastError,
                items == null ? new ArrayList<StatusSummary.Item>() : items);
        if ("READY".equals(summary.state)) {
            return READINESS_READY;
        }
        if ("STOPPED".equals(process) || "STARTING".equals(process) ||
                "STOPPING".equals(process)) {
            return READINESS_UNKNOWN;
        }
        return READINESS_NOT_READY;
    }

    private static String cleanError(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if ("null".equalsIgnoreCase(trimmed)) {
            return "";
        }
        return trimmed;
    }

    private static String loadingText(String step) {
        return step == null || !step.matches("[a-z0-9_]{1,40}") ? "" :
                "Loading " + step.replace('_', ' ').trim();
    }

    private static Service service(String label, boolean statusOk, String raw,
                                   Boolean probeReady) {
        if (!statusOk) {
            return new Service(label, "Unknown", false);
        }
        String state = normalize(raw);
        boolean healthy = "running".equals(state) || "ready".equals(state);
        String stateText;
        if ("running".equals(state) || "ready".equals(state)) {
            stateText = "Running";
        } else if ("starting".equals(state)) {
            stateText = "Starting";
        } else if ("stopping".equals(state)) {
            stateText = "Stopping";
        } else if ("stopped".equals(state) || state.isEmpty()) {
            stateText = "Stopped";
        } else if ("degraded".equals(state)) {
            stateText = "Degraded";
        } else if ("unverified".equals(state)) {
            stateText = "Unverified";
        } else {
            stateText = "Unknown";
        }
        if (healthy && probeReady != null) {
            stateText = stateText + (probeReady ? " \u00b7 Ready" :
                    " \u00b7 Not ready");
        }
        return new Service(label, stateText, healthy);
    }

    private static String cacheSuffix(boolean cached, long ageSeconds) {
        if (!cached) {
            return "";
        }
        return " \u00b7 last verified " + formatAge(ageSeconds);
    }

    private static Reading memoryReading(long kb, String source, boolean stale,
                                         long ageSeconds, boolean cached) {
        String detail = ("pss".equals(source) ?
                "PSS, deduplicated" : "RSS, summed") +
                cacheSuffix(cached, ageSeconds);
        if (kb >= 1024L * 1024L) {
            return new Reading(true,
                    String.format(Locale.US, "%.1f", kb / 1048576.0),
                    "GB", detail, stale, ageSeconds);
        }
        long mb = Math.round(kb / 1024.0);
        return new Reading(true, Long.toString(mb), "MB", detail, stale,
                ageSeconds);
    }
}
