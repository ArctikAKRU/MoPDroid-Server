package org.loa.companion;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.Callable;

import org.loa.companion.core.CharacterTransfer;
import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.DashboardTheme;
import org.loa.companion.core.ExtractionProgress;
import org.loa.companion.core.FailureHints;

/**
 * Character Management: one character from a file into an account, or out of an
 * account into a file. What was chosen and what came of it belongs to the app,
 * not to this screen: Android may build a new one while a file is chosen or
 * while the helper works. No name of a character goes into the notes of a task,
 * because those can end up in the diagnostics.
 */
final class CharacterPage {
    static final String SCREEN = "characters";
    static final int REQUEST_OPEN = 1010;
    static final int REQUEST_SAVE = 1011;
    private static final String WAIT =
            "Wait until the current task has finished";

    /** Guarded by itself. One task at a time changes it. */
    private static final class Shared {
        boolean busy;
        boolean reading;
        volatile boolean cancel;
        /** The file that is read; closed if its place does not answer. */
        InputStream source;
        // To import: what was found, and what was chosen for it.
        CharacterTransfer.Preview found;
        CharacterTransfer.Account account;
        String name = "";
        int nameTurn;
        /** In use here, as an import has just been told. */
        String taken = "";
        // To export.
        CharacterTransfer.Listing listing;
        CharacterTransfer.Account owner;
        CharacterTransfer.Entry entry;
        CharacterTransfer.Preview ready;
        /** Its file is asked a place for. Also kept by the screen's state. */
        String saving = "";
        CharacterTransfer.Unfinished open;
        String result = "";
        boolean good;
        CharacterPage page;

        void name(String text) {
            name = text;
            nameTurn++;
        }

        void dropImport() {
            found = null;
            account = null;
            taken = "";
            name("");
        }

        void dropExport() {
            listing = null;
            owner = null;
            entry = null;
            ready = null;
        }

        void tell(String text, boolean success) {
            result = text;
            good = success;
        }
    }

    private static final Shared SHARED = new Shared();

    private final MainActivity screen;
    private TextView server;
    private Button importButton;
    private Button exportButton;
    private Button stopButton;
    private LinearLayout openCard;
    private TextView openText;
    private Button openButton;
    private LinearLayout resultCard;
    private TextView resultText;
    private LinearLayout importCard;
    private TextView importTitle;
    private TextView importFacts;
    private TextView importLeft;
    private Button accountButton;
    private EditText nameInput;
    private TextView nameNote;
    private Button applyButton;
    private Button dropButton;
    private LinearLayout exportCard;
    private Button ownerButton;
    private Button entryButton;
    private TextView exportFacts;
    private Button saveButton;
    private Button closeButton;
    private int nameShown = -1;
    private boolean stoppedShown;

    CharacterPage(MainActivity screen) {
        this.screen = screen;
    }

    // What is shown ----------------------------------------------------------

    View build() {
        LinearLayout body = screen.screenBody();
        screen.addBlock(body, screen.subHeader("Character Management"), 16);

        LinearLayout start = screen.card();
        start.addView(screen.textView("One character at a time", 16f,
                DashboardTheme.HEADER, true));
        start.addView(screen.textView("Import Character brings a character " +
                "from a file into one of your accounts. Export Character " +
                "saves one as a file, for another phone or to keep. The " +
                "original always stays as it is, and so do all other " +
                "characters.", 13f, DashboardTheme.SECONDARY, false));
        server = screen.textView("", 13f, DashboardTheme.HEADER, false);
        server.setPadding(0, screen.dp(8), 0, 0);
        start.addView(server);
        importButton = screen.addCardButton(start, "Import Character",
                this::chooseFile);
        stopButton = screen.addCardButton(start, "Cancel reading",
                this::stopReading);
        exportButton = screen.addCardButton(start, "Export Character",
                this::readCharacters);
        screen.addBlock(body, start, 16);

        openCard = screen.card();
        openCard.addView(screen.textView("The end of an import was not seen",
                16f, DashboardTheme.GOLD, true));
        openText = screen.textView("", 13f, DashboardTheme.HEADER, false);
        openCard.addView(openText);
        openButton = screen.addCardButton(openCard, "Check now", this::settle);
        screen.addBlock(body, openCard, 16);

        resultCard = screen.card();
        resultText = screen.textView("", 14f, DashboardTheme.HEADER, false);
        resultText.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        resultCard.addView(resultText);
        screen.addBlock(body, resultCard, 16);

        buildImport(body);
        buildExport(body);
        synchronized (SHARED) {
            SHARED.page = this;
        }
        render();
        return screen.scrollScreen(body);
    }

    private void buildImport(LinearLayout body) {
        importCard = screen.card();
        importTitle = screen.textView("", 18f, DashboardTheme.HEADER, true);
        importCard.addView(importTitle);
        importFacts = screen.textView("", 13f, DashboardTheme.SECONDARY,
                false);
        importFacts.setPadding(0, screen.dp(4), 0, screen.dp(8));
        importCard.addView(importFacts);
        importLeft = screen.textView("", 13f, DashboardTheme.HEADER, false);
        importLeft.setPadding(0, 0, 0, screen.dp(8));
        importCard.addView(importLeft);
        accountButton = screen.addCardButton(importCard, "", () ->
                chooseAccount());
        nameInput = new EditText(screen);
        nameInput.setHint("Name of the character");
        nameInput.setSingleLine(true);
        nameInput.setInputType(InputType.TYPE_CLASS_TEXT);
        nameInput.setSaveEnabled(false);
        screen.styleInput(nameInput);
        importCard.addView(screen.labeled("Name on this server (2-12 letters)",
                nameInput));
        nameNote = screen.textView("", 13f, DashboardTheme.SECONDARY, false);
        importCard.addView(nameNote);
        applyButton = screen.addCardButton(importCard, "Import this character",
                this::askImport);
        applyButton.setTextColor(DashboardTheme.GOLD);
        dropButton = screen.addCardButton(importCard, "Cancel",
                this::dropImport);
        screen.addBlock(body, importCard, 16);
    }

    private void buildExport(LinearLayout body) {
        exportCard = screen.card();
        exportCard.addView(screen.textView("Export", 18f,
                DashboardTheme.HEADER, true));
        ownerButton = screen.addCardButton(exportCard, "",
                this::chooseOwner);
        entryButton = screen.addCardButton(exportCard, "",
                this::chooseCharacter);
        exportFacts = screen.textView("", 13f, DashboardTheme.HEADER, false);
        exportFacts.setPadding(0, screen.dp(8), 0, 0);
        exportCard.addView(exportFacts);
        saveButton = screen.addCardButton(exportCard, "Save file",
                this::choosePlace);
        saveButton.setTextColor(DashboardTheme.GOLD);
        closeButton = screen.addCardButton(exportCard, "Close",
                this::dropExport);
        screen.addBlock(body, exportCard, 16);
    }

    /** UI thread. */
    void render() {
        synchronized (SHARED) {
            boolean stopped = stopped();
            stoppedShown = stopped;
            server.setText(SHARED.busy ? "Working\u2026 Please keep the app " +
                    "open." : stopped ? "The server is stopped. You can " +
                    "begin." : "The server is running. Stop it on Home " +
                    "first: characters can only be moved while nobody " +
                    "plays.");
            boolean free = !SHARED.busy;
            for (Button one : new Button[]{importButton, exportButton,
                    openButton, accountButton, applyButton, ownerButton,
                    entryButton, saveButton, closeButton}) {
                one.setEnabled(free);
            }
            stopButton.setEnabled(!SHARED.cancel);
            show(stopButton, SHARED.busy && SHARED.reading);
            show(openCard, SHARED.open != null);
            if (SHARED.open != null) {
                openText.setText((SHARED.open.name.isEmpty() ? "A character " +
                        "is" : SHARED.open.name + " is") + " there " +
                        "completely or not at all. The app has to look " +
                        "before anything is imported again.");
            }
            show(resultCard, !SHARED.result.isEmpty());
            if (!SHARED.result.contentEquals(resultText.getText())) {
                resultText.setText(SHARED.result);      // read aloud once
            }
            resultText.setTextColor(SHARED.good ? DashboardTheme.HEADER :
                    DashboardTheme.GOLD);
            renderImport();
            renderExport();
        }
    }

    private static boolean stopped() {
        return !GameServerService.isActive() &&
                !GameServerService.isActionPending();
    }

    /** Each second while the page is open: the server may have ended. */
    void tick() {
        if (stoppedShown != stopped()) {
            render();
        }
    }

    private static void show(View view, boolean visible) {
        view.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private void renderImport() {
        CharacterTransfer.Preview found = SHARED.found;
        show(importCard, found != null);
        if (nameShown == SHARED.nameTurn) {
            SHARED.name = nameInput.getText().toString();
        } else {
            nameShown = SHARED.nameTurn;
            nameInput.setText(SHARED.name);
        }
        if (found == null) {
            return;
        }
        importTitle.setText(found.name);
        importFacts.setText(found.look.text() + "\n" + found.contentsText() +
                "\n\n" + found.formatText() + ", " +
                ExtractionProgress.formatBytes(found.bytes) + "\nFits this " +
                "server: yes" + (found.omitted.isEmpty() ? "" : ", but not " +
                "with all items"));
        importLeft.setText(lists(found, "Does not come along",
                "Everything in this file comes along."));
        accountButton.setText(SHARED.account == null ? "Choose the account" :
                "Account: " + SHARED.account.name);
        nameNote.setText(!SHARED.taken.isEmpty() ? "Another character " +
                "here is called " + SHARED.taken + "." + (SHARED.taken.equals(
                        SHARED.name) ? " Please enter another one." :
                        " A free one is suggested; you can change it.") :
                "free".equals(found.nameState) ?
                "Its own name is free here. You can also give it another " +
                        "one." :
                ("taken".equals(found.nameState) ? "Another character here " +
                        "is called " + found.name + "." :
                        "This server does not allow the name " + found.name +
                                ".") + (found.suggestion.isEmpty() ?
                        " Please enter another one." :
                        " A free one is suggested; you can change it."));
    }

    private void renderExport() {
        CharacterTransfer.Preview ready = SHARED.ready;
        show(exportCard, SHARED.listing != null || ready != null);
        show(ownerButton, SHARED.listing != null);
        show(entryButton, SHARED.listing != null && SHARED.owner != null);
        ownerButton.setText(SHARED.owner == null ? "Choose the account" :
                "Account: " + SHARED.owner.name);
        entryButton.setText(SHARED.entry == null ? "Choose the character" :
                "Character: " + SHARED.entry.name);
        show(saveButton, ready != null);
        exportFacts.setText(ready == null ? SHARED.listing != null &&
                SHARED.listing.characters.isEmpty() ? "There is no " +
                "character in your accounts yet." : "" : ready.name + "\n" +
                ready.look.text() + "\n" + ready.contentsText() + "\n\n" +
                "The file is ready, " + ExtractionProgress.formatBytes(
                        ready.bytes) + ". Choose where to save it.\n\n" +
                lists(ready, "Not in the file",
                        "Everything of this character is in the file."));
    }

    private static String lists(CharacterTransfer.Preview preview,
                                String title, String none) {
        StringBuilder out = new StringBuilder();
        List<String> left = preview.leftOut();
        out.append(left.isEmpty() ? none : title + ":");
        for (String one : left) {
            out.append("\n\u2022 ").append(one);
        }
        List<String> changed = preview.changed();
        if (!changed.isEmpty()) {
            out.append("\n\nDifferent afterwards:");
            for (String one : changed) {
                out.append("\n\u2022 ").append(one);
            }
        }
        return out.toString();
    }

    /** On the screen that is there now, which need not be this one. */
    private static void changed() {
        final CharacterPage page;
        synchronized (SHARED) {
            page = SHARED.page;
        }
        if (page != null) {
            page.screen.postUi(page::render);
        }
    }

    /** When the page is opened: an import may have ended with the app. */
    void refresh() {
        render();
        screen.lookUp(() -> {
            try {
                CompanionLayout layout = screen.layout();
                synchronized (SHARED) {
                    if (SHARED.busy) {
                        return;
                    }
                    SHARED.open = CharacterTransfer.unfinished(layout);
                    if (SHARED.found == null) {
                        CharacterTransfer.discardPicked(layout);
                    }
                    if (SHARED.ready == null && SHARED.saving.isEmpty()) {
                        CharacterTransfer.discardExport(layout);
                    }
                }
                changed();
            } catch (IOException ignored) {
                // The next task says what is wrong with the storage.
            }
        });
    }

    // What the owner does ----------------------------------------------------

    /** True if nothing hinders; if not, the reason is shown. */
    private boolean free() {
        String blocker = screen.characterBlocker();
        synchronized (SHARED) {
            if (blocker.isEmpty() && SHARED.busy) {
                blocker = WAIT;
            }
        }
        if (!blocker.isEmpty()) {
            screen.showProblem(blocker);
        }
        return blocker.isEmpty();
    }

    /** One at a time in the whole app, whatever screen has started it. */
    private void run(String label, Callable<String> task) {
        synchronized (SHARED) {
            if (SHARED.busy) {
                screen.showProblem(WAIT);
                return;
            }
            SHARED.busy = true;
            SHARED.cancel = false;
            SHARED.result = "";
        }
        render();
        screen.runSideTask(label, () -> {
            try {
                screen.requireStoppedForCharacters();
                return task.call();
            } finally {
                synchronized (SHARED) {
                    SHARED.busy = false;
                    SHARED.reading = false;
                }
                changed();
            }
        });
    }

    private void chooseFile() {
        synchronized (SHARED) {
            if (SHARED.open != null) {
                screen.showProblem("First tap Check now: the end of the " +
                        "last import is not known yet.");
                return;
            }
        }
        if (!free()) {
            return;
        }
        // Of every kind: phones know no type for .pdump. The content decides.
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ask(intent, REQUEST_OPEN);
    }

    private boolean ask(Intent intent, int request) {
        try {
            screen.startActivityForResult(intent, request);
            return true;
        } catch (RuntimeException exc) {
            screen.showProblem("Failed: CHARACTER_PICKER_UNAVAILABLE\nHint: " +
                    FailureHints.hint("CHARACTER_PICKER_UNAVAILABLE"));
            return false;
        }
    }

    /** What a picker has answered, maybe to a screen that did not ask. */
    void answered(int request, int result, Intent data) {
        Uri place = result == Activity.RESULT_OK && data != null ?
                data.getData() : null;
        if (request == REQUEST_OPEN) {
            screen.answerAt(importButton);
            if (place == null) {
                screen.showProblem("No file chosen; nothing was changed");
            } else if (free()) {
                read(place);
            }
            return;
        }
        final String wanted;
        synchronized (SHARED) {
            wanted = SHARED.saving;
            SHARED.saving = "";
        }
        screen.answerAt(exportButton);
        if (place == null) {
            screen.showProblem("No place chosen; nothing was saved");
        } else if (wanted.isEmpty()) {
            screen.showProblem("It is no longer known which character this " +
                    "file was for, so nothing was written to it. Tap Export " +
                    "Character again.");
        } else if (free()) {
            save(place, wanted);
        }
    }

    private void read(Uri place) {
        synchronized (SHARED) {
            SHARED.dropImport();
            SHARED.reading = true;
        }
        run("Reading the character file", () -> {
            CompanionLayout layout = screen.layout();
            CharacterTransfer.Unfinished open =
                    CharacterTransfer.unfinished(layout);
            if (open != null) {
                // The app was ended meanwhile and has only now seen it.
                synchronized (SHARED) {
                    SHARED.open = open;
                }
                throw new IOException("CHARACTER_IMPORT_UNCERTAIN");
            }
            InputStream raw = null;
            try {
                raw = screen.getContentResolver().openInputStream(place);
            } catch (IOException | RuntimeException ignored) {
                // Said below.
            }
            if (raw == null) {
                throw new IOException("CHARACTER_READ_FAILED");
            }
            CharacterTransfer.Preview found;
            boolean known = false;
            synchronized (SHARED) {
                SHARED.source = raw;
            }
            try (InputStream in = raw) {
                CharacterTransfer.take(layout, in, () -> SHARED.cancel);
            } finally {
                synchronized (SHARED) {
                    SHARED.source = null;
                }
            }
            try {
                found = CharacterTransfer.inspect(layout,
                        screen.nativeLibDir());
                if (SHARED.cancel) {
                    throw new IOException("CHARACTER_CANCELLED");
                }
                known = true;
            } finally {
                if (!known) {
                    CharacterTransfer.discardPicked(layout);
                }
            }
            synchronized (SHARED) {
                SHARED.dropExport();
                SHARED.found = found;
                SHARED.name(found.firstName());
                CharacterTransfer.Account only = null;
                int usable = 0;
                for (CharacterTransfer.Account one : found.accounts) {
                    if (one.blocked.isEmpty()) {
                        only = one;
                        usable++;
                    }
                }
                SHARED.account = usable == 1 ? only : null;
                if (found.accounts.isEmpty()) {
                    SHARED.tell("There is no account yet. Start the server " +
                            "and create one on the Accounts page, then stop " +
                            "the server and choose the file again.", false);
                }
            }
            return "The file is read. Look at what it holds, then choose an " +
                    "account and a name. Nothing is imported yet.";
        });
    }

    private void stopReading() {
        final InputStream source;
        synchronized (SHARED) {
            SHARED.cancel = true;
            source = SHARED.source;
        }
        if (source != null) {
            // A file in the cloud may keep the reader waiting forever.
            new Thread(() -> {
                try {
                    source.close();
                } catch (IOException | RuntimeException ignored) {
                    // It is not used any more.
                }
            }, "character-cancel").start();
        }
        screen.answerAt(importButton);
        stopButton.setEnabled(false);
    }

    private void chooseAccount() {
        final List<CharacterTransfer.Account> accounts;
        synchronized (SHARED) {
            if (SHARED.found == null) {
                return;
            }
            accounts = SHARED.found.accounts;
        }
        CharSequence[] items = new CharSequence[accounts.size()];
        for (int i = 0; i < items.length; ++i) {
            CharacterTransfer.Account one = accounts.get(i);
            items[i] = one.name + ", " + characters(one.characters) +
                    (one.blocked.isEmpty() ? "" : " (not possible)");
        }
        final Button control = accountButton;
        new AlertDialog.Builder(screen).setTitle("Into which account?")
                .setItems(items, (dialog, which) -> {
                    CharacterTransfer.Account one = accounts.get(which);
                    if (!one.blocked.isEmpty()) {
                        screen.showProblemAt(control, FailureHints.hint(
                                one.blocked));
                        return;
                    }
                    screen.forgetAnswer(control);
                    synchronized (SHARED) {
                        if (SHARED.found != null &&
                                SHARED.found.accounts == accounts) {
                            SHARED.account = one;
                        }
                    }
                    render();
                }).setNegativeButton("Cancel", null).show();
    }

    private static String characters(long count) {
        return count + (count == 1L ? " character" : " characters");
    }

    private void askImport() {
        final CharacterTransfer.Preview found;
        final CharacterTransfer.Account account;
        final String name = nameInput.getText().toString().trim();
        synchronized (SHARED) {
            found = SHARED.found;
            account = SHARED.account;
        }
        if (found == null || !free()) {
            return;
        }
        if (account == null) {
            screen.showProblem("Choose the account first.");
            return;
        }
        if (!CharacterTransfer.possibleName(name)) {
            screen.showProblem(FailureHints.hint("CHARACTER_NAME_INVALID"));
            nameInput.setError("2 to 12 letters");
            nameInput.requestFocus();
            return;
        }
        int left = found.leftOut().size();
        new AlertDialog.Builder(screen).setTitle("Import this character?")
                .setMessage(name + (name.equalsIgnoreCase(found.name) ? "" :
                        " (in the file: " + found.name + ")") + "\n" +
                        found.look.text() + "\nInto the account " +
                        account.name + "\n\n" + (left == 0 ?
                        "Everything in the file comes along." :
                        found.omitted.isEmpty() ? "Some things do not come " +
                                "along, as listed on the page." : "Items do " +
                                "not come along, as listed on the page.") +
                        "\n\nNo other character, item or account is " +
                        "changed. The character is stored completely or not " +
                        "at all, and this cannot be stopped halfway.")
                .setPositiveButton("Import", (dialog, which) ->
                        bring(found, account, name))
                .setNegativeButton("Cancel", null).show();
    }

    /** Exactly what was shown and confirmed, or nothing. */
    private void bring(CharacterTransfer.Preview found,
                       CharacterTransfer.Account account, String name) {
        screen.answerAt(importButton);
        if (!free()) {
            return;
        }
        run("Importing the character", () -> {
            CompanionLayout layout = screen.layout();
            Path libs = screen.nativeLibDir();
            synchronized (SHARED) {
                if (SHARED.found != found || SHARED.account != account) {
                    throw new IOException("CHARACTER_SOURCE_CHANGED");
                }
            }
            try {
                CharacterTransfer.Preview done = CharacterTransfer.bring(
                        layout, libs, found, account.id, name);
                synchronized (SHARED) {
                    SHARED.dropImport();
                    SHARED.tell("Imported: " + done.look.text() + ", now in " +
                            "the account " + account.name + " as " + name +
                            ". It was stored completely and read back. " +
                            "Start the server and log in to play.", true);
                }
                return "The character is imported.";
            } catch (CharacterTransfer.NameTaken exc) {
                synchronized (SHARED) {
                    SHARED.taken = name;
                    SHARED.name(exc.suggestion.isEmpty() ? name :
                            exc.suggestion);
                }
                throw exc;
            } catch (IOException exc) {
                String code = String.valueOf(exc.getMessage());
                synchronized (SHARED) {
                    SHARED.open = CharacterTransfer.unfinished(layout);
                    if (SHARED.open != null || code.matches("CHARACTER_(" +
                            "PLAN|SOURCE)_CHANGED|CHARACTER_FILE_UNSAFE|" +
                            "CHARACTER_ACCOUNT_MISSING")) {
                        // To be looked at again before anything else.
                        SHARED.dropImport();
                    } else if (code.matches("CHARACTER_(ACCOUNT_FULL|" +
                            "DEATH_KNIGHT_LIMIT|OTHER_FACTION)")) {
                        SHARED.account = null;
                    }
                }
                throw exc;
            }
        });
    }

    private void dropImport() {
        synchronized (SHARED) {
            SHARED.cancel = true;
            if (SHARED.busy) {
                screen.showProblem("This cannot be stopped halfway. Wait " +
                        "for its end.");
                return;
            }
            SHARED.dropImport();
        }
        screen.forgetAnswer(importButton);
        refresh();
    }

    private void settle() {
        if (!free()) {
            return;
        }
        run("Looking for the character", () -> {
            CompanionLayout layout = screen.layout();
            CharacterTransfer.Unfinished open =
                    CharacterTransfer.unfinished(layout);
            if (open == null) {
                synchronized (SHARED) {
                    SHARED.open = null;
                }
                return "Nothing is open any more.";
            }
            CharacterTransfer.Listing all = CharacterTransfer.list(layout,
                    screen.nativeLibDir());
            boolean there = open.isIn(all);
            CharacterTransfer.forgetUnfinished(layout);
            synchronized (SHARED) {
                SHARED.open = null;
                SHARED.tell(open.name.isEmpty() ? "The app no longer knows " +
                        "which character it was. Look for it under Export " +
                        "Character before you import it again." :
                        there ? open.name + " is there: the import was " +
                                "complete." : open.name + " is not there: " +
                                "nothing was changed. You can import it " +
                                "again.", there);
            }
            return "Looked at the characters.";
        });
    }

    private void readCharacters() {
        if (!free()) {
            return;
        }
        synchronized (SHARED) {
            SHARED.dropExport();
        }
        run("Reading the characters", () -> {
            CompanionLayout layout = screen.layout();
            CharacterTransfer.discardExport(layout);
            CharacterTransfer.Listing all = CharacterTransfer.list(layout,
                    screen.nativeLibDir());
            synchronized (SHARED) {
                SHARED.listing = all;
                List<CharacterTransfer.Account> owners = owners(all);
                SHARED.owner = owners.size() == 1 ? owners.get(0) : null;
            }
            return all.characters.isEmpty() ? "There is no character yet." :
                    "Now choose the character to export.";
        });
    }

    private static List<CharacterTransfer.Account> owners(
            CharacterTransfer.Listing all) {
        List<CharacterTransfer.Account> out = new ArrayList<>();
        for (CharacterTransfer.Account one : all.accounts) {
            if (!all.of(one.id).isEmpty()) {
                out.add(one);
            }
        }
        return out;
    }

    private void chooseOwner() {
        final CharacterTransfer.Listing all;
        synchronized (SHARED) {
            all = SHARED.listing;
        }
        if (all == null) {
            return;
        }
        final List<CharacterTransfer.Account> owners = owners(all);
        CharSequence[] items = new CharSequence[owners.size()];
        for (int i = 0; i < items.length; ++i) {
            items[i] = owners.get(i).name + ", " + characters(all.of(
                    owners.get(i).id).size());
        }
        new AlertDialog.Builder(screen).setTitle("From which account?")
                .setItems(items, (dialog, which) -> {
                    synchronized (SHARED) {
                        if (SHARED.listing != all || SHARED.busy) {
                            return;
                        }
                        SHARED.owner = owners.get(which);
                        SHARED.entry = null;
                        SHARED.ready = null;
                    }
                    render();
                }).setNegativeButton("Cancel", null).show();
    }

    private void chooseCharacter() {
        final CharacterTransfer.Listing all;
        final CharacterTransfer.Account owner;
        synchronized (SHARED) {
            all = SHARED.listing;
            owner = SHARED.owner;
        }
        if (all == null || owner == null) {
            return;
        }
        final List<CharacterTransfer.Entry> entries = all.of(owner.id);
        CharSequence[] items = new CharSequence[entries.size()];
        for (int i = 0; i < items.length; ++i) {
            items[i] = entries.get(i).name + "\n" +
                    entries.get(i).look.text();
        }
        new AlertDialog.Builder(screen).setTitle("Which character?")
                .setItems(items, (dialog, which) ->
                        prepare(all, entries.get(which)))
                .setNegativeButton("Cancel", null).show();
    }

    private void prepare(CharacterTransfer.Listing all,
                         CharacterTransfer.Entry entry) {
        screen.answerAt(entryButton);
        if (!free()) {
            return;
        }
        synchronized (SHARED) {
            if (SHARED.listing != all) {
                return;
            }
            SHARED.entry = entry;
            SHARED.ready = null;
        }
        run("Writing the character to a file", () -> {
            CharacterTransfer.Preview ready = CharacterTransfer.export(
                    screen.layout(), screen.nativeLibDir(), entry);
            synchronized (SHARED) {
                SHARED.ready = ready;
            }
            return "The file is ready and checked. Now save it.";
        });
    }

    private void choosePlace() {
        final CharacterTransfer.Preview ready;
        synchronized (SHARED) {
            ready = SHARED.ready;
        }
        if (ready == null || !free()) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        // Any other type and some phones add an ending of their own.
        intent.setType("application/octet-stream");
        intent.putExtra(Intent.EXTRA_TITLE, CharacterTransfer.fileName(
                ready.name, new Date()));
        synchronized (SHARED) {
            SHARED.saving = ready.sha256;
        }
        if (!ask(intent, REQUEST_SAVE)) {
            synchronized (SHARED) {
                SHARED.saving = "";
            }
        }
    }

    private void save(Uri place, String wanted) {
        run("Saving the file", () -> {
            CompanionLayout layout = screen.layout();
            long bytes = CharacterTransfer.waiting(layout, wanted);
            if (bytes < 0L) {
                throw new IOException("CHARACTER_EXPORT_GONE");
            }
            ContentResolver resolver = screen.getContentResolver();
            OutputStream out = null;
            try {
                out = resolver.openOutputStream(place, "wt");
            } catch (IOException | RuntimeException ignored) {
                // Said below.
            }
            if (out == null) {
                // Nothing was written, so whatever is there stays there.
                throw new IOException("CHARACTER_SAVE_FAILED");
            }
            boolean whole = false;
            try {
                write(resolver, out, place, layout, wanted);
                whole = true;
            } finally {
                if (!whole) {
                    boolean gone = remove(resolver, place);
                    synchronized (SHARED) {
                        SHARED.tell("The character is not saved. " + (gone ?
                                "The incomplete file was removed again." :
                                "An incomplete file may be left at the " +
                                        "chosen place: do not use it, and " +
                                        "delete it there.") + " The " +
                                "character itself stays as it is.", false);
                    }
                }
            }
            CharacterTransfer.discardExport(layout);
            synchronized (SHARED) {
                SHARED.tell((SHARED.ready == null ? "The character" :
                        SHARED.ready.name) + " is saved, " +
                        ExtractionProgress.formatBytes(bytes) + ". The file " +
                        "was read back from its place: complete and " +
                        "unchanged. Import Character reads it, here or on " +
                        "another phone. It is as private as the character: " +
                        "keep it to yourself.", true);
                SHARED.dropExport();
            }
            return "The file is saved and was read back.";
        });
    }

    private static void write(ContentResolver resolver, OutputStream raw,
                              Uri place, CompanionLayout layout, String wanted)
            throws IOException {
        try (OutputStream out = raw) {
            CharacterTransfer.save(layout, wanted, out);
        } catch (IOException exc) {
            // Closing may say only now that the storage is full.
            throw String.valueOf(exc.getMessage()).startsWith("CHARACTER_") ?
                    exc : new IOException("CHARACTER_SAVE_FAILED");
        }
        InputStream back = null;
        try {
            back = resolver.openInputStream(place);
        } catch (IOException | RuntimeException ignored) {
            // Said below.
        }
        if (back == null) {
            throw new IOException("CHARACTER_SAVE_DIFFERENT");
        }
        try (InputStream in = back) {
            CharacterTransfer.verifySaved(layout, wanted, in);
        }
    }

    private static boolean remove(ContentResolver resolver, Uri place) {
        try {
            return DocumentsContract.deleteDocument(resolver, place);
        } catch (IOException | RuntimeException exc) {
            return false;
        }
    }

    private void dropExport() {
        synchronized (SHARED) {
            if (SHARED.busy) {
                screen.showProblem(WAIT);
                return;
            }
            SHARED.dropExport();
            SHARED.saving = "";
        }
        screen.forgetAnswer(exportButton);
        refresh();
    }

    // The screen may be ended while a picker is open -------------------------

    static String waitingToSave() {
        synchronized (SHARED) {
            return SHARED.saving;
        }
    }

    static void restoreWaiting(String sha256) {
        synchronized (SHARED) {
            if (SHARED.saving.isEmpty() && sha256 != null &&
                    sha256.matches("[0-9a-f]{64}")) {
                SHARED.saving = sha256;
            }
        }
    }

    /** What is typed goes to the next screen; this one is not used again. */
    void retain() {
        synchronized (SHARED) {
            if (SHARED.page != this) {
                return;
            }
            if (nameShown == SHARED.nameTurn) {
                SHARED.name(nameInput.getText().toString());
            }
            SHARED.page = null;
        }
    }
}
