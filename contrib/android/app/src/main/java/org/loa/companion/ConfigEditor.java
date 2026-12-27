package org.loa.companion;

import android.app.AlertDialog;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.DateFormat;
import java.util.Date;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.ConfigFiles;
import org.loa.companion.core.DashboardTheme;
import org.loa.companion.core.StoppedHold;

/**
 * Settings, Advanced, Server Config Files: the list of the two files and the
 * editor. Reading is always possible; writing needs a stopped server.
 */
final class ConfigEditor {
    static final String LIST = "configs";
    static final String EDIT = "config-edit";
    static final String WARNING = "For experienced users. A wrong value can " +
            "keep the server from starting or make it behave unexpectedly.";

    /** Unsaved text outlives the screen, for as long as the app lives. */
    private static ConfigFiles.Opened keptOpened;
    private static String keptText;

    private final MainActivity screen;
    private final Map<ConfigFiles.Kind, TextView> states =
            new EnumMap<>(ConfigFiles.Kind.class);
    private LinearLayout editorView;
    private TextView title;
    private TextView state;
    private TextView found;
    private EditText search;
    private EditText input;
    private Button save;
    private ConfigFiles.Opened opened;

    ConfigEditor(MainActivity screen) {
        this.screen = screen;
    }

    View buildList() {
        LinearLayout body = screen.screenBody();
        screen.addBlock(body, screen.subHeader("Server Config Files"), 16);
        LinearLayout warning = screen.card();
        warning.setBackground(screen.goldFrame());
        warning.addView(screen.textView("Careful", 16f, DashboardTheme.GOLD,
                true));
        warning.addView(screen.textView(WARNING + " Before every change the " +
                "former version is kept, and you can bring it back here. " +
                "Changes can only be saved while the server is stopped, and " +
                "they apply when you start it again.", 14f,
                DashboardTheme.HEADER, false));
        screen.addBlock(body, warning, 16);
        for (ConfigFiles.Kind kind : ConfigFiles.Kind.values()) {
            LinearLayout card = screen.card();
            card.addView(screen.textView(kind.title, 16f,
                    DashboardTheme.HEADER, true));
            TextView text = screen.textView(kind.fileName, 13f,
                    DashboardTheme.SECONDARY, false);
            text.setPadding(0, screen.dp(4), 0, 0);
            card.addView(text);
            states.put(kind, text);
            screen.addCardButton(card, "Edit " + kind.fileName,
                    () -> open(kind));
            screen.addCardButton(card, "Earlier versions",
                    () -> listVersions(kind));
            screen.addBlock(body, card, 16);
        }
        refresh();
        return screen.scrollScreen(body);
    }

    View buildEditor() {
        editorView = new LinearLayout(screen);
        editorView.setOrientation(LinearLayout.VERTICAL);
        editorView.setBackgroundColor(DashboardTheme.BACKGROUND);
        editorView.setPadding(screen.dp(12), screen.dp(8), screen.dp(12),
                screen.dp(4));

        LinearLayout actions = row();
        actions.addView(screen.styledButton("Cancel", false,
                screen::handleBack));
        title = screen.textView("", 16f, DashboardTheme.HEADER, true);
        title.setPadding(screen.dp(12), 0, screen.dp(12), 0);
        wide(title);
        actions.addView(title);
        save = screen.styledButton("Save", true, () -> save(null));
        actions.addView(save);
        screen.addBlock(editorView, actions, 4);
        state = screen.textView("", 12f, DashboardTheme.GOLD, false);
        screen.addBlock(editorView, state, 4);

        LinearLayout tools = row();
        search = new EditText(screen);
        search.setHint("Search");
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT |
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        screen.styleInput(search);
        wide(search);
        tools.addView(search);
        tools.addView(screen.styledButton("\u2039", false, () -> find(false)));
        tools.addView(screen.styledButton("\u203a", false, () -> find(true)));
        found = screen.textView("", 12f, DashboardTheme.SECONDARY, false);
        found.setPadding(screen.dp(8), 0, 0, 0);
        tools.addView(found);
        screen.addBlock(editorView, tools, 4);

        input = new EditText(screen);
        input.setInputType(InputType.TYPE_CLASS_TEXT |
                InputType.TYPE_TEXT_FLAG_MULTI_LINE |
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        // The text stays out of what a keyboard learns, out of autofill and
        // out of the state Android stores for the screen.
        input.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI |
                EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setSaveEnabled(false);
        input.setHorizontallyScrolling(true);
        screen.styleInput(input);
        input.setTypeface(Typeface.MONOSPACE);
        input.setTextSize(13f);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        editorView.addView(input);
        if (keptOpened != null) {
            show(keptOpened, keptText);
        }
        return editorView;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(screen);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private static void wide(View view) {
        view.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
    }

    boolean hasFile() {
        return opened != null;
    }

    /** What the list says about each file. UI thread; one look at the disk. */
    void refresh() {
        for (Map.Entry<ConfigFiles.Kind, TextView> entry :
                states.entrySet()) {
            ConfigFiles.Kind kind = entry.getKey();
            String text = kind.fileName;
            try {
                if (!ConfigFiles.available(screen.layout(), kind)) {
                    text += " is there after the first setup.";
                }
            } catch (Exception exc) {
                text += " cannot be looked up.";
            }
            if (changed() && opened.kind == kind) {
                text += "\nHas changes you have not saved. Tap Edit to go on.";
            }
            entry.getValue().setText(text);
        }
    }

    void serverState(boolean stopped) {
        if (state != null) {
            state.setText(stopped ? WARNING :
                    "The server is not stopped. You can read and edit; " +
                    "saving needs a stopped server.");
        }
    }

    private void open(ConfigFiles.Kind kind) {
        if (changed()) {
            if (opened.kind == kind) {
                screen.showSubscreen(EDIT);
            } else {
                screen.showProblem("Save or discard the changes in " +
                        opened.kind.fileName + " first.");
            }
            return;
        }
        screen.runSideTask("Opening " + kind.fileName, () -> {
            ConfigFiles.Opened file = ConfigFiles.open(screen.layout(), kind);
            screen.postUi(() -> {
                show(file, file.text);
                screen.showSubscreen(EDIT);
            });
            return "Opened " + kind.fileName;
        });
    }

    private void show(ConfigFiles.Opened file, String text) {
        opened = file;
        title.setText(file.kind.fileName);
        found.setText("");
        input.setText(text);
        input.setSelection(0);
        // What was said at Save was about the text that is gone now.
        screen.forgetAnswer(save);
        keep(null);
    }

    private static void keep(ConfigFiles.Opened file) {
        keptOpened = file;
        keptText = null;
    }

    boolean changed() {
        return opened != null && !opened.text.contentEquals(input.getText());
    }

    /** The screen goes away; what is not saved waits for the next one. */
    void retain() {
        if (changed()) {
            keep(opened);
            keptText = input.getText().toString();
        }
    }

    /** True while the owner is asked; {@code next} leaves the editor. */
    boolean asksBefore(Runnable next) {
        if (!changed()) {
            return false;
        }
        new AlertDialog.Builder(screen)
                .setTitle("Unsaved changes")
                .setMessage("The changes in " + opened.kind.fileName +
                        " are not saved.")
                .setPositiveButton("Keep editing", null)
                .setNeutralButton("Save", (dialog, which) -> save(next))
                .setNegativeButton("Discard", (dialog, which) -> {
                    show(opened, opened.text);
                    next.run();
                })
                .show();
        return true;
    }

    private void save(Runnable next) {
        final ConfigFiles.Opened file = opened;
        if (file == null) {
            return;
        }
        final String text = input.getText().toString();
        // Also from the dialog: the answer belongs next to Save.
        screen.answerAt(save);
        screen.runTask("Saving " + file.kind.fileName, () -> {
            CompanionLayout layout = screen.layout();
            boolean written;
            ConfigFiles.Opened now;
            try (StoppedHold hold = screen.holdStopped(layout)) {
                written = ConfigFiles.save(layout, file, text, hold);
                now = ConfigFiles.open(layout, file.kind);
            } catch (ConfigFiles.Problem exc) {
                screen.showProblemAt(save, "Not saved. " + exc.getMessage());
                screen.postUi(() -> select(text, exc.line));
                return "Not saved";
            }
            screen.postUi(() -> {
                boolean same = text.contentEquals(input.getText());
                opened = now;
                refresh();
                if (same && next != null) {
                    next.run();
                }
            });
            return written ? "Saved. Applies when you start the server." :
                    "Nothing was changed.";
        });
    }

    private void select(String text, int line) {
        if (line < 1 || !text.contentEquals(input.getText())) {
            return;
        }
        int start = 0;
        for (int i = 1; i < line; i++) {
            start = text.indexOf('\n', start) + 1;
        }
        int end = text.indexOf('\n', start);
        input.requestFocus();
        input.setSelection(start, end < 0 ? text.length() : end);
    }

    private void find(boolean forward) {
        String text = input.getText().toString().toLowerCase(Locale.ROOT);
        String part = search.getText().toString().toLowerCase(Locale.ROOT);
        int count = 0;
        int first = -1;
        int last = -1;
        int hit = -1;
        int number = 0;
        int from = input.getSelectionStart();
        for (int at = part.isEmpty() ? -1 : text.indexOf(part); at >= 0;
                at = text.indexOf(part, at + part.length())) {
            count++;
            first = first < 0 ? at : first;
            last = at;
            boolean marked = at == from &&
                    input.getSelectionEnd() == at + part.length();
            if (forward ? hit < 0 && at >= from && !marked : at < from) {
                hit = at;
                number = count;
            }
        }
        if (count == 0) {
            found.setText(part.isEmpty() ? "" : "Not found");
            return;
        }
        if (hit < 0) {
            hit = forward ? first : last;
            number = forward ? 1 : count;
        }
        found.setText(number + " of " + count);
        input.requestFocus();
        input.setSelection(hit, hit + part.length());
    }

    private void listVersions(ConfigFiles.Kind kind) {
        if (changed() && opened.kind == kind) {
            screen.showProblem("Save or discard your changes first.");
            return;
        }
        screen.runSideTask("Looking for earlier versions", () -> {
            List<ConfigFiles.Version> versions = ConfigFiles.versions(
                    screen.layout(), kind);
            if (versions.isEmpty()) {
                return "No earlier version. The file was not edited here yet.";
            }
            CharSequence[] names = new CharSequence[versions.size()];
            DateFormat format = DateFormat.getDateTimeInstance(
                    DateFormat.MEDIUM, DateFormat.MEDIUM);
            for (int i = 0; i < names.length; i++) {
                names[i] = "Replaced " + format.format(new Date(
                        versions.get(i).millis));
            }
            screen.postUi(() -> new AlertDialog.Builder(screen)
                    .setTitle("Earlier versions of " + kind.fileName)
                    .setItems(names, (dialog, which) -> confirmRestore(
                            versions.get(which), names[which]))
                    .setNegativeButton("Cancel", null)
                    .show());
            return names.length + " earlier versions";
        });
    }

    private void confirmRestore(ConfigFiles.Version version,
                                CharSequence name) {
        new AlertDialog.Builder(screen)
                .setTitle("Bring this version back?")
                .setMessage(version.kind.fileName + ", " + name + ".\n\n" +
                        "The file of now is kept as an earlier version. " +
                        "Ports, addresses and the database login stay as " +
                        "they are.")
                .setPositiveButton("Bring back", (dialog, which) ->
                        restore(version))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void restore(ConfigFiles.Version version) {
        screen.runTask("Restoring " + version.kind.fileName, () -> {
            CompanionLayout layout = screen.layout();
            boolean written;
            try (StoppedHold hold = screen.holdStopped(layout)) {
                written = ConfigFiles.restore(layout, ConfigFiles.open(layout,
                        version.kind), version, hold);
            }
            screen.postUi(() -> {
                if (!changed()) {
                    opened = null;
                }
                refresh();
            });
            return written ? "The earlier version is back. Applies when you " +
                    "start the server." : "It is the same as now.";
        });
    }
}
