import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;

import org.loa.companion.core.*;

/**
 * Character Management, the way the page takes. Arguments: "character-out",
 * private folder, helper folder, app assets, character, file; or
 * "character-in" with file, account and new name.
 */
public final class Characters {
    public static void main(String[] args) throws Exception {
        CompanionLayout layout = new CompanionLayout(Paths.get(args[1]));
        Path libs = Paths.get(args[2]);
        if (args[0].equals("character-out")) {
            CharacterTransfer.Listing all = CharacterTransfer.list(layout,
                    libs);
            CharacterTransfer.Entry wanted = null;
            for (CharacterTransfer.Entry one : all.characters) {
                System.out.println("LISTED " + one.name + " of " +
                        one.account + ", " + one.look.text());
                wanted = one.name.equals(args[4]) ? one : wanted;
            }
            CharacterTransfer.Preview ready = CharacterTransfer.export(layout,
                    libs, wanted);
            tell(ready);
            Path file = Paths.get(args[5]);
            Files.createFile(file, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rw-------")));
            try (OutputStream out = Files.newOutputStream(file)) {
                CharacterTransfer.save(layout, ready.sha256, out);
            }
            try (InputStream in = Files.newInputStream(file)) {
                CharacterTransfer.verifySaved(layout, ready.sha256, in);
            }
            CharacterTransfer.discardExport(layout);
            System.out.println("SAVED " + Files.size(file));
            return;
        }
        try (InputStream in = Files.newInputStream(Paths.get(args[4]))) {
            CharacterTransfer.take(layout, in, () -> false);
        }
        CharacterTransfer.Preview found = CharacterTransfer.inspect(layout,
                libs);
        tell(found);
        System.out.println("NAME " + found.nameState + " " +
                found.firstName());
        for (CharacterTransfer.Account one : found.accounts) {
            if (one.name.equals(args[5])) {
                try {
                    tell(CharacterTransfer.bring(layout, libs, found, one.id,
                            args[6]));
                    System.out.println("IMPORTED " + args[6]);
                } catch (CharacterTransfer.NameTaken taken) {
                    System.out.println("TAKEN " + taken.suggestion);
                }
            }
        }
        System.out.println("UNFINISHED " + (CharacterTransfer.unfinished(
                layout) != null));
    }

    private static void tell(CharacterTransfer.Preview one) {
        System.out.println("PREVIEW " + one.name + ", " + one.look.text() +
                ": " + one.contentsText());
        for (String line : one.leftOut()) {
            System.out.println("LEFT " + line);
        }
        for (String line : one.changed()) {
            System.out.println("CHANGED " + line);
        }
    }
}
