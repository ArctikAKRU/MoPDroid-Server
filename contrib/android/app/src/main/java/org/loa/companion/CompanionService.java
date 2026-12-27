package org.loa.companion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.BatteryManager;
import android.os.IBinder;
import android.os.PowerManager;

import org.loa.companion.core.AppFlavor;
import org.loa.companion.core.AppIdentity;
import org.loa.companion.core.BackendConfig;
import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.CompanionSettings;
import org.loa.companion.core.ControlHelper;
import org.loa.companion.core.PowerState;
import org.loa.companion.core.RuntimeAssets;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

public final class CompanionService extends Service {
    public static final String ACTION_STOP =
            AppFlavor.ACTION_PREFIX + ".STOP";
    private static final String CHANNEL_ID =
            AppFlavor.CHANNEL_ID_COMPANION;
    private static final int NOTIFICATION_ID =
            AppFlavor.NOTIFICATION_ID_COMPANION;
    private static final long POWER_POLL_MS = 15000L;

    private final Object lock = new Object();
    private volatile boolean stopping = false;
    private Thread workerThread;
    private Thread powerThread;
    private Process controlProcess;

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                "Companion control service", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Loopback companion control and runtime helpers");
        manager.createNotificationChannel(channel);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForeground(NOTIFICATION_ID,
                    buildNotification("Starting control service"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } catch (RuntimeException exc) {
            stopSelf();
            return START_NOT_STICKY;
        }
        synchronized (lock) {
            if (workerThread == null || !workerThread.isAlive()) {
                stopping = false;
                workerThread = new Thread(this::runControlLoop,
                        "companion-control");
                workerThread.start();
            }
            if (powerThread == null || !powerThread.isAlive()) {
                powerThread = new Thread(this::runPowerLoop,
                        "companion-power");
                powerThread.start();
            }
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopping = true;
        Process active;
        synchronized (lock) {
            active = controlProcess;
        }
        if (active != null) {
            active.destroy();
        }
        if (workerThread != null) {
            workerThread.interrupt();
            try {
                workerThread.join(5000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (lock) {
            active = controlProcess;
        }
        if (active != null && active.isAlive()) {
            active.destroyForcibly();
        }
        if (powerThread != null) {
            powerThread.interrupt();
            try {
                powerThread.join(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void runControlLoop() {
        try {
            CompanionLayout layout = new CompanionLayout(
                    getFilesDir().toPath());
            layout.ensureLayout();
            RuntimeAssets.extract(new AndroidAssetSource(getAssets()),
                    layout.runtimeDir(), RuntimeAssets.Limits.DEFAULT,
                    new RuntimeAssets.Listener() {
                        @Override
                        public boolean isCancelled() {
                            return stopping;
                        }

                        @Override
                        public void heartbeat() {
                        }

                        @Override
                        public void progress(RuntimeAssets.Progress progress) {
                        }
                    });
        } catch (Exception exc) {
            if (!stopping) {
                updateNotification(
                        "Runtime assets unavailable; open companion app");
            }
            return;
        }
        long backoffMs = 1000L;
        while (!stopping) {
            Process process = null;
            try {
                CompanionLayout layout = new CompanionLayout(
                        getFilesDir().toPath());
                layout.ensureLayout();
                CompanionSettings settings = CompanionSettings.load(layout);
                Path nativeLibs = new File(getApplicationInfo().nativeLibraryDir)
                        .toPath();
                BackendConfig config = BackendConfig.create(layout, nativeLibs,
                        settings);
                config.write(layout.backendConfig());
                Path controlHelper = nativeLibs.resolve(
                        "libcompanion_control.so");
                Path backendHelper = nativeLibs.resolve(
                        "libcompanion_backend.so");
                List<String> argv = ControlHelper.serveArgv(controlHelper,
                        layout.controlDir(), backendHelper,
                        ControlHelper.LOOPBACK_HOST, settings.controlPort,
                        10, 0, 15);
                Path logFile = layout.logsDir().resolve(
                        "control-service.log");
                if (Files.isSymbolicLink(logFile) ||
                        (Files.exists(logFile, LinkOption.NOFOLLOW_LINKS) &&
                         !Files.isRegularFile(logFile,
                                 LinkOption.NOFOLLOW_LINKS))) {
                    throw new IOException("CONTROL_LOG_UNSAFE");
                }
                if (!Files.exists(logFile, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createFile(logFile, PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-------")));
                }
                ProcessBuilder builder = new ProcessBuilder(argv);
                builder.redirectErrorStream(true);
                builder.redirectOutput(ProcessBuilder.Redirect.appendTo(
                        logFile.toFile()));
                process = builder.start();
                synchronized (lock) {
                    controlProcess = process;
                }
                updateNotification("Control service active on 127.0.0.1:" +
                        settings.controlPort);
                backoffMs = 1000L;
                process.waitFor();
                synchronized (lock) {
                    if (controlProcess == process) {
                        controlProcess = null;
                    }
                }
                if (stopping) {
                    break;
                }
                Thread.sleep(backoffMs);
                backoffMs = Math.min(backoffMs * 2L, 30000L);
            } catch (InterruptedException exc) {
                break;
            } catch (Exception exc) {
                synchronized (lock) {
                    if (controlProcess == process) {
                        controlProcess = null;
                    }
                }
                if (stopping) {
                    break;
                }
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException interrupted) {
                    break;
                }
                backoffMs = Math.min(backoffMs * 2L, 30000L);
            }
        }
    }

    private void runPowerLoop() {
        while (!stopping) {
            try {
                writePowerSnapshot();
                Thread.sleep(POWER_POLL_MS);
            } catch (InterruptedException exc) {
                break;
            } catch (Exception ignored) {
                try {
                    Thread.sleep(POWER_POLL_MS);
                } catch (InterruptedException exc) {
                    break;
                }
            }
        }
    }

    private void writePowerSnapshot() throws IOException {
        CompanionLayout layout = new CompanionLayout(getFilesDir().toPath());
        layout.ensureLayout();
        BatteryManager battery = getSystemService(BatteryManager.class);
        if (battery == null) {
            return;
        }
        int percent = battery.getIntProperty(
                BatteryManager.BATTERY_PROPERTY_CAPACITY);
        if (percent < 0 || percent > 100) {
            return;
        }
        boolean plugged = battery.isCharging();
        PowerManager power = getSystemService(PowerManager.class);
        boolean powerSave = power != null && power.isPowerSaveMode();
        Path powerFile = layout.runDir().resolve("power-state");
        long seq = PowerState.readSeq(powerFile) + 1;
        PowerState.write(powerFile, seq, plugged, percent, powerSave);
    }

    private Notification buildNotification(String text) {
        Intent intent = new Intent(this, MainActivity.class);
        PendingIntent pending = PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stopIntent = new Intent(this, CompanionService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(this, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .setContentTitle(AppIdentity.title())
                .setContentText(text)
                .setContentIntent(pending)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        "Stop control service", stopPending).build())
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification(text));
        }
    }
}
