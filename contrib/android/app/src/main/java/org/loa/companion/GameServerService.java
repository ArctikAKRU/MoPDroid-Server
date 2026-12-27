package org.loa.companion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import org.json.JSONObject;
import org.loa.companion.core.AppEnd;
import org.loa.companion.core.AppFlavor;
import org.loa.companion.core.AppIdentity;
import org.loa.companion.core.BackendActionGate;
import org.loa.companion.core.BackendConfig;
import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.CompanionOperations;
import org.loa.companion.core.CompanionSettings;
import org.loa.companion.core.DesiredRun;
import org.loa.companion.core.FailureHints;
import org.loa.companion.core.FailureRecord;
import org.loa.companion.core.HelperRunner;
import org.loa.companion.core.ImportSession;
import org.loa.companion.core.PlayerbotConfig;
import org.loa.companion.core.PortSync;
import org.loa.companion.core.PowerState;
import org.loa.companion.core.RuntimeAssets;
import org.loa.companion.core.ServerLifecycle;
import org.loa.companion.core.WorldContent;
import org.loa.companion.core.TimedWakeLease;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class GameServerService extends Service {
    static final String START = AppFlavor.ACTION_PREFIX + ".START_RUNTIME";
    static final String STOP = AppFlavor.ACTION_PREFIX + ".STOP_RUNTIME";
    static final String ATTACH = AppFlavor.ACTION_PREFIX + ".ATTACH_RUNTIME";
    static final String EXTRA_AUTO_RECOVERY =
            AppFlavor.EXTRA_PREFIX + ".AUTO_RECOVERY";
    static final String EXTRA_RECOVERY =
            AppFlavor.EXTRA_PREFIX + ".RECOVERY";
    static final ExecutorService queue = Executors.newSingleThreadExecutor();
    /**
     * Writes the owner's wish, in the order of the taps. Storage can be slow
     * and must hold up neither the main thread nor, for a Stop, the queue.
     */
    static final ExecutorService wishes = Executors.newSingleThreadExecutor();

    public interface Listener {
        void onServerServiceResult(String message);
    }

    private static volatile WeakReference<Listener> listener =
            new WeakReference<Listener>(null);
    private static final int NOTIFICATION_ID =
            AppFlavor.NOTIFICATION_ID_GAME_SERVER;
    private static final String CHANNEL_ID =
            AppFlavor.CHANNEL_ID_GAME_SERVER;
    private static final long MONITOR_MS = 30000L;
    private static final long MONITOR_FAILURE_MS = 60000L;
    private static final long WAKE_TIMEOUT_MS = 15L * 60L * 1000L;
    private static final String RUNNING_TEXT =
            "Running on this phone - open for readiness";
    /** What is left of a server that ended with the app settles in this. */
    private static final int RESUME_CHECKS = 10;
    static long resumeCheckMs = 2000L;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private TimedWakeLease wakeLease;
    private final Object stateLock = new Object();
    private final BackendActionGate actionGate = new BackendActionGate();
    private volatile int activeStartId = 0;
    private volatile int latestStartId = 0;
    private volatile long activeActionToken = 0L;
    private volatile boolean destroyed = false;
    private int recoveryAttempts = 0;
    private long runningSinceMs = 0L;
    private String lastNotificationText = "";
    private String lastUnverifiedNotice = "";
    private static volatile String pendingAction = "";
    private static volatile boolean pendingRecovery = false;
    private static volatile boolean pendingRecoveryDataCheck = false;
    private static volatile FailureRecord lastServiceFailure =
            FailureRecord.empty();
    private static volatile Path lastFailureStore = null;
    private static volatile boolean serviceActive = false;
    private static volatile int activeServiceInstance = 0;
    private static int nextServiceInstance = 0;
    private int serviceInstance = 0;
    /** Android is to bring the service back if it ends the app. */
    private volatile boolean wanted = false;
    /** What the notification says while the server runs. */
    private volatile String runningText = RUNNING_TEXT;
    /** Stays as a notification when the service has given up. */
    private volatile String outcome = "";
    private PressureWatch pressure;
    /** The failure that began the current start or recovery attempts. */
    private volatile FailureRecord firstFailure = FailureRecord.empty();

    static boolean isActive() {
        return serviceActive;
    }

    static boolean isActionPending() {
        return !pendingAction.isEmpty();
    }

    static boolean isStopPending() {
        return "stopping".equals(pendingAction);
    }

    static boolean isRecoveryPending() {
        return pendingRecovery;
    }

    static boolean recoveryDataCheckRunning() {
        return pendingRecovery && pendingRecoveryDataCheck;
    }

    static String recoveryMessage() {
        if (!pendingRecovery) {
            return "";
        }
        return FailureHints.recoveryMessage(true, pendingRecoveryDataCheck);
    }

    static String lastFailureDetail() {
        FailureRecord current = lastServiceFailure;
        return current == null ? "" : current.diagnosticValue();
    }

    static FailureRecord lastFailure() {
        FailureRecord current = lastServiceFailure;
        return current == null ? FailureRecord.empty() : current;
    }

    /** A server the app could not see ending, found when it opens again. */
    static void rememberLoss(Path stateDir, FailureRecord record) {
        lastFailureStore = FailureRecord.defaultPath(stateDir);
        rememberFailure(record);
    }

    /** For changes that make the last failed start out of date. */
    static void closeStartFailure(Path stateDir) {
        Path store = FailureRecord.defaultPath(stateDir);
        FailureRecord live = lastServiceFailure;
        FailureRecord record = live != null && live.isOpen() ? live :
                FailureRecord.load(store);
        if (!record.isOpen()) {
            return;
        }
        FailureRecord closed = record.withOpen(false);
        lastServiceFailure = closed;
        try {
            closed.store(store);
        } catch (IOException ignored) {
            // The next successful start closes it as well.
        }
    }

    static String pendingActionLabel() {
        if (pendingRecovery) {
            return pendingRecoveryDataCheck ? "Recovering\u2026" :
                    "Restarting\u2026";
        }
        if ("stopping".equals(pendingAction)) {
            return "Stopping\u2026";
        }
        if ("starting".equals(pendingAction)) {
            return "Starting\u2026";
        }
        if ("attaching".equals(pendingAction)) {
            return "Attaching\u2026";
        }
        return "";
    }

    private void startSucceeded() {
        firstFailure = FailureRecord.empty();
        FailureRecord last = lastServiceFailure;
        if (last != null && last.isOpen()) {
            rememberFailure(last.withOpen(false));
        }
    }

    private static void setPendingAction(String value) {
        pendingAction = value == null ? "" : value;
    }

    private static void clearPendingAction() {
        pendingAction = "";
        pendingRecovery = false;
        pendingRecoveryDataCheck = false;
    }

    private static void setRecoveryPhase(boolean dataCheck) {
        pendingRecovery = true;
        pendingRecoveryDataCheck = dataCheck;
    }

    static void setListener(Listener value) {
        listener = new WeakReference<Listener>(value);
    }

    /** A screen that closes late must not silence the one after it. */
    static void removeListener(Listener value) {
        if (listener.get() == value) {
            setListener(null);
        }
    }

    /** The app shows it now, so a notification left behind can go. */
    static void clearOutcome(Context context) {
        NotificationManager manager = context.getSystemService(
                NotificationManager.class);
        if (manager != null && !serviceActive) {
            manager.cancel(NOTIFICATION_ID);
        }
    }

    private static void notifyUi(String message) {
        Listener current = listener.get();
        if (current != null) {
            current.onServerServiceResult(message);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        serviceInstance = ++nextServiceInstance;
        activeServiceInstance = serviceInstance;
        serviceActive = true;
        try {
            Path store = FailureRecord.defaultPath(layout().stateDir());
            lastFailureStore = store;
            FailureRecord loaded = FailureRecord.load(store);
            if (loaded.hasFailure()) {
                lastServiceFailure = loaded;
            }
        } catch (IOException ignored) {
            lastFailureStore = null;
        }
        wakeLease = AndroidWakeLock.create(this, "wowee:server",
                WAKE_TIMEOUT_MS);
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    "Local game server", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(
                    "User-started offline game server");
            manager.createNotificationChannel(channel);
        }
    }

    /**
     * Android keeps the answer to the last command only, so each one has to
     * tell whether the server is wanted, also one that changes nothing.
     */
    private int answer() {
        return wanted ? START_STICKY : START_NOT_STICKY;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        // Android ended the app and has now brought the service back.
        boolean resume = intent == null;
        if (!resume && !START.equals(action) && !STOP.equals(action) &&
                !ATTACH.equals(action) || resume && !resumeWanted()) {
            synchronized (stateLock) {
                if (actionGate.isActive()) {
                    latestStartId = startId;
                    return answer();
                }
            }
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        boolean stop = STOP.equals(action);
        boolean attach = ATTACH.equals(action);
        boolean autoRecovery = START.equals(action) && intent.getBooleanExtra(
                EXTRA_AUTO_RECOVERY, false);
        boolean recovery = START.equals(action) && (autoRecovery ||
                intent.getBooleanExtra(EXTRA_RECOVERY, false));
        if (stop) {
            // Before anything else: the app may be ended while it stops. The
            // answer below already tells Android not to bring it back.
            forgetWish();
        }
        long actionToken;
        String rejected = "";
        synchronized (stateLock) {
            actionToken = stop ? actionGate.requestStop() :
                    actionGate.requestStart();
            latestStartId = startId;
            if (actionToken == 0L) {
                if (actionGate.isStopUnconfirmed()) {
                    rejected = "Stop is unconfirmed; retry stop safely before " +
                            "starting.";
                } else {
                    rejected = stop ? "Server is already stopping." :
                            "Server is already running or starting.";
                }
            }
        }
        if (actionToken == 0L) {
            if (!actionGate.isActive()) {
                clearPendingAction();
            }
            notifyUi(rejected);
            return answer();
        }
        clearPendingAction();
        setPendingAction(stop ? "stopping" :
                (attach ? "attaching" : "starting"));
        if (recovery || resume) {
            setRecoveryPhase(true);
        }
        outcome = "";
        runningText = RUNNING_TEXT;
        try {
            Notification notification = buildNotification(stop ?
                    "Stopping safely" : (attach ?
                    "Attaching to running server" :
                    (recovery || resume ?
                            FailureHints.RECOVERY_CHECKING_MESSAGE :
                            "Starting local server")));
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (RuntimeException exc) {
            synchronized (stateLock) {
                if (stop) {
                    actionGate.stopFailed(actionToken);
                } else {
                    actionGate.startFailed(actionToken);
                }
            }
            clearPendingAction();
            notifyUi("Cannot start foreground service. Keep app visible and retry.");
            if (resume) {
                // The mark of the lost server stays: the app reports it when
                // it opens. Without foreground no server can last.
                forgetWish();
                outcome = FailureHints.userMessage("RESTART_REFUSED");
                leaveNotification(outcome);
            }
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        synchronized (stateLock) {
            activeStartId = startId;
            activeActionToken = actionToken;
            recoveryAttempts = 0;
            runningSinceMs = 0L;
            firstFailure = FailureRecord.empty();
        }
        if (stop) {
            mainHandler.removeCallbacksAndMessages(null);
        } else {
            wanted = true;
            if (START.equals(action)) {
                rememberWish(autoRecovery);
            }
            if (pressure == null) {
                pressure = new PressureWatch(this);
            }
        }
        final long operation = actionToken;
        queue.execute(() -> {
            if (stop) {
                executeStop(startId, operation);
            } else if (resume) {
                executeResume(startId, operation);
            } else if (attach) {
                executeAttach(startId, operation);
            } else {
                executeStart(startId, operation, recovery, autoRecovery,
                        recovery);
            }
        });
        return answer();
    }

    private boolean resumeWanted() {
        try {
            return DesiredRun.read(layout()) != null;
        } catch (IOException exc) {
            return false;
        }
    }

    /** The owner's tap is a new wish; anything else keeps the one there is. */
    private void rememberWish(boolean automatic) {
        long now = System.currentTimeMillis();
        wishes.execute(() -> {
            try {
                if (automatic) {
                    DesiredRun.keep(layout(), now);
                } else {
                    DesiredRun.begin(layout(), now);
                }
            } catch (IOException exc) {
                // The server runs without it, but is not started by itself.
            }
        });
    }

    private void forgetWish() {
        wanted = false;
        wishes.execute(() -> {
            try {
                DesiredRun.clear(layout());
            } catch (IOException exc) {
                // The mark of a manual stop overrides it.
            }
        });
    }

    @Override
    public void onDestroy() {
        if (activeServiceInstance == serviceInstance) {
            serviceActive = false;
            clearPendingAction();
        }
        destroyed = true;
        if (wakeLease != null) {
            wakeLease.release();
        }
        mainHandler.removeCallbacksAndMessages(null);
        if (pressure != null) {
            pressure.end();
        }
        if (outcome.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void publishRecoveryPhase(boolean dataCheck) {
        setRecoveryPhase(dataCheck);
        String message = FailureHints.recoveryMessage(true, dataCheck);
        notifyUi(message);
        updateNotification(message);
    }

    private void executeStart(int startId, long actionToken, boolean recovery,
                              boolean autoRecovery, boolean unexpectedStop) {
        if (destroyed || startId != activeStartId ||
                !actionGate.isCurrent(actionToken) || actionGate.isStopping()) {
            return;
        }
        try {
            if (wakeLease != null) {
                wakeLease.renew();
            }
            // On disk before the first program starts; the app may end soon.
            wishes.submit(() -> { }).get();
            if (unexpectedStop) {
                publishRecoveryPhase(true);
            }
            AppEnd.serverStarts(layout(), System.currentTimeMillis());
            String message = startServer(startId, actionToken, recovery,
                    autoRecovery);
            mainHandler.post(() -> nowRunning(startId, actionToken, message));
        } catch (ActionAborted exc) {
            if ("RECOVERY_BLOCKED_MANUAL_STOP".equals(exc.getMessage())) {
                synchronized (stateLock) {
                    if (actionGate.isCurrent(actionToken)) {
                        actionGate.startFailed(actionToken);
                        actionGate.stopped(actionToken);
                    }
                }
                clearPendingAction();
                notifyUi("Automatic recovery skipped: manual stop is active.");
                mainHandler.post(() -> finishService(startId));
            }
        } catch (Exception exc) {
            String message = describeFailure(
                    (recovery || autoRecovery) ? "Recovery failed" :
                            "Start failed", exc, firstFailure);
            if (autoRecovery) {
                failStart(startId, actionToken, message);
            } else {
                handleRecoveryFailure(startId, actionToken, message,
                        unexpectedStop, retryPossible());
            }
        }
    }

    private void nowRunning(int startId, long actionToken, String message) {
        if (destroyed || startId != activeStartId ||
                !actionGate.isCurrent(actionToken)) {
            return;
        }
        synchronized (stateLock) {
            if (!actionGate.markRunning(actionToken)) {
                return;
            }
        }
        // Also after an attach; here no Stop can come in between.
        rememberWish(true);
        startSucceeded();
        clearPendingAction();
        notifyUi(message);
        updateNotification(runningText);
        scheduleMonitor(startId, actionToken, MONITOR_MS);
    }

    /**
     * The app was ended while the server was wanted. What is left of it is
     * looked at first: one that still runs is only watched again, one that
     * was certainly lost is started again a few times at most, and for
     * everything else the owner is needed.
     */
    private void executeResume(int startId, long actionToken) {
        if (!actionStillValid(startId, actionToken)) {
            return;
        }
        FailureRecord loss = FailureRecord.empty();
        String code = "RESTART_UNCLEAR";
        try {
            if (wakeLease != null) {
                wakeLease.renew();
            }
            CompanionLayout layout = layout();
            DesiredRun wish = DesiredRun.read(layout);
            if (wish == null) {
                giveUp(startId, actionToken, "RESTART_UNCLEAR", loss);
                return;
            }
            long started = Math.max(AppEnd.unfinished(layout),
                    wish.lastStartMillis());
            List<AppEnd> ends = AndroidAppEnds.read(this);
            AppEnd end = AppEnd.after(ends, started);
            JSONObject root = null;
            ServerLifecycle.AfterEnd next = ServerLifecycle.AfterEnd.UNCLEAR;
            for (int check = 0; check < RESUME_CHECKS && next ==
                    ServerLifecycle.AfterEnd.UNCLEAR; ++check) {
                if (check > 0) {
                    Thread.sleep(resumeCheckMs);
                }
                if (!actionStillValid(startId, actionToken)) {
                    return;
                }
                try {
                    root = statusJson();
                } catch (Exception exc) {
                    continue;
                }
                next = ServerLifecycle.afterAppEnd(
                        root.optString("state", ""),
                        root.optString("failure_class", ""),
                        root.optString("identity", ""),
                        root.optBoolean("identity_verified", false),
                        root.optBoolean("recovery_safe", false),
                        root.optString("persisted_state", ""));
            }
            if (!actionStillValid(startId, actionToken)) {
                return;
            }
            if (next == ServerLifecycle.AfterEnd.ATTACH) {
                clearPendingAction();
                setPendingAction("attaching");
                executeAttach(startId, actionToken);
                return;
            }
            if (next == ServerLifecycle.AfterEnd.ENDED) {
                loss = recordedFailure(root);
            } else if (root != null) {
                loss = AppEnd.loss(started, ends,
                        root.optString("loading_steps", ""), lastFailure(),
                        recordedFailure(root), System.currentTimeMillis());
            }
            if (end != null && end.byOwner()) {
                code = "RESTART_BY_OWNER";
            } else if (next == ServerLifecycle.AfterEnd.ENDED) {
                code = "RESTART_STOPPED";
            } else if (next == ServerLifecycle.AfterEnd.OWNER) {
                code = "RESTART_CUT_OFF";
            } else if (next == ServerLifecycle.AfterEnd.RESTART) {
                long now = System.currentTimeMillis();
                if (DesiredRun.allowRestart(layout, now)) {
                    rememberFailure(loss);
                    firstFailure = loss;
                    runningText = "Started again at " +
                            new SimpleDateFormat("HH:mm", Locale.US)
                                    .format(new Date(now)) + " after the " +
                            "phone ended it - log in again";
                    executeStart(startId, actionToken, true, false, true);
                    return;
                }
                code = "RESTART_LIMIT";
            }
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
        } catch (Exception exc) {
            // Not certain enough to start or stop anything.
        }
        giveUp(startId, actionToken, code, loss);
    }

    /** Nothing more happens by itself; a notification tells the owner. */
    private void giveUp(int startId, long actionToken, String code,
                        FailureRecord loss) {
        synchronized (stateLock) {
            if (!actionGate.startFailed(actionToken)) {
                return;
            }
        }
        FailureRecord last = FailureRecord.create(code, "",
                System.currentTimeMillis());
        rememberFailure((loss.hasFailure() ? loss.followedBy(last) : last)
                .withOpen(true));
        clearPendingAction();
        String text = FailureHints.userMessage(code);
        outcome = text;
        notifyUi(text);
        mainHandler.post(() -> finishService(startId));
    }

    private void executeAttach(int startId, long actionToken) {
        if (destroyed || startId != activeStartId ||
                !actionGate.isCurrent(actionToken) || actionGate.isStopping()) {
            return;
        }
        try {
            if (wakeLease != null) {
                wakeLease.renew();
            }
            CompanionLayout layout = layout();
            layout.ensureLayout();
            if (ServerLifecycle.manualStopRequested(layout)) {
                throw new IOException("RECOVERY_MANUAL_STOP");
            }
            JSONObject root = statusJson();
            if (!"running".equals(root.optString("state", "")) ||
                    !root.optBoolean("identity_verified", false) ||
                    !"none".equals(root.optString("failure_class", ""))) {
                throw new IOException("ATTACH_NOT_RUNNING");
            }
            AppEnd.serverStarts(layout, System.currentTimeMillis());
            mainHandler.post(() -> nowRunning(startId, actionToken,
                    "Server running"));
        } catch (Exception exc) {
            failStart(startId, actionToken,
                    describeFailure("Attach failed", exc));
        }
    }

    private void failStart(int startId, long actionToken, String message) {
        synchronized (stateLock) {
            if (!actionGate.isCurrent(actionToken)) {
                return;
            }
            actionGate.startFailed(actionToken);
        }
        clearPendingAction();
        String human = FailureHints.userMessage(message);
        if (human.isEmpty()) {
            human = "The server could not start. Open Diagnostics for details.";
        }
        String report = FailureHints.failureReport(firstFailure.followedBy(
                FailureRecord.fromMessage(message,
                        System.currentTimeMillis())));
        notifyUi(report.isEmpty() ? human : report);
        outcome = human + " - open the app for diagnostics";
        updateNotification(outcome);
        mainHandler.post(() -> finishService(startId));
    }

    private static final class ActionAborted extends Exception {
        ActionAborted(String code) {
            super(code);
        }
    }

    private boolean actionStillValid(int startId, long actionToken) {
        synchronized (stateLock) {
            return !destroyed && startId == activeStartId &&
                    actionGate.isCurrent(actionToken) &&
                    !actionGate.isStopping() && !actionGate.isStopUnconfirmed();
        }
    }

    private void executeStop(int startId, long actionToken) {
        if (destroyed || startId != activeStartId ||
                !actionGate.isCurrent(actionToken)) {
            return;
        }
        try {
            if (wakeLease != null) {
                wakeLease.renew();
            }
            CompanionLayout layout = layout();
            layout.ensureLayout();
            ServerLifecycle.markManualStop(layout);
            updateNotification("Stopping safely");
            String message = stopServer();
            if (!actionGate.isCurrent(actionToken) ||
                    !actionGate.isStopping()) {
                return;
            }
            clearPendingAction();
            notifyUi(message);
            mainHandler.post(() -> finishService(startId));
        } catch (Exception exc) {
            String detail = describeFailure("Stop failed", exc);
            String human = FailureHints.userMessage(detail);
            if (human.isEmpty()) {
                human = "The server stop was not confirmed.";
            }
            synchronized (stateLock) {
                actionGate.stopFailed(actionToken);
            }
            clearPendingAction();
            notifyUi(human + "\nStop not confirmed; retry stop safely " +
                    "before starting. Monitoring for backend exit.");
            updateNotification(human +
                    " - stop not confirmed; retry stop");
            scheduleMonitor(startId, actionToken, 5000L);
        }
    }

    private void scheduleMonitor(int startId, long actionToken, long delayMs) {
        mainHandler.postDelayed(
                () -> queue.execute(() -> monitor(startId, actionToken)),
                delayMs);
    }

    private void monitor(int startId, long actionToken) {
        if (destroyed || startId != activeStartId ||
                !actionGate.isCurrent(actionToken)) {
            return;
        }
        if (wakeLease != null) {
            wakeLease.renew();
        }
        if (actionGate.isStopUnconfirmed()) {
            String current;
            try {
                current = state();
            } catch (Exception exc) {
                scheduleMonitor(startId, actionToken, MONITOR_MS);
                return;
            }
            if ("stopped".equals(current)) {
                boolean stopped;
                synchronized (stateLock) {
                    stopped = actionGate.stopped(actionToken);
                }
                if (stopped) {
                    notifyUi("Server stopped");
                    mainHandler.post(() -> finishService(startId));
                }
                return;
            }
            scheduleMonitor(startId, actionToken, 5000L);
            return;
        }
        if (actionGate.isStopping() || actionGate.isFailed()) {
            return;
        }
        JSONObject root;
        try {
            root = statusJson();
        } catch (Exception exc) {
            String detail = describeFailure("Status failed", exc);
            String human = FailureHints.userMessage(detail);
            if (human.isEmpty()) {
                human = "Server status could not be verified.";
            }
            updateNotification("Status unverified - monitoring only");
            if (!detail.equals(lastUnverifiedNotice)) {
                lastUnverifiedNotice = detail;
                notifyUi(human + "\nMonitoring only; no automatic restart.");
            }
            scheduleMonitor(startId, actionToken, MONITOR_MS);
            return;
        }
        String current = root.optString("state", "unknown");
        if ("running".equals(current)) {
            lastUnverifiedNotice = "";
            synchronized (stateLock) {
                long now = System.currentTimeMillis();
                if (runningSinceMs == 0L) {
                    runningSinceMs = now;
                } else if (now - runningSinceMs >= 300000L) {
                    recoveryAttempts = 0;
                    try {
                        DesiredRun.stable(layout());
                    } catch (IOException ignored) {
                        // Then the failed starts stay counted.
                    }
                }
            }
            updateNotification(runningText);
            scheduleMonitor(startId, actionToken, MONITOR_FAILURE_MS);
            return;
        }
        synchronized (stateLock) {
            runningSinceMs = 0L;
        }
        if ("starting".equals(current) || "stopping".equals(current)) {
            lastUnverifiedNotice = "";
            scheduleMonitor(startId, actionToken, 5000L);
            return;
        }
        if ("degraded".equals(current)) {
            boolean identityVerified = root.optBoolean("identity_verified", false);
            boolean recoverySafe = root.optBoolean("recovery_safe", false);
            String failureClass = root.optString("failure_class", "");
            String identity = root.optString("identity", "unknown");
            boolean serviceFailure = identityVerified && recoverySafe &&
                    "service".equals(failureClass);
            boolean lostIdentity = ServerLifecycle.isConfirmedLost(
                    failureClass, recoverySafe, identity, identityVerified);
            if (serviceFailure || lostIdentity) {
                lastUnverifiedNotice = "";
                String lastError = root.optString("last_error", "");
                if ("null".equals(lastError)) {
                    lastError = "";
                }
                // The status only says that the server is gone. Keep what it
                // recorded itself as the first cause; whether to try again
                // does not change.
                FailureRecord recorded = recordedFailure(root);
                if (recorded.hasFailure() && !firstFailure.hasFailure()) {
                    firstFailure = recorded;
                    rememberFailure(recorded.withOpen(true));
                }
                handleRecoveryFailure(startId, actionToken,
                        lastError.isEmpty() ?
                                "Server degraded (" + failureClass + ")" :
                                lastError, true, true);
                return;
            }
            String notice = "Server state unverified: " +
                    (failureClass.isEmpty() ? "unknown" : failureClass) +
                    " (" + identity + "). Monitoring only; no restart or stop.";
            updateNotification("State unverified - monitoring without restart");
            if (!notice.equals(lastUnverifiedNotice)) {
                lastUnverifiedNotice = notice;
                notifyUi(notice);
            }
            scheduleMonitor(startId, actionToken, MONITOR_MS);
            return;
        }
        handleRecoveryFailure(startId, actionToken,
                "Server " + current, true,
                ServerLifecycle.automaticRetryPossible(current));
    }

    static FailureRecord recordedFailure(JSONObject status) {
        JSONObject last = status.optJSONObject("last_good");
        long when = last == null ? 0L : last.optLong("observed_at_ms", 0L);
        return AppEnd.recorded(status.optString("recorded_error", ""),
                status.optString("recorded_detail", ""),
                when > 0L ? when : System.currentTimeMillis());
    }

    /** Unknown counts as possible: the recovery guard still decides. */
    private boolean retryPossible() {
        try {
            return ServerLifecycle.automaticRetryPossible(state());
        } catch (Exception exc) {
            return true;
        }
    }

    static String failureCode(String message) {
        return FailureRecord.fromMessage(message, 0).code();
    }

    private void handleRecoveryFailure(int startId, long actionToken,
                                       String message, boolean unexpectedStop,
                                       boolean retryPossible) {
        int attempt;
        synchronized (stateLock) {
            if (destroyed || startId != activeStartId ||
                    !actionGate.isCurrent(actionToken) ||
                    actionGate.isStopping() || actionGate.isFailed() ||
                    !actionGate.beginRecovery(actionToken)) {
                return;
            }
            ++recoveryAttempts;
            try {
                // Those before the app was ended count as well.
                recoveryAttempts = Math.max(recoveryAttempts,
                        DesiredRun.countFailure(layout()));
            } catch (IOException ignored) {
                // This service still counts by itself.
            }
            attempt = recoveryAttempts;
        }
        String code = failureCode(message);
        FailureRecord latest = FailureRecord.fromMessage(message,
                System.currentTimeMillis());
        if (!firstFailure.hasFailure()) {
            firstFailure = latest;
        }
        String brief = FailureHints.userMessage(firstFailure.hasFailure() ?
                firstFailure.code() : message);
        if (brief.isEmpty()) {
            brief = "The server reported a failure. Open Diagnostics for details.";
        }
        String report = FailureHints.failureReport(
                firstFailure.followedBy(latest));
        String human = report.isEmpty() ? brief : report;
        boolean deterministic = ServerLifecycle.isDeterministicFailure(code);
        if (deterministic || !retryPossible ||
                attempt > ServerLifecycle.MAX_RECOVERY_ATTEMPTS) {
            synchronized (stateLock) {
                actionGate.runtimeFailed(actionToken);
            }
            clearPendingAction();
            String suffix;
            if (deterministic) {
                suffix = unexpectedStop
                        ? "\nAutomatic recovery stopped: this failure needs attention."
                        : "\nThe server did not start: this failure needs attention.";
            } else if (!retryPossible) {
                suffix = "\nThe server is stopped. Tap Start server to try again.";
            } else {
                suffix = "\nRecovery attempts exhausted.";
            }
            notifyUi(human + suffix);
            outcome = retryPossible ? brief +
                    " - open the app for diagnostics" :
                    "The server has stopped - open the app for details";
            updateNotification(outcome);
            if (wakeLease != null) {
                wakeLease.release();
            }
            mainHandler.post(() -> finishService(startId));
            return;
        }
        long delay = ServerLifecycle.recoveryDelayMillis(attempt);
        long seconds = Math.max(1L, delay / 1000L);
        if (unexpectedStop) {
            setRecoveryPhase(false);
            String phaseMessage = FailureHints.RECOVERY_RESTARTING_MESSAGE;
            notifyUi(phaseMessage + "\n" + human +
                    "\nRetrying automatically (" + attempt + "/" +
                    ServerLifecycle.MAX_RECOVERY_ATTEMPTS + ") in " + seconds +
                    "s.");
            updateNotification(phaseMessage);
        } else {
            String retryNotice = FailureHints.startRetryNotice(attempt,
                    ServerLifecycle.MAX_RECOVERY_ATTEMPTS, seconds);
            notifyUi(human + "\n" + retryNotice);
            updateNotification(retryNotice);
        }
        mainHandler.postDelayed(
                () -> queue.execute(() -> executeStart(startId, actionToken,
                        true, false, unexpectedStop)),
                delay);
    }

    private void finishService(int startId) {
        if (destroyed) {
            return;
        }
        int stopId;
        synchronized (stateLock) {
            if (startId != activeStartId) {
                return;
            }
            long token = activeActionToken;
            if (!actionGate.stopped(token) &&
                    !BackendActionGate.IDLE.equals(actionGate.state())) {
                return;
            }
            activeStartId = 0;
            activeActionToken = 0L;
            recoveryAttempts = 0;
            runningSinceMs = 0L;
            stopId = latestStartId;
        }
        mainHandler.removeCallbacksAndMessages(null);
        wishes.execute(() -> {
            try {
                AppEnd.serverEnded(layout());
            } catch (IOException ignored) {
                // At worst the next opening reports an end that was seen.
            }
        });
        forgetWish();
        if (pressure != null) {
            pressure.end();
            pressure = null;
        }
        if (wakeLease != null) {
            wakeLease.release();
        }
        if (outcome.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(STOP_FOREGROUND_DETACH);
            leaveNotification(outcome);
        }
        stopSelf(startId);
        if (stopId != 0 && stopId != startId) {
            stopSelf(stopId);
        }
    }

    private String state() throws Exception {
        return statusJson().optString("state", "unknown");
    }

    private JSONObject statusJson() throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        ensureBackendConfig(layout);
        HelperRunner.Result result = HelperRunner.status(
                nativeLib("libcompanion_backend.so"),
                layout.backendConfig());
        if (!result.ok()) {
            throw new IOException("STATUS_FAILED " + result.redactedSummary());
        }
        return new JSONObject(result.stdout);
    }

    private String startServer(int startId, long actionToken, boolean recovery,
                               boolean autoRecovery) throws Exception {
        markActivity();
        updateNotification("Preparing runtime assets");
        ensureAssets();
        if (!actionStillValid(startId, actionToken)) {
            throw new ActionAborted("CANCELLED");
        }
        CompanionLayout layout = layout();
        layout.ensureLayout();
        if (ExtractionService.isRunning() ||
                CompanionOperations.hasRunningExtraction(layout)) {
            throw new IOException("EXTRACTION_RUNNING");
        }
        if (ImportSession.shared().running()) {
            throw new IOException("IMPORT_RUNNING");
        }
        CompanionOperations.recoverPublication(
                nativeLib("libcompanion_data.so"), layout);
        if (!CompanionOperations.hasCompletedDbInit(layout) ||
                !CompanionOperations.hasGameDataManifest(layout) ||
                !CompanionOperations.hasStagedGameDataMarker(layout) ||
                !CompanionOperations.hasValidStagedMarker(layout)) {
            throw new IOException("GAME_DATA_NOT_READY");
        }
        String worldBlocker = WorldContent.startBlocker(layout);
        if (!worldBlocker.isEmpty()) {
            throw new IOException(worldBlocker);
        }
        CompanionSettings settings = loadSettings(layout);
        ensureBackendConfig(layout);
        Path nativeLibDir =
                new File(getApplicationInfo().nativeLibraryDir).toPath();
        PortSync.RealmUpdater updater =
                CompanionOperations.realmUpdater(layout, nativeLibDir);
        if (recovery) {
            if (ServerLifecycle.manualStopRequested(layout)) {
                throw new ActionAborted("RECOVERY_BLOCKED_MANUAL_STOP");
            }
            JSONObject before = statusJson();
            String expectedGeneration =
                    before.optString("runtime_generation", "");
            String beforeState = before.optString("state", "");
            boolean identityVerified =
                    before.optBoolean("identity_verified", false);
            boolean recoverySafe = before.optBoolean("recovery_safe", false);
            String failureClass = before.optString("failure_class", "");
            String identity = before.optString("identity", "");
            boolean verifiedServiceFailure = "degraded".equals(beforeState) &&
                    identityVerified && recoverySafe &&
                    "service".equals(failureClass);
            boolean verifiedLostIdentity = "degraded".equals(beforeState) &&
                    ServerLifecycle.isConfirmedLost(failureClass,
                            recoverySafe, identity, identityVerified) &&
                    ServerLifecycle.isRecoverablePersistedState(
                            before.optString("persisted_state", ""));
            if (!verifiedServiceFailure && !verifiedLostIdentity) {
                if ("running".equals(beforeState) &&
                        identityVerified &&
                        "none".equals(failureClass)) {
                    return "Server running";
                }
                throw new IOException("RECOVERY_NOT_SAFE");
            }
            if (verifiedServiceFailure) {
                long stopTimeout = Math.min(3600L,
                        settings.shutdownTimeout + 90L);
                if (!actionStillValid(startId, actionToken)) {
                    throw new ActionAborted("CANCELLED");
                }
                JSONObject recheck = statusJson();
                boolean stillVerified = "degraded".equals(
                        recheck.optString("state", "")) &&
                        recheck.optBoolean("identity_verified", false) &&
                        recheck.optBoolean("recovery_safe", false) &&
                        "service".equals(recheck.optString(
                                "failure_class", "")) &&
                        expectedGeneration.equals(
                                recheck.optString("runtime_generation", ""));
                if (!stillVerified) {
                    if ("running".equals(recheck.optString("state", "")) &&
                            recheck.optBoolean("identity_verified", false) &&
                            "none".equals(recheck.optString(
                                    "failure_class", ""))) {
                        return "Server running";
                    }
                    throw new IOException("RECOVERY_GENERATION_CHANGED");
                }
                HelperRunner.Result stopResult = HelperRunner.stopDefault(
                        nativeLib("libcompanion_backend.so"),
                        layout.backendConfig(),
                        Duration.ofSeconds(stopTimeout));
                if (!actionStillValid(startId, actionToken)) {
                    throw new ActionAborted("CANCELLED");
                }
                if (!stopResult.ok()) {
                    throw new IOException("RECOVERY_STOP_FAILED " +
                            stopResult.redactedSummary());
                }
                if (ServerLifecycle.manualStopRequested(layout)) {
                    throw new ActionAborted("RECOVERY_BLOCKED_MANUAL_STOP");
                }
                JSONObject after = statusJson();
                if (!"stopped".equals(after.optString("state", ""))) {
                    if ("running".equals(after.optString("state", "")) &&
                            after.optBoolean("identity_verified", false) &&
                            "none".equals(after.optString(
                                    "failure_class", ""))) {
                        return "Server running";
                    }
                    throw new IOException("RECOVERY_STOP_UNCONFIRMED");
                }
            }
        }
        if (!actionStillValid(startId, actionToken)) {
            throw new ActionAborted("CANCELLED");
        }
        boolean allowPending = !recovery && !autoRecovery;
        if (!recovery) {
            updateNotification("Checking previous server state");
        }
        long prepareTimeout = Math.min(3600L,
                settings.shutdownTimeout + 120L);
        HelperRunner.Result prepared = HelperRunner.prepare(
                nativeLib("libcompanion_backend.so"), layout.backendConfig(),
                Duration.ofSeconds(prepareTimeout), allowPending);
        if (!actionStillValid(startId, actionToken)) {
            throw new ActionAborted("CANCELLED");
        }
        if (!prepared.ok()) {
            String code = prepared.errorCode();
            if (code.isEmpty()) {
                throw new IOException("PREPARE_FAILED " +
                        prepared.redactedSummary());
            }
            throw new IOException(code + prepared.safeStage());
        }
        if (prepared.stdout.contains("COMPANION_PREPARE_RUNNING")) {
            return "Server running";
        }
        if (recovery && pendingRecoveryDataCheck) {
            publishRecoveryPhase(false);
        }
        PlayerbotConfig.sync(
                layout.runtimeDir().resolve("templates/playerbots.conf.in"),
                layout.configDir().resolve("playerbots.conf"),
                settings.playerbotsBots);
        settings = loadSettings(layout);
        PortSync.recover(layout, settings, nativeLibDir, updater);
        settings = loadSettings(layout);
        PortSync.adoptRestored(layout, settings, nativeLibDir, updater);
        CompanionOperations.rebaseClient(layout,
                nativeLib("libmariadb_cli.so"));
        if (!actionStillValid(startId, actionToken)) {
            throw new ActionAborted("CANCELLED");
        }
        if (!recovery) {
            synchronized (stateLock) {
                if (destroyed || startId != activeStartId ||
                        !actionGate.isCurrent(actionToken) ||
                        actionGate.isStopping() ||
                        actionGate.isStopUnconfirmed()) {
                    throw new ActionAborted("CANCELLED");
                }
                ServerLifecycle.clearManualStop(layout);
            }
            if (!actionStillValid(startId, actionToken)) {
                throw new ActionAborted("CANCELLED");
            }
        }
        if (!recovery) {
            updateNotification("Starting local server");
        }
        long timeout = Math.min(7200L,
                settings.startBudgetSeconds() + settings.shutdownTimeout +
                        120L);
        HelperRunner.Result result = HelperRunner.start(
                nativeLib("libcompanion_backend.so"), layout.backendConfig(),
                Duration.ofSeconds(timeout), allowPending);
        if (!result.ok()) {
            throw new IOException("START_FAILED " +
                    result.redactedSummary());
        }
        return "Server running";
    }

    private String stopServer() throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        ensureBackendConfig(layout);
        CompanionSettings settings = loadSettings(layout);
        long timeout = Math.min(3600L, settings.shutdownTimeout + 90L);
        HelperRunner.Result result = HelperRunner.stopDefault(
                nativeLib("libcompanion_backend.so"), layout.backendConfig(),
                Duration.ofSeconds(timeout));
        if (!result.ok()) {
            String summary = result.redactedSummary();
            if (summary.contains("RUNTIME_STOP_PENDING")) {
                throw new IOException("STOP_UNVERIFIED");
            }
            throw new IOException("STOP_FAILED " + summary);
        }
        return "Server stopped";
    }

    private void ensureAssets() throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        RuntimeAssets.Result result = RuntimeAssets.extract(
                new AndroidAssetSource(getAssets()), layout.runtimeDir(),
                RuntimeAssets.Limits.DEFAULT, new RuntimeAssets.Listener() {
                    @Override
                    public boolean isCancelled() {
                        return destroyed || actionGate.isStopping();
                    }

                    @Override
                    public void heartbeat() throws IOException {
                        markActivity();
                    }

                    @Override
                    public void progress(RuntimeAssets.Progress progress) {
                    }
                });
        if (result.cancelled || destroyed || actionGate.isStopping()) {
            throw new IOException("CANCELLED");
        }
    }

    private CompanionLayout layout() throws IOException {
        return new CompanionLayout(getFilesDir().toPath());
    }

    private Path nativeLib(String name) {
        return new File(getApplicationInfo().nativeLibraryDir, name).toPath();
    }

    private CompanionSettings loadSettings(CompanionLayout layout)
            throws IOException {
        layout.ensureLayout();
        return CompanionSettings.load(layout);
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

    private BackendConfig ensureBackendConfig(CompanionLayout layout)
            throws IOException {
        layout.ensureLayout();
        CompanionSettings settings = loadSettings(layout);
        BackendConfig config = BackendConfig.create(layout,
                new File(getApplicationInfo().nativeLibraryDir).toPath(),
                settings);
        config.write(layout.backendConfig());
        return config;
    }

    /** Names the installation and its port: several may run on one phone. */
    private String notificationTitle() {
        try {
            CompanionSettings settings = loadSettings(layout());
            return AppIdentity.title(settings.authPort) + (
                    settings.thisDeviceOnly() ? " - local only" :
                    " - local network");
        } catch (IOException | RuntimeException exc) {
            return AppIdentity.title();
        }
    }

    private Notification buildNotification(String text) {
        return buildNotification(text, true);
    }

    /** Can be swiped away and offers nothing to stop. */
    private void leaveNotification(String text) {
        NotificationManager manager = getSystemService(
                NotificationManager.class);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification(text, false));
        }
    }

    private Notification buildNotification(String text, boolean active) {
        int flags = PendingIntent.FLAG_IMMUTABLE |
                PendingIntent.FLAG_UPDATE_CURRENT;
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP |
                Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPending = PendingIntent.getActivity(this, 1,
                openIntent, flags);
        Intent stopIntent = new Intent(this, GameServerService.class);
        stopIntent.setAction(STOP);
        PendingIntent stopPending = PendingIntent.getService(this, 2,
                stopIntent, flags);
        Notification.Builder builder = new Notification.Builder(this,
                CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(notificationTitle())
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openPending)
                .setOngoing(active)
                .setOnlyAlertOnce(true);
        if (!active) {
            return builder.setAutoCancel(true).build();
        }
        if (Build.VERSION.SDK_INT >= 31) {
            // Android may otherwise show it ten seconds late.
            builder.setForegroundServiceBehavior(
                    Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        "Stop safely", stopPending).build())
                .build();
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

    static String describeFailure(String prefix, Exception exc) {
        return describeFailure(prefix, exc, null);
    }

    /**
     * Outside a start {@code cause} is null. Within one it is the failure that
     * led to this attempt, which must not be replaced by the retry's failure.
     */
    private static String describeFailure(String prefix, Exception exc,
                                          FailureRecord cause) {
        String message = exc == null ? null : exc.getMessage();
        long now = System.currentTimeMillis();
        FailureRecord record = FailureRecord.fromMessage(message, now);
        if (cause != null) {
            FailureRecord known = record.hasFailure() ? record :
                    FailureRecord.create("UNKNOWN", "", now);
            rememberFailure(cause.followedBy(known).withOpen(true));
        } else if (record.hasFailure()) {
            rememberFailure(record);
        }
        String code = record.code();
        String detail = record.detail();
        return code.isEmpty() ? prefix + ": UNKNOWN" + detail :
                prefix + ": " + code + detail;
    }

    private static void rememberFailure(FailureRecord record) {
        lastServiceFailure = record;
        Path store = lastFailureStore;
        if (store != null) {
            try {
                record.store(store);
            } catch (IOException ignored) {
                // Keep the in-memory record; diagnostics still show it.
            }
        }
    }
}
