package org.loa.companion;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import org.loa.companion.core.CharacterTransfer;
import org.loa.companion.core.CompanionLayout;

import static org.loa.companion.ConfigEditorSelfTest.check;
import static org.loa.companion.ConfigEditorSelfTest.get;
import static org.loa.companion.ConfigEditorSelfTest.settle;
import static org.loa.companion.ConfigEditorSelfTest.tap;
import static org.loa.companion.ConfigEditorSelfTest.texts;
import static org.loa.companion.ConfigEditorSelfTest.where;

/**
 * Character Management with the real screen on the stubs of the app check: what
 * is shown before anything is changed, that only the confirmed is done and only
 * once, and what is said if a file, a place or the end of an import is lost.
 */
public final class CharacterPageSelfTest {
    private static final byte[] FILE = "a file with a character\n".getBytes(
            StandardCharsets.UTF_8);
    private static final byte[] SAVED = "the character as a file\n".getBytes(
            StandardCharsets.UTF_8);
    private static final String LOOK = " race=1 class=8 gender=1 level=85";
    private static final String CONTENTS = " items=8 stored=2 pets=3 " +
            "spells=6 skills=1 quests=1 quests_done=2 achievements=3 " +
            "reputations=1 currencies=1\n";
    private static final String NOTES = "COMPANION_CHARACTER_OMITTED " +
            "reason=unknown entry=70 stacks=1 count=2 worn=0 stored=0 " +
            "holds=0 enchanted=1 transmogrified=1 reforged=0 upgraded=0 " +
            "written=0 wrapped=0 sets=0\nCOMPANION_CHARACTER_NOTE " +
            "code=ITEMS_UNKNOWN count=1\nCOMPANION_CHARACTER_NOTE " +
            "code=PARTS_NOT_IN_FILE count=1\n";
    /** None of them may get into the notes of a task. */
    private static final String[] PRIVATE = {"Oldname", "Newname", "Resident",
            "Keeper", "FIRST", "SECOND"};

    private static MainActivity screen;
    private static CompanionLayout layout;
    private static Path libs;

    public static void main(String[] args) throws Exception {
        ServicePersistenceSelfTest.prepare(new File(args[0]));
        layout = new CompanionLayout(Context.files.toPath());
        libs = new File(Context.nativeDir).toPath();
        write("libmariadbd.so", "#!/bin/sh\nexit 1\n");
        write("libcompanion_db.so", "#!/bin/sh\ncd '" + libs + "'\n" +
                "command=$1\ncase $1 in character-*) ;; *) exit 1;; esac\n" +
                "echo \"$*\" >> asked\n" +
                "while [ -f wait-$command ]; do sleep 0.02; done\n" +
                "for a; do [ \"$last\" = --output ] && cat saved > \"$a\"; " +
                "last=$a; done\n[ -f problem ] && { echo " +
                "COMPANION_CHARACTER_FAIL code=$(cat problem) >&2; " +
                "exit $(cat code); }\ncat $command\n");
        for (String name : new String[]{"libmariadbd.so",
                "libcompanion_db.so"}) {
            Files.setPosixFilePermissions(libs.resolve(name),
                    PosixFilePermissions.fromString("rwx------"));
        }
        write("asked", "");
        write("code", "1");
        Files.write(libs.resolve("saved"), SAVED);
        String preview = "COMPANION_CHARACTER_PREVIEW name_hex=";
        write("character-inspect", "COMPANION_CHARACTER_SOURCE format=pdump " +
                "sha256=" + sha(FILE) + " bytes=" + FILE.length + " rows=7 " +
                "plan=" + sha(SAVED) + "\n" + preview + hex("Oldname") + LOOK +
                CONTENTS + NOTES + "COMPANION_CHARACTER_NAME state=free\n" +
                account(1, "FIRST", "none") + account(2, "SECOND", "none") +
                account(3, "FULL", "CHARACTER_ACCOUNT_FULL") +
                "COMPANION_CHARACTER_INSPECT_OK\n");
        write("character-import", preview + hex("Newname") + LOOK + CONTENTS +
                NOTES + "COMPANION_CHARACTER_IMPORT_OK guid=22 account=2 " +
                "rows=9\n");
        write("character-list", account(1, "FIRST", "none") +
                account(2, "SECOND", "none") + "COMPANION_CHARACTER_ENTRY " +
                "guid=21 account=2" + LOOK + " name_hex=" + hex("Resident") +
                "\nCOMPANION_CHARACTER_LIST_OK\n");
        write("character-export", preview + hex("Resident") + LOOK + CONTENTS +
                "COMPANION_CHARACTER_NOTE code=MAIL_LEFT_OUT count=1\n" +
                "COMPANION_CHARACTER_EXPORT_OK sha256=" + sha(SAVED) +
                " bytes=" + SAVED.length + "\n");
        screen(null);
        settle();

        // Before the first setup there is nothing to look at.
        screen.showSubscreen("characters");
        settle();
        Activity.requested = 0;
        press("Import Character");
        check(Activity.requested == 0 && note().contains(
                "Set up this device first"), "no database: " + note());
        Files.createDirectories(layout.dbDataDir().resolve("mysql"));
        Files.write(layout.dbDataDir().resolve(".loa-init-complete"),
                "format=loa-db-init/v1\nengine_version=11.8.10-MariaDB\n"
                        .getBytes(StandardCharsets.UTF_8));
        for (String name : new String[]{"mariadb.cnf", "db-credentials"}) {
            Files.write(layout.configDir().resolve(name), new byte[]{'x'});
        }
        screen(null);
        settle();

        navigation();
        importing();
        refusals();
        newScreens();
        uncertain();
        exporting();
        badPlaces();
        System.out.println("CHARACTER_PAGE_SELF_TEST_PASS");
        System.exit(0);
    }

    private static void navigation() throws Exception {
        for (int from : new int[]{3, 1}) {
            ConfigEditorSelfTest.showTab(from);
            tap(tab("tabScreens", from), "Character Management");
            settle();
            check("characters".equals(where()) && get("activeTab").equals(
                    from), "opened from " + from);
            screen.handleBack();
            check(where().isEmpty() && get("activeTab").equals(from),
                    "back to " + from);
        }
        screen.showSubscreen("characters");
        settle();
        check(!shown("importCard") && !shown("exportCard") && !shown(
                "openCard") && !shown("resultCard") && !shown("stopButton"),
                "nothing yet: " + all());

        // With the server running nobody is even asked for a file.
        active(true);
        page("tick");
        check(all().contains("The server is running. Stop it on Home first"),
                "running: " + all());
        for (String button : new String[]{"Import Character",
                "Export Character"}) {
            Activity.requested = 0;
            press(button);
            check(Activity.requested == 0 && note().contains(
                    "Stop the server on Home first") && calls().isEmpty(),
                    button + " while it runs: " + note());
        }
        active(false);
        page("tick");
        check(all().contains("The server is stopped"), "stopped: " + all());
    }

    private static void importing() throws Exception {
        press("Import Character");
        check(Activity.requested == CharacterPage.REQUEST_OPEN && "*/*".equals(
                Activity.asked.texts.get("type")), "asked for a file");
        screen.onActivityResult(CharacterPage.REQUEST_OPEN, 0, null);
        check(note().contains("nothing was changed") && calls().isEmpty(),
                "none chosen: " + note());

        // All that matters is on the page before anything can be confirmed.
        pick(FILE);
        String told = all();
        for (String part : new String[]{"Oldname", "Level 85 Human Mage",
                "8 items", "3 combat pets", "Character dump of a server",
                "Fits this server: yes, but not with all items",
                "Item number 70: 2 pieces, not known to this server; with " +
                        "enchantments or gems; with a changed look.",
                "counters of quest objectives", "Its own name is free"}) {
            check(told.contains(part), "not told: " + part + " in " + told);
        }
        check(name().equals("Oldname") && calls().equals("character-inspect"),
                "only looked at: " + calls());

        // No account, an impossible one, no name.
        tap(body(), "Import this character");
        check(note().contains("Choose the account first") &&
                AlertDialog.last == null, "no account: " + note());
        tap(body(), "Choose the account");
        check(AlertDialog.last.items.length == 3 && AlertDialog.last.items[2]
                .toString().equals("FULL, 1 character (not possible)"),
                "accounts: " + Arrays.toString(AlertDialog.last.items));
        AlertDialog.last.choose(2);
        check(note().contains("as many characters as this server allows") &&
                all().contains("Choose the account"), "full: " + note());
        tap(body(), "Choose the account");
        AlertDialog.last.choose(1);
        check(all().contains("Account: SECOND"), "chosen: " + all());
        for (String odd : new String[]{"", "x", "Two words", "N4me"}) {
            name(odd);
            tap(body(), "Import this character");
            check(note().startsWith("A name has 2 to 12 letters") &&
                    AlertDialog.last == null, odd + ": " + note());
        }

        // Asked once more; no is no.
        name("Newname");
        tap(body(), "Import this character");
        String question = String.valueOf(AlertDialog.last.message);
        check(question.contains("Newname (in the file: Oldname)") &&
                question.contains("Into the account SECOND") &&
                question.contains("Items do not come along"),
                "question: " + question);
        AlertDialog asked = AlertDialog.last;
        asked.press("Cancel");
        settle();
        check(calls().isEmpty(), "not confirmed: " + calls());

        // Another file since the question: the old yes means nothing.
        tap(body(), "Import this character");
        asked = AlertDialog.last;
        pick(FILE);
        calls();
        asked.press("Import");
        settle();
        check(calls().isEmpty() && note().contains(
                "CHARACTER_SOURCE_CHANGED"), "an old yes: " + note());

        // Taken meanwhile: a free one is offered, nothing else is lost.
        pick(FILE);
        choose(1);
        name("Newname");
        problem("CHARACTER_NAME_TAKEN detail=suggestion_hex=" +
                hex("Newnamea"), 1);
        confirm();
        check(name().equals("Newnamea") && all().contains("Another " +
                "character here is called Newname. A free one is suggested") &&
                all().contains("Account: SECOND") && note().contains(
                "Nothing was changed"), "taken: " + note() + all());
        problem(null, 0);

        // Confirmed: exactly this file, this result, this account and name.
        calls();
        name("Newname");
        tap(body(), "Import this character");
        asked = AlertDialog.last;
        asked.press("Import");
        settle();
        check(calls().equals("character-import") && lastCall.contains(
                "--sha256 " + sha(FILE) + " --plan " + sha(SAVED) +
                " --account 2 --name-hex " + hex("Newname")), "asked for: " +
                lastCall);
        check(all().contains("Imported: Level 85 Human Mage, now in the " +
                "account SECOND as Newname") && !shown("importCard") &&
                note().equals("The character is imported."), "done: " + all());
        // The same yes a second time.
        asked.press("Import");
        settle();
        check(calls().isEmpty(), "twice: " + calls());
        check(!Files.exists(CharacterTransfer.dir(layout).resolve("picked")),
                "the copy is gone");
    }

    private static void refusals() throws Exception {
        problem("CHARACTER_ROW_BROKEN detail=line=7", 1);
        pick(FILE);
        check(!shown("importCard") && note().contains("damaged or was " +
                "changed by hand") && !Files.exists(CharacterTransfer.dir(
                layout).resolve("picked")), "damaged: " + note());
        problem(null, 0);

        // The file cannot be opened, or is stopped while it is read.
        ContentResolver.sources.put("content://none", () -> null);
        answer(CharacterPage.REQUEST_OPEN, "content://none");
        settle();
        check(note().contains("CHARACTER_READ_FAILED"), "none: " + note());
        CountDownLatch begun = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        ContentResolver.sources.put("content://slow", () -> new InputStream() {
            @Override
            public int read() throws IOException {
                begun.countDown();                  // and never an answer
                try {
                    closed.await();
                } catch (InterruptedException ignored) {
                }
                throw new IOException("closed");
            }

            @Override
            public void close() {
                closed.countDown();
            }
        });
        calls();
        answer(CharacterPage.REQUEST_OPEN, "content://slow");
        begun.await();
        check(shown("stopButton") && all().contains("Working"), "reading");
        // Meanwhile nothing else begins, whatever is tapped.
        for (String other : new String[]{"exportButton", "importButton"}) {
            check(!((Button) part(other)).isEnabled(), other + " is off");
            Activity.requested = 0;
            ((Button) part(other)).performClick();
            check(Activity.requested == 0, other + " beside a task");
        }
        tap(body(), "Cancel reading");
        settle();
        check(note().contains("CHARACTER_CANCELLED") && calls().isEmpty() &&
                !shown("importCard") && !shown("stopButton"),
                "stopped: " + note());

        // Reasons to look at the file again, and those to choose another
        // account.
        pick(FILE);
        choose(1);
        problem("CHARACTER_PLAN_CHANGED", 1);
        confirm();
        check(!shown("importCard") && note().contains("look at the new " +
                "preview"), "another result: " + note());
        problem(null, 0);
        pick(FILE);
        choose(1);
        problem("CHARACTER_ACCOUNT_FULL", 1);
        confirm();
        check(shown("importCard") && all().contains("Choose the account"),
                "full since: " + all());
        problem(null, 0);
        tap((View) part("importCard"), "Cancel");
        settle();
        check(!shown("importCard") && !Files.exists(CharacterTransfer.dir(
                layout).resolve("picked")), "cancelled");

        // The server was started somewhere else meanwhile.
        pick(FILE);
        choose(1);
        calls();
        Files.copy(libs.resolve("running"), libs.resolve("status"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        confirm();
        check(calls().isEmpty() && !note().contains("imported"),
                "the server itself says that it runs: " + note());
        Files.copy(libs.resolve("stopped"), libs.resolve("status"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        tap((View) part("importCard"), "Cancel");
        settle();
    }

    private static void newScreens() throws Exception {
        // The picker answers to a screen that did not ask.
        press("Import Character");
        recreate();
        pick(FILE);
        check("characters".equals(where()) && shown("importCard"),
                "a file for a new screen: " + all());
        // What was chosen and typed is still there on the next one.
        choose(1);
        name("Keeper");
        recreate();
        check(name().equals("Keeper") && all().contains("Account: SECOND"),
                "kept: " + name());
        // A task that began on the old screen ends on the new one.
        calls();
        write("wait-character-import", "");
        tap(body(), "Import this character");
        AlertDialog.last.press("Import");
        waitFor("character-import");
        MainActivity old = screen;
        recreate(false);
        check(all().contains("Working") && !((Button) part("applyButton"))
                .isEnabled(), "still at work: " + all());
        tap((View) part("importCard"), "Cancel");
        check(note().contains("cannot be stopped halfway"), "" + note());
        Files.delete(libs.resolve("wait-character-import"));
        ConfigEditorSelfTest.screen = old;
        settle();
        ConfigEditorSelfTest.screen = screen;
        check(all().contains("in the account SECOND as Keeper") &&
                !shown("importCard") && calls().equals("character-import"),
                "told on the new screen: " + all());
    }

    private static void uncertain() throws Exception {
        for (boolean there : new boolean[]{true, false}) {
            pick(FILE);
            choose(1);
            name(there ? "resident" : "Newname");
            problem("X", 139);                      // it has just gone
            confirm();
            problem(null, 0);
            check(shown("openCard") && !shown("importCard") && note().contains(
                    "completely or not at all"), "unknown: " + note() + all());
            // Nothing is imported before it is known, also after a restart.
            if (there) {
                forget();
                screen(null);
                screen.showSubscreen("characters");
                settle();
                check(shown("openCard"), "after a restart: " + all());
                forget();
                pick(FILE);
                check(shown("openCard") && calls().endsWith(
                        "character-import"), "a late file: " + note());
            }
            calls();
            Activity.requested = 0;
            press("Import Character");
            check(Activity.requested == 0 && note().contains("Check now"),
                    "first look: " + note());
            tap(body(), "Check now");
            settle();
            check(calls().equals("character-list") && !shown("openCard") &&
                    all().contains(there ? "resident is there: the import " +
                            "was complete" : "Newname is not there: nothing " +
                            "was changed"), "looked: " + all());
        }
        press("Import Character");
        check(Activity.requested == CharacterPage.REQUEST_OPEN, "again");
    }

    private static void exporting() throws Exception {
        calls();
        press("Export Character");
        settle();
        // Only one account has characters.
        check(calls().equals("character-list") && all().contains(
                "Account: SECOND"), "listed: " + all());
        ((Button) part("ownerButton")).performClick();
        check(AlertDialog.last.items.length == 1, "no empty accounts");
        AlertDialog.last.choose(0);
        tap(body(), "Choose the character");
        check(AlertDialog.last.items[0].toString().equals("Resident\nLevel " +
                "85 Human Mage"), "" + AlertDialog.last.items[0]);
        check(!shown("saveButton"), "nothing to save yet");
        AlertDialog.last.choose(0);
        settle();
        check(calls().equals("character-export") && all().contains(
                "Not in the file:\n\u2022 1 mail with all that is attached") &&
                shown("saveButton"), "ready: " + all());

        for (int round = 0; round < 3; ++round) {
            if (round > 0) {
                prepareExport();
            }
            String title = place();
            check(title.matches("Resident-20[0-9]{2}-[0-9]{2}-[0-9]{2}\\" +
                    ".pdump") && "application/octet-stream".equals(
                    Activity.asked.texts.get("type")), "name: " + title);
            if (round == 1) {
                recreate();
            } else if (round == 2) {
                ended();                    // the app itself was ended
            }
            ByteArrayOutputStream file = document("content://out" + round);
            answer(CharacterPage.REQUEST_SAVE, "content://out" + round);
            settle();
            check(Arrays.equals(file.toByteArray(), SAVED) && all().contains(
                    " is saved, ") && all().contains("read back from its " +
                    "place: complete and unchanged") && !shown("exportCard") &&
                    !Files.exists(CharacterTransfer.dir(layout).resolve(
                            "export.pdump")), round + ": " + all());
            // The same answer again: nobody knows for what.
            ByteArrayOutputStream twice = document("content://twice");
            answer(CharacterPage.REQUEST_SAVE, "content://twice");
            settle();
            check(twice.size() == 0 && note().contains("no longer known " +
                    "which character"), "twice: " + note());
        }
    }

    private static void badPlaces() throws Exception {
        // Full, also if that is only said at the end; or not what was written.
        OutputStream full = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("No space left on device");
            }
        };
        OutputStream late = new ByteArrayOutputStream() {
            @Override
            public void close() throws IOException {
                throw new IOException("No space left on device");
            }
        };
        prepareExport();
        for (int i = 0; i < 4; ++i) {
            String uri = "content://bad" + i;
            place();
            ContentResolver.documents.put(uri, i == 0 ? full : i == 1 ? late :
                    new ByteArrayOutputStream());
            if (i > 1) {
                byte[] other = SAVED.clone();
                other[0] ^= 1;
                ContentResolver.sources.put(uri, i == 2 ? () -> null :
                        () -> new ByteArrayInputStream(other));
            }
            if (i % 2 == 0) {
                DocumentsContract.removable.add(uri);
            }
            answer(CharacterPage.REQUEST_SAVE, uri);
            settle();
            check(all().contains("The character is not saved. " + (i % 2 == 0 ?
                    "The incomplete file was removed again." :
                    "An incomplete file may be left at the chosen place")) &&
                    !all().contains(" is saved, ") && shown("saveButton") &&
                    DocumentsContract.removed.contains(uri) && note().contains(
                    i < 2 ? "CHARACTER_SAVE_FAILED" :
                            "CHARACTER_SAVE_DIFFERENT"), i + ": " + all() +
                    note());
        }
        // Not even opened: what is there may be somebody's older file.
        place();
        DocumentsContract.removed.clear();
        answer(CharacterPage.REQUEST_SAVE, "content://closed");
        settle();
        check(DocumentsContract.removed.isEmpty() && note().contains(
                "CHARACTER_SAVE_FAILED"), "left alone: " + note());

        // None chosen, then a place that works.
        place();
        screen.onActivityResult(CharacterPage.REQUEST_SAVE, 0, null);
        check(note().contains("nothing was saved") && shown("saveButton"),
                "none: " + note());
        // An answer for a file that has been replaced since.
        place();
        Path info = CharacterTransfer.dir(layout).resolve("export.info");
        byte[] before = Files.readAllBytes(info);
        Files.write(info, new String(before, StandardCharsets.UTF_8).replace(
                sha(SAVED), sha(FILE)).getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream wrong = document("content://wrong");
        answer(CharacterPage.REQUEST_SAVE, "content://wrong");
        settle();
        check(wrong.size() == 0 && note().contains("CHARACTER_EXPORT_GONE"),
                "another one: " + note());
        Files.write(info, before);
        place();
        ByteArrayOutputStream good = document("content://good");
        answer(CharacterPage.REQUEST_SAVE, "content://good");
        settle();
        check(Arrays.equals(good.toByteArray(), SAVED), "at last: " + note());

        // What was kept by the system is not what the app has kept.
        for (String odd : new String[]{"../x", "", null, sha(FILE)}) {
            forget();
            Bundle state = new Bundle();
            state.putString("screen", "sub:characters");
            state.putString("character_export", odd);
            screen(state);
            ByteArrayOutputStream file = document("content://odd");
            answer(CharacterPage.REQUEST_SAVE, "content://odd");
            settle();
            check(file.size() == 0, odd + ": " + note());
        }
    }

    // ------------------------------------------------------------------------

    private static String lastCall = "";

    /** The commands since the last look. */
    private static String calls() throws Exception {
        List<String> lines = Files.readAllLines(libs.resolve("asked"));
        write("asked", "");
        StringBuilder out = new StringBuilder();
        for (String line : lines) {
            out.append(out.length() == 0 ? "" : " ").append(line.split(" ")[0]);
            lastCall = line;
        }
        return out.toString();
    }

    private static void waitFor(String command) throws Exception {
        for (int i = 0; i < 400; ++i) {
            if (new String(Files.readAllBytes(libs.resolve("asked")),
                    StandardCharsets.UTF_8).contains(command)) {
                return;
            }
            Thread.sleep(25L);
        }
        check(false, command + " was not asked");
    }

    private static void pick(byte[] content) throws Exception {
        String uri = "content://file" + System.nanoTime();
        ContentResolver.sources.put(uri, () -> new ByteArrayInputStream(
                content));
        answer(CharacterPage.REQUEST_OPEN, uri);
        settle();
    }

    private static void choose(int account) throws Exception {
        ((Button) part("accountButton")).performClick();
        AlertDialog.last.choose(account);
    }

    private static void confirm() throws Exception {
        tap(body(), "Import this character");
        check(AlertDialog.last != null, "no question: " + note());
        AlertDialog.last.press("Import");
        settle();
    }

    private static void prepareExport() throws Exception {
        press("Export Character");
        settle();
        ((Button) part("entryButton")).performClick();
        AlertDialog.last.choose(0);
        settle();
    }

    private static String place() throws Exception {
        Activity.requested = 0;
        tap(body(), "Save file");
        check(Activity.requested == CharacterPage.REQUEST_SAVE, "a place: " +
                note());
        return Activity.asked.texts.get(Intent.EXTRA_TITLE);
    }

    private static void answer(int code, String uri) {
        screen.onActivityResult(code, Activity.RESULT_OK,
                new Intent().setData(Uri.parse(uri)));
    }

    private static ByteArrayOutputStream document(String uri) {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        ContentResolver.documents.put(uri, file);
        return file;
    }

    private static void problem(String code, int exit) throws Exception {
        if (code == null) {
            Files.deleteIfExists(libs.resolve("problem"));
        } else {
            write("problem", code);
            write("code", Integer.toString(exit));
        }
    }

    private static void screen(Bundle state) throws Exception {
        screen = new MainActivity();
        ConfigEditorSelfTest.screen = screen;
        screen.onCreate(state);
        Field shown = MainActivity.class.getDeclaredField("batteryGuideShown");
        shown.setAccessible(true);
        shown.set(screen, true);
        if (state == null) {
            screen.onResume();
        }
    }

    private static void recreate() throws Exception {
        recreate(true);
        settle();
    }

    private static void recreate(boolean quiet) throws Exception {
        Bundle state = new Bundle();
        screen.onPause();
        screen.onSaveInstanceState(state);
        screen.onDestroy();
        screen(state);
        if (quiet) {
            settle();
        }
    }

    /** The app is gone; only the state kept by the system comes back. */
    private static void ended() throws Exception {
        Bundle state = new Bundle();
        screen.onPause();
        screen.onSaveInstanceState(state);
        screen.onDestroy();
        forget();
        screen(state);
        settle();
    }

    private static void forget() throws Exception {
        Field field = CharacterPage.class.getDeclaredField("SHARED");
        field.setAccessible(true);
        Object shared = field.get(null);
        for (String name : new String[]{"dropImport", "dropExport"}) {
            Method method = shared.getClass().getDeclaredMethod(name);
            method.setAccessible(true);
            method.invoke(shared);
        }
        for (String name : new String[]{"open", "saving", "result"}) {
            Field one = shared.getClass().getDeclaredField(name);
            one.setAccessible(true);
            one.set(shared, "open".equals(name) ? null : "");
        }
    }

    private static Object part(String name) throws Exception {
        Field field = CharacterPage.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(get("characterPage"));
    }

    private static void page(String method) throws Exception {
        CharacterPage.class.getDeclaredMethod(method).invoke(get(
                "characterPage"));
    }

    private static boolean shown(String name) throws Exception {
        return ((View) part(name)).getVisibility() == View.VISIBLE;
    }

    private static String name() throws Exception {
        return ((EditText) part("nameInput")).getText().toString();
    }

    private static void name(String text) throws Exception {
        ((EditText) part("nameInput")).setText(text);
    }

    private static View body() throws Exception {
        return ConfigEditorSelfTest.tab("characterScreen");
    }

    private static View tab(String name, int index) throws Exception {
        return ((android.widget.ScrollView[]) get(name))[index].child;
    }

    /** What can be seen on the page. */
    private static String all() throws Exception {
        StringBuilder out = new StringBuilder();
        for (View part : ((android.widget.LinearLayout) body()).added) {
            if (part.getVisibility() == View.VISIBLE) {
                out.append(texts(part));
            }
        }
        return out.toString();
    }

    private static void press(String label) throws Exception {
        tap(body(), label);
    }

    /** The last answer; it may end up in the diagnostics. */
    private static String note() throws Exception {
        Button last = (Button) get("lastControl");
        String text = ((java.util.Map<?, ?>) get("actionSlots")).containsKey(
                last) ? ConfigEditorSelfTest.note(last) : "";
        String output = String.valueOf(((TextView) get("outputView"))
                .getText());
        for (String name : PRIVATE) {
            check(!text.contains(name) && !output.contains(name),
                    "a name in the notes: " + text + " / " + output);
        }
        return text;
    }

    private static void active(boolean on) throws Exception {
        Field field = GameServerService.class.getDeclaredField(
                "serviceActive");
        field.setAccessible(true);
        field.set(null, on);
    }

    private static String account(int id, String name, String blocked) {
        return "COMPANION_CHARACTER_ACCOUNT id=" + id + " name_hex=" +
                hex(name) + " characters=1 blocked=" + blocked + "\n";
    }

    private static void write(String name, String text) throws Exception {
        Files.write(libs.resolve(name), text.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha(byte[] content) throws Exception {
        return hexOf(MessageDigest.getInstance("SHA-256").digest(content));
    }

    private static String hexOf(byte[] bytes) {
        return String.format("%0" + bytes.length * 2 + "x", new BigInteger(1,
                bytes));
    }

    private static String hex(String text) {
        return hexOf(text.getBytes(StandardCharsets.UTF_8)).toUpperCase();
    }
}
