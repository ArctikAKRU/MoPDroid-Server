package org.loa.companion;

import android.content.Context;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;

import static org.loa.companion.ConfigEditorSelfTest.check;
import static org.loa.companion.ConfigEditorSelfTest.get;
import static org.loa.companion.ConfigEditorSelfTest.settle;
import static org.loa.companion.ConfigEditorSelfTest.texts;

/**
 * Accounts, with the real screen on the stubs of the app check: what the mark
 * "Make this a GM account" sends to the helper, and when it is off again. A
 * script stands for the helper and writes down its arguments.
 */
public final class AccountPageSelfTest {
    private static final String PASSWORD = "Pass word!7";
    private static final String GM = " --role gm";

    public static void main(String[] args) throws Exception {
        ServicePersistenceSelfTest.prepare(new File(args[0]));
        write("libcompanion_db.so", "#!/bin/sh\ncd '" + Context.nativeDir +
                "'\n[ $1 = account-create ] || { echo " +
                "COMPANION_DB_ACCOUNT_COUNT count=1; exit 0; }\n" +
                "echo \"$*\" >> asked\nIFS= read -r word\n" +
                "echo ${#word} >> lengths\n" +
                "[ -f refusal ] && { echo COMPANION_DB_ACCOUNT_FAIL " +
                "code=$(cat refusal) >&2; exit 1; }\nrole=\n" +
                "while [ $# -gt 0 ]; do case $1 in --username) name=$2;; " +
                "--role) role=\" role=$2\";; esac; shift; done\n" +
                "[ -f other-role ] && role=$(cat other-role)\n" +
                "echo \"COMPANION_DB_ACCOUNT_OK username=$name id=7$role\"\n");
        Files.setPosixFilePermissions(file("libcompanion_db.so"),
                PosixFilePermissions.fromString("rwx------"));
        ConfigEditorSelfTest.open();
        ConfigEditorSelfTest.showTab(1);

        // Off at first. A name gives no rights.
        check(!mark().isChecked() && !mark().saved,
                "off at first, and the system does not bring it back");
        check(texts(page()).contains("also if you name it admin") &&
                texts(page()).contains("full administrator rights"),
                "told what it means");
        for (String name : new String[]{"admin", "GM", "Administrator"}) {
            String said = create(name);
            check(!last().contains("--role") && last().endsWith(
                    "--username " + name.toUpperCase()) && said.contains(
                    "Role: player, without GM rights"), name + ": " + last() +
                    " / " + said);
        }

        // On for one account, then off by itself.
        mark().setChecked(true);
        String said = create("Keeper");
        check(last().endsWith("--username KEEPER" + GM) && said.contains(
                "Account KEEPER created") && said.contains("Role: GM"),
                "marked: " + last() + " / " + said);
        check(!mark().isChecked() && password().getText().length() == 0,
                "off again, and the password is gone");
        create("Second");
        check(!last().contains("--role"), "the next one: " + last());

        // Not created: the mark stays as it is seen, and is what is sent.
        write("refusal", "ACCOUNT_EXISTS\n");
        mark().setChecked(true);
        said = create("Keeper");
        check(said.contains("already exists") && said.contains(
                "rights were not changed") && !said.contains("Role: GM") &&
                mark().isChecked(), "a second try: " + said);
        write("refusal", "ACCOUNT_GM_NOT_CREATED\n");
        said = create("Third");
        check(said.contains("no account was created") && last().endsWith(GM),
                "rights not stored: " + said);
        Files.delete(file("refusal"));
        mark().setChecked(false);
        create("Third");
        check(!last().contains("--role"), "taken off by hand: " + last());

        // An answer with another role than the chosen one is no success.
        write("other-role", " role=gm");
        said = create("Fourth");
        check(!said.contains("created (id") && !said.contains("Role:"),
                "rights nobody asked for: " + said);
        write("other-role", "");
        mark().setChecked(true);
        said = create("Fifth");
        check(!said.contains("created (id") && !said.contains("Role:"),
                "rights that are missing: " + said);
        Files.delete(file("other-role"));

        // Refused before the helper is asked.
        int before = asked().size();
        create("bad-name");
        create("");
        name().setText("Sixth");
        password().setText("");
        press();
        check(asked().size() == before, "wrong input asks nobody");

        // Two taps while the app is busy make one account, and what was
        // chosen at the tap counts.
        CountDownLatch busy = new CountDownLatch(1);
        ((ExecutorService) get("executor")).submit(() -> {
            busy.await();
            return null;
        });
        mark().setChecked(true);
        name().setText("Seventh");
        password().setText(PASSWORD);
        button(page()).performClick();
        mark().setChecked(false);
        button(page()).performClick();
        busy.countDown();
        settle();
        check(asked().size() == before + 1 && last().endsWith(
                "--username SEVENTH" + GM), "two taps: " + asked());

        // A new screen begins without it.
        mark().setChecked(true);
        ConfigEditorSelfTest.open();
        check(!mark().isChecked(), "off on a new screen");

        // The password went to the helper's input only.
        for (String length : Files.readAllLines(file("lengths"))) {
            check(length.equals(Integer.toString(PASSWORD.length())),
                    "the whole password: " + length);
        }
        check(!asked().toString().contains(PASSWORD), "not as an argument");
        System.out.println("ACCOUNT_PAGE_SELF_TEST_PASS");
        System.exit(0);
    }

    private static String create(String account) throws Exception {
        name().setText(account);
        password().setText(PASSWORD);
        return press();
    }

    /** Create game account, and what the button says below itself. */
    private static String press() throws Exception {
        Button create = button(page());
        create.performClick();
        settle();
        String said = ConfigEditorSelfTest.note(create);
        check(!said.contains(PASSWORD), "the password is not shown");
        return said;
    }

    private static View page() throws Exception {
        return ((ScrollView[]) get("tabScreens"))[1].child;
    }

    private static Button button(View view) {
        if (view instanceof Button && "Create game account".contentEquals(
                ((Button) view).getText())) {
            return (Button) view;
        }
        if (view instanceof LinearLayout) {
            for (View part : ((LinearLayout) view).added) {
                Button found = button(part);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static CheckBox mark() throws Exception {
        return (CheckBox) get("accountGmCheck");
    }

    private static EditText name() throws Exception {
        return (EditText) get("accountUsernameInput");
    }

    private static EditText password() throws Exception {
        return (EditText) get("accountPasswordInput");
    }

    private static List<String> asked() throws Exception {
        return Files.exists(file("asked")) ? Files.readAllLines(file("asked"),
                StandardCharsets.UTF_8) : new ArrayList<>();
    }

    private static String last() throws Exception {
        List<String> all = asked();
        return all.isEmpty() ? "" : all.get(all.size() - 1);
    }

    private static Path file(String name) {
        return new File(Context.nativeDir, name).toPath();
    }

    private static void write(String name, String text) throws Exception {
        ServicePersistenceSelfTest.write(name, text);
    }
}
