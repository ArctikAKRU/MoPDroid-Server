package org.loa.companion;

import android.content.Context;
import android.widget.Button;
import android.widget.TextView;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;

import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.CompanionSettings;

import static org.loa.companion.ConfigEditorSelfTest.check;
import static org.loa.companion.ConfigEditorSelfTest.get;
import static org.loa.companion.ConfigEditorSelfTest.settle;
import static org.loa.companion.ConfigEditorSelfTest.tab;
import static org.loa.companion.ConfigEditorSelfTest.tap;
import static org.loa.companion.ConfigEditorSelfTest.texts;
import static org.loa.companion.ConfigEditorSelfTest.where;

/**
 * Database Access, with the real screen on the stubs of the app check: what is
 * checked, what is not, and that no login ever gets onto it.
 */
public final class DatabasePageSelfTest {
    private static final String[] SECRETS = {"loa_secret_user",
            "SecretAppPassword77", "SecretRootPassword88"};

    public static void main(String[] args) throws Exception {
        ServicePersistenceSelfTest.prepare(new File(args[0]));
        CompanionLayout layout = new CompanionLayout(Context.files.toPath());
        Path config = layout.configDir().resolve("mariadb.cnf");
        Files.deleteIfExists(config);
        script("libcompanion_db.so", "#!/bin/sh\ncd '" + Context.nativeDir +
                "'\necho $1 >> db-calls\n[ -f db-answer ] || { echo " +
                "COMPANION_DB_ACCESS_FAIL code=DB_NOT_RUNNING >&2; exit 1; }" +
                "\ncat db-answer\n");
        script("libmariadb_cli.so", "#!/bin/sh\nexit 1\n");
        ConfigEditorSelfTest.open();
        ConfigEditorSelfTest.showTab(3);

        // Before the first setup.
        tap(tab("advancedScreen"), "Database Access");
        settle();
        check("database".equals(where()), "the screen");
        check(shown("answer").equals("No database yet") &&
                shown("checked").contains("finish the first setup"),
                "without a database: " + all());

        // Set up and stopped: told as set up, not as checked.
        Files.write(config, ("[mysqld]\nskip-networking\nport=3306\n" +
                "bind-address=127.0.0.1\n").getBytes(
                        StandardCharsets.UTF_8));
        Files.write(layout.configDir().resolve("db-credentials"), ("DB_USER=" +
                SECRETS[0] + "\nDB_PASSWORD=" + SECRETS[1] +
                "\nDB_ROOT_PASSWORD=" + SECRETS[2] + "\n").getBytes(
                        StandardCharsets.UTF_8));
        String said = press();
        check(shown("answer").equals("No, by its configuration") &&
                shown("checked").startsWith("Not checked: the server is " +
                "stopped") && shown("details").contains(
                "Engine: not checked") && said.contains("Start the server"),
                "stopped: " + all());
        check(!Files.exists(new File(Context.nativeDir, "db-calls").toPath()),
                "a stopped database is not started for this");

        // Running, in both network modes.
        active(true);
        answers("version=11.8.10-MariaDB-log networking=off port=0 " +
                "login=mysql_native_password");
        for (String address : new String[]{"127.0.0.1", "192.168.1.20"}) {
            (address.startsWith("127") ? CompanionSettings.defaults() :
                    CompanionSettings.defaults().withNetwork("lan", address))
                    .save(layout.settingsFile());
            said = press();
            check(shown("answer").equals("No") && shown("checked").matches(
                    "Checked on the running database at .*[0-9].*\\.") &&
                    shown("details").contains("Engine: MariaDB 11.8.10\n") &&
                    shown("details").contains("Host and port: none\n") &&
                    shown("details").contains("Login: by password\n") &&
                    said.contains("no other app can connect"),
                    address + ": " + all());
            check(!all().contains("3306") && !all().contains(address),
                    "no address or port that could be tried");
        }

        // Opened again while the app is busy: the older answer is gone.
        CountDownLatch busy = new CountDownLatch(1);
        ((ExecutorService) get("executor")).submit(() -> {
            busy.await();
            return null;
        });
        ConfigEditorSelfTest.screen.showSubscreen("database");
        check(shown("answer").equals("Not checked yet") &&
                shown("reason").isEmpty() && shown("details").isEmpty() &&
                !all().contains("running database"), "stale: " + all());
        busy.countDown();
        settle();
        check(shown("answer").equals("No") && shown("checked").startsWith(
                "Checked on the running database"), "asked: " + all());

        // No answer, or one that is not understood: never a checked "No".
        Files.delete(new File(Context.nativeDir, "db-answer").toPath());
        said = press();
        check(!shown("answer").equals("No") && shown("checked").contains(
                "Could not be checked. The database did not answer"),
                "no answer: " + all());
        for (String odd : new String[]{"version=1 networking=off port=0",
                "version=1 networking=maybe port=0 login=other",
                "version=1 networking=off port=0 login=other password=x"}) {
            answers(odd);
            said = press();
            check(!shown("answer").equals("No") && shown("checked")
                    .startsWith("Could not be checked") &&
                    !(all() + said).contains("password=x"), odd + ": " + all());
        }

        // A database that is open after all is not called closed.
        for (String open : new String[]{"networking=on port=3306",
                "networking=off port=3306", "networking=on port=0"}) {
            answers("version=11.8.10-MariaDB " + open + " login=other");
            said = press();
            check(shown("answer").equals("Not as this app set it up") &&
                    shown("reason").contains("Stop the server") &&
                    shown("details").contains("unexpected, not for use") &&
                    !(all() + said).contains("3306"), open + ": " + all());
        }
        // The folder of the app cannot be read: said, not checked for ever.
        File files = Context.files;
        Context.files = new File(files, "db-calls-no-folder\0");
        ConfigEditorSelfTest.screen.showSubscreen("database");
        settle();
        Context.files = files;
        check(shown("answer").equals("Not checked yet") && shown("checked")
                .startsWith("Could not be checked"), "no folder: " + all());

        active(false);
        Files.write(config, "[mysqld]\nport=3306\n".getBytes(
                StandardCharsets.UTF_8));
        ConfigEditorSelfTest.screen.showSubscreen("database");
        settle();
        check(shown("answer").equals("Not as this app set it up") &&
                shown("details").contains("Host and port: not checked"),
                "configured otherwise: " + all());

        // Only the plain line turns the network off, and the last one counts.
        for (String[] line : new String[][]{
                {"skip-networking", "No, by its configuration"},
                {" skip_networking ", "No, by its configuration"},
                {"skip-networking=0", "Not as this app set it up"},
                {"skip-networking\nskip-networking=OFF",
                        "Not as this app set it up"},
                {"#skip-networking", "Not as this app set it up"}}) {
            Files.write(config, ("[mysqld]\n" + line[0] + "\n").getBytes(
                    StandardCharsets.UTF_8));
            press();
            check(shown("answer").equals(line[1]), line[0] + ": " + all());
        }

        // The ways out, and nothing to copy or type.
        tap(tab("databaseScreen"), "Open backups");
        check("backups".equals(where()), "to the backups");
        ConfigEditorSelfTest.screen.showSubscreen("database");
        settle();
        ConfigEditorSelfTest.screen.handleBack();
        check("advanced".equals(where()), "back to Advanced");
        System.out.println("DATABASE_PAGE_SELF_TEST_PASS");
        System.exit(0);
    }

    /** All of the page. No login is on it, whatever happened before. */
    private static String all() throws Exception {
        String text = texts(tab("databaseScreen"));
        for (String secret : SECRETS) {
            check(!text.contains(secret), "a login on the page");
        }
        return text;
    }

    /** Check now, and what the button says below itself. */
    private static String press() throws Exception {
        Button now = (Button) part("now");
        now.performClick();
        settle();
        return ConfigEditorSelfTest.note(now);
    }

    private static void answers(String facts) throws Exception {
        ServicePersistenceSelfTest.write("db-answer",
                "COMPANION_DB_ACCESS " + facts + "\n");
    }

    private static void script(String name, String text) throws Exception {
        ServicePersistenceSelfTest.write(name, text);
        Files.setPosixFilePermissions(new File(Context.nativeDir, name)
                .toPath(), PosixFilePermissions.fromString("rwx------"));
    }

    private static void active(boolean value) throws Exception {
        Field field = GameServerService.class.getDeclaredField(
                "serviceActive");
        field.setAccessible(true);
        field.set(null, value);
    }

    private static Object part(String name) throws Exception {
        Field field = DatabasePage.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(get("databasePage"));
    }

    private static String shown(String name) throws Exception {
        return ((TextView) part(name)).getText().toString();
    }
}
