package org.loa.companion;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;

import org.loa.companion.core.AppEnd;

import java.util.ArrayList;
import java.util.List;

/** Android's record of how this app's process ended, newest first. */
final class AndroidAppEnds {
    private static final int MOST = 10;

    private AndroidAppEnds() {
    }

    static List<AppEnd> read(Context context) {
        List<AppEnd> ends = new ArrayList<>();
        try {
            ActivityManager manager = context.getSystemService(
                    ActivityManager.class);
            for (ApplicationExitInfo info :
                    manager.getHistoricalProcessExitReasons(null, 0, MOST)) {
                if (context.getPackageName().equals(info.getProcessName())) {
                    ends.add(new AppEnd(info.getTimestamp(), info.getReason(),
                            info.getStatus(), info.getImportance(),
                            info.getRss(), info.getDescription()));
                }
            }
        } catch (RuntimeException exc) {
            // Without the record the loss is reported as not recorded.
        }
        return ends;
    }
}
