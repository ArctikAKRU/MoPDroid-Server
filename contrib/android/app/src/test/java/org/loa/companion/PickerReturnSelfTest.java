package org.loa.companion;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Button;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.zip.ZipInputStream;

import org.loa.companion.core.ActionNote;
import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.ImportFeedback;
import org.loa.companion.core.ImportSession;
import org.loa.companion.core.SetupState;

import static org.loa.companion.ConfigEditorSelfTest.check;
import static org.loa.companion.ConfigEditorSelfTest.get;
import static org.loa.companion.ConfigEditorSelfTest.settle;

/**
 * Android may end the app while the owner chooses a file or folder in another
 * one. What comes back goes to a new screen, before that is visible, and has
 * to mean what it meant when it was asked for. With the real screen on the
 * stubs of the app check.
 */
public final class PickerReturnSelfTest {
    private static final String UNKNOWN = "It is no longer known which " +
            "backup this file was for";

    private static MainActivity screen;
    private static CompanionLayout layout;

    public static void main(String[] args) throws Exception {
        ServicePersistenceSelfTest.prepare(new File(args[0]));
        layout = new CompanionLayout(Context.files.toPath());
        screen(null);

        // The folder of the game stays that, the one of a server data too.
        for (boolean anew : new boolean[]{false, true}) {
            for (String route : new String[]{SetupState.ROUTE_EXTRACT,
                    SetupState.ROUTE_IMPORT}) {
                boolean generate = SetupState.ROUTE_EXTRACT.equals(route);
                String what = route + (anew ? ", new screen" : "");
                int code = ask(route);
                if (anew) {
                    recreate();
                }
                String uri = "content://" + route + anew;
                String before = String.valueOf(get("lastOriginalSourceUri"));
                answer(code, uri);
                String now = String.valueOf(get("lastOriginalSourceUri"));
                check(now.equals(generate ? uri : before), what + ": " + now);
                ended(what);
                // The same answer once more, and none at all.
                ask(route);
                screen.onActivityResult(code, 0, null);
                check(note().contains("nothing was changed") &&
                        !ImportSession.shared().running(),
                        what + ", cancelled: " + note());
            }
        }

        // Both were open, one after the other: each keeps its meaning.
        int first = ask(SetupState.ROUTE_EXTRACT);
        int second = ask(SetupState.ROUTE_IMPORT);
        check(first != second, "one code for two meanings");
        answer(first, "content://late");
        check("content://late".equals(String.valueOf(get(
                "lastOriginalSourceUri"))), "a late answer keeps its meaning");
        ended("late");

        // The backup that was chosen, though there is a newer one by now.
        backup("backup-a");
        for (boolean anew : new boolean[]{false, true}) {
            int code = export("backup-a");
            if (anew) {
                recreate();
                recreate();
            }
            backup("backup-b" + anew);
            ByteArrayOutputStream file = document("content://export" + anew);
            answer(code, "content://export" + anew);
            settle();
            check(entries(file) > 8 && note().startsWith(
                    "Backup exported: backup-a."), anew + ": " + note());
            // The same answer again must not write another one.
            ByteArrayOutputStream again = document("content://again");
            answer(code, "content://again");
            settle();
            check(again.size() == 0 && note().startsWith(UNKNOWN),
                    "twice: " + note());
            remove("backup-b" + anew);
        }

        // Not chosen: the next tap asks for the newest again.
        int code = export("backup-a");
        recreate();
        screen.onActivityResult(code, 0, null);
        check(note().equals("Backup export cancelled"), "cancelled: " + note());
        backup("backup-c");
        code = export("backup-c");
        // It is gone when the answer comes, or the place takes nothing.
        recreate();
        remove("backup-c");
        ByteArrayOutputStream none = document("content://gone");
        answer(code, "content://gone");
        settle();
        check(!note().contains("exported") && entries(none) == 0,
                "never another backup: " + note());
        code = export("backup-a");
        recreate();
        answer(code, "content://no-such-place");
        settle();
        check(note().contains("EXPORT_OPEN_FAILED"), "no place: " + note());
        // A new screen is not held up by the picker of the old one.
        export("backup-a");
        recreate();
        export("backup-a");

        // What was kept is not a name of a backup.
        for (String odd : new String[]{"../backup-a", "", null}) {
            Bundle state = new Bundle();
            state.putString("export_backup", odd);
            screen(state);
            ByteArrayOutputStream file = document("content://odd");
            answer(code, "content://odd");
            settle();
            check(file.size() == 0 && note().startsWith(UNKNOWN),
                    odd + ": " + note());
        }

        // The finished game data is looked for by the copy, not by a state
        // that a new screen does not have yet.
        call("chooseCopyFolder");
        Field request = MainActivity.class.getDeclaredField(
                "REQUEST_COPY_TREE");
        request.setAccessible(true);
        recreate();
        Field state = MainActivity.class.getDeclaredField("setupSnapshot");
        state.setAccessible(true);
        state.set(screen, null);
        answer(request.getInt(null), "content://copy");
        check(!note().contains("There is no finished game data"),
                "copy: " + note());
        ended("copy");

        settle();
        System.out.println("PICKER_RETURN_SELF_TEST_PASS");
        System.exit(0);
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
        settle();
    }

    /** Saved, ended and built again, while the picker is still open. */
    private static void recreate() throws Exception {
        Bundle state = new Bundle();
        screen.onPause();
        screen.onSaveInstanceState(state);
        screen.onDestroy();
        screen(state);
    }

    private static int ask(String route) throws Exception {
        Method method = MainActivity.class.getDeclaredMethod(
                "openTreePicker", String.class);
        method.setAccessible(true);
        Activity.requested = 0;
        method.invoke(screen, route);
        check(Activity.requested != 0, "the picker for " + route);
        return Activity.requested;
    }

    private static int export(String expected) throws Exception {
        Activity.requested = 0;
        call("startExportLatest");
        settle();
        check(Activity.requested != 0 && String.valueOf(get(
                "pendingExportName")).equals(expected), "export of " +
                expected + ": " + note());
        return Activity.requested;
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

    /** These folders are empty; what counts is which work was begun. */
    private static void ended(String what) throws Exception {
        ImportSession session = ImportSession.shared();
        for (int i = 0; i < 200 && session.running(); i++) {
            Thread.sleep(25L);
        }
        settle();
        ImportFeedback view = session.view(0L);
        check(!session.running() && view != null, what + " has ended");
        session.end(null);
    }

    private static void backup(String name) throws Exception {
        Class<?> core = Class.forName("org.loa.companion.core.CoreSelfTest");
        Method make = core.getDeclaredMethod("writeBackupFixture", Path.class,
                String.class, boolean.class, boolean.class, boolean.class,
                String.class);
        make.setAccessible(true);
        make.invoke(null, layout.dbBackupsDir(), name, true, true, true,
                "rw-------");
    }

    private static void remove(String name) throws Exception {
        Files.move(layout.dbBackupsDir().resolve(name), Files.createDirectories(
                Context.files.toPath().resolve("removed")).resolve(name),
                StandardCopyOption.ATOMIC_MOVE);
    }

    private static int entries(ByteArrayOutputStream file) throws Exception {
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(
                file.toByteArray()))) {
            while (zip.getNextEntry() != null) {
                count++;
            }
        }
        return count;
    }

    /** The answer below the button that was used last. */
    private static String note() throws Exception {
        Object control = get("lastControl");
        Object slot = control == null ? get("statusSlot") :
                ((Map<?, ?>) get("actionSlots")).get((Button) control);
        if (slot == null) {
            return "";
        }
        Field field = slot.getClass().getDeclaredField("note");
        field.setAccessible(true);
        ActionNote note = (ActionNote) field.get(slot);
        return note == null ? "" : note.text;
    }

    private static void call(String name) throws Exception {
        Method method = MainActivity.class.getDeclaredMethod(name);
        method.setAccessible(true);
        method.invoke(screen);
    }
}
