import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.loa.companion.core.*;

/**
 * "Use the standard address" on Home: the same calls in the same order as
 * MainActivity. Arguments: step, private folder, helper folder, app assets,
 * login port, world port. The step "gaps" says what the game data lacks.
 */
public final class Ports {
    public static void main(String[] args) throws Exception {
        CompanionLayout layout = new CompanionLayout(Paths.get(args[1]));
        if ("gaps".equals(args[0])) {
            System.out.println("GAPS " + GameDataGaps.find(layout)
                    .diagnostics() + " unsettled=" +
                    MmapReplay.unsettled(layout));
            return;
        }
        Path libs = Paths.get(args[2]);
        CompanionSettings existing = CompanionSettings.load(layout);
        if (PortSync.hasPending(layout)) {
            throw new IOException("PORT_SYNC_PENDING");
        }
        PortSync.apply(layout, existing, existing.withGamePorts(
                Integer.parseInt(args[4]), Integer.parseInt(args[5])), libs,
                (from, to) -> CompanionOperations.updateRealmPort(layout,
                        libs, from, to),
                saved -> saved.save(layout.settingsFile()));
        CompanionSettings now = CompanionSettings.load(layout);
        System.out.println("PORTS " + existing.authPort + "/" +
                existing.worldPort + " -> " + now.authPort + "/" +
                now.worldPort + " address=" +
                CompanionSettings.address(now.authPort));
    }
}
