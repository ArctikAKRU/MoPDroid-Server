package org.loa.companion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import org.loa.companion.core.AppFlavor;
import org.loa.companion.core.AppIdentity;
import org.loa.companion.core.ImportFeedback;
import org.loa.companion.core.ImportSession;
import org.loa.companion.core.TimedWakeLease;

/**
 * Keeps the process running and the phone awake while an import of game data or
 * of the server database runs, and shows it as a notification. The import
 * itself is ImportSession's; this service neither starts nor resumes one.
 */
public final class ImportService extends Service {
    static final String START = AppFlavor.ACTION_PREFIX + ".KEEP_IMPORT";
    private static final String CANCEL = AppFlavor.ACTION_PREFIX +
            ".CANCEL_IMPORT";
    private static final String EXTRA_ID = AppFlavor.EXTRA_PREFIX +
            ".IMPORT_ID";
    private static final int NOTIFICATION_ID =
            AppFlavor.NOTIFICATION_ID_IMPORT;
    private static final String CHANNEL_ID = AppFlavor.CHANNEL_ID_IMPORT;
    private static final long TICK_MS = 1000L;
    private static final long WAKE_RENEW_MS = 5L * 60L * 1000L;
    private static final long WAKE_TIMEOUT_MS = 15L * 60L * 1000L;

    private final ImportSession session = ImportSession.shared();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TimedWakeLease wakeLease;
    private long wakeRenewedAt;
    private boolean ticking = false;
    private int latestStartId;
    private String shownText = "";

    /** The result is on screen now, so its notification can go. */
    static void clearOutcome(Context context) {
        NotificationManager manager = context.getSystemService(
                NotificationManager.class);
        if (manager != null) {
            manager.cancel(NOTIFICATION_ID);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        wakeLease = AndroidWakeLock.create(this, "wowee:import",
                WAKE_TIMEOUT_MS);
        NotificationManager manager = getSystemService(
                NotificationManager.class);
        if (manager != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    "Imports", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("User-started import of game data or of " +
                    "the server database");
            manager.createNotificationChannel(channel);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Every start counts: stopSelf() ignores all but the newest.
        latestStartId = startId;
        if (intent != null && CANCEL.equals(intent.getAction())) {
            if (intent.getLongExtra(EXTRA_ID, -1L) == session.id()) {
                session.cancel();
            }
            if (!ticking) {
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        try {
            startForeground(NOTIFICATION_ID, buildNotification(
                    session.view(SystemClock.elapsedRealtime()), true),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } catch (RuntimeException exc) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        session.keep(true);
        wakeLease.renew();
        wakeRenewedAt = SystemClock.elapsedRealtime();
        handler.removeCallbacksAndMessages(null);
        ticking = true;
        tick();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        ticking = false;
        session.keep(false);
        wakeLease.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void tick() {
        long now = SystemClock.elapsedRealtime();
        boolean running = session.running();
        ImportFeedback view = session.view(now);
        if (!running) {
            finish(view);
            return;
        }
        if (now - wakeRenewedAt >= WAKE_RENEW_MS) {
            wakeLease.renew();
            wakeRenewedAt = now;
        }
        String text = view.heading + "\n" + view.shortLine() + view.action;
        if (!text.equals(shownText)) {
            shownText = text;
            post(buildNotification(view, true));
        }
        handler.postDelayed(this::tick, TICK_MS);
    }

    private void finish(ImportFeedback outcome) {
        ticking = false;
        shownText = "";
        wakeLease.release();
        if (outcome == null || session.screenVisible()) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(STOP_FOREGROUND_DETACH);
            post(buildNotification(outcome, false));
        }
        stopSelf(latestStartId);
    }

    private void post(Notification notification) {
        NotificationManager manager = getSystemService(
                NotificationManager.class);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, notification);
        }
    }

    private Notification buildNotification(ImportFeedback view,
                                           boolean ongoing) {
        int flags = PendingIntent.FLAG_IMMUTABLE |
                PendingIntent.FLAG_UPDATE_CURRENT;
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP |
                Intent.FLAG_ACTIVITY_CLEAR_TOP);
        Notification.Builder builder =
                new Notification.Builder(this, CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.stat_notify_sync)
                        .setContentTitle(view == null ?
                                "Importing" : view.heading)
                        .setContentText(view == null ? "" : view.shortLine())
                        .setSubText(AppIdentity.title())
                        .setContentIntent(PendingIntent.getActivity(this, 5,
                                open, flags))
                        .setOngoing(ongoing)
                        .setAutoCancel(!ongoing)
                        .setOnlyAlertOnce(true);
        if (ongoing && view != null) {
            builder.setProgress(100, Math.max(0, view.percent),
                    view.percent < 0);
        }
        if (ongoing && view != null &&
                view.action == ImportFeedback.Action.CANCEL) {
            Intent cancel = new Intent(this, ImportService.class)
                    .setAction(CANCEL).putExtra(EXTRA_ID, session.id());
            builder.addAction(new Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Cancel import", PendingIntent.getService(this, 6, cancel,
                    flags)).build());
        }
        return builder.build();
    }
}
