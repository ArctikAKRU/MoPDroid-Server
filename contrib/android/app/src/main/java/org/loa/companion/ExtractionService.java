package org.loa.companion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONObject;
import org.loa.companion.core.AppFlavor;
import org.loa.companion.core.AppIdentity;
import org.loa.companion.core.BackendConfig;
import org.loa.companion.core.BackupGuard;
import org.loa.companion.core.BundledWorld;
import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.CompanionOperations;
import org.loa.companion.core.CompanionSettings;
import org.loa.companion.core.ExtractionAvailability;
import org.loa.companion.core.ExtractionEngine;
import org.loa.companion.core.ExtractionFinalization;
import org.loa.companion.core.ExtractionLock;
import org.loa.companion.core.ExtractionProcessExecutor;
import org.loa.companion.core.ExtractionProgress;
import org.loa.companion.core.ExtractionRunStore;
import org.loa.companion.core.ExtractionStatusStore;
import org.loa.companion.core.ExtractionStorage;
import org.loa.companion.core.ExtractionStop;
import org.loa.companion.core.ExtractionThermal;
import org.loa.companion.core.GameDataManifest;
import org.loa.companion.core.HelperRunner;
import org.loa.companion.core.ImportSession;
import org.loa.companion.core.OfflineSetup;
import org.loa.companion.core.PowerState;
import org.loa.companion.core.RuntimeAssets;
import org.loa.companion.core.SafImport;
import org.loa.companion.core.SetupState;
import org.loa.companion.core.SourceValidation;
import org.loa.companion.core.TimedWakeLease;
import org.loa.companion.core.WorldSetup;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** User-started foreground service for resumable on-phone extraction. */
public final class ExtractionService extends Service {
    static final String START = AppFlavor.ACTION_PREFIX +
            ".START_EXTRACTION";
    static final String CANCEL = AppFlavor.ACTION_PREFIX +
            ".CANCEL_EXTRACTION";
    static final String PAUSE = AppFlavor.ACTION_PREFIX +
            ".PAUSE_EXTRACTION";
    static final String EXTRA_RUN_ID = AppFlavor.EXTRA_PREFIX + ".RUN_ID";

    public interface Listener {
        void onExtractionUpdate(ExtractionAvailability availability,
                                String message, boolean finished);

        /** The service has nothing left to do; not after a new start. */
        default void onExtractionIdle() {
        }

        default void onExtractionProgress(ExtractionProgress progress) {
        }
    }

    private static volatile WeakReference<Listener> listener =
            new WeakReference<Listener>(null);
    private static volatile boolean running = false;
    private static volatile ExtractionAvailability latest = null;
    private static volatile ExtractionProgress latestProgress = null;
    private static volatile long latestRunSeq = 0L;
    private static volatile String latestRunId = "";

    private static final int NOTIFICATION_ID =
            AppFlavor.NOTIFICATION_ID_EXTRACTION;
    private static final String CHANNEL_ID =
            AppFlavor.CHANNEL_ID_EXTRACTION;
    private static final long NOTIFICATION_INTERVAL_MS = 1000L;
    private static final long WAKE_TIMEOUT_MS = 15L * 60L * 1000L;
    private static final long WAKE_RENEW_MS = 5L * 60L * 1000L;
    private static final long FINALIZATION_BEAT_MS = 5000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private TimedWakeLease wakeLease;
    private final ExtractionStop stop = new ExtractionStop();
    private final ExtractionThermal thermal = new ExtractionThermal();
    private volatile String pauseDetail = "";
    private final Object publishLock = new Object();
    private volatile boolean terminalPublished = false;
    private volatile boolean destroyed = false;
    private long lastProgressElapsedRealtime = 0L;
    /** Tile reports and the heartbeat come from different threads. */
    private final Object progressLock = new Object();
    private volatile long databaseWakeAt = 0L;
    private volatile int latestStartId = -1;
    private int pendingStartId = -1;
    private String pendingExpectedRunId = null;
    private String lastNotificationText = "";

    static void setListener(Listener value) {
        listener = new WeakReference<Listener>(value);
    }

    /** A screen that closes late must not silence the one after it. */
    static void removeListener(Listener value) {
        if (listener.get() == value) {
            setListener(null);
        }
    }

    static boolean isRunning() {
        return running;
    }

    static ExtractionAvailability currentAvailability() {
        return latest;
    }

    static ExtractionProgress currentProgress() {
        return latestProgress;
    }

    static String currentRunId() {
        return latestRunId;
    }

    private static void notifyUpdate(ExtractionAvailability availability,
                                     String message, boolean finished) {
        Listener current = listener.get();
        if (current != null) {
            try {
                current.onExtractionUpdate(availability, message, finished);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static void notifyIdle() {
        Listener current = listener.get();
        if (current != null) {
            try {
                current.onExtractionIdle();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static void notifyProgress(ExtractionProgress progress) {
        Listener current = listener.get();
        if (current != null && progress != null) {
            try {
                current.onExtractionProgress(progress);
            } catch (RuntimeException ignored) {
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        wakeLease = AndroidWakeLock.create(this, "wowee:extraction",
                WAKE_TIMEOUT_MS);
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    "Game data extraction", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(
                    "User-started on-phone extraction of selected game data");
            manager.createNotificationChannel(channel);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        String requestedRunId = intent == null ? null :
                runIdExtra(intent);
        if (running) {
            latestStartId = startId;
        }
        if (CANCEL.equals(action)) {
            if (requestedRunId == null) {
                if (!running) {
                    stopSelf(startId);
                }
                return START_NOT_STICKY;
            }
            if (running) {
                if (!ExtractionStatusStore.validRunId(requestedRunId)) {
                    return START_NOT_STICKY;
                }
                synchronized (publishLock) {
                    if (terminalPublished) {
                        updateNotification("Extraction already finished");
                        return START_NOT_STICKY;
                    }
                    try {
                        CompanionLayout layout = layout();
                        layout.ensureLayout();
                        ExtractionRunStore.Transition transition =
                                ExtractionRunStore.cancel(layout,
                                        requestedRunId,
                                        System.currentTimeMillis(),
                                        freeBytes(layout));
                        if (!transition.accepted) {
                            updateNotification("Extraction already finished");
                            return START_NOT_STICKY;
                        }
                        if (transition.terminal) {
                            publishStoredLocked(layout, transition.status,
                                    transition.progress);
                            return START_NOT_STICKY;
                        }
                        stop.cancel();
                        updateNotification("Cancelling extraction");
                    } catch (Exception exc) {
                        signalControlPersistenceFailure(requestedRunId,
                                true);
                    }
                }
            } else {
                cancelPausedExtraction(requestedRunId);
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (PAUSE.equals(action)) {
            if (requestedRunId == null ||
                    !ExtractionStatusStore.validRunId(requestedRunId)) {
                if (!running) {
                    stopSelf(startId);
                }
                return START_NOT_STICKY;
            }
            if (running) {
                synchronized (publishLock) {
                    if (terminalPublished) {
                        updateNotification("Extraction already finished");
                        return START_NOT_STICKY;
                    }
                    try {
                        CompanionLayout layout = layout();
                        layout.ensureLayout();
                        ExtractionRunStore.Transition transition =
                                ExtractionRunStore.pause(layout,
                                        requestedRunId,
                                        System.currentTimeMillis());
                        if (transition.accepted) {
                            if (!thermal.latched()) {
                                pauseDetail = "";
                            }
                            stop.pause();
                            updateNotification(thermal.latched() &&
                                    !pauseDetail.isEmpty() ? pauseDetail :
                                    "Pausing extraction: stops the active " +
                                            "step; completed maps are saved");
                        } else if (transition.status != null &&
                                ExtractionStatusStore.CONTROL_CANCEL.equals(
                                        transition.status.control)) {
                            updateNotification("Cancelling extraction");
                        } else {
                            updateNotification(
                                    "Extraction already finished");
                        }
                    } catch (Exception exc) {
                        signalControlPersistenceFailure(requestedRunId,
                                false);
                    }
                }
            } else {
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (!START.equals(action)) {
            if (!running) {
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (requestedRunId == null) {
            if (running) {
                try {
                    startForeground(NOTIFICATION_ID,
                            buildNotification("Extraction already running"));
                } catch (RuntimeException ignored) {
                }
                return START_NOT_STICKY;
            }
            try {
                startForeground(NOTIFICATION_ID,
                        buildNotification(
                                "Ignoring stale extraction request"));
            } catch (RuntimeException ignored) {
            }
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        latestStartId = startId;
        if (running) {
            if (terminalPublished) {
                try {
                    startForeground(NOTIFICATION_ID, buildNotification(
                            "Preparing next extraction"));
                } catch (RuntimeException ignored) {
                }
                pendingStartId = startId;
                pendingExpectedRunId = requestedRunId;
                return START_NOT_STICKY;
            }
            try {
                startForeground(NOTIFICATION_ID,
                        buildNotification("Extraction already running"));
            } catch (RuntimeException ignored) {
            }
            ExtractionAvailability current = latest;
            if (current != null) {
                notifyUpdate(current, stop.pauseRequested() ?
                        "Finishing pause request" :
                        "Extraction already running", false);
            }
            return START_NOT_STICKY;
        }
        return beginStart(requestedRunId, startId);
    }

    private int beginStart(String requestedRunId, int startId) {
        try {
            Notification notification = buildNotification(
                    "Preparing on-phone extraction");
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (RuntimeException exc) {
            running = false;
            ExtractionAvailability failed = ExtractionAvailability.of(
                    ExtractionAvailability.FAILED, true,
                    "FOREGROUND_SERVICE_START_FAILED", 0);
            latest = failed;
            notifyUpdate(failed,
                    "Cannot start extraction foreground service. " +
                            "Keep app visible and retry.", true);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        destroyed = false;
        terminalPublished = false;
        stop.reset();
        thermal.reset();
        pauseDetail = "";
        running = true;
        latestRunId = "";
        latestRunSeq = 0L;
        latestProgress = null;
        ExtractionAvailability starting = ExtractionAvailability.of(
                ExtractionAvailability.RUNNING, true, "", -1);
        latest = starting;
        notifyUpdate(starting, "", false);
        final String expectedRunId = requestedRunId;
        GameServerService.queue.execute(
                () -> executeExtraction(expectedRunId));
        return START_NOT_STICKY;
    }

    private static String runIdExtra(Intent intent) {
        String raw = intent.getStringExtra(EXTRA_RUN_ID);
        if (raw == null) {
            return null;
        }
        return raw.trim();
    }

    private void signalControlPersistenceFailure(String requestedRunId,
                                                 boolean cancel) {
        String liveId = latestRunId;
        boolean live = running &&
                ExtractionStatusStore.validRunId(requestedRunId) &&
                ExtractionStatusStore.validRunId(liveId) &&
                requestedRunId.equals(liveId);
        if (live) {
            if (cancel) {
                stop.cancel();
            } else if (!stop.cancelRequested()) {
                stop.pause();
            }
            updateNotification(cancel ?
                    "Could not save cancellation; stopping extraction" :
                    "Could not save pause; stopping extraction");
        } else {
            updateNotification(cancel ?
                    "Could not save cancellation request" :
                    "Could not save pause request");
        }
    }

    private boolean isCancelRequested() {
        return stop.cancelRequested() ||
                (destroyed && !stop.pauseRequested());
    }

    private boolean isPauseRequested() {
        return stop.pauseRequested() && !stop.cancelRequested();
    }

    private boolean isStopRequested() {
        return destroyed || stop.stopRequested();
    }

    private void cancelPausedExtraction(String expectedRunId) {
        synchronized (publishLock) {
            try {
                CompanionLayout layout = layout();
                layout.ensureLayout();
                ExtractionRunStore.Transition transition =
                        ExtractionRunStore.cancel(layout, expectedRunId,
                                System.currentTimeMillis(),
                                freeBytes(layout));
                if (!transition.accepted || !transition.terminal ||
                        transition.status == null) {
                    return;
                }
                cleanupExtraction(layout);
                publishStoredLocked(layout, transition.status,
                        transition.progress);
            } catch (Exception ignored) {
            }
        }
    }

    private void publishStoredLocked(CompanionLayout layout,
                                     ExtractionStatusStore.Stored stored,
                                     ExtractionProgress progress) {
        if (terminalPublished) {
            return;
        }
        terminalPublished = true;
        if (progress != null) {
            latestProgress = progress;
            notifyProgress(progress);
        }
        if (stored == null) {
            return;
        }
        latestRunId = stored.runId;
        ExtractionAvailability availability = availabilityFor(layout,
                stored, progress);
        latest = availability;
        String message;
        if (ExtractionAvailability.COMPLETED.equals(stored.state)) {
            message = "Extraction complete";
        } else if (ExtractionAvailability.PAUSED.equals(stored.state)) {
            message = "Extraction paused";
        } else if (ExtractionAvailability.FAILED.equals(stored.state)) {
            if ("Cancelled".equals(stored.reason)) {
                message = "Extraction cancelled: Cancelled";
            } else if (ExtractionFinalization.isRetainedFailure(
                    stored.reason)) {
                message = availability.statusText;
            } else {
                message = "Extraction failed: " + stored.reason;
            }
        } else {
            message = "";
        }
        notifyUpdate(availability, message, true);
    }

    private ExtractionAvailability availabilityFor(CompanionLayout layout,
                                                   ExtractionStatusStore.Stored stored,
                                                   ExtractionProgress progress) {
        int percent = progress != null && progress.overallPercent >= 0 ?
                progress.overallPercent : 0;
        boolean ready = false;
        if (layout != null) {
            try {
                ready = sourceReady(layout);
            } catch (RuntimeException ignored) {
                ready = false;
            }
        }
        if (ExtractionAvailability.COMPLETED.equals(stored.state)) {
            return ExtractionAvailability.of(
                    ExtractionAvailability.COMPLETED, true, "", 100);
        }
        if (ExtractionAvailability.PAUSED.equals(stored.state)) {
            return ExtractionAvailability.of(
                    ExtractionAvailability.PAUSED, ready, "", percent);
        }
        if (ExtractionAvailability.FAILED.equals(stored.state)) {
            return ExtractionAvailability.of(
                    ExtractionAvailability.FAILED, ready, stored.reason,
                    percent);
        }
        if (ExtractionAvailability.RUNNING.equals(stored.state)) {
            return ExtractionAvailability.of(
                    ExtractionAvailability.RUNNING, true, "", percent);
        }
        return ExtractionAvailability.of(stored.state, ready,
                stored.reason, percent);
    }

    @Override
    public void onTimeout(int startId) {
        if (!running) {
            stopSelf(startId);
            return;
        }
        synchronized (publishLock) {
            if (terminalPublished) {
                return;
            }
            if (ExtractionStatusStore.validRunId(latestRunId)) {
                try {
                    CompanionLayout layout = layout();
                    layout.ensureLayout();
                    ExtractionRunStore.pause(layout, latestRunId,
                            System.currentTimeMillis());
                } catch (Exception ignored) {
                }
            }
            stop.pause();
            updateNotification(
                    "Pausing extraction after background time limit");
        }
        stopSelf(startId);
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        synchronized (publishLock) {
            if (!terminalPublished) {
                // Only an explicit cancellation may discard extraction
                // files. Unintended service destruction remains a
                // recoverable pause so staged work survives.
                if (!stop.cancelRequested()) {
                    if (!stop.pauseRequested()) {
                        if (running && ExtractionStatusStore.validRunId(
                                latestRunId)) {
                            try {
                                CompanionLayout layout = layout();
                                layout.ensureLayout();
                                ExtractionRunStore.pause(layout,
                                        latestRunId,
                                        System.currentTimeMillis());
                            } catch (Exception ignored) {
                            }
                        }
                        stop.pause();
                    }
                }
            }
            pendingStartId = -1;
            pendingExpectedRunId = null;
            running = false;
        }
        if (wakeLease != null) {
            wakeLease.release();
        }
        mainHandler.removeCallbacksAndMessages(null);
        notifyIdle();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void executeExtraction(String expectedRunId) {
        CompanionLayout layout = null;
        ExtractionRunStore.Run activeRun = null;
        try {
            if (wakeLease != null) {
                wakeLease.renew();
            }
            if (isCancelRequested()) {
                throw new IOException("EXTRACTION_CANCELLED");
            }
            markActivity();
            layout = layout();
            layout.ensureLayout();
            int startTemperature = batteryTemperatureDeciC();
            if (ExtractionThermal.tooHotToStart(startTemperature)) {
                throw new IOException(ExtractionThermal.hotStartReason(
                        startTemperature));
            }
            try (ExtractionLock lease =
                         ExtractionLock.acquire(layout.extractionWorkDir())) {
                ExtractionRunStore.Start start = ExtractionRunStore.start(
                        layout, expectedRunId,
                        System.currentTimeMillis(), freeBytes(layout),
                        batteryTemperatureDeciC());
                if (start.cancelled) {
                    cleanupExtraction(layout);
                    synchronized (publishLock) {
                        publishStoredLocked(layout, start.status,
                                start.progress);
                    }
                    return;
                }
                activeRun = start.run;
                latestRunId = activeRun.runId;
                latestRunSeq = activeRun.runSeq;
                latestProgress = start.progress;
                lastProgressElapsedRealtime = SystemClock.elapsedRealtime();
                notifyProgress(start.progress);
                updateNotification("Running on-phone extraction");
                if (isCancelRequested()) {
                    ExtractionRunStore.cancel(layout, activeRun.runId,
                            System.currentTimeMillis(), freeBytes(layout));
                    throw new IOException("EXTRACTION_CANCELLED");
                }
                runOwned(layout, activeRun, lease);
            }
        } catch (Exception exc) {
            if (activeRun != null && layout != null) {
                if (isPauseRequested() && !isCancelRequested()) {
                    reportPaused(layout, activeRun);
                } else {
                    reportFailure(layout, exc, true, activeRun);
                }
            } else {
                reportFailure(layout, exc, false, null);
            }
        } finally {
            if (wakeLease != null) {
                wakeLease.release();
            }
            mainHandler.post(this::finishWorker);
        }
    }

    private void finishWorker() {
        running = false;
        if (pendingStartId != -1) {
            int nextId = pendingStartId;
            String nextExpected = pendingExpectedRunId;
            pendingStartId = -1;
            pendingExpectedRunId = null;
            beginStart(nextExpected == null ? "" : nextExpected, nextId);
            return;
        }
        notifyIdle();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf(latestStartId);
    }

    private void runOwned(CompanionLayout layout, ExtractionRunStore.Run run,
                          ExtractionLock lease) {
        try {
            if (isCancelRequested()) {
                throw new IOException("EXTRACTION_CANCELLED");
            }
            if (!sourceReady(layout)) {
                throw new IOException("EXTRACTION_SOURCE_MISSING");
            }
            requireStoppedRuntime(layout);
            if (isCancelRequested()) {
                throw new IOException("EXTRACTION_CANCELLED");
            }
            // Returning means the set is published. A stop request arriving
            // later cannot undo that, so it must not be reported as cancelled.
            String summary = extractGameData(layout, run.resume, lease, run);
            if (latestProgress != null) {
                refreshProgressActivity(layout);
            }
            boolean cleanCompleted = false;
            synchronized (publishLock) {
                if (terminalPublished) {
                    return;
                }
                ExtractionRunStore.Finish finish =
                        ExtractionRunStore.completeCommitted(
                                layout, run.runId,
                                System.currentTimeMillis(),
                                freeBytes(layout),
                                batteryTemperatureDeciC(), latestProgress);
                publishFinishLocked(layout, finish, summary);
                cleanCompleted = !finish.stale && finish.status != null &&
                        ExtractionAvailability.COMPLETED.equals(
                                finish.status.state);
            }
            if (cleanCompleted) {
                cleanupExtraction(layout);
                fillServerDatabase(layout);
            }
        } catch (Exception exc) {
            if (isPauseRequested() && !isCancelRequested()) {
                reportPaused(layout, run);
            } else {
                reportFailure(layout, exc, true, run);
            }
        }
    }

    /**
     * Fills the empty server database from the app itself, before this service
     * lets the phone sleep. The generated data is complete and recorded by
     * now, so nothing here can fail or cancel the extraction: what is left to
     * do stays on the card and on Home.
     */
    private void fillServerDatabase(CompanionLayout layout) {
        ImportSession session = ImportSession.shared();
        BundledWorld world = AndroidWorldSeed.load(getAssets());
        try {
            if (destroyed || world == null ||
                    !world.fits(SetupState.evaluate(layout)) ||
                    !session.beginDatabase(SystemClock.elapsedRealtime())) {
                return;
            }
        } catch (IOException exc) {
            return;
        }
        session.keep(true);
        updateNotification("Game data is ready. Setting up the server " +
                "database");
        // An open screen hides the step that has begun here.
        notifyUpdate(latest, "", true);
        Exception failure = null;
        try {
            int temperature = batteryTemperatureDeciC();
            if (ExtractionThermal.tooHotToStart(temperature)) {
                throw new IOException(ExtractionThermal.hotStartReason(
                        temperature));
            }
            WorldSetup.fill(layout,
                    new File(getApplicationInfo().nativeLibraryDir).toPath(),
                    WorldSetup.bundled(world, session, this::databaseAlive),
                    false, session, this::databaseAlive);
            GameServerService.closeStartFailure(layout.stateDir());
        } catch (Exception exc) {
            failure = exc;
        } finally {
            WorldSetup.end(layout, session, world, failure,
                    failure == null ? "" : safeMessage(failure));
        }
    }

    private void databaseAlive() {
        if (destroyed) {
            ImportSession.shared().cancel();
        }
        long now = SystemClock.elapsedRealtime();
        if (wakeLease != null && now - databaseWakeAt >= WAKE_RENEW_MS) {
            databaseWakeAt = now;
            wakeLease.renew();
        }
    }

    private void reportPaused(CompanionLayout layout,
                              ExtractionRunStore.Run run) {
        synchronized (publishLock) {
            if (terminalPublished) {
                return;
            }
            if (!isPauseRequested()) {
                return;
            }
            if (layout != null && latestProgress != null) {
                refreshProgressActivity(layout);
            }
            String detail = pauseDetail == null ||
                    pauseDetail.trim().isEmpty() ? "Paused" : pauseDetail;
            try {
                ExtractionRunStore.Finish finish = ExtractionRunStore.finish(
                        layout, run.runId, ExtractionAvailability.PAUSED,
                        detail, System.currentTimeMillis(),
                        freeBytes(layout), batteryTemperatureDeciC(),
                        latestProgress);
                publishFinishLocked(layout, finish, "");
            } catch (Exception exc) {
                reportUnrecordedFailureLocked(layout, exc, false);
            }
        }
    }

    private void publishFinishLocked(CompanionLayout layout,
                                     ExtractionRunStore.Finish finish,
                                     String summary) {
        if (terminalPublished) {
            return;
        }
        terminalPublished = true;
        if (finish.progress != null) {
            latestProgress = finish.progress;
            notifyProgress(finish.progress);
        }
        if (finish.status == null) {
            return;
        }
        latestRunId = finish.status.runId;
        latestRunSeq = finish.status.runSeq;
        ExtractionAvailability availability = availabilityFor(layout,
                finish.status, finish.progress);
        latest = availability;
        String message;
        if (ExtractionAvailability.COMPLETED.equals(finish.status.state)) {
            message = summary == null ? "Extraction complete" : summary;
        } else if (ExtractionAvailability.PAUSED.equals(finish.status.state)) {
            String detail = finish.progress == null ? "" :
                    finish.progress.message;
            message = detail != null && detail.startsWith(
                    ExtractionThermal.PAUSE_PREFIX) ?
                    detail : "Extraction paused";
        } else if (finish.cancelled ||
                "Cancelled".equals(finish.status.reason)) {
            message = "Extraction cancelled: Cancelled";
        } else if (availability.interrupted() ||
                ExtractionFinalization.isRetainedFailure(
                        finish.status.reason)) {
            message = availability.statusText;
        } else {
            message = "Extraction failed: " + finish.status.reason;
        }
        notifyUpdate(availability, message, true);
    }

    private void reportFailure(CompanionLayout layout, Exception exc,
                               boolean ownsStatus,
                               ExtractionRunStore.Run run) {
        synchronized (publishLock) {
            if (terminalPublished) {
                return;
            }
            if (ownsStatus && layout != null && run != null) {
                boolean wasCancelled = isCancelRequested();
                String reason = wasCancelled ? "Cancelled" :
                        safeMessage(exc);
                if (latestProgress != null) {
                    refreshProgressActivity(layout);
                }
                try {
                    ExtractionRunStore.Finish finish =
                            ExtractionRunStore.finish(layout, run.runId,
                                    ExtractionAvailability.FAILED, reason,
                                    System.currentTimeMillis(),
                                    freeBytes(layout),
                                    batteryTemperatureDeciC(),
                                    latestProgress);
                    publishFinishLocked(layout, finish, "");
                    if (finish.cancelled) {
                        cleanupExtraction(layout);
                    }
                    return;
                } catch (Exception ignored) {
                }
            }
            boolean cancelled = isCancelRequested();
            reportUnrecordedFailureLocked(layout, exc, cancelled);
            if (cancelled) {
                cleanupExtraction(layout);
            }
        }
    }

    private void reportUnrecordedFailureLocked(CompanionLayout layout,
                                               Exception exc,
                                               boolean wasCancelled) {
        if (terminalPublished) {
            return;
        }
        terminalPublished = true;
        String reason = wasCancelled ? "Cancelled" : safeMessage(exc);
        boolean ready = false;
        if (layout != null) {
            try {
                ready = sourceReady(layout);
            } catch (RuntimeException ignored) {
                ready = false;
            }
            if (!ExtractionStatusStore.validRunId(latestRunId)) {
                try {
                    ExtractionRunStore.Snapshot snapshot =
                            ExtractionRunStore.read(layout);
                    if (snapshot != null && !snapshot.corrupt &&
                            snapshot.status != null &&
                            ExtractionStatusStore.validRunId(
                                    snapshot.status.runId)) {
                        latestRunId = snapshot.status.runId;
                        latestRunSeq = snapshot.status.runSeq;
                    }
                } catch (RuntimeException ignored) {
                }
            }
        }
        int percent = latestProgress != null &&
                latestProgress.overallPercent >= 0 ?
                latestProgress.overallPercent : 0;
        ExtractionAvailability terminal = ExtractionAvailability.of(
                ExtractionAvailability.FAILED, ready, reason, percent);
        latest = terminal;
        String failedMessage;
        if (wasCancelled) {
            failedMessage = "Extraction cancelled: " + reason;
        } else if (ExtractionFinalization.isRetainedFailure(reason)) {
            failedMessage = terminal.statusText;
        } else {
            failedMessage = "Extraction failed: " + reason;
        }
        notifyUpdate(terminal, failedMessage, true);
    }

    private ExtractionProgress initialProgress(CompanionLayout layout,
                                                long now) {
        if (ExtractionStatusStore.validRunId(latestRunId)) {
            return ExtractionProgress.initial(latestRunId, latestRunSeq,
                    now, freeBytes(layout));
        }
        return null;
    }

    private String extractGameData(CompanionLayout layout, boolean resume,
                                   ExtractionLock lease,
                                   ExtractionRunStore.Run run)
            throws Exception {
        SourceValidation.Verification source =
                SourceValidation.verifyForExtraction(layout,
                        nativeLib("libmapextractor.so"));
        CompanionOperations.requireStagingPreflight(
                nativeLib("libcompanion_data.so"), layout);
        final long[] lastNotification = new long[]{0L};
        final long[] lastProgressPersist = new long[]{0L};
        final String[] lastStage = new String[]{""};
        final String[] recheckStage = new String[]{""};
        final boolean[] rebuiltStage = new boolean[]{false};
        ExtractionEngine.Listener engineListener =
                new ExtractionEngine.Listener() {
            @Override
            public boolean isCancelled() {
                return isStopRequested();
            }

            @Override
            public void heartbeat() throws IOException {
                if (wakeLease != null) {
                    wakeLease.renew();
                }
                markActivity();
                checkThermalPause(layout);
                long now = System.currentTimeMillis();
                if (now - lastProgressPersist[0] >=
                        NOTIFICATION_INTERVAL_MS) {
                    lastProgressPersist[0] = now;
                    refreshProgressActivity(layout);
                }
            }

            @Override
            public void progress(String stage, int completed, int total) {
                checkThermalPause(layout);
                refreshProgressActivity(layout);
            }

            @Override
            public void stageProgress(String stage, int stageCompleted,
                                      int stageTotal, int overallCompleted,
                                      int overallTotal) {
                stageProgress(stage, stageCompleted, stageTotal,
                        overallCompleted, overallTotal, false);
            }

            @Override
            public void stageProgress(String stage, int stageCompleted,
                                      int stageTotal, int overallCompleted,
                                      int overallTotal, boolean reused) {
                checkThermalPause(layout);
                if (isStopRequested()) {
                    return;
                }
                String mapped = mapProgressStage(stage);
                if (mapped == null) {
                    return;
                }
                if (!mapped.equals(recheckStage[0])) {
                    recheckStage[0] = mapped;
                    rebuiltStage[0] = false;
                }
                long now = System.currentTimeMillis();
                ExtractionProgress current;
                ExtractionProgress next;
                synchronized (progressLock) {
                    long delta = consumeProgressDelta();
                    current = latestProgress;
                    if (current == null) {
                        current = initialProgress(layout, now);
                    }
                    next = current.advanceDelta(mapped, stageCompleted,
                            stageTotal, delta, now, reused);
                    next = next.activityDelta(0L, now, freeBytes(layout),
                            batteryTemperatureDeciC());
                    if (reused && !rebuiltStage[0]) {
                        next = next.withMessage(
                                ExtractionProgress.recheckMessage(mapped,
                                        stageCompleted, stageTotal,
                                        run.priorPercent));
                    } else if (!reused) {
                        rebuiltStage[0] = true;
                    }
                    latestProgress = next;
                }
                boolean stageChanged = !mapped.equals(lastStage[0]);
                boolean stageFinished = stageTotal > 0 &&
                        stageCompleted >= stageTotal;
                boolean messageChanged = current == null ||
                        !next.message.equals(current.message);
                if (stageChanged || stageFinished || messageChanged ||
                        now - lastProgressPersist[0] >=
                                NOTIFICATION_INTERVAL_MS) {
                    lastProgressPersist[0] = now;
                    lastStage[0] = mapped;
                    try {
                        ExtractionProgress.write(
                                layout.extractionProgressFile(), next);
                    } catch (IOException ignored) {
                    }
                }
                ExtractionAvailability currentAvailability = latest;
                ExtractionAvailability nextAvailability = currentAvailability ==
                        null ? ExtractionAvailability.of(
                                ExtractionAvailability.RUNNING, true, "",
                                next.overallPercent) :
                        ExtractionAvailability.progress(currentAvailability,
                                next.overallPercent);
                if (nextAvailability == null) {
                    nextAvailability = ExtractionAvailability.of(
                            ExtractionAvailability.RUNNING, true, "",
                            next.overallPercent);
                }
                if (nextAvailability != currentAvailability) {
                    latest = nextAvailability;
                    notifyUpdate(nextAvailability, "", false);
                }
                notifyProgress(next);
                if (now - lastNotification[0] >= NOTIFICATION_INTERVAL_MS ||
                        stageChanged || stageFinished) {
                    lastNotification[0] = now;
                    updateNotification(next.summaryText());
                }
            }

            @Override
            public void mmapProgress(int mapId, int mapsDone, int mapsTotal,
                                     int mapDone, int mapTotal,
                                     int generated, int skipped, int reused,
                                     int tilesDone, int tilesTotal,
                                     int reusedTiles, boolean reusedMap) {
                checkThermalPause(layout);
                if (isStopRequested()) {
                    return;
                }
                long now = System.currentTimeMillis();
                ExtractionProgress next;
                synchronized (progressLock) {
                    long delta = consumeProgressDelta();
                    ExtractionProgress current = latestProgress;
                    if (current == null) {
                        current = initialProgress(layout, now);
                    }
                    next = current.mmapProgress(mapId, mapDone, mapTotal,
                            generated, skipped, reused, mapsDone, mapsTotal,
                            tilesDone, tilesTotal, reusedTiles, reusedMap,
                            delta, now, freeBytes(layout),
                            batteryTemperatureDeciC());
                    latestProgress = next;
                }
                boolean stageChanged = !ExtractionProgress.STAGE_MMAPS.equals(
                        lastStage[0]);
                boolean mapStarted = mapDone == 0;
                boolean mapFinished = mapTotal > 0 && mapDone >= mapTotal;
                if (stageChanged || mapStarted || mapFinished ||
                        now - lastProgressPersist[0] >=
                                NOTIFICATION_INTERVAL_MS) {
                    lastProgressPersist[0] = now;
                    lastStage[0] = ExtractionProgress.STAGE_MMAPS;
                    try {
                        ExtractionProgress.write(
                                layout.extractionProgressFile(), next);
                    } catch (IOException ignored) {
                    }
                }
                ExtractionAvailability currentAvailability = latest;
                ExtractionAvailability nextAvailability = currentAvailability ==
                        null ? ExtractionAvailability.of(
                                ExtractionAvailability.RUNNING, true, "",
                                next.overallPercent) :
                        ExtractionAvailability.progress(currentAvailability,
                                next.overallPercent);
                if (nextAvailability != null &&
                        nextAvailability != currentAvailability) {
                    latest = nextAvailability;
                    notifyUpdate(nextAvailability, "", false);
                }
                notifyProgress(next);
                if (now - lastNotification[0] >= NOTIFICATION_INTERVAL_MS ||
                        stageChanged || mapStarted || mapFinished) {
                    lastNotification[0] = now;
                    updateNotification(next.summaryText());
                }
            }
        };
        ExtractionEngine.Config config = new ExtractionEngine.Config(
                layout.gameImportDir(), layout.extractionOutputDir(),
                layout.extractionWorkDir(), source.locale,
                ExtractionEngine.TARGET_BUILD, true,
                run.workers(),
                nativeLib("libmapextractor.so"),
                nativeLib("libvmap4extractor.so"),
                nativeLib("libvmap4assembler.so"),
                nativeLib("libmmaps_generator.so"));
        ExtractionEngine engine = new ExtractionEngine(config,
                new ExtractionProcessExecutor(
                        nativeLib("libcompanion_runtime.so"),
                        run.childLock), engineListener);
        final long[] lastFinalizationBeat = new long[]{0L};
        CompanionOperations.CancellationCheck finalizing = () -> {
            checkThermalPause(layout);
            if (isStopRequested()) {
                throw new IOException("EXTRACTION_CANCELLED");
            }
            long now = SystemClock.elapsedRealtime();
            if (now - lastFinalizationBeat[0] >= FINALIZATION_BEAT_MS) {
                lastFinalizationBeat[0] = now;
                // Hashing and copying a full set can outlast one wake lease.
                engineListener.heartbeat();
            }
        };
        ExtractionFinalization.Stored finalization = null;
        ExtractionEngine.Result result = null;
        GameDataManifest.Result manifest = null;
        if (resume) {
            updateNotification("Checking saved extraction");
            ExtractionFinalization.Retained retained;
            try {
                retained = ExtractionFinalization.openRetained(
                        nativeLib("libcompanion_data.so"), layout, config,
                        finalizing);
            } catch (IOException exc) {
                throw finalizationFailure(exc);
            }
            if (retained != null) {
                finalization = retained.stored;
                manifest = retained.manifest;
                if (latestProgress != null) {
                    latestProgress = latestProgress.activityDelta(0L,
                            System.currentTimeMillis(), freeBytes(layout),
                            batteryTemperatureDeciC()).withMessage(
                            "Resuming final staging: retained verified " +
                                    "extraction is saved; retrying staging " +
                                    "and verification");
                    try {
                        ExtractionProgress.write(
                                layout.extractionProgressFile(),
                                latestProgress);
                    } catch (IOException ignored) {
                    }
                    notifyProgress(latestProgress);
                }
            }
        } else {
            ExtractionFinalization.clear(layout.extractionWorkDir());
        }
        final boolean finalizationOnly = finalization != null;
        if (!finalizationOnly) {
            result = engine.runLeased(resume, lease);
            if (isStopRequested()) {
                throw new IOException("EXTRACTION_CANCELLED");
            }
        }
        final String expectedSourceFingerprint = finalizationOnly ?
                finalization.sourceFingerprint : result.sourceFingerprint;
        if (!finalizationOnly) {
            engineListener.stageProgress("database", 0, -1, -1, -1);
        }
        updateNotification("Preparing private database");
        OfflineSetup.Result offline = preparePrivateDatabase(layout, lease);
        if (isStopRequested()) {
            throw new IOException("EXTRACTION_CANCELLED");
        }
        if (!finalizationOnly) {
            engineListener.stageProgress("database", 1, 1, -1, -1);
            engineListener.stageProgress("verify", 0, -1, -1, -1);
            updateNotification("Generating verified game-data manifest");
            manifest = GameDataManifest.generate(
                    layout.extractionOutputDir(), source.locale,
                    "android-companion-extraction");
            checkThermalPause(layout);
            if (isStopRequested()) {
                throw new IOException("EXTRACTION_CANCELLED");
            }
            try {
                ExtractionFinalization.write(layout.extractionWorkDir(),
                        manifest, result,
                        ExtractionEngine.producerIdentity(config));
            } catch (IOException exc) {
                clearFinalizationQuietly(layout);
                throw exc;
            }
        }
        updateNotification("Staging verified extracted game data");
        if (isStopRequested()) {
            throw new IOException("EXTRACTION_CANCELLED");
        }
        // Files already staged by an interrupted attempt need no new space; the
        // helper enforces the exact remainder after dropping stale ones.
        long stagingBytes = Math.max(0L, ExtractionStorage.treeBytes(
                layout.extractionOutputDir()) - ExtractionStorage.treeBytes(
                layout.gameDataStagingDir()));
        if (isStopRequested()) {
            throw new IOException("EXTRACTION_CANCELLED");
        }
        ExtractionStorage.requireSpace(
                ExtractionStorage.usableSpace(layout.gameDataDir()),
                stagingBytes, "stage");
        if (isStopRequested()) {
            throw new IOException("EXTRACTION_CANCELLED");
        }
        try {
            CompanionOperations.stageVerifiedGameData(
                    nativeLib("libcompanion_data.so"), layout,
                    layout.extractionOutputDir(), manifest, finalizing,
                    () -> {
                        checkThermalPause(layout);
                        if (isStopRequested()) {
                            throw new IOException("EXTRACTION_CANCELLED");
                        }
                        ExtractionEngine.requireUnchangedSource(
                                layout.gameImportDir(),
                                expectedSourceFingerprint);
                        checkThermalPause(layout);
                        if (isStopRequested()) {
                            throw new IOException("EXTRACTION_CANCELLED");
                        }
                    });
        } catch (IOException exc) {
            throw finalizationFailure(exc);
        }
        clearFinalizationQuietly(layout);
        engineListener.stageProgress("verify", 1, 1, -1, -1);
        int mapsOut = finalizationOnly ? finalization.maps : result.maps;
        int tilesOut = finalizationOnly ? finalization.tiles : result.tiles;
        int mmapTilesOut = finalizationOnly ? finalization.mmapTiles :
                result.mmapTiles;
        int targetBuildOut = finalizationOnly ? finalization.targetBuild :
                result.sidecar.targetBuild;
        Integer headerBuildOut = finalizationOnly ?
                finalization.headerBuild : result.sidecar.headerBuild;
        boolean buildOverrideOut = finalizationOnly ?
                finalization.buildOverride : result.sidecar.buildOverride;
        return "On-phone extraction complete\n" +
                "Maps: " + mapsOut +
                " Tiles: " + tilesOut +
                " MMap tiles: " + mmapTilesOut +
                "\nDBC: " + manifest.coverage("dbc") +
                " Maps: " + manifest.coverage("maps") +
                " Vmaps: " + manifest.coverage("vmaps") +
                " Mmaps: " + manifest.coverage("mmaps") +
                " Cameras: " + manifest.coverage("cameras") +
                "\nDatabase: " + offline.summary +
                "\nBuild: " + targetBuildOut +
                " Terrain header build: " +
                (headerBuildOut == null ? "unknown" :
                        headerBuildOut) +
                " Override: " + buildOverrideOut;
    }

    private static void clearFinalizationQuietly(CompanionLayout layout) {
        if (layout == null) {
            return;
        }
        try {
            ExtractionFinalization.clear(layout.extractionWorkDir());
        } catch (IOException ignored) {
        }
    }

    private static IOException finalizationFailure(IOException exc) {
        String message = exc.getMessage() == null ? "" :
                exc.getMessage().trim();
        if (ExtractionFinalization.isRetainedFailure(message)) {
            return exc;
        }
        String code;
        if (message.startsWith("DATA_VERIFY_FAILED")) {
            code = "DATA_VERIFY_FAILED";
        } else if (message.startsWith("DATA_STAGE_FAILED")) {
            code = "DATA_STAGE_FAILED";
        } else if (message.startsWith("DATA_PUBLISH_FAILED")) {
            code = "DATA_PUBLISH_FAILED";
        } else {
            return exc;
        }
        String detail = message.substring(code.length()).trim();
        String reason = code + " FINALIZATION_RETAINED: verified " +
                "extracted files are still saved on this device; Resume " +
                "only retries final staging and verification." +
                (detail.isEmpty() ? "" : " " + detail);
        return new IOException(reason, exc);
    }

    private OfflineSetup.Result preparePrivateDatabase(CompanionLayout layout,
                                                       ExtractionLock lease)
            throws Exception {
        RuntimeAssets.Listener assetListener = new RuntimeAssets.Listener() {
            @Override
            public boolean isCancelled() {
                return isStopRequested();
            }

            @Override
            public void heartbeat() throws IOException {
                if (wakeLease != null) {
                    wakeLease.renew();
                }
                markActivity();
                checkThermalPause(layout);
                refreshProgressActivity(layout);
            }

            @Override
            public void progress(RuntimeAssets.Progress progress) {
            }
        };
        CompanionOperations.CancellationCheck cancellation = () -> {
            checkThermalPause(layout);
            if (isStopRequested()) {
                throw new IOException("EXTRACTION_CANCELLED");
            }
        };
        return OfflineSetup.ensureDatabase(layout,
                new File(getApplicationInfo().nativeLibraryDir).toPath(),
                new AndroidAssetSource(getAssets()), assetListener,
                cancellation);
    }

    private long consumeProgressDelta() {
        long nowMono = SystemClock.elapsedRealtime();
        long delta = lastProgressElapsedRealtime <= 0L ? 0L :
                Math.max(0L, nowMono - lastProgressElapsedRealtime);
        lastProgressElapsedRealtime = nowMono;
        return delta;
    }

    private void refreshProgressActivity(CompanionLayout layout) {
        long now = System.currentTimeMillis();
        ExtractionProgress next;
        synchronized (progressLock) {
            long delta = consumeProgressDelta();
            ExtractionProgress current = latestProgress;
            if (current == null) {
                return;
            }
            next = current.activityDelta(delta, now, freeBytes(layout),
                    batteryTemperatureDeciC());
            latestProgress = next;
        }
        try {
            ExtractionProgress.write(layout.extractionProgressFile(), next);
        } catch (IOException ignored) {
        }
        notifyProgress(next);
    }

    private static String mapProgressStage(String stage) {
        if ("database".equals(stage)) {
            return ExtractionProgress.STAGE_DATABASE;
        }
        return ExtractionProgress.engineEventStage(stage);
    }


    private long freeBytes(CompanionLayout layout) {
        try {
            return ExtractionStorage.measuredSpace(
                    layout.stateDir().toFile());
        } catch (Exception ignored) {
            return ExtractionProgress.UNKNOWN_FREE_BYTES;
        }
    }

    private void checkThermalPause(CompanionLayout layout) {
        if (!running || terminalPublished || stop.stopRequested() ||
                thermal.latched()) {
            return;
        }
        int temperature = batteryTemperatureDeciC();
        if (!thermal.observe(temperature,
                SystemClock.elapsedRealtime())) {
            return;
        }
        synchronized (publishLock) {
            if (!running || terminalPublished || stop.stopRequested()) {
                return;
            }
            boolean persistFailed = false;
            boolean valid = layout != null &&
                    ExtractionStatusStore.validRunId(latestRunId);
            if (valid) {
                try {
                    ExtractionRunStore.Transition transition =
                            ExtractionRunStore.pauseThermal(layout,
                                    latestRunId,
                                    System.currentTimeMillis(),
                                    temperature);
                    if (!transition.accepted) {
                        return;
                    }
                } catch (Exception exc) {
                    persistFailed = true;
                }
            } else {
                persistFailed = true;
            }
            String message = persistFailed ?
                    ExtractionThermal.pauseFailureMessage(temperature) :
                    ExtractionThermal.pauseMessage(temperature);
            pauseDetail = message;
            ExtractionProgress updated = null;
            synchronized (progressLock) {
                if (valid && latestProgress != null) {
                    updated = latestProgress.withMessage(message);
                    latestProgress = updated;
                }
            }
            if (updated != null) {
                try {
                    ExtractionProgress.write(
                            layout.extractionProgressFile(), updated);
                } catch (IOException ignored) {
                }
                notifyProgress(updated);
            }
            if (!stop.pause()) {
                return;
            }
            updateNotification(message);
            if (latest != null) {
                notifyUpdate(latest, message, false);
            }
        }
    }

    private int batteryTemperatureDeciC() {
        try {
            Intent battery = registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery == null) {
                return ExtractionProgress.UNKNOWN_TEMPERATURE;
            }
            int tenths = battery.getIntExtra(
                    BatteryManager.EXTRA_TEMPERATURE,
                    Integer.MIN_VALUE);
            if (tenths > -800 && tenths < 1500) {
                return tenths;
            }
        } catch (RuntimeException ignored) {
        }
        return ExtractionProgress.UNKNOWN_TEMPERATURE;
    }

    private boolean sourceReady(CompanionLayout layout) {
        Path data = layout.gameImportDir().resolve("Data");
        return !Files.isSymbolicLink(data) &&
                Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS) &&
                SourceValidation.hasPersisted(
                        layout.extractionSourceFile());
    }

    private void requireStoppedRuntime(CompanionLayout layout)
            throws Exception {
        ensureBackendConfig(layout);
        HelperRunner.Result status = HelperRunner.status(
                nativeLib("libcompanion_backend.so"),
                layout.backendConfig());
        String state = "";
        if (status.ok()) {
            try {
                state = new JSONObject(status.stdout)
                        .optString("state", "");
            } catch (Exception ignored) {
                state = "";
            }
        }
        BackupGuard.requireStopped(status, state);
    }

    private BackendConfig ensureBackendConfig(CompanionLayout layout)
            throws IOException {
        layout.ensureLayout();
        CompanionSettings settings = CompanionSettings.load(layout);
        BackendConfig config = BackendConfig.create(layout,
                new File(getApplicationInfo().nativeLibraryDir).toPath(),
                settings);
        config.write(layout.backendConfig());
        return config;
    }

    private void cleanupExtraction(CompanionLayout layout) {
        try {
            CompanionOperations.discardStaging(
                    nativeLib("libcompanion_data.so"), layout);
        } catch (Exception ignored) {
            // Reused or replaced by the next staging attempt.
        }
        try {
            SafImport.cleanup(layout.gameImportDir(), layout.stateDir());
            SourceValidation.clearPersisted(
                    layout.extractionSourceFile());
            ExtractionEngine.cleanup(layout.extractionOutputDir(),
                    layout.extractionWorkDir());
            layout.ensureLayout();
        } catch (Exception ignored) {
        }
    }

    private CompanionLayout layout() throws IOException {
        return new CompanionLayout(getFilesDir().toPath());
    }

    private Path nativeLib(String name) {
        return new File(getApplicationInfo().nativeLibraryDir, name).toPath();
    }

    private void markActivity() throws IOException {
        synchronized (MainActivity.activityLock) {
            CompanionLayout layout = layout();
            layout.ensureLayout();
            Path activityFile = layout.runDir().resolve("activity");
            long seq = PowerState.readSeq(activityFile) + 1;
            PowerState.writeActivity(activityFile, seq);
        }
    }

    private String safeMessage(Exception exc) {
        String message = exc.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return exc.getClass().getSimpleName();
        }
        String trimmed = message.trim();
        if (trimmed.length() > 400) {
            trimmed = trimmed.substring(0, 400);
        }
        return trimmed.replaceAll("[\\x00-\\x1f\\x7f]", " ");
    }

    private Notification buildNotification(String text) {
        int flags = PendingIntent.FLAG_IMMUTABLE |
                PendingIntent.FLAG_UPDATE_CURRENT;
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP |
                Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPending = PendingIntent.getActivity(this, 3,
                openIntent, flags);
        Notification.Builder builder =
                new Notification.Builder(this, CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.stat_notify_sync)
                        .setContentTitle(AppIdentity.title() +
                                " - on-phone extraction")
                        .setContentText(text)
                        .setContentIntent(openPending)
                        .setOngoing(true)
                        .setOnlyAlertOnce(true);
        if (!terminalPublished &&
                ExtractionStatusStore.validRunId(latestRunId)) {
            Intent cancelIntent = new Intent(this, ExtractionService.class);
            cancelIntent.setAction(CANCEL);
            cancelIntent.setData(Uri.parse(
                    "wowee://extraction/cancel/" + latestRunId));
            cancelIntent.putExtra(EXTRA_RUN_ID, latestRunId);
            PendingIntent cancelPending = PendingIntent.getService(this, 4,
                    cancelIntent, flags);
            builder.addAction(new Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Cancel extraction", cancelPending).build());
        }
        return builder.build();
    }

    private void updateNotification(String text) {
        if (text == null || text.equals(lastNotificationText) || destroyed) {
            return;
        }
        lastNotificationText = text;
        NotificationManager manager = getSystemService(
                NotificationManager.class);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification(text));
        }
    }
}
