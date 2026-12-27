import java.nio.file.Path;
import java.nio.file.Paths;

import org.loa.companion.core.*;

/**
 * Accounts, Create game account, with the mark "Make this a GM account" set
 * or not. Arguments: "account", private folder, helper folder, app assets,
 * name, "true" or "false". The password comes on the standard input.
 */
public final class GameMaster {
    public static void main(String[] args) throws Exception {
        CompanionLayout layout = new CompanionLayout(Paths.get(args[1]));
        Path libs = Paths.get(args[2]);
        boolean marked = Boolean.parseBoolean(args[5]);
        String password = new java.io.BufferedReader(
                new java.io.InputStreamReader(System.in)).readLine();
        HelperRunner.Result made = CompanionOperations.createAccount(
                libs.resolve("libcompanion_db.so"), layout, libs, args[4],
                password, marked);
        if (!made.ok()) {
            throw new java.io.IOException(made.redactedSummary());
        }
        System.out.println(AccountAdmin.createdSummary(made.stdout, marked));
    }
}
