package org.loa.companion.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;

/** The app's side of moving a character, with a helper that is made up. */
final class CharacterTransferSelfTest {
    private static final String A = repeat("a1", 32);
    private static final String B = repeat("b2", 32);
    private static final String LOOK = " race=1 class=8 gender=1 level=85";
    private static final String CONTENTS = " items=8 stored=2 pets=1 " +
            "spells=1268 skills=1 quests=0 quests_done=2 achievements=3 " +
            "reputations=1 currencies=1";
    private static final String PREVIEW = "COMPANION_CHARACTER_PREVIEW " +
            "name_hex=" + hex("Oldname") + LOOK + CONTENTS + "\n";
    private static final String LOST = "COMPANION_CHARACTER_OMITTED " +
            "reason=unknown entry=70 stacks=1 count=1 worn=1 stored=0 " +
            "holds=2 enchanted=1 transmogrified=0 reforged=0 upgraded=0 " +
            "written=0 wrapped=0 sets=0\nCOMPANION_CHARACTER_OMITTED " +
            "reason=in_unknown_bag entry=38 stacks=2 count=30 worn=0 " +
            "stored=0 holds=0 enchanted=1 transmogrified=0 reforged=0 " +
            "upgraded=0 written=0 wrapped=0 sets=2 name_hex=" +
            hex("Thing \u00e4") + "\n";
    private static final String NOTES = "COMPANION_CHARACTER_NOTE " +
            "code=ITEMS_UNKNOWN count=1\nCOMPANION_CHARACTER_NOTE " +
            "code=EFFECTS_LEFT_OUT count=13\nCOMPANION_CHARACTER_NOTE " +
            "code=REVIVED count=1\n";
    private static final String INSPECTED = "COMPANION_CHARACTER_SOURCE " +
            "format=pdump sha256=" + A + " bytes=5 rows=7 plan=" + B + "\n" +
            PREVIEW + LOST + NOTES + "COMPANION_CHARACTER_NAME state=taken " +
            "suggestion_hex=" + hex("Oldnamea") + "\n" +
            "COMPANION_CHARACTER_ACCOUNT id=1 name_hex=" + hex("FIRST") +
            " characters=2 blocked=none\nCOMPANION_CHARACTER_ACCOUNT id=3 " +
            "name_hex=" + hex("FULL") + " characters=11 " +
            "blocked=CHARACTER_ACCOUNT_FULL\nCOMPANION_CHARACTER_INSPECT_OK\n";
    private static final String IMPORTED = PREVIEW + LOST + NOTES +
            "COMPANION_CHARACTER_IMPORT_OK guid=22 account=1 rows=3824\n";
    private static final String LISTED = "COMPANION_CHARACTER_ACCOUNT id=1 " +
            "name_hex=" + hex("FIRST") + " characters=2 blocked=none\n" +
            entry(21, 1, "Resident") + entry(22, 1, "Newname") +
            "COMPANION_CHARACTER_LIST_OK\n";

    private static CompanionLayout layout;
    private static Path libs;

    private CharacterTransferSelfTest() {
    }

    static void test(Path tmp) throws Exception {
        Path base = Files.createDirectory(tmp.resolve("character"));
        libs = Files.createDirectory(base.resolve("libs"));
        layout = new CompanionLayout(base.resolve("files"));
        for (String name : new String[]{"libmariadbd.so",
                "libmariadb_cli.so"}) {
            script(name, "#!/bin/sh\nexit 1\n");
        }
        script("libcompanion_db.so", "#!/bin/sh\ncd '" + libs + "'\n" +
                "printf '%s\\n' \"$@\" > args\n" +
                "for a; do [ \"$last\" = --output ] && cat made > \"$a\"; " +
                "last=$a; done\ncat answer\ncat problem >&2\n" +
                "exit $(cat code)\n");
        taking();
        inspecting();
        bringing();
        listing();
        exporting();
        words();
    }

    private static void taking() throws Exception {
        Path picked = CharacterTransfer.dir(layout).resolve("picked");
        take("one".getBytes(StandardCharsets.UTF_8));
        take("twice".getBytes(StandardCharsets.UTF_8));
        check(new String(Files.readAllBytes(picked), StandardCharsets.UTF_8)
                .equals("twice") && PosixFilePermissions.toString(
                Files.getPosixFilePermissions(picked)).equals("rw-------") &&
                PosixFilePermissions.toString(Files.getPosixFilePermissions(
                        picked.getParent())).equals("rwx------"), "private");
        fails("CHARACTER_CANCELLED", () -> CharacterTransfer.take(layout,
                new ByteArrayInputStream(new byte[9]), () -> true));
        check(!Files.exists(picked), "nothing is left of a cancelled copy");
        // Cancelling closes the source: then neither an error nor an end of
        // it is what the file itself had to say.
        for (boolean error : new boolean[]{true, false}) {
            boolean[] cancel = {false};
            fails("CHARACTER_CANCELLED", () -> CharacterTransfer.take(layout,
                    new InputStream() {
                        @Override
                        public int read() throws IOException {
                            cancel[0] = true;
                            if (error) {
                                throw new IOException("closed");
                            }
                            return -1;
                        }
                    }, () -> cancel[0]));
            check(!Files.exists(picked), "nor of one that was closed");
        }
        fails("CHARACTER_READ_FAILED", () -> CharacterTransfer.take(layout,
                new InputStream() {
                    private int given = 0;

                    @Override
                    public int read() throws IOException {
                        if (++given > 70000) {
                            throw new IOException("/storage/somebody/file");
                        }
                        return 'x';
                    }
                }, () -> false));
        check(!Files.exists(picked), "nothing is left of half a file");
        fails("CHARACTER_FILE_TOO_LARGE", () -> CharacterTransfer.take(layout,
                new InputStream() {
                    @Override
                    public int read() {
                        return 'x';
                    }

                    @Override
                    public int read(byte[] buffer) {
                        return buffer.length;
                    }
                }, () -> false));
        // A link in its place is replaced, never followed.
        Path other = libs.resolve("other");
        Files.write(other, new byte[]{1});
        Files.createSymbolicLink(picked, other);
        take("new".getBytes(StandardCharsets.UTF_8));
        check(Files.size(other) == 1L && !Files.isSymbolicLink(picked),
                "a link is not followed");
    }

    private static void inspecting() throws Exception {
        answers(INSPECTED, "", 0);
        CharacterTransfer.Preview seen = CharacterTransfer.inspect(layout,
                libs);
        List<String> args = args();
        check(args.get(0).equals("character-inspect") && args.contains(
                "--source") && args.contains(CharacterTransfer.dir(layout)
                .resolve("picked").toString()) && args.contains(
                layout.gameDataDir().toString()), "arguments " + args);
        check(seen.name.equals("Oldname") && seen.look.text().equals(
                "Level 85 Human Mage") && seen.nameState.equals("taken") &&
                seen.firstName().equals("Oldnamea") && seen.sha256.equals(A) &&
                seen.accounts.size() == 2 && seen.accounts.get(0).blocked
                .isEmpty() && seen.accounts.get(1).blocked.equals(
                "CHARACTER_ACCOUNT_FULL"), "preview");
        check(seen.contentsText().equals("8 items, 2 items in the void " +
                "storage, 1 combat pet, 1,268 spells, 1 skill or " +
                "profession, 2 quests done, 3 achievements, 1 reputation, " +
                "1 currency"), "contents: " + seen.contentsText());
        List<String> lost = seen.leftOut();
        check(lost.size() == 3 && lost.get(0).equals("Item number 70: 1 " +
                "piece, not known to this server; worn; with enchantments " +
                "or gems; a bag with 2 things in it, which stay behind " +
                "too.") && lost.get(1).equals("Thing \u00e4 (item 38): 30 " +
                "pieces in 2 stacks, in a bag that is not known to this " +
                "server; 1 of them with enchantments or gems; part of a " +
                "saved equipment set.") && lost.get(2).equals("13 temporary " +
                "effects, such as buffs."), "left out: " + lost);
        check(seen.changed().equals(Collections.singletonList(
                "The character is alive again.")), "" + seen.changed());

        // Anything that is not understood is not half shown.
        String[] odd = {"", "x\n", INSPECTED.substring(0, 900),
                INSPECTED + "\n", INSPECTED + "hello\n",
                INSPECTED.replace("COMPANION_CHARACTER_INSPECT_OK\n", ""),
                INSPECTED.replace("INSPECT_OK", "LIST_OK"),
                INSPECTED + "COMPANION_CHARACTER_INSPECT_OK\n",
                INSPECTED.replace(PREVIEW, ""),
                INSPECTED.replace(PREVIEW, PREVIEW + PREVIEW),
                INSPECTED.replace(" level=85", ""),
                INSPECTED.replace(" level=85", " level=85 level=86"),
                INSPECTED.replace(" level=85", " level=85 extra=1"),
                INSPECTED.replace(" level=85", " level=-85"),
                INSPECTED.replace("format=pdump", "format=sql"),
                INSPECTED.replace("state=taken", "state=maybe"),
                INSPECTED.replace("reason=unknown", "reason=other"),
                INSPECTED.replace("plan=" + B, "plan=" + B.substring(2)),
                INSPECTED.replace("sha256=" + A, "sha256=" + A.toUpperCase()),
                INSPECTED.replace(hex("Oldname"), hex("Old\nname")),
                INSPECTED.replace(hex("Oldname"), "4F6"),
                INSPECTED.replace(hex("Oldname"), "4FFF"),
                INSPECTED.replace("blocked=none", "blocked=why/not"),
                INSPECTED.replace(NOTES, NOTES + NOTES)};
        for (int i = 0; i < odd.length; ++i) {
            check(i < 2 || !odd[i].equals(INSPECTED), "changed " + i);
            answers(odd[i], "", 0);
            fails("CHARACTER_OUTPUT_INVALID",
                    () -> CharacterTransfer.inspect(layout, libs));
        }
        answers("", "COMPANION_CHARACTER_FAIL code=CHARACTER_ROW_BROKEN " +
                "detail=line=5\n", 1);
        fails("CHARACTER_ROW_BROKEN", () -> CharacterTransfer.inspect(layout,
                libs));
        answers(INSPECTED, "", 1);
        fails("CHARACTER_HELPER_FAILED failed exit=1",
                () -> CharacterTransfer.inspect(layout, libs));
    }

    private static void bringing() throws Exception {
        answers(INSPECTED, "", 0);
        CharacterTransfer.Preview seen = CharacterTransfer.inspect(layout,
                libs);
        Path picked = CharacterTransfer.dir(layout).resolve("picked");
        for (String odd : new String[]{null, "", "A", "Thirteenchars",
                "Two words", "Name1", "Na-me", "Na\nme", "x' OR '1"}) {
            Files.deleteIfExists(libs.resolve("args"));
            fails("CHARACTER_NAME_INVALID", () -> CharacterTransfer.bring(
                    layout, libs, seen, 1L, odd));
            check(!Files.exists(libs.resolve("args")) &&
                    CharacterTransfer.unfinished(layout) == null,
                    "not even asked");
        }

        // The end is told: nothing is open any more.
        answers(IMPORTED, "", 0);
        CharacterTransfer.Preview done = CharacterTransfer.bring(layout, libs,
                seen, 1L, "Z\u00e4hler");
        List<String> args = args();
        check(args.get(0).equals("character-import") && after(args, "--sha256")
                .equals(A) && after(args, "--plan").equals(B) && after(args,
                "--account").equals("1") && after(args, "--name-hex").equals(
                hex("Z\u00e4hler")), "exactly what was shown: " + args);
        check(done.notes.equals(seen.notes) && done.leftOut().equals(
                seen.leftOut()) && !Files.exists(picked) &&
                CharacterTransfer.unfinished(layout) == null, "imported");

        // Refused before or during it: nothing was changed.
        for (String code : new String[]{"CHARACTER_IMPORT_FAILED",
                "CHARACTER_PLAN_CHANGED", "DB_PORT_LOCKED"}) {
            answers("", "COMPANION_CHARACTER_FAIL code=" + code + "\n", 1);
            fails(code, () -> CharacterTransfer.bring(layout, libs, seen, 1L,
                    "Newname"));
            check(CharacterTransfer.unfinished(layout) == null, code);
        }
        for (String more : new String[]{" detail=suggestion_hex=" +
                hex("Newnamea"), "", " detail=suggestion_hex=zz"}) {
            answers("", "COMPANION_CHARACTER_FAIL code=CHARACTER_NAME_TAKEN" +
                    more + "\n", 1);
            try {
                CharacterTransfer.bring(layout, libs, seen, 1L, "Newname");
                throw new AssertionError("taken");
            } catch (CharacterTransfer.NameTaken exc) {
                check(exc.suggestion.equals(more.endsWith("61") ? "Newnamea" :
                        ""), more + ": " + exc.suggestion);
            }
        }

        // Nobody knows: remembered, also by the next start of the app.
        String[][] open = {
                {"", "COMPANION_CHARACTER_FAIL code=CHARACTER_IMPORT_" +
                        "UNCERTAIN detail=different\n", "1"},
                {"", "COMPANION_CHARACTER_FAIL code=EXCEPTION\n", "1"},
                {"", "", "1"}, {"", "", "137"}, {"", "code=X\n", "139"},
                {"", "", "0"}, {IMPORTED.substring(0, 200), "", "0"},
                {IMPORTED.replace("account=1", "account=2"), "", "0"}};
        for (String[] one : open) {
            answers(one[0], one[1], Integer.parseInt(one[2]));
            fails("CHARACTER_IMPORT_UNCERTAIN", () -> CharacterTransfer.bring(
                    layout, libs, seen, 1L, "newname"));
            CharacterTransfer.Unfinished left = CharacterTransfer.unfinished(
                    layout);
            check(left != null && left.account == 1L && left.name.equals(
                    "newname"), "remembered");
            CharacterTransfer.forgetUnfinished(layout);
        }
        // Not even started.
        Path helper = libs.resolve("libcompanion_db.so");
        Files.move(helper, libs.resolve("aside"));
        try {
            CharacterTransfer.bring(layout, libs, seen, 1L, "Newname");
            throw new AssertionError("no helper");
        } catch (IOException exc) {
            check(!exc.getMessage().contains("UNCERTAIN") && CharacterTransfer
                    .unfinished(layout) == null, "no helper: " +
                    exc.getMessage());
        }
        Files.move(libs.resolve("aside"), helper);
        // A mark that cannot be read still says that something is open.
        Path mark = CharacterTransfer.dir(layout).resolve("unfinished");
        Files.write(mark, "account=x".getBytes(StandardCharsets.UTF_8));
        check(CharacterTransfer.unfinished(layout).name.isEmpty(), "damaged");
    }

    private static void listing() throws Exception {
        answers(LISTED, "", 0);
        CharacterTransfer.Listing all = CharacterTransfer.list(layout, libs);
        check(all.of(1L).size() == 2 && all.of(2L).isEmpty() &&
                all.characters.get(1).name.equals("Newname") &&
                all.characters.get(0).look.text().equals(
                        "Level 85 Human Mage"), "listing");
        check(new CharacterTransfer.Unfinished(1L, "newNAME").isIn(all) &&
                !new CharacterTransfer.Unfinished(2L, "Newname").isIn(all) &&
                !new CharacterTransfer.Unfinished(1L, "Newnam").isIn(all) &&
                !new CharacterTransfer.Unfinished(0L, "").isIn(all),
                "found by account and name");
        answers(LISTED.replace("guid=22 account=1", "guid=22 account=5"), "",
                0);
        fails("CHARACTER_OUTPUT_INVALID", () -> CharacterTransfer.list(layout,
                libs));
        answers("COMPANION_CHARACTER_LIST_OK\n", "", 0);
        check(CharacterTransfer.list(layout, libs).accounts.isEmpty(), "none");
    }

    private static void exporting() throws Exception {
        byte[] content = "a character \u00e4\n".getBytes(
                StandardCharsets.UTF_8);
        String sha = new String(hexOf(MessageDigest.getInstance("SHA-256")
                .digest(content)));
        Files.write(libs.resolve("made"), content);
        answers(LISTED, "", 0);
        CharacterTransfer.Entry entry = CharacterTransfer.list(layout, libs)
                .characters.get(0);
        String made = PREVIEW.replace(hex("Oldname"), hex("Resident")) +
                "COMPANION_CHARACTER_NOTE code=MAIL_LEFT_OUT count=1\n" +
                "COMPANION_CHARACTER_NOTE code=SPELLS_OF_ACCOUNT count=2\n" +
                "COMPANION_CHARACTER_EXPORT_OK sha256=" + sha + " bytes=" +
                content.length + "\n";
        answers(made, "", 0);
        CharacterTransfer.Preview out = CharacterTransfer.export(layout, libs,
                entry);
        check(after(args(), "--guid").equals("21") && after(args(),
                "--account").equals("1") && out.sha256.equals(sha) &&
                CharacterTransfer.waiting(layout, sha) == content.length &&
                CharacterTransfer.waiting(layout, A) == -1L &&
                CharacterTransfer.waiting(layout, null) == -1L, "export");
        check(out.leftOut().get(0).startsWith("1 mail with all") &&
                out.changed().get(0).startsWith("2 mounts and companions"),
                out.leftOut() + " " + out.changed());
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        CharacterTransfer.save(layout, sha, file);
        CharacterTransfer.verifySaved(layout, sha, new ByteArrayInputStream(
                file.toByteArray()));
        // Shorter, longer, other, unreadable.
        byte[] longer = java.util.Arrays.copyOf(content, content.length + 1);
        byte[] other = content.clone();
        other[3] ^= 1;
        for (byte[] back : new byte[][]{{}, longer, other,
                java.util.Arrays.copyOf(content, content.length - 1)}) {
            fails("CHARACTER_SAVE_DIFFERENT", () -> CharacterTransfer
                    .verifySaved(layout, sha, new ByteArrayInputStream(back)));
        }
        fails("CHARACTER_SAVE_DIFFERENT", () -> CharacterTransfer.verifySaved(
                layout, sha, new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException("gone");
                    }
                }));
        fails("CHARACTER_SAVE_FAILED", () -> CharacterTransfer.save(layout,
                sha, new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        throw new IOException("No space left on device");
                    }
                }));
        fails("CHARACTER_EXPORT_GONE", () -> CharacterTransfer.save(layout, A,
                new ByteArrayOutputStream()));
        // The private file was changed after it had been made.
        Files.write(CharacterTransfer.dir(layout).resolve("export.pdump"),
                other);
        fails("CHARACTER_EXPORT_DIFFERENT", () -> CharacterTransfer.save(
                layout, sha, new ByteArrayOutputStream()));
        CharacterTransfer.discardExport(layout);
        check(CharacterTransfer.waiting(layout, sha) == -1L, "discarded");

        // What the helper says and what it wrote have to agree.
        for (String odd : new String[]{made.replace(sha, A),
                made.replace("bytes=" + content.length, "bytes=3"),
                made.replace(hex("Resident"), hex("Another"))}) {
            answers(odd, "", 0);
            fails("CHARACTER_EXPORT_DIFFERENT", () -> CharacterTransfer.export(
                    layout, libs, entry));
            check(!Files.exists(CharacterTransfer.dir(layout).resolve(
                    "export.pdump")), "nothing waits");
        }
        answers("", "COMPANION_CHARACTER_FAIL code=CHARACTER_MISSING\n", 1);
        fails("CHARACTER_MISSING", () -> CharacterTransfer.export(layout, libs,
                entry));
    }

    private static void words() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        Date day = new Date(1798243200000L);
        check(CharacterTransfer.fileName("Resident", day).equals(
                "Resident-2026-12-26.pdump") && CharacterTransfer.fileName(
                "Z\u00e4hler", day).equals("Z\u00e4hler-2026-12-26.pdump") &&
                CharacterTransfer.fileName("../a/b\\c:*?\"<>|\n", day).equals(
                        "abc-2026-12-26.pdump") && CharacterTransfer.fileName(
                "", day).equals("Character-2026-12-26.pdump"), "file names " +
                CharacterTransfer.fileName("Resident", day));
        check(CharacterTransfer.raceName(5).equals("Undead") &&
                CharacterTransfer.raceName(22).equals("Worgen") &&
                CharacterTransfer.raceName(26).equals("Pandaren") &&
                CharacterTransfer.raceName(23).equals("(race 23)") &&
                CharacterTransfer.className(6).equals("Death Knight") &&
                CharacterTransfer.className(11).equals("Druid") &&
                CharacterTransfer.className(12).equals("(class 12)"), "names");
        check(CharacterTransfer.noteText("SOMETHING_NEW", 4L).equals(
                "Something else: SOMETHING_NEW, 4."), "never silent");
    }

    // ------------------------------------------------------------------------

    private interface Task {
        void run() throws Exception;
    }

    private static void fails(String message, Task task) throws Exception {
        try {
            task.run();
        } catch (IOException exc) {
            check(message.equals(exc.getMessage()), message + " but " +
                    exc.getMessage());
            return;
        }
        throw new AssertionError("not refused: " + message);
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("character: " + what);
        }
        CoreSelfTest.count();
    }

    private static void take(byte[] content) throws IOException {
        CharacterTransfer.take(layout, new ByteArrayInputStream(content),
                () -> false);
    }

    private static void answers(String answer, String problem, int code)
            throws IOException {
        Files.write(libs.resolve("answer"), answer.getBytes(
                StandardCharsets.UTF_8));
        Files.write(libs.resolve("problem"), problem.getBytes(
                StandardCharsets.UTF_8));
        Files.write(libs.resolve("code"), Integer.toString(code).getBytes(
                StandardCharsets.UTF_8));
    }

    private static List<String> args() throws IOException {
        return Files.readAllLines(libs.resolve("args"));
    }

    private static String after(List<String> args, String key) {
        return args.get(args.indexOf(key) + 1);
    }

    private static void script(String name, String text) throws IOException {
        Path file = libs.resolve(name);
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(
                "rwx------"));
    }

    private static String entry(int guid, int account, String name) {
        return "COMPANION_CHARACTER_ENTRY guid=" + guid + " account=" +
                account + LOOK + " name_hex=" + hex(name) + "\n";
    }

    private static String hexOf(byte[] bytes) {
        return String.format("%0" + bytes.length * 2 + "x",
                new BigInteger(1, bytes));
    }

    private static String hex(String text) {
        return hexOf(text.getBytes(StandardCharsets.UTF_8)).toUpperCase();
    }

    private static String repeat(String text, int times) {
        return String.join("", Collections.nCopies(times, text));
    }
}
