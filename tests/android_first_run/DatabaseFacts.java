import java.nio.file.Path;
import java.nio.file.Paths;

import org.loa.companion.core.*;

/**
 * What the page Database Access is told by the running database. Arguments:
 * "database", private folder, helper folder, app assets.
 */
public final class DatabaseFacts {
    public static void main(String[] args) throws Exception {
        CompanionLayout layout = new CompanionLayout(Paths.get(args[1]));
        Path libs = Paths.get(args[2]);
        DatabaseAccess told = CompanionOperations.databaseAccess(layout, libs);
        System.out.println("DATABASE private=" + told.privateOnly() +
                " configured=" + DatabaseAccess.configuredPrivate(layout) +
                " engine=" + told.engine() + " login=" + told.login);
    }
}
