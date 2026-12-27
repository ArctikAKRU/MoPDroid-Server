import java.nio.file.Path;
import java.nio.file.Paths;

import org.loa.companion.core.*;

/**
 * Realm Network Settings: the calls of its screen after the question, except
 * that nobody asks whether this device has the address. Arguments: "network",
 * private folder, helper folder, app assets, mode, address.
 */
public final class Network {
    public static void main(String[] args) throws Exception {
        CompanionLayout layout = new CompanionLayout(Paths.get(args[1]));
        Path libs = Paths.get(args[2]);
        try (StoppedHold hold = StoppedHold.acquire(libs.resolve(
                "libcompanion_backend.so"), layout.backendConfig())) {
            PortSync.moveTo(layout, CompanionSettings.load(layout)
                    .withNetwork(args[4], args[5]), libs,
                    CompanionOperations.realmUpdater(layout, libs), hold);
            String[] realm = CompanionOperations.readRealm(layout, libs);
            CompanionSettings now = CompanionSettings.load(layout);
            System.out.println("NETWORK " + now.networkMode() + " " +
                    now.realmlist() + " realm=" + realm[0] + "/" + realm[1] +
                    ":" + realm[2]);
        }
    }
}
