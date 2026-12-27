package org.loa.companion;

import android.app.AlertDialog;
import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.ExtractionAvailability;
import org.loa.companion.core.ExtractionProgress;
import org.loa.companion.core.ExtractionThermal;
import org.loa.companion.core.ImportFeedback;
import org.loa.companion.core.ImportProgress;
import org.loa.companion.core.ImportSession;

import static org.loa.companion.ConfigEditorSelfTest.check;
import static org.loa.companion.ConfigEditorSelfTest.get;
import static org.loa.companion.ConfigEditorSelfTest.settle;
import static org.loa.companion.ConfigEditorSelfTest.tab;

/**
 * Game data, with the real screen on the stubs of the app check, from the
 * folder that was checked to the finished set: no line may ask for a step that
 * has been taken, and every number is there once.
 */
public final class ExtractionPageSelfTest {
    private static final String RUN = "0123456789abcdef";
    private static final String CHECKED = "Original enUS game folder " +
            "checked. Nothing has been copied yet.";
    private static final String VERIFIED =
            "Original enUS game files verified.";
    /** Whoever reads one of these is asked to start. */
    private static final Pattern START = Pattern.compile("(?i)not started|" +
            "tap extract|ready to extract|confirm to copy");

    private static MainActivity screen;
    private static ExtractionService service;
    private static ExtractionProgress progress;

    public static void main(String[] args) throws Exception {
        ServicePersistenceSelfTest.prepare(new File(args[0]));
        open();
        service = new ExtractionService();
        check(source().isEmpty(), "nothing to say yet");
        Method free = ExtractionService.class.getDeclaredMethod("freeBytes",
                CompanionLayout.class);
        free.setAccessible(true);
        check((Long) free.invoke(service, new CompanionLayout(
                Context.files.toPath())) > 0L && free.invoke(service,
                new CompanionLayout(new File(Context.files, "none")
                        .toPath())).equals(
                ExtractionProgress.UNKNOWN_FREE_BYTES),
                "free space, and none where there is no storage");

        // The folder is looked at; the owner may still say no.
        call("showCheckedSource", null, "enUS", "Archives to copy: 17");
        check(source().equals(CHECKED) && AlertDialog.last != null &&
                AlertDialog.last.message.toString().contains(
                        "Archives to copy: 17"),
                "folder checked: " + page());
        check(prompts() == 0, "nothing can be started yet: " + page());

        // Copied and verified: one prompt, on the card of this import.
        call("setOriginalSourceChecking",
                "Copying and validating enUS original game archives...");
        ImportSession session = ImportSession.shared();
        check(session.begin(0L), "the copy begins");
        call("showVerifiedSource", "enUS", "Validated original MoP 5.4.8 " +
                "folder\nLocale: enUS\nCopied: 17");
        session.end(ImportFeedback.completed(ImportProgress.initial(
                "0123456789abcdef", 1L, ImportProgress.ROUTE_ORIGINAL,
                "enUS", 0L), null, ImportFeedback.Action.NONE));
        call("renderImportCards");
        check(source().equals(VERIFIED), "verified: " + page());
        check(prompts() == 2 && status().startsWith("Ready to extract") &&
                page().contains("Next: tap Extract game data on phone."),
                "one state and one prompt: " + page());

        // Started: the prompt is gone before the service has said a word.
        call("startExtraction");
        running("after the tap");
        check(numbers().isEmpty(), "nothing measured yet: " + page());

        // Under way, with percentages that differ.
        tell(ExtractionAvailability.RUNNING, "", 3, false);
        progress = ExtractionProgress.initial(RUN, 1L, 1_000L,
                ExtractionProgress.UNKNOWN_FREE_BYTES).withWorkers(4, false);
        progress = progress.advanceDelta("maps", 200, 1174, 90_000L, 91_000L);
        show();
        running("maps");
        once("Extracting maps: 200 / 1174");
        progress = progress.advanceDelta("maps", 1174, 1174, 100_000L,
                191_000L).advanceDelta("vmaps", 1, 1, 147_000L, 338_000L)
                .advanceDelta("mmaps", 0, 220, 0L, 338_000L);
        tiles(571, 0, 1131, 3608, 9724);
        show();
        running("no estimate yet");
        once("Estimated remaining: calculating");
        check(!numbers().contains("total"), "no total without an estimate");
        for (int tile = 1; tile <= 644; tile++) {
            tiles(571, tile, 1131, 3608 + tile, 9724);
        }
        show();
        running("MMaps");
        String all = numbers();
        once("Overall 44%");
        once("Generating MMaps: 30 / 220 maps complete");
        once("All maps: 4252 / 9724 tiles");
        once("Current map 0571: 644 / 1131 tiles");
        once("Estimated remaining ");
        once("Battery 35.0 \u00b0C");
        check(count(all, "%") == 1 && all.matches("(?s).*Elapsed [0-9:]+\n" +
                "Estimated remaining 1h [0-9]+m, total 1h [0-9]+m " +
                "\\(without the final checks\\)\n.*") &&
                !all.toLowerCase().contains("space") &&
                !all.contains("reused") && !all.contains("range") &&
                all.split("\n").length == 7, "compact: " + all);
        check(bar().equals("Extraction progress. Overall 44%"),
                "the bar says one thing: " + bar());
        String detail = text("extractionDetailView");
        check(detail.contains("(generated 644, skipped 0, reused 0)") &&
                detail.contains("(range ") && detail.contains("(43%)") &&
                detail.contains("Free space unknown"),
                "the rest is in Diagnostics: " + detail);

        // The screen is opened anew while it runs.
        set(service, "running", true);
        set(service, "latest", ExtractionAvailability.of(
                ExtractionAvailability.RUNNING, true, "", 44));
        set(service, "latestProgress", progress);
        set(service, "latestRunId", RUN);
        open();
        running("opened again");
        check(numbers().equals(all), "the same numbers: " + page());

        // Another folder was looked at before: that does not stay either.
        call("applyOriginalSourceInfo", CHECKED);
        tell(ExtractionAvailability.RUNNING, "", 44, false);
        check(source().isEmpty(), "the older note: " + page());

        // Paused by the heat, and a report that comes too late.
        set(service, "running", false);
        ExtractionProgress late = progress;
        progress = progress.pausedDelta(0L, progress.updatedAtMillis + 1L,
                ExtractionThermal.pauseMessage(452));
        show();
        tell(ExtractionAvailability.PAUSED, "", 44, true);
        String paused = numbers();
        check(status().startsWith("Extraction paused.") &&
                paused.contains("Overall 44%") && paused.contains("45.2") &&
                !paused.contains("Estimated") && prompts() == 0,
                "paused: " + page());
        screen.onExtractionProgress(late);
        check(numbers().equals(paused), "a late report: " + page());

        // Resumed: what was paused is not shown as if it were still so.
        call("startExtraction");
        running("resumed");
        check(numbers().isEmpty(), "no reason of the pause: " + page());
        set(service, "running", true);
        tell(ExtractionAvailability.RUNNING, "", 44, false);
        progress = progress.resumedRun("fedcba9876543210", 2L, 9_000_000L,
                -1L, 350, ExtractionProgress.recheckMessage("mmaps", 12, 220,
                        44), 4);
        show();
        running("checking saved work");
        once("Estimated remaining: recalculating");
        once("Rechecking MMap files");
        check(count(numbers(), "%") == 1 && !numbers().contains("12/220") &&
                text("extractionDetailView").contains("(12/220 verified)"),
                "one percentage while checking: " + page());

        // Failed: the error stays, the retry is offered, nothing else asks.
        set(service, "running", false);
        String reason = "EXTRACTION_STORAGE_LOW free=1";
        progress = progress.failedDelta(0L, progress.updatedAtMillis + 1L,
                reason);
        show();
        tell(ExtractionAvailability.FAILED, reason, 44, true);
        check(status().contains(reason) && prompts() == 0 &&
                !numbers().contains(reason) &&
                numbers().contains("Overall 44%") && text("extractionButton")
                .equals("Free space, then resume"), "failed: " + page());
        call("startExtraction");
        running("retried");
        check(!page().contains(reason), "the old error: " + page());

        // A folder check that failed is an error and no old instruction.
        call("applyOriginalSourceStatus", "Check failed: X", true, true);
        set(screen, "lastOriginalSourceFailed", true);
        tell(ExtractionAvailability.RUNNING, "", 44, false);
        check(source().equals("Check failed: X") && ((View) get(
                "sourceCheckRetryButton")).getVisibility() == View.VISIBLE,
                "a real error stays: " + page());

        // Finished.
        call("applyOriginalSourceInfo", "");
        call("showVerifiedSource", "enUS", "Locale: enUS");
        tell(ExtractionAvailability.RUNNING, "", 99, false);
        progress = progress.completedDelta(0L, progress.updatedAtMillis + 1L);
        show();
        tell(ExtractionAvailability.COMPLETED, "", 100, true);
        check(source().equals(VERIFIED) && prompts() == 0 &&
                status().startsWith("Extraction complete") &&
                numbers().startsWith("Overall 100%\nElapsed ") &&
                !numbers().contains("Estimated"), "finished: " + page());

        // Cancelled: the copy that was verified is gone.
        tell(ExtractionAvailability.FAILED, "Cancelled", 0, true);
        check(source().isEmpty() && status().contains("cancelled"),
                "cancelled: " + page());

        settle();
        System.out.println("EXTRACTION_PAGE_SELF_TEST_PASS");
        System.exit(0);
    }

    /** What has to hold as long as the extraction runs. */
    private static void running(String when) throws Exception {
        check(status().equals("Extracting original files on phone...") &&
                prompts() == 0, when + ": " + page());
        check(source().isEmpty() || source().equals(VERIFIED),
                when + ", source: " + page());
    }

    private static void open() throws Exception {
        ConfigEditorSelfTest.open();
        screen = ConfigEditorSelfTest.screen;
        ConfigEditorSelfTest.showTab(3);
        set(screen, "batteryGuideShown", true);
    }

    private static void tiles(int map, int done, int of, int allDone,
                              int all) {
        progress = progress.mmapProgress(map, done, of, done, 0, 0, 30, 220,
                allDone, all, 0, false, 1_100L,
                progress.updatedAtMillis + 1_100L,
                ExtractionProgress.UNKNOWN_FREE_BYTES, 350);
    }

    private static void show() {
        screen.onExtractionProgress(progress);
    }

    private static void tell(String state, String reason, int percent,
                             boolean finished) {
        screen.onExtractionUpdate(ExtractionAvailability.of(state, true,
                reason, percent), reason, finished);
    }

    private static void once(String part) throws Exception {
        check(count(page(), part) == 1, "once " + part + ": " + page());
    }

    private static int prompts() throws Exception {
        Matcher found = START.matcher(page());
        int count = 0;
        while (found.find()) {
            count++;
        }
        return count;
    }

    private static int count(String text, String part) {
        return text.split(Pattern.quote(part), -1).length - 1;
    }

    private static String source() throws Exception {
        return text("sourceCheckView");
    }

    private static String status() throws Exception {
        return text("extractionStatusView");
    }

    private static String numbers() throws Exception {
        return text("extractionProgressView");
    }

    private static String bar() throws Exception {
        return String.valueOf(((ProgressBar) get("extractionProgressBar"))
                .getContentDescription());
    }

    private static String text(String view) throws Exception {
        return ((TextView) get(view)).getText().toString();
    }

    /** What can be read on the page, hidden parts left out. */
    private static String page() throws Exception {
        return visible(tab("gameDataScreen"));
    }

    private static String visible(View view) {
        StringBuilder out = new StringBuilder();
        if (view == null || view.getVisibility() != View.VISIBLE) {
            return "";
        }
        if (view instanceof TextView) {
            out.append(((TextView) view).getText()).append('\n');
        } else if (view instanceof LinearLayout) {
            for (View part : ((LinearLayout) view).added) {
                out.append(visible(part));
            }
        }
        return out.toString();
    }

    private static void set(Object target, String name, Object value)
            throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void call(String name, Object... values)
            throws Exception {
        for (Method method : MainActivity.class.getDeclaredMethods()) {
            if (method.getName().equals(name) &&
                    method.getParameterCount() == values.length) {
                method.setAccessible(true);
                try {
                    method.invoke(screen, values);
                } catch (InvocationTargetException exc) {
                    throw new IllegalStateException(name, exc.getCause());
                }
                return;
            }
        }
        throw new NoSuchMethodException(name);
    }
}
