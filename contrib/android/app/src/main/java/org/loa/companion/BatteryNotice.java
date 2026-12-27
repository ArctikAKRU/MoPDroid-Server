package org.loa.companion;

import android.app.AlertDialog;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.loa.companion.core.BatteryGuide;
import org.loa.companion.core.DashboardTheme;

/**
 * The advice in front of the first import or extraction. It stays open while
 * the owner is in Android's settings and shows the new state afterwards; only
 * the owner's tap goes on, and then the asked step begins once.
 */
final class BatteryNotice {
    private final MainActivity screen;
    private final Runnable next;
    private final TextView status;
    private final TextView manual;
    private final Button go;
    private final AlertDialog dialog;
    private boolean open = true;

    BatteryNotice(MainActivity screen, BatteryGuide.Mode mode,
                  Runnable next) {
        this.screen = screen;
        this.next = next;
        LinearLayout box = screen.card();
        box.setBackground(screen.goldFrame());
        TextView title = screen.textView(BatteryGuide.TITLE, 20f,
                DashboardTheme.GOLD, true);
        box.addView(title);
        status = screen.textView("", 15f, DashboardTheme.HEADER, true);
        status.setPadding(0, screen.dp(10), 0, screen.dp(10));
        box.addView(status);
        box.addView(screen.textView(BatteryGuide.beforeSetup(), 14f,
                DashboardTheme.HEADER, false));
        manual = screen.textView(BatteryGuide.manualSteps(), 13f,
                DashboardTheme.SECONDARY, false);
        manual.setPadding(0, screen.dp(10), 0, screen.dp(12));
        box.addView(manual);
        Button settings = screen.goldButton(BatteryGuide.OPEN,
                this::openSettings);
        settings.setGravity(Gravity.CENTER);
        screen.addBlock(box, settings, 10);
        go = screen.styledButton(BatteryGuide.CONTINUE_ANYWAY, false,
                this::proceed);
        screen.addBlock(box, go, 0);
        ScrollView scroll = new ScrollView(screen);
        scroll.addView(box);
        refresh(mode);
        dialog = new AlertDialog.Builder(screen).setView(scroll)
                .setOnCancelListener(gone -> cancelled()).show();
    }

    boolean open() {
        return open;
    }

    void refresh(BatteryGuide.Mode mode) {
        boolean free = mode == BatteryGuide.Mode.UNRESTRICTED;
        status.setText(BatteryGuide.status(mode));
        status.setTextColor(free ? DashboardTheme.HEALTHY :
                DashboardTheme.HEADER);
        go.setText(free ? BatteryGuide.CONTINUE :
                BatteryGuide.CONTINUE_ANYWAY);
    }

    private void openSettings() {
        if (!screen.openAppSettings()) {
            manual.setText("This phone did not open the page. " +
                    BatteryGuide.manualSteps());
            manual.setTextColor(DashboardTheme.GOLD);
        }
    }

    private void proceed() {
        if (open) {
            close();
            next.run();
        }
    }

    private void cancelled() {
        if (open) {
            open = false;
            screen.batteryNoticeCancelled();
        }
    }

    /** Also when the screen goes away; nothing has begun then. */
    void close() {
        open = false;
        dialog.dismiss();
    }
}
