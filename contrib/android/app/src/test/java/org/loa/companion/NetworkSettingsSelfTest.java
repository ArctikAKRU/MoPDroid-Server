package org.loa.companion;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;

import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.CompanionSettings;
import org.loa.companion.core.LocalNetwork;
import org.loa.companion.core.PortSync;

import static org.loa.companion.ConfigEditorSelfTest.check;
import static org.loa.companion.ConfigEditorSelfTest.get;
import static org.loa.companion.ConfigEditorSelfTest.settle;
import static org.loa.companion.ConfigEditorSelfTest.tab;
import static org.loa.companion.ConfigEditorSelfTest.tap;
import static org.loa.companion.ConfigEditorSelfTest.texts;
import static org.loa.companion.ConfigEditorSelfTest.where;

/**
 * Who can reach the server, with the real screen on the stubs of the app
 * check. Scripts stand for the helpers; one keeps the realm in a file.
 */
public final class NetworkSettingsSelfTest {
    private static final String HOME = "192.168.1.20";

    private static CompanionLayout layout;

    public static void main(String[] args) throws Exception {
        ServicePersistenceSelfTest.prepare(new File(args[0]));
        layout = new CompanionLayout(Context.files.toPath());
        ServicePersistenceSelfTest.write("realm", "8085 127.0.0.1\n");
        ServicePersistenceSelfTest.write("libmariadbd.so", "#!/bin/sh\n");
        ServicePersistenceSelfTest.write("libcompanion_db.so", "#!/bin/sh\n" +
                "cd '" + Context.nativeDir + "'\nverb=$1; port=; to=; old=\n" +
                "read p a l < realm\nwhile [ $# -gt 0 ]; do case $1 in\n" +
                "--world-port) port=$2;; --expected-world-port) old=$2;;\n" +
                "--realm-address) to=$2;; esac; shift; done\n" +
                "echo $verb >> realm-calls\ncase $verb in\n" +
                "read-realm) echo \"COMPANION_DB_REALM port=$p address=$a " +
                "local_address=${l:-$a}\";;\n" +
                "update-realm-address) [ -f realm-fails ] && { " +
                "grep -q once realm-fails && rm realm-fails; echo " +
                "COMPANION_DB_REALM_FAIL code=SERVER_NOT_READY >&2; exit 1; }\n" +
                "[ $p = $port ] || [ $p = \"$old\" ] || exit 1\n" +
                "echo \"$port $to\" > realm\n" +
                "echo \"COMPANION_DB_REALM_ADDRESS_OK address=$to\";;\n" +
                "*) exit 1;; esac\n");
        for (String name : new String[]{"libmariadbd.so",
                "libcompanion_db.so"}) {
            Files.setPosixFilePermissions(new File(Context.nativeDir, name)
                    .toPath(), PosixFilePermissions.fromString("rwx------"));
        }
        phone();
        ConfigEditorSelfTest.open();
        String before = served();

        // In by Advanced and back again; this device only until chosen.
        ConfigEditorSelfTest.showTab(3);
        tap(tab("advancedScreen"), "Realm Network Settings");
        settle();
        check("network".equals(where()), "the screen");
        check(shown("mode").equals("This device only") &&
                shown("address").equals("127.0.0.1") &&
                shown("warning").isEmpty() && shown("detail").contains(
                "Login port 3724, world port 8085") &&
                shown("detail").contains("SET realmlist \"127.0.0.1\"") &&
                shown("detected").contains("no address in a local network"),
                "the standard: " + texts(tab("networkScreen")));
        ConfigEditorSelfTest.screen.handleBack();
        check("advanced".equals(where()), "back to Advanced");
        ConfigEditorSelfTest.screen.showSubscreen("network");

        // Nothing to offer it at.
        AlertDialog.last = null;
        check(press("lan").contains("no address in a local network") &&
                AlertDialog.last == null, "no network");
        check(before.equals(served()), "nothing changed");

        // Offered only after the question was answered.
        phone("wlan0", HOME, "rmnet0", "10.20.30.40");
        press("lan");
        check(AlertDialog.last.message.toString().contains("not encrypted"),
                "told what it means");
        AlertDialog.last.press("Cancel");
        settle();
        check(before.equals(served()), "cancelled");
        press("lan");
        AlertDialog.last.press("Offer in this network");
        settle();
        String lan = before.replace("127.0.0.1", HOME);
        check(note("lan").startsWith("Offered at " + HOME), note("lan"));
        check(served().equals(lan) && settings().networkMode().equals("lan"),
                "everything names it: " + served());
        check(shown("mode").equals("Local network (LAN)") &&
                shown("warning").isEmpty() && shown("detail").contains(
                "SET realmlist \"" + HOME + "\"") &&
                shown("detected").contains(HOME + " (Wi-Fi)"), "and is shown");
        check(HOME.contentEquals(((TextView) get("connectionAddressView"))
                .getText()) && ((TextView) get("connectionScopeView"))
                .getText().toString().contains("local network"), "on Home");
        check(shownRealm().equals("LAN realm"), "Home: " + shownRealm());
        String proof = "auth=listening,world=listening,proof=verified";
        check(readiness("pass", proof + ",scope=local_network").equals(
                "Ready 2/2\nmmap_coverage: ready\nlocal_network_ports: " +
                "ready"), readiness("pass", proof + ",scope=local_network"));
        String unproved = readiness("fail", "verify peer is not the live " +
                "supervisor");
        check(unproved.startsWith("Ready 1/2\nmmap_coverage: ready\n" +
                "game_ports: not-ready code=LISTENER_PROOF_REJECTED") &&
                !unproved.contains("loopback_only"), unproved);
        check(Activity.started.isEmpty(), "and nothing is started");

        // A running server keeps what it has.
        ServicePersistenceSelfTest.write("status", new String(
                Files.readAllBytes(new File(Context.nativeDir, "running")
                        .toPath()), StandardCharsets.UTF_8));
        check(press("local").contains("still running") &&
                served().equals(lan), "not while it runs: " + note("local"));
        ServicePersistenceSelfTest.write("status", "{\"state\": " +
                "\"stopped\", \"identity\": \"none\", \"failure_class\": " +
                "\"none\"}");

        // The phone moved to another network: said, and only the owner acts.
        phone("wlan0", "192.168.1.33");
        ConfigEditorSelfTest.screen.showSubscreen("network");
        settle();
        check(shown("warning").contains("does not have the address " + HOME)
                && served().equals(lan), "an outdated address");
        ConfigEditorSelfTest.showTab(0);
        settle();
        TextView onHome = (TextView) get("connectionWarningView");
        check(onHome.getText().toString().contains("does not have the " +
                "address " + HOME) && onHome.getVisibility() == View.VISIBLE,
                "Home says it too: " + onHome.getText());
        ConfigEditorSelfTest.screen.showSubscreen("network");
        settle();
        press("lan");
        AlertDialog.last.press("Offer in this network");
        settle();
        check(served().equals(lan.replace(HOME, "192.168.1.33")) &&
                shown("warning").isEmpty(), "chosen again");
        ConfigEditorSelfTest.showTab(0);
        settle();
        check(onHome.getText().length() == 0 &&
                onHome.getVisibility() == View.GONE, "and Home is calm");
        ConfigEditorSelfTest.screen.showSubscreen("network");
        settle();

        // Two networks: the owner says which.
        phone("wlan0", HOME, "ap0", "192.168.43.1");
        press("lan");
        check(AlertDialog.last.items.length == 2, "two to choose from");
        AlertDialog.last.choose(1);
        AlertDialog.last.press("Offer in this network");
        settle();
        String hotspot = lan.replace(HOME, "192.168.43.1");
        check(served().equals(hotspot), "the hotspot: " + served());

        // Typed in.
        for (String[] bad : new String[][]{{"192.168.1", "four numbers"},
                {"8.8.8.8", "private network"}, {"0.0.0.0", "private"},
                {"127.0.0.1", "device itself"}}) {
            AlertDialog.last = null;
            type(bad[0]);
            check(press("custom").contains(bad[1]) &&
                    AlertDialog.last == null, bad[0] + note("custom"));
        }
        for (String elsewhere : new String[]{"192.168.1.99",
                "10.20.30.40"}) {
            phone("wlan0", HOME, "rmnet0", "10.20.30.40");
            type(elsewhere);
            press("custom");
            AlertDialog.last.press("Offer in this network");
            settle();
            check(note("custom").contains("Realm Network Settings") &&
                    served().equals(hotspot), elsewhere + note("custom"));
        }
        type(" " + HOME + " ");
        press("custom");
        AlertDialog.last.press("Offer in this network");
        settle();
        check(served().equals(lan) && settings().networkMode().equals(
                "custom") && shown("mode").equals("Custom IP address"),
                "typed: " + note("custom"));

        // The database refuses once: all stays, and it is said.
        ServicePersistenceSelfTest.write("realm-fails", "once");
        String failed = press("local");
        check(failed.contains("former address is kept") &&
                failed.contains("SERVER_NOT_READY") && served().equals(lan) &&
                settings().networkMode().equals("custom") &&
                !PortSync.hasPending(layout), "taken back: " + failed);
        // It refuses that as well: finished at the next try.
        ServicePersistenceSelfTest.write("realm-fails", "always");
        failed = press("local");
        check(failed.contains("stopped half way") && PortSync.hasPending(
                layout) && !settings().thisDeviceOnly(), failed);
        Files.delete(new File(Context.nativeDir, "realm-fails").toPath());
        type(HOME);
        press("custom");
        AlertDialog.last.press("Offer in this network");
        settle();
        check(served().equals(lan) && !PortSync.hasPending(layout),
                "put back: " + note("custom") + served());

        // Another address in the realm list: seen when asked, and corrected.
        ServicePersistenceSelfTest.write("realm", "8085 10.9.9.9\n");
        tap(tab("networkScreen"), "Check the realm list");
        settle();
        check(shown("realm").contains("10.9.9.9, port 8085") &&
                shown("warning").contains("does not match"), "asked: " +
                shown("realm") + shown("warning"));
        for (String[] odd : new String[][]{
                {"8086 " + HOME, HOME + ", port 8086"},
                {"8085 " + HOME + " 10.9.9.9", HOME + " and 10.9.9.9, port"},
                {"8085 10.9.9.9 " + HOME, "10.9.9.9 and " + HOME}}) {
            ServicePersistenceSelfTest.write("realm", odd[0] + "\n");
            tap(tab("networkScreen"), "Check the realm list");
            settle();
            check(shown("realm").contains(odd[1]) && shown("warning")
                    .contains("does not match"), "only one of them: " +
                    shown("realm") + shown("warning"));
        }
        ServicePersistenceSelfTest.write("realm", "8085 " + HOME + "\n");
        tap(tab("networkScreen"), "Check the realm list");
        settle();
        check(shown("warning").isEmpty(), "as it should be");
        ServicePersistenceSelfTest.write("realm", "8085 10.9.9.9\n");
        type(HOME);
        press("custom");
        AlertDialog.last.press("Offer in this network");
        settle();
        check(served().equals(lan), "corrected: " + served());

        // The address is no secret, but is not passed on either.
        check(!settings().diagnosticsSummary().contains(HOME), "diagnostics");

        // Ports changed meanwhile keep it, and one tap ends it.
        check(press("local").contains("Only this device"), note("local"));
        check(served().equals(before) && settings().thisDeviceOnly() &&
                !new String(Files.readAllBytes(layout.settingsFile()),
                        StandardCharsets.UTF_8).contains("network"),
                "as at the beginning: " + served());
        check(shownRealm().equals("Local realm") && readiness("pass", proof)
                .endsWith("\nloopback_only_ports: ready"), "this device");
        check(shown("mode").equals("This device only") && ((TextView) get(
                "connectionScopeView")).getText().toString().contains(
                "no other device"), "shown");
        check(Activity.started.isEmpty(), "nothing was ever started");

        // Without the files of the first setup there is nothing to change.
        Files.delete(layout.configDir().resolve("worldserver.conf"));
        press("lan");
        AlertDialog.last.press("Offer in this network");
        settle();
        check(note("lan").contains("Finish the first setup") &&
                settings().thisDeviceOnly(), note("lan"));
        System.out.println("NETWORK_SETTINGS_SELF_TEST_PASS");
        System.exit(0);
    }

    private static String shownRealm() throws Exception {
        return ((TextView) get("realmScopeView")).getText().toString();
    }

    /** What Diagnostics makes of the helper's answer about the ports. */
    private static String readiness(String status, String detail)
            throws Exception {
        Method format = MainActivity.class.getDeclaredMethod(
                "formatReadiness", String.class);
        format.setAccessible(true);
        return (String) format.invoke(ConfigEditorSelfTest.screen,
                "{\"ready\": true, \"items\": [{\"id\": " +
                "\"mmap_coverage\", \"status\": \"pass\", \"code\": " +
                "\"OK\"}, {\"id\": \"loopback_only_ports\", \"status\": " +
                "\"" + status + "\", \"code\": \"" + ("pass".equals(status) ?
                "OK" : "LISTENER_PROOF_REJECTED") + "\", \"detail\": \"" +
                detail + "\"}]}");
    }

    /** What this phone's interfaces have from now on. */
    private static void phone(String... pairs) {
        LocalNetwork.Found[] all = new LocalNetwork.Found[
                pairs.length / 2 + 1];
        all[0] = new LocalNetwork.Found("127.0.0.1", "lo", false);
        for (int i = 0; i < pairs.length; i += 2) {
            all[i / 2 + 1] = new LocalNetwork.Found(pairs[i + 1], pairs[i],
                    !pairs[i].startsWith("rmnet"));
        }
        NetworkSettings.addresses = () -> Arrays.asList(all);
    }

    /** Every place that names the address, without the login. */
    private static String served() throws Exception {
        StringBuilder out = new StringBuilder();
        for (Path file : new Path[]{
                layout.configDir().resolve("authserver.conf"),
                layout.configDir().resolve("worldserver.conf"),
                new File(Context.nativeDir, "realm").toPath()}) {
            for (String line : Files.readAllLines(file)) {
                if (!line.startsWith("MySQL")) {
                    out.append(line).append('\n');
                }
            }
        }
        String bind = "";
        if (Files.exists(layout.backendConfig())) {
            for (String line : Files.readAllLines(layout.backendConfig())) {
                bind = line.startsWith("bind_address=") ?
                        line.substring(13) : bind;
            }
        }
        // The helper's file names it only if it is another device's, too.
        String address = settings().networkAddress();
        check(bind.isEmpty() ? address.equals("127.0.0.1") :
                bind.equals(address), "helper " + bind + " " + address);
        return out + address;
    }

    private static CompanionSettings settings() throws Exception {
        return CompanionSettings.load(layout);
    }

    private static Object part(String name) throws Exception {
        Field field = NetworkSettings.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(get("networkSettings"));
    }

    private static String shown(String name) throws Exception {
        View view = (View) part(name);
        return ((TextView) view).getText().toString();
    }

    private static void type(String text) throws Exception {
        ((EditText) part("input")).setText(text);
    }

    private static String press(String name) throws Exception {
        ((Button) part(name)).performClick();
        settle();
        return note(name);
    }

    private static String note(String name) throws Exception {
        return ConfigEditorSelfTest.note((Button) part(name));
    }
}
