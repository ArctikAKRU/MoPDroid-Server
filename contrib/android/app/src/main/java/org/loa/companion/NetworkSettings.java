package org.loa.companion;

import android.app.AlertDialog;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Callable;

import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.CompanionOperations;
import org.loa.companion.core.CompanionSettings;
import org.loa.companion.core.ConfigFiles;
import org.loa.companion.core.DashboardTheme;
import org.loa.companion.core.FailureHints;
import org.loa.companion.core.LocalNetwork;
import org.loa.companion.core.PortSync;
import org.loa.companion.core.StoppedHold;

/**
 * Settings, Advanced, Realm Network Settings: who can reach the server. This
 * device only unless the owner chooses an address of the local network here.
 */
final class NetworkSettings {
    static final String SCREEN = "network";
    private static final String RULE = "Changes need a stopped server. They " +
            "apply when you start it again; the app never restarts it for " +
            "this.";

    /** The addresses of this phone; the test has its own. */
    static Callable<List<LocalNetwork.Found>> addresses = LocalNetwork::read;

    private final MainActivity screen;
    private TextView mode;
    private TextView address;
    private TextView detail;
    private TextView realm;
    private TextView warning;
    private TextView detected;
    private Button local;
    private Button lan;
    private Button custom;
    private EditText input;
    private CompanionSettings settings = CompanionSettings.defaults();
    /** From the database, or null while it was not asked. */
    private String[] told;

    NetworkSettings(MainActivity screen) {
        this.screen = screen;
    }

    View build() {
        LinearLayout body = screen.screenBody();
        screen.addBlock(body, screen.subHeader("Realm Network Settings"), 16);

        LinearLayout now = screen.card();
        mode = screen.textView("", 16f, DashboardTheme.HEADER, true);
        now.addView(mode);
        address = screen.textView("", 20f, DashboardTheme.HEADER, true);
        address.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        address.setPadding(0, screen.dp(4), 0, screen.dp(4));
        now.addView(address);
        detail = note(now, DashboardTheme.SECONDARY);
        realm = note(now, DashboardTheme.SECONDARY);
        warning = note(now, DashboardTheme.GOLD);
        screen.addCardButton(now, "Copy address", () -> screen.copyText(
                "Address", settings.realmlist()));
        screen.addCardButton(now, "Copy realmlist line", () ->
                screen.copyText("Realmlist line", line()));
        screen.addCardButton(now, "Check the realm list", this::checkRealm);
        screen.addBlock(body, now, 16);

        LinearLayout home = choice(body, "This device only", "The game " +
                "client has to run on this phone. This is the standard, " +
                "with the address " + LocalNetwork.THIS_DEVICE + ".");
        local = screen.addCardButton(home, "Use this device only", () ->
                apply(local, CompanionSettings.MODE_LOCAL,
                        LocalNetwork.THIS_DEVICE));

        LinearLayout network = choice(body, "Local network (LAN)", "Phones " +
                "and computers in the same Wi-Fi or hotspot can play too. " +
                "Your router is not changed, and the server is not offered " +
                "on the internet.");
        detected = note(network, DashboardTheme.HEADER);
        lan = screen.addCardButton(network, "Offer in the local network",
                this::chooseLan);

        LinearLayout typed = choice(body, "Custom IP address", "For one " +
                "certain address of this phone in the local network.");
        input = new EditText(screen);
        input.setHint("192.168.1.20");
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT |
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        screen.styleInput(input);
        typed.addView(input);
        custom = screen.addCardButton(typed, "Use this address",
                this::chooseCustom);
        show(settings, null, null);
        return screen.scrollScreen(body);
    }

    private TextView note(LinearLayout card, int color) {
        TextView text = screen.textView("", 13f, color, false);
        text.setPadding(0, screen.dp(4), 0, 0);
        card.addView(text);
        return text;
    }

    private LinearLayout choice(LinearLayout body, String title,
                                String text) {
        LinearLayout card = screen.card();
        card.addView(screen.textView(title, 16f, DashboardTheme.HEADER,
                true));
        card.addView(screen.textView(text, 13f, DashboardTheme.SECONDARY,
                false));
        screen.addBlock(body, card, 16);
        return card;
    }

    private String line() {
        return "SET realmlist \"" + settings.realmlist() + "\"";
    }

    /** Looks everything up again. A running database is asked as well. */
    void refresh() {
        screen.lookUp(() -> {
            try {
                CompanionLayout layout = screen.layout();
                CompanionSettings saved = CompanionSettings.load(layout);
                List<LocalNetwork.Found> all = addresses.call();
                screen.postUi(() -> show(saved, all, null));
                if (GameServerService.isActive() &&
                        !GameServerService.isActionPending()) {
                    String[] answer = CompanionOperations.readRealm(layout,
                            screen.nativeLibDir());
                    screen.postUi(() -> show(saved, all, answer));
                }
            } catch (Exception exc) {
                screen.postUi(() -> realm.setText("Could not be looked up " +
                        "completely. " + FailureHints.hintFromMessage(
                                String.valueOf(exc.getMessage()))));
            }
        });
    }

    /** {@code all} and {@code answer} are null as long as unknown. */
    private void show(CompanionSettings saved, List<LocalNetwork.Found> all,
                      String[] answer) {
        settings = saved;
        told = answer;
        mode.setText(title(saved.networkMode()));
        address.setText(saved.realmlist());
        detail.setText("Login port " + saved.authPort + ", world port " +
                saved.worldPort + ". In the game client use this address, " +
                "or this line in WTF/Config.wtf:\n" + line() + "\n" + RULE);
        realm.setText(told == null ? "" : "Realm list in the database: " +
                (told[0].equals(told[1]) ? told[0] : told[0] + " and " +
                        told[1]) + ", port " + told[2]);
        String text = all == null ? "" : problem(saved, all);
        if (told != null && !(told[0].equals(saved.networkAddress()) &&
                told[1].equals(saved.networkAddress()) &&
                told[2].equals(Integer.toString(saved.worldPort)))) {
            text += (text.isEmpty() ? "" : "\n") + "The realm list does not " +
                    "match these settings, so the game client cannot enter " +
                    "the world. Stop the server and choose the address " +
                    "again below.";
        }
        warning.setText(text);
        warning.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        if (all != null) {
            StringBuilder found = new StringBuilder();
            for (LocalNetwork.Found one : LocalNetwork.choices(all)) {
                found.append(found.length() == 0 ? "This phone: " : ", ")
                        .append(one.address).append(" (").append(one.label())
                        .append(")");
            }
            detected.setText(found.length() == 0 ? NO_NETWORK : found);
        }
    }

    private static final String NO_NETWORK = "This phone has no address in " +
            "a local network now. Connect to Wi-Fi or turn on the hotspot.";

    static String title(String mode) {
        return CompanionSettings.MODE_LAN.equals(mode) ?
                "Local network (LAN)" :
                CompanionSettings.MODE_CUSTOM.equals(mode) ?
                "Custom IP address" : "This device only";
    }

    /** What is wrong with the saved address now, or empty. */
    static String problem(CompanionSettings saved,
                          List<LocalNetwork.Found> all) {
        String code = LocalNetwork.refusal(all, saved.networkAddress());
        if (code.isEmpty()) {
            return "";
        }
        return "LAN_ADDRESS_MISSING".equals(code) ? "This phone does not " +
                "have the address " + saved.networkAddress() + " any more. " +
                "Others cannot reach the server there, and it does not " +
                "start with it. Choose an address in Settings, Advanced, " +
                "Realm Network Settings." :
                FailureHints.hint(code);
    }

    /** The same for Home, looked up now; not for the UI thread. */
    static String problem(CompanionSettings saved) {
        if (saved.thisDeviceOnly()) {
            return "";
        }
        try {
            return problem(saved, addresses.call());
        } catch (Exception exc) {
            return FailureHints.hint("LAN_INTERFACES_UNREADABLE");
        }
    }

    private void chooseLan() {
        screen.runSideTask("Looking for the local network", () -> {
            List<LocalNetwork.Found> found = LocalNetwork.choices(
                    addresses.call());
            if (found.isEmpty()) {
                throw new IOException(NO_NETWORK);
            }
            screen.postUi(() -> {
                if (found.size() == 1) {
                    confirm(lan, CompanionSettings.MODE_LAN,
                            found.get(0).address);
                    return;
                }
                CharSequence[] names = new CharSequence[found.size()];
                for (int i = 0; i < names.length; i++) {
                    names[i] = found.get(i).address + " (" +
                            found.get(i).label() + ")";
                }
                new AlertDialog.Builder(screen)
                        .setTitle("Which network?")
                        .setItems(names, (dialog, which) -> confirm(lan,
                                CompanionSettings.MODE_LAN,
                                found.get(which).address))
                        .setNegativeButton("Cancel", null)
                        .show();
            });
            return found.size() == 1 ? "Found " + found.get(0).address :
                    "Found " + found.size() + " networks";
        });
    }

    private void chooseCustom() {
        String text = input.getText().toString().trim();
        String problem = LocalNetwork.problem(text);
        if (!problem.isEmpty()) {
            screen.showProblemAt(custom, problem);
            return;
        }
        confirm(custom, CompanionSettings.MODE_CUSTOM, text);
    }

    private void confirm(Button control, String mode, String to) {
        new AlertDialog.Builder(screen)
                .setTitle("Offer the server at " + to + "?")
                .setMessage("Every device in this network can then reach " +
                        "the login and the game world. Whoever wants to " +
                        "play still needs an account of this server.\n\n" +
                        "Only do this in a network you trust, not in a " +
                        "public Wi-Fi: the connection is not encrypted. " +
                        "The database and the control service stay on this " +
                        "phone, and nothing is offered on the internet.\n\n" +
                        "A game client on this phone has to use " + to +
                        " as well. If the phone gets another address, the " +
                        "server does not start until you choose again.")
                .setPositiveButton("Offer in this network",
                        (dialog, which) -> apply(control, mode, to))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void apply(Button control, String mode, String to) {
        // Also from a dialog: the answer belongs below the choice.
        screen.answerAt(control);
        screen.runTask("Changing the address", () -> {
            CompanionLayout layout = screen.layout();
            for (ConfigFiles.Kind kind : ConfigFiles.Kind.values()) {
                if (!ConfigFiles.available(layout, kind)) {
                    throw new IOException("Finish the first setup, then " +
                            "choose the address. Nothing was changed.");
                }
            }
            CompanionSettings after;
            try (StoppedHold hold = screen.holdStopped(layout)) {
                after = CompanionSettings.load(layout).withNetwork(mode, to);
                String refusal = LocalNetwork.refusal(addresses.call(),
                        after.networkAddress());
                if (!refusal.isEmpty()) {
                    throw new IOException(refusal);
                }
                PortSync.moveTo(layout, after, screen.nativeLibDir(),
                        CompanionOperations.realmUpdater(layout,
                                screen.nativeLibDir()), hold);
            } catch (IOException exc) {
                String code = String.valueOf(exc.getMessage());
                boolean open = PortSync.hasPending(layout);
                if (!open && !code.startsWith("REALMLIST_")) {
                    throw exc;
                }
                // The helper says what failed, not what that means here.
                screen.showProblemAt(control, (open ? "The change stopped " +
                        "half way. The former address is put back as soon " +
                        "as you choose again or start the server." :
                        "The realm list could not be changed. The former " +
                        "address is kept.") + "\nFree some storage, then " +
                        "try again. (" + code + ")");
                return "Not changed";
            } finally {
                refresh();
            }
            screen.settingsChanged(after);
            return after.thisDeviceOnly() ? "Only this device reaches the " +
                    "server from the next start on: " + after.realmlist() :
                    "Offered at " + after.realmlist() + " from the next " +
                            "start on.";
        });
    }

    private void checkRealm() {
        Callable<String> ask = () -> {
            CompanionLayout layout = screen.layout();
            String[] answer;
            if (GameServerService.isActive()) {
                answer = CompanionOperations.readRealm(layout,
                        screen.nativeLibDir());
            } else {
                try (StoppedHold hold = screen.holdStopped(layout)) {
                    hold.verify();
                    answer = CompanionOperations.readRealm(layout,
                            screen.nativeLibDir());
                }
            }
            CompanionSettings saved = CompanionSettings.load(layout);
            List<LocalNetwork.Found> all = addresses.call();
            screen.postUi(() -> show(saved, all, answer));
            return "The realm list names " + answer[0] + ".";
        };
        screen.runTask("Reading the realm list", ask);
    }
}
