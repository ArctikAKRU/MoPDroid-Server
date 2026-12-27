package org.loa.companion;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetManager;
import android.os.Handler;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import org.loa.companion.core.AppEnd;
import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.CompanionSettings;
import org.loa.companion.core.DesiredRun;
import org.loa.companion.core.FailureRecord;
import org.loa.companion.core.PressureLog;
import org.loa.companion.core.ServerLifecycle;

/**
 * Android ends the app while the server runs and brings the service back: the
 * real server service on the stubs of the app check, with a script in place of
 * the native helper. What Android itself does is only played here.
 */
public final class ServicePersistenceSelfTest {
    private static final int SIGNALED = 2;
    private static final int USER_REQUESTED = 10;
    private static final String STOPPED = "{\"state\": \"stopped\", " +
            "\"identity\": \"none\", \"failure_class\": \"none\"}";
    private static final String RUNNING = "{\"state\": \"running\", " +
            "\"identity\": \"verified\", \"identity_verified\": true, " +
            "\"failure_class\": \"none\", \"persisted_state\": \"running\"}";

    private static CompanionLayout layout;
    private static Path helper;
    private static NotificationManager shade;
    private static GameServerService service;
    private static int startId;

    public static void main(String[] args) throws Exception {
        prepare(new File(args[0]));

        Path[] serverFiles = {layout.configDir().resolve("authserver.conf"),
                layout.configDir().resolve("worldserver.conf")};
        byte[][] asWritten = {Files.readAllBytes(serverFiles[0]),
                Files.readAllBytes(serverFiles[1])};

        // Nothing is wanted: the service leaves without a trace.
        launch();
        check(resume() == Service.START_NOT_STICKY && service.stoppedId ==
                startId && !service.foreground && calls().isEmpty(),
                "no first start by itself");

        // A tap, and commands that change nothing.
        launch();
        check(start(false) == Service.START_STICKY, "start is sticky");
        check(service.foreground && starts() == 1 && wish() != null,
                "started once: " + calls() + " " +
                        GameServerService.lastFailureDetail());
        check("Running on this phone - open for readiness".equals(
                shade.shown.text) && shade.shown.ongoing, "says it runs");
        check(start(false) == Service.START_STICKY &&
                command(GameServerService.ATTACH) == Service.START_STICKY &&
                command("org.example.UNKNOWN") == Service.START_STICKY &&
                resume() == Service.START_STICKY,
                "a refused command does not end the restart by Android");
        check(starts() == 1 && service.stoppedId == 0 && service.foreground,
                "and does not touch the server");
        int newest = startId;
        for (int i = 0; i < 100 && PressureLog.report(layout).isEmpty(); i++) {
            Thread.sleep(20L);
        }
        check(PressureLog.report(layout).contains(" importance=125 trim=0 " +
                "free_mb=3072 low_at_mb=1024 low=false processes="),
                "evidence is written: " + PressureLog.report(layout));

        // Stop also ends a service that got refused commands meanwhile.
        check(command(GameServerService.STOP) == Service.START_NOT_STICKY,
                "stop is final");
        check(service.stoppedId == newest + 1 && !service.foreground &&
                shade.shown == null && wish() == null &&
                ServerLifecycle.manualStopRequested(layout), "stopped");
        check(count("stop") == 1, "one stop");
        kill(SIGNALED, STOPPED);
        check(resume() == Service.START_NOT_STICKY && starts() == 1,
                "a stopped server stays stopped");

        // The app is killed with its server while a game opens.
        start(false);
        check(starts() == 2, "started by hand again");
        kill(SIGNALED, lost("running"));
        check(resume() == Service.START_STICKY && starts() == 3,
                "started again by itself");
        check(shade.shown.text.matches("Started again at [0-9:]{5} after " +
                "the phone ended it - log in again") && service.foreground,
                "and says so: " + shade.shown.text);
        check(count("start explicit") == 2 && count("prepare explicit") == 2,
                "a restart never takes over a pending start");
        FailureRecord loss = GameServerService.lastFailure();
        check("APP_ENDED_BY_SIGNAL".equals(loss.code()) && !loss.isOpen(),
                "the cause is kept: " + loss.diagnosticValue());
        check(wish().restarts.size() == 1, "counted");

        // It outlived the app: no second server.
        kill(SIGNALED, RUNNING);
        check(resume() == Service.START_STICKY && starts() == 3 &&
                wish().restarts.size() == 1 && service.foreground,
                "a living server is only watched again");

        // Over and over: the limit survives every end of the app.
        for (int i = 4; i <= 5; i++) {
            kill(SIGNALED, lost("running"));
            check(resume() == Service.START_STICKY && starts() == i,
                    "restart " + i);
        }
        kill(SIGNALED, lost("running"));
        resume();
        check(starts() == 5 && service.stoppedId == startId &&
                !service.foreground && wish() == null, "the limit holds");
        check(shade.shown != null && !shade.shown.ongoing &&
                shade.shown.text.contains("again and again"),
                "and is told: " + (shade.shown == null ? "" :
                        shade.shown.text));
        loss = GameServerService.lastFailure();
        check(loss.isOpen() && "APP_ENDED_BY_SIGNAL".equals(loss.code()) &&
                "RESTART_LIMIT".equals(loss.retryCode()), "on record: " +
                loss.diagnosticValue());
        service.onDestroy();
        check(shade.shown != null, "it stays after the service has gone");
        GameServerService.clearOutcome(service);
        check(shade.shown == null, "until the app is opened");
        kill(SIGNALED, lost("running"));
        check(resume() == Service.START_NOT_STICKY && starts() == 5,
                "nothing more by itself");

        // The owner's tap counts anew.
        check(start(true) == Service.START_STICKY && starts() == 6 &&
                wish().restarts.isEmpty(), "recovered by hand");

        // Cut off while starting or stopping, stopped by its own rules, or
        // not certain: no start, no stop, but a word to the owner.
        for (String[] left : new String[][]{
                {lost("starting"), "RESTART_CUT_OFF"},
                {lost("stopping"), "RESTART_CUT_OFF"},
                {STOPPED, "RESTART_STOPPED"},
                {lost("running").replace("dead", "unreadable"),
                        "RESTART_UNCLEAR"},
                {lost("running").replace("true", "false"),
                        "RESTART_UNCLEAR"},
                {RUNNING.replace("true", "false"), "RESTART_UNCLEAR"},
                {"not json", "RESTART_UNCLEAR"}}) {
            again();
            int before = calls("start") + calls("stop") + calls("prepare");
            kill(SIGNALED, left[0]);
            resume();
            loss = GameServerService.lastFailure();
            check(calls("start") + calls("stop") + calls("prepare") ==
                    before && wish() == null && service.stoppedId == startId &&
                    !service.foreground && shade.shown != null &&
                    !shade.shown.ongoing && loss.isOpen() &&
                    left[1].equals(loss.hasRetry() ? loss.retryCode() :
                            loss.code()),
                    left[1] + ": " + loss.diagnosticValue());
        }

        // Force stop and the cleaning functions of a phone are an answer.
        again();
        int before = starts();
        kill(USER_REQUESTED, lost("running"));
        resume();
        check(starts() == before && wish() == null &&
                shade.shown.text.contains("stopped by hand"),
                "a force stop is not undone");

        // Android refuses the foreground: no crash, no half-running server.
        again();
        before = starts();
        kill(SIGNALED, lost("running"));
        Service.refuseForeground = true;
        check(resume() == Service.START_NOT_STICKY && starts() == before &&
                service.stoppedId == startId && wish() == null &&
                shade.shown.text.contains("not let this app start it") &&
                AppEnd.unfinished(layout) > 0L, "refused by Android");
        Service.refuseForeground = false;
        launch();
        start(true);
        check(starts() == before + 1, "and recovered by a tap");

        // Stop is remembered before the queue gets to it.
        again();
        before = starts();
        CountDownLatch busy = new CountDownLatch(1);
        GameServerService.queue.execute(() -> {
            try {
                busy.await();
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
            }
        });
        deliver(new Intent(service, GameServerService.class).setAction(
                GameServerService.STOP));
        written();
        check(wish() == null && !ServerLifecycle.manualStopRequested(layout),
                "stop reaches the disk first");
        abandon();
        busy.countDown();
        settle();
        kill(SIGNALED, lost("running"));
        check(resume() == Service.START_NOT_STICKY && starts() == before,
                "killed while stopping");

        // Storage that answers late holds up no tap. The server starts only
        // with the wish on disk, and the last tap counts.
        kill(SIGNALED, STOPPED);
        before = starts();
        CountDownLatch slow = new CountDownLatch(1);
        GameServerService.wishes.execute(() -> {
            try {
                slow.await();
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
            }
        });
        long tapped = System.nanoTime();
        check(deliver(new Intent(service, GameServerService.class).setAction(
                GameServerService.START)) == Service.START_STICKY &&
                service.foreground, "a tap is answered");
        Thread.sleep(200L);
        check(starts() == before && wish() == null, "not before the wish");
        check(deliver(new Intent(service, GameServerService.class).setAction(
                GameServerService.STOP)) == Service.START_NOT_STICKY &&
                System.nanoTime() - tapped < 2000000000L, "nor is Stop held");
        slow.countDown();
        settle();
        check(wish() == null && starts() == before && !service.foreground &&
                ServerLifecycle.manualStopRequested(layout),
                "stopped in the end");

        // Stop while the service still looks at what is left.
        again();
        before = starts();
        kill(SIGNALED, lost("running").replace("dead", "unreadable"));
        GameServerService.resumeCheckMs = 100L;
        deliver(null);
        check(command(GameServerService.STOP) == Service.START_NOT_STICKY &&
                starts() == before && wish() == null &&
                service.stoppedId == startId && !service.foreground &&
                ServerLifecycle.manualStopRequested(layout),
                "stop during a restart");
        GameServerService.resumeCheckMs = 1L;

        // Failed starts are not forgotten when the app ends in between.
        again();
        before = starts();
        kill(SIGNALED, lost("running"));
        write("start-fails", "1");
        resume();
        check(starts() == before + 1 && wish().failures == 1, "failed once");
        delayed();
        check(starts() == before + 2 && wish().failures == 2, "twice");
        kill(SIGNALED, lost("running"));
        resume();
        check(starts() == before + 3 && wish().failures == 3 &&
                wish().restarts.size() == 2, "three times, two apps");
        delayed();
        check(starts() == before + 4 && wish() == null &&
                service.stoppedId == startId && shade.shown != null &&
                !shade.shown.ongoing, "and then no more");
        Files.delete(helper.resolveSibling("start-fails"));

        // The server stops by its own rules after a refused second tap: the
        // service ends as well, under the ID of that tap.
        again();
        before = starts();
        start(false);
        check(startId == 2 && service.stoppedId == 0, "only refused");
        write("status", STOPPED);
        delayed();
        check(service.stoppedId == startId && !service.foreground &&
                wish() == null && starts() == before &&
                shade.shown.text.startsWith("The server has stopped"),
                "ended with it");

        // A damaged or foreign file is no wish.
        again();
        before = starts();
        Path file = layout.stateDir().resolve("desired-run.txt");
        String good = new String(Files.readAllBytes(file),
                StandardCharsets.US_ASCII);
        for (String bad : new String[]{"", "x", good + "more\n",
                good.replace("v1", "v2"), good.replace("failures=0",
                "failures=-1"), good.replace("restarts=", "restarts=1,,2")}) {
            kill(SIGNALED, lost("running"));
            Files.write(file, bad.getBytes(StandardCharsets.US_ASCII));
            check(resume() == Service.START_NOT_STICKY &&
                    starts() == before, "not a wish: " + bad);
        }
        Files.delete(file);
        Path other = layout.stateDir().resolve("other.txt");
        Files.write(other, good.getBytes(StandardCharsets.US_ASCII));
        Files.createSymbolicLink(file, other);
        kill(SIGNALED, lost("running"));
        check(resume() == Service.START_NOT_STICKY && starts() == before,
                "no link is followed");
        Files.delete(file);

        // An app from before this file existed: attached, then it is wanted.
        kill(SIGNALED, RUNNING);
        check(command(GameServerService.ATTACH) == Service.START_STICKY &&
                wish() != null && starts() == before, "attached and wanted");
        kill(SIGNALED, lost("running"));
        check(resume() == Service.START_STICKY && starts() == before + 1,
                "and restarted");
        for (int i = 0; i < 2; i++) {
            check(starts() > 5 && java.util.Arrays.equals(asWritten[i],
                    Files.readAllBytes(serverFiles[i])),
                    "no start changes " + serverFiles[i].getFileName());
        }
        System.out.println("SERVICE_PERSISTENCE_SELF_TEST_PASS");
        System.exit(0);
    }

    static void prepare(File files) throws Exception {
        Context.files = files;
        layout = new CompanionLayout(files.toPath());
        layout.ensureLayout();
        Path libs = Files.createDirectories(files.toPath().resolveSibling(
                "persist-libs"));
        Context.nativeDir = libs.toString();
        helper = libs.resolve("libcompanion_backend.so");
        write("running", RUNNING);
        write("stopped", STOPPED);
        write("status", STOPPED);
        write("calls", "");
        write("libcompanion_backend.so", "#!/bin/sh\ncd '" + libs + "'\n" +
                "[ \"$1\" = status ] && exec cat status\n" +
                "if [ \"$1\" = hold ]; then\n" +
                "grep -q '\"stopped\"' status || " +
                "{ echo CODE=RUNTIME_NOT_STOPPED; exit 1; }\n" +
                "echo COMPANION_STOPPED_HELD; exec cat > /dev/null\nfi\n" +
                "echo \"$*\" >> calls\ncase $1 in\n" +
                "start) [ -f start-fails ] && { echo CODE=START_TIMEOUT " +
                ">&2; exit 1; }; cp running status;;\n" +
                "stop) cp stopped status;;\nesac\nexit 0\n");
        write("libmariadb_cli.so", "#!/bin/sh\nexit 0\n");
        for (String name : new String[]{"libcompanion_backend.so",
                "libmariadb_cli.so"}) {
            Files.setPosixFilePermissions(libs.resolve(name),
                    PosixFilePermissions.fromString("rwx------"));
        }

        Class<?> core = Class.forName("org.loa.companion.core.CoreSelfTest");
        Method make = core.getDeclaredMethod("runtimeFixture");
        make.setAccessible(true);
        Object fixture = make.invoke(null);
        Method source = fixture.getClass().getDeclaredMethod("source");
        source.setAccessible(true);
        Object assets = source.invoke(fixture);
        Field map = assets.getClass().getDeclaredField("files");
        map.setAccessible(true);
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) map.get(assets))
                .entrySet()) {
            AssetManager.files.put("runtime/" + entry.getKey(),
                    (byte[]) entry.getValue());
        }
        Method install = FirstStartSelfTest.class.getDeclaredMethod("install",
                CompanionLayout.class);
        install.setAccessible(true);
        install.invoke(null, layout);
        Files.write(layout.dbDataDir().resolve(".loa-init-complete"),
                ("format=loa-db-init/v1\nengine_version=11.8.10-MariaDB\n")
                        .getBytes(StandardCharsets.UTF_8));
        CompanionSettings settings = CompanionSettings.load(layout);
        String client = "BindIP = \"127.0.0.1\"\nMySQLExecutable = \"" +
                libs.resolve(
                "libmariadb_cli.so") + "\"\n";
        Files.write(layout.configDir().resolve("authserver.conf"),
                ("RealmServerPort = " + settings.authPort + "\n" + client)
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(layout.configDir().resolve("worldserver.conf"),
                ("WorldServerPort = " + settings.worldPort + "\n" + client)
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(layout.configDir().resolve("playerbots.conf"),
                "[playerbots]\n".getBytes(StandardCharsets.UTF_8));

        shade = new NotificationManager();
        Context.services.put(NotificationManager.class, shade);
        Context.services.put(ActivityManager.class, new ActivityManager());
        Handler.direct = true;
        GameServerService.resumeCheckMs = 1L;
    }

    /** A new process: whatever the last one kept in memory is gone. */
    private static void launch() throws Exception {
        still("pendingAction", "");
        still("pendingRecovery", false);
        still("pendingRecoveryDataCheck", false);
        still("lastServiceFailure", FailureRecord.empty());
        still("serviceActive", false);
        startId = 0;
        Constructor<GameServerService> create =
                GameServerService.class.getDeclaredConstructor();
        service = create.newInstance();
        service.onCreate();
    }

    /** Nothing of the old process acts any more. */
    private static void abandon() throws Exception {
        Field destroyed = GameServerService.class.getDeclaredField(
                "destroyed");
        destroyed.setAccessible(true);
        destroyed.set(service, true);
        Field pressure = GameServerService.class.getDeclaredField("pressure");
        pressure.setAccessible(true);
        if (pressure.get(service) != null) {
            ((PressureWatch) pressure.get(service)).end();
        }
        Handler.delayed.clear();
    }

    private static void kill(int reason, String status) throws Exception {
        abandon();
        settle();
        shade.shown = null;
        Thread.sleep(3L);
        ActivityManager.ends.add(0, new ApplicationExitInfo(
                System.currentTimeMillis(), reason));
        Thread.sleep(3L);
        write("status", status);
        launch();
    }

    /** A running server, started by a tap with nothing counted. */
    private static void again() throws Exception {
        kill(SIGNALED, STOPPED);
        int before = starts();
        check(start(false) == Service.START_STICKY &&
                starts() == before + 1 && wish() != null &&
                wish().failures == 0, "running again");
    }

    private static int start(boolean recovery) throws Exception {
        int answer = deliver(new Intent(service, GameServerService.class)
                .setAction(GameServerService.START).putExtra(
                        GameServerService.EXTRA_RECOVERY, recovery));
        settle();
        return answer;
    }

    private static int command(String action) throws Exception {
        int answer = deliver(new Intent(service, GameServerService.class)
                .setAction(action));
        settle();
        return answer;
    }

    private static int resume() throws Exception {
        int answer = deliver(null);
        settle();
        return answer;
    }

    private static int deliver(Intent intent) {
        return service.onStartCommand(intent, 0, ++startId);
    }

    private static void delayed() throws Exception {
        List<Runnable> due = new ArrayList<>(Handler.delayed);
        Handler.delayed.clear();
        for (Runnable action : due) {
            action.run();
        }
        settle();
    }

    private static void settle() throws Exception {
        for (int i = 0; i < 3; i++) {
            written();
            GameServerService.queue.submit(() -> { }).get();
        }
        written();
    }

    private static void written() throws Exception {
        GameServerService.wishes.submit(() -> { }).get();
    }

    private static DesiredRun wish() {
        return DesiredRun.read(layout);
    }

    private static String lost(String persisted) {
        return "{\"state\": \"degraded\", \"identity\": \"dead\", " +
                "\"identity_verified\": false, \"recovery_safe\": true, " +
                "\"failure_class\": \"identity_lost\", " +
                "\"persisted_state\": \"" + persisted + "\"}";
    }

    private static List<String> calls() throws Exception {
        return Files.readAllLines(helper.resolveSibling("calls"));
    }

    private static int calls(String verb) throws Exception {
        int found = 0;
        for (String call : calls()) {
            found += call.split(" ")[0].equals(verb) ? 1 : 0;
        }
        return found;
    }

    private static int count(String call) throws Exception {
        int found = 0;
        for (String line : calls()) {
            found += line.equals(call) || line.startsWith(call + " ") ? 1 : 0;
        }
        return found;
    }

    private static int starts() throws Exception {
        return calls("start");
    }

    static void write(String name, String text) throws Exception {
        Files.write(new File(Context.nativeDir, name).toPath(),
                text.getBytes(StandardCharsets.UTF_8));
    }

    private static void still(String name, Object value) throws Exception {
        Field field = GameServerService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static void check(boolean condition, String what) {
        if (!condition) {
            throw new AssertionError(what);
        }
    }
}
