package org.loa.companion;

import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.text.DateFormat;
import java.util.Date;

import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.CompanionOperations;
import org.loa.companion.core.DashboardTheme;
import org.loa.companion.core.DatabaseAccess;
import org.loa.companion.core.FailureHints;

/**
 * Settings, Advanced, Database Access: says why other SQL programs cannot
 * connect. Information only. It changes nothing and shows no login.
 */
final class DatabasePage {
    static final String SCREEN = "database";
    private static final String STOPPED = "Not checked: the server is " +
            "stopped, and the database only runs together with it.";
    private static final String CONFIGURED = "No, by its configuration";
    private static final String OPEN = "Not as this app set it up";
    private static final String ASKING = "Not checked yet";

    private final MainActivity screen;
    private TextView answer;
    private TextView reason;
    private TextView checked;
    private TextView details;
    private Button now;

    DatabasePage(MainActivity screen) {
        this.screen = screen;
    }

    View build() {
        LinearLayout body = screen.screenBody();
        screen.addBlock(body, screen.subHeader("Database Access"), 16);

        LinearLayout risk = screen.card();
        risk.addView(screen.textView("Only for experienced users", 16f,
                DashboardTheme.GOLD, true));
        risk.addView(screen.textView("Direct changes to the database can " +
                "damage accounts, characters and the game world, and the " +
                "app cannot repair that. Always make a full backup first.",
                13f,
                DashboardTheme.HEADER, false));
        screen.addCardButton(risk, "Open backups",
                () -> screen.showSubscreen("backups"));
        screen.addBlock(body, risk, 16);

        LinearLayout reach = screen.card();
        reach.addView(screen.textView("Can another app connect?", 13f,
                DashboardTheme.SECONDARY, false));
        answer = screen.textView("", 20f, DashboardTheme.HEADER, true);
        reach.addView(answer);
        reason = screen.textView("", 13f, DashboardTheme.SECONDARY, false);
        reason.setPadding(0, screen.dp(4), 0, 0);
        reach.addView(reason);
        screen.addBlock(body, reach, 16);

        LinearLayout facts = screen.card();
        facts.addView(screen.textView("Details", 16f, DashboardTheme.HEADER,
                true));
        checked = screen.textView("", 13f, DashboardTheme.HEADER, false);
        facts.addView(checked);
        details = screen.textView("", 13f, DashboardTheme.SECONDARY, false);
        details.setPadding(0, screen.dp(4), 0, 0);
        facts.addView(details);
        now = screen.addCardButton(facts, "Check now", () ->
                screen.runSideTask("Checking the database", this::check));
        screen.addBlock(body, facts, 16);
        show(null, CONFIGURED, STOPPED);
        return screen.scrollScreen(body);
    }

    /** An older answer goes at once: the server may have ended since. */
    void refresh() {
        show(null, ASKING, "Checking the database\u2026");
        screen.lookUp(() -> {
            try {
                check();
            } catch (Exception exc) {
                // Mostly check() has put it on the page. If not, the page
                // must not say for ever that it is being checked.
                screen.postUi(() -> {
                    if (ASKING.contentEquals(answer.getText())) {
                        show(null, ASKING, "Could not be checked. Open this " +
                                "page again in a moment.");
                    }
                });
            }
        });
    }

    private String check() throws Exception {
        CompanionLayout layout = screen.layout();
        String configured;
        try {
            configured = DatabaseAccess.configuredPrivate(layout) ?
                    CONFIGURED : OPEN;
        } catch (IOException exc) {
            screen.postUi(() -> show(null, "No database yet",
                    "Not checked: finish the first setup."));
            return "There is no database yet.";
        }
        if (!GameServerService.isActive()) {
            screen.postUi(() -> show(null, configured, STOPPED));
            return "Not checked. Start the server first.";
        }
        try {
            DatabaseAccess told = CompanionOperations.databaseAccess(layout,
                    screen.nativeLibDir());
            screen.postUi(() -> show(told, told.privateOnly() ? "No" : OPEN,
                    "Checked on the running database at " +
                            DateFormat.getTimeInstance(DateFormat.SHORT)
                                    .format(new Date()) + "."));
            return told.privateOnly() ? "Checked: no other app can connect." :
                    "Checked: this is not as the app set it up.";
        } catch (Exception exc) {
            String hint = FailureHints.hintFromMessage(
                    String.valueOf(exc.getMessage()));
            screen.postUi(() -> show(null, configured, "Could not be " +
                    "checked. " + hint));
            throw exc;
        }
    }

    /** {@code told} is null as long as the running database was not asked. */
    private void show(DatabaseAccess told, String text, String state) {
        boolean closed = !OPEN.equals(text);
        answer.setText(text);
        reason.setText(closed ? "SQL programs cannot connect, not even on " +
                "this phone. The database has no network port, so there is " +
                "no host and no port to enter. It only talks to this app's " +
                "own server, through a private file that Android keeps " +
                "other apps away from. That stays so when you offer the " +
                "game in your local network." :
                "The database is set to use a network port. This app never " +
                "does that. Stop the server and copy the diagnostics.");
        checked.setText(state);
        if (ASKING.equals(text)) {
            reason.setText("");
            details.setText("");
            return;
        }
        details.setText("Engine: " + (told == null ? "not checked" :
                told.engine()) +
                "\nConnection: private file inside this app (Unix socket)" +
                "\nHost and port: " + (told == null ? closed ?
                "none set up" : "not checked" : closed ? "none" :
                "unexpected, not for use") +
                "\nLogin: " + (told == null ? "not checked" :
                "mysql_native_password".equals(told.login) ? "by password" :
                "not recognized") +
                "\nUser name and password: not available. The only login " +
                "for programs is the server's own. It works only inside " +
                "this app, so it is not shown here. There is no standard " +
                "login such as root without a password.");
    }
}
