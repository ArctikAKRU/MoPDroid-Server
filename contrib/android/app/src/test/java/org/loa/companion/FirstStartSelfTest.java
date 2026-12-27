package org.loa.companion;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;

import org.loa.companion.core.ActionNote;
import org.loa.companion.core.BatteryGuide;
import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.ExtractionAvailability;
import org.loa.companion.core.GameDataGaps;
import org.loa.companion.core.GameDataManifest;
import org.loa.companion.core.ImportFeedback;
import org.loa.companion.core.ImportSession;
import org.loa.companion.core.MmapReplay;
import org.loa.companion.core.SetupState;
import org.loa.companion.core.WorldSetup;

/**
 * Generate, fill the server database, Home, Start: the real classes of the
 * screen and of the extraction service, on the stubs of the app check.
 * Nothing is drawn and no server runs; what counts is whether Start asks the
 * server service. On one phone it did not until the screen was opened anew.
 */
public final class FirstStartSelfTest {
    private static final ExtractionAvailability RUNNING =
            ExtractionAvailability.of(ExtractionAvailability.RUNNING, true,
                    "", 50);
    private static final ExtractionAvailability COMPLETED =
            ExtractionAvailability.of(ExtractionAvailability.COMPLETED, true,
                    "", 100);
    private static final String WAIT =
            "Wait for game-data preparation to finish before starting";
    private static final String IMPORT = "The server database import is " +
            "running. Wait until it has finished.";

    public static void main(String[] args) throws Exception {
        Context.files = new File(args[0]);
        CompanionLayout layout = new CompanionLayout(Context.files.toPath());
        layout.ensureLayout();
        ImportSession session = ImportSession.shared();

        Context.services.put(PowerManager.class, new PowerManager());
        Context.services.put(ActivityManager.class, new ActivityManager());
        batteryNotice(layout);
        MainActivity screen = open();
        ExtractionService service = running(RUNNING);
        tell(RUNNING, "", false);
        refused(screen, WAIT);

        // The set is published, the service goes on with the database. The
        // owner leaves the app and comes back meanwhile.
        set(null, "latest", COMPLETED);
        tell(COMPLETED, "Extraction complete", true);
        check(session.beginDatabase(0L), "import begins");
        screen.onPause();
        screen.onResume();
        settle(screen);
        refused(screen, IMPORT);
        WorldSetup.end(layout, session, null, null, "");
        refused(screen, WAIT);
        call(service, "finishWorker");
        settle(screen);
        accepted(screen, "after the import, without a new screen");

        // A report that was on its way when the service ended.
        service = running(COMPLETED);
        call(service, "finishWorker");
        tell(RUNNING, "", false);
        accepted(screen, "after a late report");
        screen.onPause();
        screen.onResume();
        settle(screen);
        check(!shown(screen).equals(ExtractionAvailability.RUNNING),
                "coming back corrects the state");
        accepted(screen, "after a late report and coming back");

        // The service ends without any last word.
        service = running(RUNNING);
        tell(RUNNING, "", false);
        refused(screen, WAIT);
        service.onDestroy();
        settle(screen);
        check(!shown(screen).equals(ExtractionAvailability.RUNNING),
                "the end is noticed");
        check(note(screen).isEmpty(), "the old refusal is gone");
        accepted(screen, "after a service that was destroyed");

        // Between the tap and the first word of the service.
        set(screen, "batteryGuideShown", true);
        Activity.started.clear();
        call(screen, "startExtraction");
        check(Activity.started.size() == 1 && Activity.started.get(0).type ==
                ExtractionService.class, "extraction asked for");
        refused(screen, WAIT);
        tell(ExtractionAvailability.of(ExtractionAvailability.FAILED, true,
                "FOREGROUND_SERVICE_START_FAILED", 0), "", true);
        accepted(screen, "after an extraction that could not start");

        // The end of a start that this screen was not told about.
        set(screen, "serverActionPending", true);
        set(screen, "serverActionStartedMillis",
                android.os.SystemClock.elapsedRealtime() - 14000L);
        call(screen, "tickDashboard");
        check((Boolean) get(screen, "serverActionPending"),
                "the service has its time to answer");
        set(screen, "serverActionStartedMillis",
                android.os.SystemClock.elapsedRealtime() - 16000L);
        call(screen, "tickDashboard");
        check(!(Boolean) get(screen, "serverActionPending"),
                "a start that has ended is not pending");

        // The check of the movement maps waits for other work, blocks Start
        // while it runs and always ends with a card.
        service = running(RUNNING);
        call(screen, "startTileCheck");
        check(!session.running(), "no check during an extraction");
        call(service, "finishWorker");
        check(session.beginTiles(0L), "the check begins");
        refused(screen, "The movement maps are being checked. Wait until " +
                "this has finished, or cancel it first.");
        session.end(null);
        call(screen, "startTileCheck");
        for (int i = 0; i < 200 && session.running(); i++) {
            Thread.sleep(50L);
        }
        check(!session.running() && session.view(0L) != null &&
                session.view(0L).action == ImportFeedback.Action.CHECK_TILES,
                "a check that fails offers another try");
        settle(screen);
        accepted(screen, "after a failed check of the movement maps");

        // Imported data of another app: the check is offered as soon as the
        // import has ended, on the screen that is open.
        install(layout);
        check(session.begin(0L), "an import begins");
        check(!start(screen), "no start during an import");
        session.end(ImportFeedback.completed(null, null,
                ImportFeedback.Action.NONE));
        settle(screen);
        check(session.view(0L).action == ImportFeedback.Action.CHECK_TILES &&
                session.view(0L).detail.startsWith(
                        "Game data imported and checked."),
                "no new screen needed for the check: " +
                        session.view(0L).heading + ", valid=" +
                        SetupState.evaluate(layout).gameDataValid +
                        " open=" + MmapReplay.unsettled(layout));
        check(((GameDataGaps) get(screen, "gameDataGaps")).text().contains(
                "Map numbers: 389."), "what the set lacks is shown");
        accepted(screen, "with a check that is only offered");

        // The old screen closes after the new one has opened.
        MainActivity next = open();
        screen.onDestroy();
        running(RUNNING);
        tell(RUNNING, "", false);
        check(shown(next).equals(ExtractionAvailability.RUNNING),
                "the new screen still hears the service");
        refused(next, WAIT);
        // The screen closes while the server starts and is opened again: the
        // new one shows that start and asks for no second one.
        call(running(COMPLETED), "finishWorker");
        server("pendingAction", "starting");
        server("serviceActive", true);
        Activity.started.clear();
        next.onDestroy();
        MainActivity again = open();
        call(again, "maybeAttachRunningService");
        call(again, "onDashboardAction");
        settle(again);
        check(Activity.started.isEmpty(), "no second start");
        // It has started meanwhile; the service is still there.
        server("pendingAction", "");
        again.onPause();
        again.onResume();
        call(again, "maybeAttachRunningService");
        settle(again);
        check(Activity.started.isEmpty(), "nothing to attach to");
        server("serviceActive", false);
        System.out.println("FIRST_START_SELF_TEST_PASS");
        System.exit(0);
    }

    /** The advice in front of both routes of the first setup. */
    private static void batteryNotice(CompanionLayout layout)
            throws Exception {
        Path seen = layout.stateDir().resolve("battery-guide.txt");
        for (String route : new String[]{SetupState.ROUTE_IMPORT,
                SetupState.ROUTE_EXTRACT}) {
            MainActivity screen = open();
            Activity.opened.clear();
            choose(screen, route);
            choose(screen, route);
            check(AlertDialog.open.size() == 1 && Activity.opened.isEmpty() &&
                    !SetupState.load(layout).route.equals(route),
                    "asked once, nothing begun: " + route);
            String text = notice();
            check(text.contains(BatteryGuide.TITLE) && text.contains(
                    BatteryGuide.status(BatteryGuide.Mode.OPTIMIZED)) &&
                    text.contains(BatteryGuide.beforeSetup()) &&
                    text.contains(BatteryGuide.manualSteps()), text);

            // Back begins nothing, and the next tap asks again.
            AlertDialog.open.get(0).cancel();
            settle(screen);
            check(Activity.opened.isEmpty() && !Files.exists(seen),
                    "back begins nothing");
            choose(screen, route);
            check(AlertDialog.open.size() == 1, "asked again after back");

            // To the settings of the phone and back.
            tap(BatteryGuide.OPEN);
            check(Activity.opened.size() == 1 &&
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS.equals(
                            Activity.opened.get(0).getAction()),
                    "the page of this app");
            screen.onPause();
            PowerManager.exempt = true;
            screen.onResume();
            settle(screen);
            check(AlertDialog.open.size() == 1 && Activity.opened.size() == 1,
                    "coming back begins nothing");
            check(notice().contains(BatteryGuide.status(
                    BatteryGuide.Mode.UNRESTRICTED)), "the new state");
            PowerManager.exempt = false;
            screen.onResume();

            // A phone without such a page.
            Activity.opened = null;
            tap(BatteryGuide.OPEN);
            Activity.opened = new CopyOnWriteArrayList<>();
            check(notice().contains("did not open the page") &&
                    AlertDialog.open.size() == 1, "how to do it by hand");

            Button go = button(BatteryGuide.CONTINUE_ANYWAY);
            go.performClick();
            go.performClick();
            settle(screen);
            check(AlertDialog.open.isEmpty() && Activity.opened.size() == 1 &&
                    Intent.ACTION_OPEN_DOCUMENT_TREE.equals(
                            Activity.opened.get(0).getAction()),
                    "the folder is asked for once");
            check(SetupState.load(layout).route.equals(route) &&
                    Files.exists(seen), "the route is kept");
            choose(screen, route);
            check(AlertDialog.open.isEmpty() && Activity.opened.size() == 2,
                    "asked once only");
            screen.onDestroy();

            // The app is opened again later.
            screen = open();
            Activity.opened.clear();
            choose(screen, route);
            check(AlertDialog.open.isEmpty() && Activity.opened.size() == 1,
                    "a returning owner is not asked");
            screen.onDestroy();
            ActivityManager.restricted = true;
            screen = open();
            choose(screen, route);
            check(notice().contains(BatteryGuide.status(
                    BatteryGuide.Mode.RESTRICTED)),
                    "but told when it cannot work");
            screen.onDestroy();
            check(AlertDialog.open.isEmpty(), "closed with its screen");
            ActivityManager.restricted = false;
            Files.delete(seen);

            // Already unrestricted.
            PowerManager.exempt = true;
            screen = open();
            Activity.opened.clear();
            choose(screen, route);
            check(AlertDialog.open.isEmpty() && Activity.opened.size() == 1 &&
                    !Files.exists(seen), "nothing to advise");
            screen.onDestroy();
            PowerManager.exempt = false;
        }
        Activity.opened.clear();
    }

    private static void choose(MainActivity screen, String route)
            throws Exception {
        Method method = MainActivity.class.getDeclaredMethod(
                "chooseGameDataFolderForRoute", String.class);
        method.setAccessible(true);
        method.invoke(screen, route);
        settle(screen);
    }

    private static List<View> parts() {
        return ((LinearLayout) ((ScrollView) AlertDialog.open.get(0).view)
                .child).added;
    }

    private static String notice() {
        StringBuilder text = new StringBuilder();
        for (View part : parts()) {
            text.append(((TextView) part).getText()).append('\n');
        }
        return text.toString();
    }

    private static Button button(String label) {
        for (View part : parts()) {
            if (part instanceof Button && label.contentEquals(
                    ((Button) part).getText())) {
                return (Button) part;
            }
        }
        throw new AssertionError("no button " + label);
    }

    private static void tap(String label) {
        button(label).performClick();
    }

    private static MainActivity open() throws Exception {
        MainActivity screen = new MainActivity();
        screen.onCreate(null);
        screen.onResume();
        settle(screen);
        return screen;
    }

    /** Intact data with one tile that has no movement map and no reason. */
    private static void install(CompanionLayout layout) throws Exception {
        Path data = layout.gameDataDir();
        ByteBuffer maps = ByteBuffer.allocate(36)
                .order(ByteOrder.LITTLE_ENDIAN);
        maps.put("WDBC".getBytes(StandardCharsets.US_ASCII));
        for (int value : new int[]{1, 2, 8, 8, 389, 1}) {
            maps.putInt(value);
        }
        maps.put("\0Dungeon".getBytes(StandardCharsets.US_ASCII), 0, 8);
        maps.put(35, (byte) 0);
        write(data.resolve("dbc/Map.dbc"), maps.array());
        for (String name : new String[]{"cameras/1.m2", "maps/0001_10_10.map",
                "maps/0001_10_11.map", "vmaps/0001.vmtree",
                "vmaps/GameObjectModels.dtree", "mmaps/0001.mmap",
                "mmaps/0001_10_10.mmtile"}) {
            write(data.resolve(name), new byte[]{1});
        }
        GameDataManifest.generate(data, "enGB", "selftest").write(
                layout.gameManifest());
        write(data.resolve(".loa-game-data-staged.json"),
                GameDataManifest.read(layout.gameManifest()).markerJson()
                        .getBytes(StandardCharsets.UTF_8));
    }

    private static void write(Path file, byte[] content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, content);
    }

    private static ExtractionService running(ExtractionAvailability state)
            throws Exception {
        ExtractionService service = new ExtractionService();
        set(service, "running", true);
        set(service, "latest", state);
        return service;
    }

    private static void tell(ExtractionAvailability state, String message,
                             boolean finished) throws Exception {
        Method method = ExtractionService.class.getDeclaredMethod(
                "notifyUpdate", ExtractionAvailability.class, String.class,
                boolean.class);
        method.setAccessible(true);
        method.invoke(null, state, message, finished);
    }

    private static boolean start(MainActivity screen) throws Exception {
        Activity.started.clear();
        set(screen, "serverActionPending", false);
        Method method = MainActivity.class.getDeclaredMethod("serverAction",
                boolean.class);
        method.setAccessible(true);
        method.invoke(screen, true);
        set(screen, "serverActionPending", false);
        for (Intent intent : Activity.started) {
            if (intent.type == GameServerService.class) {
                return true;
            }
        }
        return false;
    }

    private static void refused(MainActivity screen, String why)
            throws Exception {
        check(!start(screen), "refused: " + why);
        check(why.equals(note(screen)), why + " / " + note(screen));
    }

    private static void accepted(MainActivity screen, String when)
            throws Exception {
        check(start(screen), "Start is accepted " + when + "; it said: " +
                note(screen));
    }

    /** What the Start button says below itself. */
    private static String note(MainActivity screen) throws Exception {
        Object slot = ((Map<?, ?>) get(screen, "actionSlots")).get(
                get(screen, "dashboardActionButton"));
        ActionNote note = slot == null ? null : (ActionNote) get(slot, "note");
        return note == null ? "" : note.text;
    }

    private static String shown(MainActivity screen) throws Exception {
        return ((ExtractionAvailability) get(screen,
                "extractionAvailability")).state;
    }

    /** Lets the screen finish what it reads in the background. */
    private static void settle(MainActivity screen) throws Exception {
        for (int i = 0; i < 3; i++) {
            ((ExecutorService) get(screen, "executor")).submit(() -> { })
                    .get();
        }
    }

    private static void server(String name, Object value) throws Exception {
        Field field = GameServerService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static Field field(Object target, String name) throws Exception {
        Field field = (target == null ? ExtractionService.class :
                target.getClass()).getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Object get(Object target, String name) throws Exception {
        return field(target, name).get(target);
    }

    private static void set(Object target, String name, Object value)
            throws Exception {
        field(target, name).set(target, value);
    }

    private static void call(Object target, String name) throws Exception {
        Method method = target.getClass().getDeclaredMethod(name);
        method.setAccessible(true);
        method.invoke(target);
    }

    private static void check(boolean condition, String what) {
        if (!condition) {
            System.out.println("FIRST_START_SELF_TEST_FAIL " + what);
            System.exit(1);
        }
    }
}
