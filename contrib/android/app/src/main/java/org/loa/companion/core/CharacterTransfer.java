package org.loa.companion.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One character out of the stopped server into a file, or from a file into an
 * account. The helper alone reads and writes characters. Here a chosen file is
 * copied to a private place, the answers of the helper are read strictly, and
 * an import whose end nobody has seen is remembered until it is known.
 */
public final class CharacterTransfer {
    /** As in companion_character.hpp. */
    public static final long MAX_BYTES = 64L * 1024L * 1024L;
    private static final Duration TIMEOUT = Duration.ofSeconds(900);
    private static final String PREFIX = "COMPANION_CHARACTER_";
    private static final Pattern LINE = Pattern.compile(PREFIX +
            "([A-Z_]{1,24})((?: [a-z0-9_]{1,24}=[A-Za-z0-9_]{1,2000}){0,24})");
    private static final Pattern NUMBER = Pattern.compile("[0-9]{1,18}");
    private static final Pattern CODE = Pattern.compile("[A-Z_]{1,48}");
    private static final Pattern SUGGESTION = Pattern.compile(
            " detail=suggestion_hex=((?:[0-9A-F]{2}){1,64})\\s*$");
    private static final String PICKED = "picked";
    private static final String EXPORT = "export.pdump";
    private static final String EXPORT_INFO = "export.info";
    private static final String UNFINISHED = "unfinished";
    private static final String UNCERTAIN = "CHARACTER_IMPORT_UNCERTAIN";

    /** The name is in use; {@code suggestion} is empty if none was found. */
    public static final class NameTaken extends IOException {
        private static final long serialVersionUID = 1L;
        public final String suggestion;

        NameTaken(String suggestion) {
            super("CHARACTER_NAME_TAKEN");
            this.suggestion = suggestion;
        }
    }

    /** An account of a person on this server. */
    public static final class Account {
        public final long id;
        public final String name;
        public final long characters;
        /** Empty, or the code that says why it takes no such character. */
        public final String blocked;

        Account(Map<String, String> line) throws IOException {
            this.id = number(line, "id");
            this.name = textOf(line, "name_hex");
            this.characters = number(line, "characters");
            String why = code(line, "blocked");
            this.blocked = "none".equals(why) ? "" : why;
        }
    }

    public static final class Entry {
        public final long guid;
        public final long account;
        public final String name;
        public final Look look;

        Entry(Map<String, String> line) throws IOException {
            this.guid = number(line, "guid");
            this.account = number(line, "account");
            this.name = textOf(line, "name_hex");
            this.look = new Look(line);
        }
    }

    /** What everybody knows a character by. */
    public static final class Look {
        public final int race;
        public final int classId;
        public final int gender;
        public final int level;

        Look(Map<String, String> line) throws IOException {
            this.race = (int) number(line, "race");
            this.classId = (int) number(line, "class");
            this.gender = (int) number(line, "gender");
            this.level = (int) number(line, "level");
        }

        public String text() {
            return "Level " + level + " " + raceName(race) + " " +
                    className(classId);
        }
    }

    /** All of one kind of item that stays behind for one reason. */
    public static final class Omitted {
        public final String reason;
        public final long entry;
        public final String name;
        private final Map<String, Long> counts = new LinkedHashMap<>();

        Omitted(Map<String, String> line) throws IOException {
            this.reason = line.get("reason");
            this.entry = number(line, "entry");
            this.name = line.containsKey("name_hex") ?
                    textOf(line, "name_hex") : "";
            for (String key : OMITTED_COUNTS) {
                counts.put(key, number(line, key));
            }
        }

        public long count(String key) {
            return counts.get(key);
        }

        public String text() {
            long pieces = count("count");
            long stacks = count("stacks");
            StringBuilder out = new StringBuilder(name.isEmpty() ?
                    "Item number " + entry : name + " (item " + entry + ")");
            out.append(": ").append(plural(pieces, "piece", "pieces"));
            if (stacks > 1L && stacks != pieces) {
                out.append(" in ").append(stacks).append(" stacks");
            }
            out.append(", ").append(why());
            List<String> more = new ArrayList<>();
            add(more, "worn", "worn");
            add(more, "stored", "in the void storage");
            add(more, "enchanted", "with enchantments or gems");
            add(more, "transmogrified", "with a changed look");
            add(more, "reforged", "reforged");
            add(more, "upgraded", "upgraded");
            add(more, "written", "with a text");
            add(more, "wrapped", "wrapped as a gift");
            add(more, "sets", "part of a saved equipment set");
            if (count("holds") > 0L) {
                more.add("a bag with " + plural(count("holds"), "thing",
                        "things") + " in it, which " + (count("holds") == 1L ?
                        "stays" : "stay") + " behind too");
            }
            for (String one : more) {
                out.append("; ").append(one);
            }
            return out.append('.').toString();
        }

        private void add(List<String> more, String key, String words) {
            long some = count(key);
            if (some > 0L) {
                more.add(some < count("stacks") ? some + " of them " + words :
                        words);
            }
        }

        private String why() {
            switch (reason) {
                case "unknown":
                    return "not known to this server";
                case "in_unknown_bag":
                    return "in a bag that is not known to this server";
                case "mail":
                    return "still in the mail";
                default:
                    return "without a place in the file";
            }
        }
    }

    /** What an import would bring, or an export has written. */
    public static final class Preview {
        public final String name;
        public final Look look;
        /** Kind of thing to number, in the order of the helper. */
        public final Map<String, Long> contents;
        public final List<Omitted> omitted;
        public final Map<String, Long> notes;
        // Only of a file that was chosen.
        public final String format;
        public final String sha256;
        public final long bytes;
        final String plan;
        /** free, taken, reserved or invalid. */
        public final String nameState;
        public final String suggestion;
        public final List<Account> accounts;

        private Preview(Answer answer) throws IOException {
            Map<String, String> seen = answer.only("PREVIEW");
            this.name = textOf(seen, "name_hex");
            this.look = new Look(seen);
            Map<String, Long> counts = new LinkedHashMap<>();
            for (String key : CONTENTS) {
                counts.put(key, number(seen, key));
            }
            this.contents = Collections.unmodifiableMap(counts);
            List<Omitted> lost = new ArrayList<>();
            for (Map<String, String> line : answer.all("OMITTED")) {
                lost.add(new Omitted(line));
            }
            this.omitted = Collections.unmodifiableList(lost);
            Map<String, Long> told = new LinkedHashMap<>();
            for (Map<String, String> line : answer.all("NOTE")) {
                if (told.put(code(line, "code"), number(line, "count")) !=
                        null) {
                    throw invalid();
                }
            }
            this.notes = Collections.unmodifiableMap(told);
            List<Account> people = new ArrayList<>();
            if (!answer.all("INSPECT_OK").isEmpty()) {
                Map<String, String> file = answer.only("SOURCE");
                this.format = file.get("format");
                this.sha256 = digest(file, "sha256");
                this.plan = digest(file, "plan");
                this.bytes = number(file, "bytes");
                Map<String, String> state = answer.only("NAME");
                this.nameState = state.get("state");
                this.suggestion = state.containsKey("suggestion_hex") ?
                        textOf(state, "suggestion_hex") : "";
                for (Map<String, String> line : answer.all("ACCOUNT")) {
                    people.add(new Account(line));
                }
            } else {
                boolean export = !answer.all("EXPORT_OK").isEmpty();
                Map<String, String> file = export ?
                        answer.only("EXPORT_OK") : null;
                this.format = "mopdroid";
                this.sha256 = export ? digest(file, "sha256") : "";
                this.bytes = export ? number(file, "bytes") : 0L;
                this.plan = "";
                this.nameState = "";
                this.suggestion = "";
            }
            this.accounts = Collections.unmodifiableList(people);
        }

        public String formatText() {
            return "mopdroid".equals(format) ?
                    "Character file of this app, complete and undamaged" :
                    "Character dump of a server (.pdump), complete to its " +
                            "last line";
        }

        public String contentsText() {
            StringBuilder out = new StringBuilder();
            for (Map.Entry<String, Long> one : contents.entrySet()) {
                if (one.getValue() > 0L) {
                    out.append(out.length() == 0 ? "" : ", ").append(
                            plural(one.getValue(),
                                    CONTENTS_WORDS.get(one.getKey())[0],
                                    CONTENTS_WORDS.get(one.getKey())[1]));
                }
            }
            return out.toString();
        }

        /** One line for each thing that is not carried over. */
        public List<String> leftOut() {
            List<String> out = new ArrayList<>();
            for (Omitted one : omitted) {
                out.add(one.text());
            }
            for (Map.Entry<String, Long> note : notes.entrySet()) {
                String words = noteText(note.getKey(), note.getValue());
                if (!words.isEmpty() && !CHANGES.contains(note.getKey())) {
                    out.add(words);
                }
            }
            return out;
        }

        /** What is there afterwards, but not as before. */
        public List<String> changed() {
            List<String> out = new ArrayList<>();
            for (Map.Entry<String, Long> note : notes.entrySet()) {
                if (CHANGES.contains(note.getKey())) {
                    out.add(noteText(note.getKey(), note.getValue()));
                }
            }
            return out;
        }

        /** The name to begin with: its own if it is free. */
        public String firstName() {
            return "free".equals(nameState) ? name : suggestion;
        }
    }

    public static final class Listing {
        public final List<Account> accounts;
        public final List<Entry> characters;

        private Listing(Answer answer) throws IOException {
            List<Account> people = new ArrayList<>();
            Set<Long> ids = new HashSet<>();
            for (Map<String, String> line : answer.all("ACCOUNT")) {
                Account one = new Account(line);
                people.add(one);
                ids.add(one.id);
            }
            List<Entry> all = new ArrayList<>();
            for (Map<String, String> line : answer.all("ENTRY")) {
                Entry one = new Entry(line);
                if (!ids.contains(one.account)) {
                    throw invalid();
                }
                all.add(one);
            }
            this.accounts = Collections.unmodifiableList(people);
            this.characters = Collections.unmodifiableList(all);
        }

        public List<Entry> of(long account) {
            List<Entry> out = new ArrayList<>();
            for (Entry one : characters) {
                if (one.account == account) {
                    out.add(one);
                }
            }
            return out;
        }
    }

    /** An import whose end was not seen. */
    public static final class Unfinished {
        public final long account;
        public final String name;

        Unfinished(long account, String name) {
            this.account = account;
            this.name = name;
        }

        /** It is stored as a whole or not at all, so the name decides. */
        public boolean isIn(Listing listing) {
            for (Entry one : listing.of(account)) {
                if (one.name.equalsIgnoreCase(name)) {
                    return true;
                }
            }
            return false;
        }
    }

    private static final List<String> CONTENTS = Arrays.asList("items",
            "stored", "pets", "spells", "skills", "quests", "quests_done",
            "achievements", "reputations", "currencies");
    private static final Map<String, String[]> CONTENTS_WORDS =
            new LinkedHashMap<>();
    private static final List<String> OMITTED_COUNTS = Arrays.asList("stacks",
            "count", "worn", "stored", "holds", "enchanted", "transmogrified",
            "reforged", "upgraded", "written", "wrapped", "sets");
    private static final Set<String> REASONS = new HashSet<>(Arrays.asList(
            "unknown", "in_unknown_bag", "mail", "without_place"));
    private static final Set<String> NAME_STATES = new HashSet<>(Arrays.asList(
            "free", "taken", "reserved", "invalid"));
    private static final Set<String> CHANGES = new HashSet<>(Arrays.asList(
            "PLACED_AT_HOME", "REVIVED", "SPELLS_OF_ACCOUNT"));
    /** Kind of line to its words, those that may be missing with a "?". */
    private static final Map<String, List<String>> KINDS =
            new LinkedHashMap<>();

    static {
        CONTENTS_WORDS.put("items", new String[]{"item", "items"});
        CONTENTS_WORDS.put("stored", new String[]{"item in the void storage",
                "items in the void storage"});
        CONTENTS_WORDS.put("pets", new String[]{"combat pet", "combat pets"});
        CONTENTS_WORDS.put("spells", new String[]{"spell", "spells"});
        CONTENTS_WORDS.put("skills", new String[]{"skill or profession",
                "skills and professions"});
        CONTENTS_WORDS.put("quests", new String[]{"quest in progress",
                "quests in progress"});
        CONTENTS_WORDS.put("quests_done", new String[]{"quest done",
                "quests done"});
        CONTENTS_WORDS.put("achievements", new String[]{"achievement",
                "achievements"});
        CONTENTS_WORDS.put("reputations", new String[]{"reputation",
                "reputations"});
        CONTENTS_WORDS.put("currencies", new String[]{"currency",
                "currencies"});
        List<String> look = Arrays.asList("name_hex", "race", "class",
                "gender", "level");
        List<String> preview = new ArrayList<>(look);
        preview.addAll(CONTENTS);
        List<String> entry = new ArrayList<>(look);
        entry.addAll(Arrays.asList("guid", "account"));
        List<String> lost = new ArrayList<>(OMITTED_COUNTS);
        lost.addAll(Arrays.asList("reason", "entry", "name_hex?"));
        KINDS.put("SOURCE", Arrays.asList("format", "sha256", "bytes", "rows",
                "plan"));
        KINDS.put("PREVIEW", preview);
        KINDS.put("OMITTED", lost);
        KINDS.put("NOTE", Arrays.asList("code", "count"));
        KINDS.put("NAME", Arrays.asList("state", "suggestion_hex?"));
        KINDS.put("ACCOUNT", Arrays.asList("id", "name_hex", "characters",
                "blocked"));
        KINDS.put("ENTRY", entry);
        KINDS.put("INSPECT_OK", Collections.<String>emptyList());
        KINDS.put("LIST_OK", Collections.<String>emptyList());
        KINDS.put("IMPORT_OK", Arrays.asList("guid", "account", "rows"));
        KINDS.put("EXPORT_OK", Arrays.asList("sha256", "bytes"));
    }

    private CharacterTransfer() {
    }

    public static Path dir(CompanionLayout layout) {
        return layout.dbDir().resolve("character");
    }

    /**
     * Copies the chosen file to a private place. Nothing of it is looked at
     * here, and nothing else can change it from then on.
     */
    public static void take(CompanionLayout layout, InputStream input,
                            BooleanSupplier cancelled) throws IOException {
        Path file = fresh(layout, PICKED);
        boolean whole = false;
        try (OutputStream out = create(file)) {
            byte[] buffer = new byte[65536];
            long total = 0L;
            for (;;) {
                if (cancelled.getAsBoolean()) {
                    throw new IOException("CHARACTER_CANCELLED");
                }
                int n;
                try {
                    n = input.read(buffer);
                } catch (IOException | RuntimeException exc) {
                    // Cancelling closes a source that no longer answers.
                    throw new IOException(cancelled.getAsBoolean() ?
                            "CHARACTER_CANCELLED" : "CHARACTER_READ_FAILED");
                }
                if (n < 0) {
                    if (cancelled.getAsBoolean()) {
                        throw new IOException("CHARACTER_CANCELLED");
                    }
                    break;
                }
                total += n;
                if (total > MAX_BYTES) {
                    throw new IOException("CHARACTER_FILE_TOO_LARGE");
                }
                write(out, buffer, n);
            }
            whole = true;
        } finally {
            if (!whole) {
                Files.deleteIfExists(file);
            }
        }
    }

    /** Reads the private copy and says what an import would do. */
    public static Preview inspect(CompanionLayout layout, Path nativeLibDir)
            throws IOException {
        HelperRunner.Result result = CompanionOperations.character(layout,
                nativeLibDir, TIMEOUT, "character-inspect",
                "--source", file(layout, PICKED).toString(),
                "--game-data-dir", layout.gameDataDir().toString());
        return new Preview(answer(result, "INSPECT_OK"));
    }

    /**
     * Brings in what {@code preview} has shown, and nothing else: the helper
     * refuses another file, and another result from the same file.
     */
    public static Preview bring(CompanionLayout layout, Path nativeLibDir,
                                Preview preview, long account, String name)
            throws IOException {
        if (!possibleName(name)) {
            throw new IOException("CHARACTER_NAME_INVALID");
        }
        String hex = hex(name);
        Path mark = file(layout, UNFINISHED);
        ensureDir(layout);
        FileModes.writeAtomic(mark, "account=" + account + "\nname_hex=" +
                hex + "\n");
        HelperRunner.Result result;
        try {
            result = CompanionOperations.character(layout, nativeLibDir,
                    TIMEOUT, "character-import",
                    "--source", file(layout, PICKED).toString(),
                    "--game-data-dir", layout.gameDataDir().toString(),
                    "--sha256", preview.sha256, "--plan", preview.plan,
                    "--account", Long.toString(account), "--name-hex", hex);
        } catch (IOException exc) {
            if ("HELPER_INTERRUPTED".equals(exc.getMessage())) {
                throw new IOException(UNCERTAIN);
            }
            Files.deleteIfExists(mark);         // it was never started
            throw exc;
        }
        String code = result.errorCode();
        if (!result.ok() && !result.timedOut && result.exitCode == 1 &&
                !code.isEmpty() && !UNCERTAIN.equals(code) &&
                !"EXCEPTION".equals(code)) {
            Files.deleteIfExists(mark);         // it says that nothing changed
            if ("CHARACTER_NAME_TAKEN".equals(code)) {
                throw new NameTaken(suggestion(result.stderr));
            }
            throw new IOException(code);
        }
        Preview done;
        try {
            Answer answer = answer(result, "IMPORT_OK");
            if (number(answer.only("IMPORT_OK"), "account") != account) {
                throw invalid();
            }
            done = new Preview(answer);
        } catch (IOException exc) {
            throw new IOException(UNCERTAIN);
        }
        Files.deleteIfExists(mark);
        Files.deleteIfExists(file(layout, PICKED));
        return done;
    }

    /** Null if every import so far has told its end. */
    public static Unfinished unfinished(CompanionLayout layout) {
        try {
            Path mark = file(layout, UNFINISHED);
            if (!Files.exists(mark, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            Matcher found = Pattern.compile("account=([0-9]{1,10})\n" +
                    "name_hex=((?:[0-9A-F]{2}){1,64})\n").matcher(small(mark));
            if (found.matches()) {
                return new Unfinished(Long.parseLong(found.group(1)),
                        unhex(found.group(2)));
            }
        } catch (IOException | RuntimeException exc) {
            // It was there, so it still has to be told.
        }
        return new Unfinished(0L, "");
    }

    /** After its end was told. */
    public static void forgetUnfinished(CompanionLayout layout)
            throws IOException {
        Files.deleteIfExists(file(layout, UNFINISHED));
    }

    public static Listing list(CompanionLayout layout, Path nativeLibDir)
            throws IOException {
        return new Listing(answer(CompanionOperations.character(layout,
                nativeLibDir, TIMEOUT, "character-list"), "LIST_OK"));
    }

    /** Writes the character to a private file, ready for {@link #save}. */
    public static Preview export(CompanionLayout layout, Path nativeLibDir,
                                 Entry entry) throws IOException {
        Files.deleteIfExists(file(layout, EXPORT_INFO));
        Path file = fresh(layout, EXPORT);
        boolean ready = false;
        try {
            Preview made = new Preview(answer(CompanionOperations.character(
                    layout, nativeLibDir, TIMEOUT, "character-export",
                    "--guid", Long.toString(entry.guid),
                    "--account", Long.toString(entry.account),
                    "--output", file.toString()), "EXPORT_OK"));
            if (!made.name.equals(entry.name)) {
                throw new IOException("CHARACTER_EXPORT_DIFFERENT");
            }
            try (InputStream in = open(file)) {
                compare(in, made.sha256, made.bytes,
                        "CHARACTER_EXPORT_DIFFERENT");
            }
            FileModes.writeAtomic(file(layout, EXPORT_INFO), "sha256=" +
                    made.sha256 + "\nbytes=" + made.bytes + "\n");
            ready = true;
            return made;
        } finally {
            if (!ready) {
                Files.deleteIfExists(file);
            }
        }
    }

    /** The length of the export that waits, or -1 if it is another or none. */
    public static long waiting(CompanionLayout layout, String sha256) {
        try {
            Matcher found = Pattern.compile("sha256=([0-9a-f]{64})\n" +
                    "bytes=([0-9]{1,9})\n").matcher(small(file(layout,
                            EXPORT_INFO)));
            return found.matches() && found.group(1).equals(sha256) ?
                    Long.parseLong(found.group(2)) : -1L;
        } catch (IOException | RuntimeException exc) {
            return -1L;
        }
    }

    /** Writes the waiting export to the place that was chosen for it. */
    public static void save(CompanionLayout layout, String sha256,
                            OutputStream out) throws IOException {
        long bytes = waiting(layout, sha256);
        if (bytes < 0L) {
            throw new IOException("CHARACTER_EXPORT_GONE");
        }
        MessageDigest digest = sha256();
        long total = 0L;
        try (InputStream in = open(file(layout, EXPORT))) {
            byte[] buffer = new byte[65536];
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                digest.update(buffer, 0, n);
                total += n;
                try {
                    out.write(buffer, 0, n);
                } catch (IOException | RuntimeException exc) {
                    throw new IOException("CHARACTER_SAVE_FAILED");
                }
            }
            try {
                out.flush();
            } catch (IOException | RuntimeException exc) {
                throw new IOException("CHARACTER_SAVE_FAILED");
            }
        }
        if (total != bytes || !sha256.equals(hexLower(digest.digest()))) {
            throw new IOException("CHARACTER_EXPORT_DIFFERENT");
        }
    }

    /** Reads back what was saved. Only then the export is a success. */
    public static void verifySaved(CompanionLayout layout, String sha256,
                                   InputStream in) throws IOException {
        compare(in, sha256, waiting(layout, sha256), "CHARACTER_SAVE_DIFFERENT");
    }

    public static void discardExport(CompanionLayout layout)
            throws IOException {
        Files.deleteIfExists(file(layout, EXPORT_INFO));
        Files.deleteIfExists(file(layout, EXPORT));
    }

    public static void discardPicked(CompanionLayout layout)
            throws IOException {
        Files.deleteIfExists(file(layout, PICKED));
    }

    /** Letters only, 2 to 12; the helper knows the other rules. */
    public static boolean possibleName(String name) {
        if (name == null) {
            return false;
        }
        int letters = name.codePointCount(0, name.length());
        return letters >= 2 && letters <= 12 &&
                name.codePoints().allMatch(Character::isLetter);
    }

    /** A name for the file that every storage takes. */
    public static String fileName(String name, Date now) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < name.length() && out.length() < 24; ++i) {
            if (Character.isLetterOrDigit(name.charAt(i))) {
                out.append(name.charAt(i));
            }
        }
        return (out.length() == 0 ? "Character" : out.toString()) +
                new SimpleDateFormat("-yyyy-MM-dd", Locale.US).format(now) +
                ".pdump";
    }

    public static String raceName(int race) {
        String[] names = {"", "Human", "Orc", "Dwarf", "Night Elf", "Undead",
                "Tauren", "Gnome", "Troll", "Goblin", "Blood Elf", "Draenei"};
        if (race > 0 && race < names.length) {
            return names[race];
        }
        return race == 22 ? "Worgen" : race >= 24 && race <= 26 ? "Pandaren" :
                "(race " + race + ")";
    }

    public static String className(int id) {
        String[] names = {"", "Warrior", "Paladin", "Hunter", "Rogue",
                "Priest", "Death Knight", "Shaman", "Mage", "Warlock", "Monk",
                "Druid"};
        return id > 0 && id < names.length ? names[id] : "(class " + id + ")";
    }

    /** Empty for what the list of items says already. */
    static String noteText(String code, long count) {
        switch (code) {
            case "ITEMS_UNKNOWN":
            case "ITEMS_IN_UNKNOWN_BAG":
            case "ITEMS_WITHOUT_PLACE":
                return "";
            case "MAIL_LEFT_OUT":
                return plural(count, "mail", "mails") + " with all that is " +
                        "attached. Mail is never part of a move.";
            case "SETTINGS_LEFT_OUT":
                return "Interface settings that belong to the whole account.";
            case "EFFECTS_LEFT_OUT":
                return plural(count, "temporary effect", "temporary effects") +
                        ", such as buffs.";
            case "SPELLS_UNKNOWN":
                return plural(count, "spell or talent", "spells or talents") +
                        " not known to this server.";
            case "QUESTS_UNKNOWN":
                return plural(count, "quest", "quests") + " not known to " +
                        "this server.";
            case "ACHIEVEMENTS_UNKNOWN":
                return plural(count, "achievement", "achievements") +
                        " not known to this server.";
            case "ACHIEVEMENTS_OF_ACCOUNT":
                return plural(count, "achievement", "achievements") +
                        " of the whole account or of a guild. A title that " +
                        "needs one of them goes at the first login.";
            case "BATTLE_PETS_OF_ACCOUNT":
                return plural(count, "battle pet", "battle pets") +
                        " of the whole account.";
            case "ADMIN_STATE_LEFT_OUT":
                return "Administrator rights and actions of the old server.";
            case "DECLINED_NAME_LEFT_OUT":
                return "The Russian forms of the old name.";
            case "MAKERS_LEFT_OUT":
                return "The name of another maker on " + plural(count, "item",
                        "items") + ".";
            case "PARTS_NOT_IN_FILE":
                return "This kind of file does not have: counters of quest " +
                        "objectives, daily and weekly quests, spell charges, " +
                        "battle pets, and the pet that was out. Mounts and " +
                        "companions of " +
                        "the whole account come only if the file lists them.";
            case "ROWS_WITHOUT_ITEM":
                return plural(count, "entry", "entries") + " without an " +
                        "item, already broken on this server.";
            case "PLACED_AT_HOME":
                return "The character starts at its inn, not where it was.";
            case "REVIVED":
                return "The character is alive again.";
            case "SPELLS_OF_ACCOUNT":
                return plural(count, "mount or companion",
                        "mounts and companions") + " of the account: in the " +
                        "file they belong to the character.";
            default:
                return "Something else: " + code + ", " + count + ".";
        }
    }

    private static String plural(long count, String one, String more) {
        return String.format(Locale.US, "%,d ", count) +
                (count == 1L ? one : more);
    }

    // The answers of the helper ----------------------------------------------

    private static final class Answer {
        private final List<String> kinds = new ArrayList<>();
        private final List<Map<String, String>> lines = new ArrayList<>();

        List<Map<String, String>> all(String kind) {
            List<Map<String, String>> out = new ArrayList<>();
            for (int i = 0; i < kinds.size(); ++i) {
                if (kinds.get(i).equals(kind)) {
                    out.add(lines.get(i));
                }
            }
            return out;
        }

        Map<String, String> only(String kind) throws IOException {
            List<Map<String, String>> found = all(kind);
            if (found.size() != 1) {
                throw invalid();
            }
            return found.get(0);
        }
    }

    private static Answer answer(HelperRunner.Result result, String end)
            throws IOException {
        if (!result.ok()) {
            String code = result.errorCode();
            throw new IOException(code.isEmpty() ? "CHARACTER_HELPER_FAILED " +
                    result.redactedSummary() : code);
        }
        return parse(result.stdout, end);
    }

    /** Every line has to be understood, and the last one says it is done. */
    static Answer parse(String stdout, String end) throws IOException {
        Answer out = new Answer();
        if (!stdout.endsWith("\n")) {
            throw invalid();
        }
        for (String line : stdout.substring(0, stdout.length() - 1)
                .split("\n", -1)) {
            Matcher found = LINE.matcher(line);
            if (!found.matches() || !KINDS.containsKey(found.group(1))) {
                throw invalid();
            }
            Map<String, String> values = new LinkedHashMap<>();
            for (String word : found.group(2).trim().split(" ")) {
                int equal = word.indexOf('=');
                if (equal > 0 && values.put(word.substring(0, equal),
                        word.substring(equal + 1)) != null) {
                    throw invalid();
                }
            }
            Set<String> left = new HashSet<>(values.keySet());
            for (String key : KINDS.get(found.group(1))) {
                boolean must = !key.endsWith("?");
                if (!left.remove(must ? key : key.substring(0,
                        key.length() - 1)) && must) {
                    throw invalid();
                }
            }
            if (!left.isEmpty()) {
                throw invalid();
            }
            check(found.group(1), values);
            out.kinds.add(found.group(1));
            out.lines.add(values);
        }
        if (!end.equals(out.kinds.get(out.kinds.size() - 1))) {
            throw invalid();
        }
        out.only(end);
        return out;
    }

    private static void check(String kind, Map<String, String> values)
            throws IOException {
        if ("SOURCE".equals(kind) && !"mopdroid".equals(values.get("format")) &&
                !"pdump".equals(values.get("format")) ||
                "OMITTED".equals(kind) &&
                        !REASONS.contains(values.get("reason")) ||
                "NAME".equals(kind) &&
                        !NAME_STATES.contains(values.get("state"))) {
            throw invalid();
        }
    }

    private static IOException invalid() {
        return new IOException("CHARACTER_OUTPUT_INVALID");
    }

    private static long number(Map<String, String> line, String key)
            throws IOException {
        String value = line.get(key);
        if (value == null || !NUMBER.matcher(value).matches()) {
            throw invalid();
        }
        return Long.parseLong(value);
    }

    private static String code(Map<String, String> line, String key)
            throws IOException {
        String value = line.get(key);
        if (value == null || !("none".equals(value) ||
                CODE.matcher(value).matches())) {
            throw invalid();
        }
        return value;
    }

    private static String digest(Map<String, String> line, String key)
            throws IOException {
        String value = line.get(key);
        if (value == null || !value.matches("[0-9a-f]{64}")) {
            throw invalid();
        }
        return value;
    }

    private static String textOf(Map<String, String> line, String key)
            throws IOException {
        return unhex(line.get(key));
    }

    private static String suggestion(String stderr) {
        Matcher found = SUGGESTION.matcher(stderr);
        try {
            return found.find() ? unhex(found.group(1)) : "";
        } catch (IOException exc) {
            return "";
        }
    }

    static String unhex(String hex) throws IOException {
        if (hex == null || hex.length() % 2 != 0 ||
                !hex.matches("[0-9A-Fa-f]{2,800}")) {
            throw invalid();
        }
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; ++i) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2),
                    16);
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException exc) {
            throw invalid();
        }
        for (int i = 0; i < text.length(); ++i) {
            if (Character.isISOControl(text.charAt(i))) {
                throw invalid();
            }
        }
        return text;
    }

    private static String hex(String text) {
        return hexLower(text.getBytes(StandardCharsets.UTF_8))
                .toUpperCase(Locale.ROOT);
    }

    private static String hexLower(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            out.append(Character.forDigit((value >> 4) & 15, 16))
                    .append(Character.forDigit(value & 15, 16));
        }
        return out.toString();
    }

    // Private files ----------------------------------------------------------

    private static void ensureDir(CompanionLayout layout) throws IOException {
        layout.ensureLayout();
        FileModes.ensurePrivateDir(layout.requireWithin(dir(layout)));
    }

    private static Path file(CompanionLayout layout, String name)
            throws IOException {
        return layout.requireWithin(dir(layout).resolve(name));
    }

    private static Path fresh(CompanionLayout layout, String name)
            throws IOException {
        ensureDir(layout);
        Path file = file(layout, name);
        Files.deleteIfExists(file);
        return file;
    }

    private static OutputStream create(Path file) throws IOException {
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(
                    FileModes.MODE_0600));
            return Files.newOutputStream(file, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS);
        } catch (IOException exc) {
            throw new IOException("CHARACTER_STORAGE_FAILED");
        }
    }

    private static void write(OutputStream out, byte[] buffer, int n)
            throws IOException {
        try {
            out.write(buffer, 0, n);
        } catch (IOException exc) {
            throw new IOException("CHARACTER_STORAGE_FAILED");
        }
    }

    private static InputStream open(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("CHARACTER_EXPORT_GONE");
        }
        return Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
    }

    private static String small(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(file) > 4096L) {
            throw new IOException("CHARACTER_STORAGE_FAILED");
        }
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static void compare(InputStream in, String sha256, long bytes,
                                String code) throws IOException {
        MessageDigest digest = sha256();
        long total = 0L;
        try {
            byte[] buffer = new byte[65536];
            for (int n = in.read(buffer); n >= 0 && total <= bytes;
                 n = in.read(buffer)) {
                digest.update(buffer, 0, n);
                total += n;
            }
        } catch (IOException | RuntimeException exc) {
            throw new IOException(code);
        }
        if (total != bytes || !sha256.equals(hexLower(digest.digest()))) {
            throw new IOException(code);
        }
    }

    private static MessageDigest sha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exc) {
            throw new IOException("SHA256_UNAVAILABLE", exc);
        }
    }
}
