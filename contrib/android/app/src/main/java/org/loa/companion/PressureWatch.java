package org.loa.companion;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;

import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.PressureLog;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Writes down how the phone is doing while the server is wanted, so that the
 * last moments before Android ends the app can be read afterwards.
 */
final class PressureWatch {
    private final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor();

    PressureWatch(Context context) {
        try {
            CompanionLayout layout = new CompanionLayout(
                    context.getFilesDir().toPath());
            PressureLog log = new PressureLog(layout);
            timer.scheduleWithFixedDelay(() -> {
                try {
                    log.add(layout, System.currentTimeMillis(),
                            sample(context));
                } catch (IOException | RuntimeException exc) {
                    // Evidence only; the server does not depend on it.
                }
            }, 0L, PressureLog.EVERY_MS, TimeUnit.MILLISECONDS);
        } catch (IOException | RuntimeException exc) {
            timer.shutdown();
        }
    }

    void end() {
        timer.shutdownNow();
    }

    /** Importance 125 is an app with a foreground service, 100 the one used. */
    static String sample(Context context) {
        ActivityManager manager = context.getSystemService(
                ActivityManager.class);
        ActivityManager.RunningAppProcessInfo own =
                new ActivityManager.RunningAppProcessInfo();
        ActivityManager.getMyMemoryState(own);
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memory);
        return "importance=" + own.importance + " trim=" + own.lastTrimLevel +
                " free_mb=" + (memory.availMem >> 20) + " low_at_mb=" +
                (memory.threshold >> 20) + " low=" + memory.lowMemory +
                " processes=" + PressureLog.processes(Paths.get("/proc"));
    }

    /** Whether this phone tells a kill for low memory from another one. */
    static String lowMemoryReported() {
        return Build.VERSION.SDK_INT < 30 ? "no" :
                ActivityManager.isLowMemoryKillReportSupported() ? "yes" :
                        "no";
    }
}
