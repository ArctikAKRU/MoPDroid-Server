import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.loa.companion.core.*;

/**
 * What GameServerService does with the server after Android ended the app: the
 * same calls in the same order. Arguments as for FirstRun; "want" stands for
 * the owner's Start, "resume" for the service that Android brings back.
 */
public final class Resume {
    public static void main(String[] args) throws Exception {
        FirstRun.at(args);
        CompanionLayout layout = FirstRun.layout;
        if ("want".equals(args[0])) {
            DesiredRun.begin(layout, System.currentTimeMillis());
            System.out.println("WANTED " + (DesiredRun.read(layout) != null));
            return;
        }
        if (DesiredRun.read(layout) == null) {
            System.out.println("AFTER_END NOT_WANTED");
            return;
        }
        ServerLifecycle.AfterEnd next = ServerLifecycle.AfterEnd.UNCLEAR;
        String text = "";
        for (int i = 0; i < 10 &&
                next == ServerLifecycle.AfterEnd.UNCLEAR; i++) {
            if (i > 0) {
                Thread.sleep(2000L);
            }
            HelperRunner.Result status = HelperRunner.status(
                    FirstRun.lib("backend"), layout.backendConfig());
            text = status.stdout;
            next = !status.ok() ? next : ServerLifecycle.afterAppEnd(
                    field(text, "state"), field(text, "failure_class"),
                    field(text, "identity"),
                    "true".equals(field(text, "identity_verified")),
                    "true".equals(field(text, "recovery_safe")),
                    field(text, "persisted_state"));
        }
        boolean allowed = next == ServerLifecycle.AfterEnd.RESTART &&
                DesiredRun.allowRestart(layout, System.currentTimeMillis());
        System.out.println("AFTER_END " + next + " allowed=" + allowed);
        if (allowed) {
            FirstRun.start(true);
        } else if (next == ServerLifecycle.AfterEnd.UNCLEAR) {
            System.out.println(text);
        }
    }

    private static String field(String json, String name) {
        Matcher found = Pattern.compile("\"" + name +
                "\": *(?:\"([^\"]*)\"|([a-z]+))").matcher(json);
        return !found.find() ? "" : found.group(1) == null ?
                found.group(2) : found.group(1);
    }
}
