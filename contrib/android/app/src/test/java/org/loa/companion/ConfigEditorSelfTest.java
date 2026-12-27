package org.loa.companion;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ExecutorService;

import org.loa.companion.core.ActionNote;
import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.ConfigFiles;

/**
 * The editor for the two files of the server, with the real screen on the
 * stubs of the app check and a script in place of the native helper.
 */
public final class ConfigEditorSelfTest {
    private static final String RUNNING = "{\"state\": \"running\", " +
            "\"identity\": \"verified\", \"identity_verified\": true, " +
            "\"failure_class\": \"none\", \"persisted_state\": \"running\"}";
    private static final String STOPPED = "{\"state\": \"stopped\", " +
            "\"identity\": \"none\", \"failure_class\": \"none\"}";

    static MainActivity screen;
    private static Path world;

    public static void main(String[] args) throws Exception {
        ServicePersistenceSelfTest.prepare(new File(args[0]));
        CompanionLayout layout = new CompanionLayout(Context.files.toPath());
        world = layout.configDir().resolve("worldserver.conf");
        String own = new String(Files.readAllBytes(world),
                StandardCharsets.UTF_8);
        Files.write(world, ("[worldserver]\n# private-note\n" + own +
                "WorldDatabaseInfo = \".;/s;loa_1;s3cret;world\"\n" +
                "Rate.XP.Kill = 1\nRate.XP.Quest = 1\n").getBytes(
                StandardCharsets.UTF_8));
        open();

        // In, and out again step by step.
        showTab(3);
        tap(tab("advancedScreen"), "Server Config Files");
        check("configs".equals(where()), "the list");
        check(texts(tab("configListScreen")).contains(ConfigEditor.WARNING),
                "warned before anything is opened");
        edit();
        check(text().contains("# private-note") && !text().contains("s3cret")
                && text().contains(ConfigFiles.HIDDEN), "shown without login");
        screen.handleBack();
        check("configs".equals(where()), "back to the list");
        screen.handleBack();
        check("advanced".equals(where()), "back to Advanced");
        screen.handleBack();
        check(where().isEmpty() && (Integer) get("activeTab") == 3,
                "back to Settings");

        // Nothing unsaved is lost without a word.
        edit();
        String before = text();
        type(before.replace("Kill = 1", "Kill = 5"));
        for (String way : new String[]{"back", "tab", "cancel"}) {
            leave(way);
            check("config-edit".equals(where()) && AlertDialog.last.message
                    .toString().contains("not saved"), "asked: " + way);
            AlertDialog.last.press("Keep editing");
            check(text().contains("Kill = 5"), "kept");
        }
        leave("tab");
        AlertDialog.last.press("Discard");
        check(where().isEmpty() && (Integer) get("activeTab") == 1,
                "left for the tab that was asked for");
        edit();
        check(before.equals(text()), "discarded");

        // A running server: refused, and the text stays.
        type(before.replace("Kill = 1", "Kill = 5"));
        byte[] disk = Files.readAllBytes(world);
        ServicePersistenceSelfTest.write("status", RUNNING);
        String note = save();
        check(note.contains("still running") && text().contains("Kill = 5") &&
                java.util.Arrays.equals(disk, Files.readAllBytes(world)),
                "not while it runs: " + note);

        // The screen is closed and opened again with that text.
        screen.onDestroy();
        open();
        edit();
        check(text().contains("Kill = 5"), "the text waited");
        ServicePersistenceSelfTest.write("status", STOPPED);
        Activity.started.clear();
        note = save();
        check(note.startsWith("Saved.") && disk().equals(new String(disk,
                StandardCharsets.UTF_8).replace("Kill = 1", "Kill = 5")),
                "saved: " + note);
        check(save().startsWith("Nothing was changed"), "once");
        check(Activity.started.isEmpty(), "and nothing is started");

        // A line of the app: said, marked, not written.
        String now = disk();
        type(text().replace("BindIP = \"127.0.0.1\"", "BindIP = \"0.0.0.0\""));
        note = save();
        EditText input = (EditText) part("input");
        check(note.contains("BindIP is kept by the app") &&
                !note.contains("0.0.0.0") && now.equals(disk()) &&
                "BindIP = \"0.0.0.0\"".equals(text().substring(
                        input.getSelectionStart(), input.getSelectionEnd())),
                "refused and marked: " + note);
        // The refusal stays as long as the text it is about.
        Button button = (Button) part("save");
        leave("back");
        AlertDialog.last.press("Keep editing");
        check(note(button).equals(note), "still there: " + note(button));
        screen.showSubscreen("configs");
        edit();
        check(note(button).equals(note) && text().contains("0.0.0.0"),
                "gone on with: " + note(button));
        AlertDialog.last = null;
        leave("back");
        AlertDialog.last.press("Discard");
        edit();
        check(note(button).isEmpty() && now.equals(disk()) &&
                !text().contains("0.0.0.0"), "opened again: " + note(button));
        // Neither a failed nor a finished save is said of the next file.
        ServicePersistenceSelfTest.write("status", RUNNING);
        type(text() + "\n#");
        check(save().contains("still running"), note(button));
        ServicePersistenceSelfTest.write("status", STOPPED);
        check(save().startsWith("Saved."), note(button));
        screen.handleBack();
        tap(tab("configListScreen"), "Edit authserver.conf");
        settle();
        check(note(button).isEmpty(), "another file: " + note(button));
        screen.handleBack();
        edit();
        type(text().substring(0, text().length() - 2));
        check(save().startsWith("Saved."), note(button));
        screen.handleBack();

        // Saved from the question, and then on to where it was asked.
        edit();
        type(text().replace("Quest = 1", "Quest = 7"));
        leave("back");
        AlertDialog.last.press("Save");
        settle();
        check("configs".equals(where()) && disk().contains("Quest = 7"),
                "saved and left");

        // Search.
        edit();
        ((EditText) part("search")).setText("rate.xp");
        input = (EditText) part("input");
        int first = text().indexOf("Rate.XP.Kill");
        int second = text().indexOf("Rate.XP.Quest");
        int[] expected = {first, second, first};
        for (int at : expected) {
            find(true);
            check(input.getSelectionStart() == at &&
                    input.getSelectionEnd() == at + 7, "next at " + at);
        }
        find(false);
        check(input.getSelectionStart() == second &&
                "2 of 2".contentEquals(((TextView) part("found")).getText()),
                "previous, around the start");
        ((EditText) part("search")).setText("nothing like it");
        find(true);
        check("Not found".contentEquals(((TextView) part("found")).getText())
                && input.getSelectionStart() == second, "not found");
        leave("back");

        // The version before the last change comes back.
        String latest = disk();
        tap(tab("configListScreen"), "Earlier versions", 1);
        settle();
        check(AlertDialog.last.items.length == 4, "four changes");
        AlertDialog.last.choose(0);
        AlertDialog.last.press("Bring back");
        settle();
        check(disk().equals(latest.replace("Quest = 7", "Quest = 1")),
                "brought back");
        edit();
        check(text().contains("Quest = 1"), "and shown");

        Method diagnostics = MainActivity.class.getDeclaredMethod(
                "copyDiagnostics");
        diagnostics.setAccessible(true);
        try {
            diagnostics.invoke(screen);
        } catch (java.lang.reflect.InvocationTargetException ignored) {
            // No clipboard here; the log below is what counts.
        }
        for (Field field : MainActivity.class.getDeclaredFields()) {
            field.setAccessible(true);
            Object value = field.get(screen);
            if (value instanceof CharSequence || value instanceof
                    java.util.Collection || value instanceof StringBuilder) {
                String all = String.valueOf(value);
                check(!all.contains("s3cret") && !all.contains("private-note"),
                        "leaks into " + field.getName());
            }
        }
        System.out.println("CONFIG_EDITOR_SELF_TEST_PASS");
        System.exit(0);
    }

    static void open() throws Exception {
        screen = new MainActivity();
        screen.onCreate(null);
        screen.onResume();
        settle();
    }

    private static void edit() throws Exception {
        screen.showSubscreen("configs");
        tap(tab("configListScreen"), "Edit worldserver.conf");
        settle();
        check("config-edit".equals(where()), "the editor is open");
    }

    private static void leave(String way) throws Exception {
        if ("back".equals(way)) {
            screen.handleBack();
        } else if ("cancel".equals(way)) {
            tap((View) get("configEditScreen"), "Cancel");
        } else {
            showTab(1);
        }
    }

    static void showTab(int tab) throws Exception {
        Method method = MainActivity.class.getDeclaredMethod("switchTab",
                int.class);
        method.setAccessible(true);
        method.invoke(screen, tab);
    }

    private static String save() throws Exception {
        Button save = (Button) part("save");
        save.performClick();
        settle();
        return note(save);
    }

    /** What the button says below itself. */
    static String note(Button button) throws Exception {
        Object slot = ((Map<?, ?>) get("actionSlots")).get(button);
        Field field = slot.getClass().getDeclaredField("note");
        field.setAccessible(true);
        ActionNote note = (ActionNote) field.get(slot);
        return note == null ? "" : note.text;
    }

    private static void find(boolean forward) throws Exception {
        tap((View) get("configEditScreen"), forward ? "\u203a" : "\u2039");
    }

    private static String text() throws Exception {
        return ((EditText) part("input")).getText().toString();
    }

    private static void type(String text) throws Exception {
        ((EditText) part("input")).setText(text);
    }

    private static String disk() throws Exception {
        return new String(Files.readAllBytes(world), StandardCharsets.UTF_8);
    }

    static String where() throws Exception {
        return (String) get("activeSubscreen");
    }

    static View tab(String name) throws Exception {
        return ((ScrollView) get(name)).child;
    }

    static void tap(View inside, String label) {
        tap(inside, label, 0);
    }

    private static void tap(View inside, String label, int skip) {
        int[] left = {skip};
        check(press(inside, label, left), "no button " + label);
    }

    private static boolean press(View view, String label, int[] left) {
        if (view instanceof Button && label.contentEquals(
                ((Button) view).getText()) && left[0]-- == 0) {
            return view.performClick();
        }
        if (view instanceof LinearLayout) {
            for (View part : ((LinearLayout) view).added) {
                if (press(part, label, left)) {
                    return true;
                }
            }
        }
        return false;
    }

    static String texts(View view) {
        StringBuilder out = new StringBuilder();
        if (view instanceof TextView) {
            out.append(((TextView) view).getText()).append('\n');
        } else if (view instanceof LinearLayout) {
            for (View part : ((LinearLayout) view).added) {
                out.append(texts(part));
            }
        }
        return out.toString();
    }

    static void settle() throws Exception {
        for (int i = 0; i < 3; i++) {
            ((ExecutorService) get("executor")).submit(() -> { }).get();
        }
    }

    private static Object part(String name) throws Exception {
        Field field = ConfigEditor.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(get("configEditor"));
    }

    static Object get(String name) throws Exception {
        Field field = MainActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(screen);
    }

    static void check(boolean condition, String what) {
        if (!condition) {
            System.out.println("SCREEN_SELF_TEST_FAIL " + what);
            System.exit(1);
        }
    }
}
