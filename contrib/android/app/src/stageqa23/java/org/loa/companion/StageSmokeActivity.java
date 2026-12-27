package org.loa.companion;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.nio.file.Path;

import org.loa.companion.core.StagingSmoke;

/**
 * Launcher of the staging QA build. Setup opens only after the staging check
 * has passed on this phone, so a broken helper cannot cost a long extraction.
 */
public final class StageSmokeActivity extends Activity {
    // Static so a rotation neither restarts nor loses a running check.
    private static final StringBuilder OUTPUT = new StringBuilder();
    private static boolean running;
    private static StageSmokeActivity current;

    private TextView result;
    private Button run;
    private Button setup;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setFitsSystemWindows(true);
        column.setPadding(pad, pad, pad, pad);
        TextView title = new TextView(this);
        title.setTextSize(20);
        title.setText("MoPDroid Server Stage QA");
        column.addView(title);
        TextView help = new TextView(this);
        help.setText("Separate test app. Run the staging check first. It " +
                "uses small made-up files, takes a few seconds and does not " +
                "start a server. Setup opens after it passes.");
        column.addView(help);
        run = new Button(this);
        run.setText("Run staging check");
        run.setOnClickListener(view -> startCheck());
        column.addView(run);
        setup = new Button(this);
        setup.setText("Continue to setup");
        setup.setOnClickListener(view -> startActivity(
                new Intent(this, MainActivity.class)));
        column.addView(setup);
        result = new TextView(this);
        result.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(result);
        column.addView(scroll);
        setContentView(column);
    }

    @Override
    protected void onResume() {
        super.onResume();
        synchronized (OUTPUT) {
            current = this;
        }
        refresh();
    }

    @Override
    protected void onDestroy() {
        synchronized (OUTPUT) {
            if (current == this) {
                current = null;
            }
        }
        super.onDestroy();
    }

    private Path nativeDir() {
        return new File(getApplicationInfo().nativeLibraryDir).toPath();
    }

    private void startCheck() {
        synchronized (OUTPUT) {
            if (running) {
                return;
            }
            running = true;
            OUTPUT.setLength(0);
        }
        refresh();
        final Path libs = nativeDir();
        final Path files = getFilesDir().toPath();
        final String name = getPackageName();
        new Thread(() -> {
            try {
                StagingSmoke.run(libs, files, name,
                        StageSmokeActivity::append);
            } catch (RuntimeException exc) {
                append("STAGE_SMOKE_FAIL " + exc);
            } finally {
                synchronized (OUTPUT) {
                    running = false;
                }
                refreshCurrent();
            }
        }, "stage-smoke").start();
    }

    private static void append(String line) {
        android.util.Log.i("StageSmoke", line);
        synchronized (OUTPUT) {
            OUTPUT.append(line).append('\n');
        }
        refreshCurrent();
    }

    private static void refreshCurrent() {
        StageSmokeActivity activity;
        synchronized (OUTPUT) {
            activity = current;
        }
        if (activity != null) {
            activity.runOnUiThread(activity::refresh);
        }
    }

    private void refresh() {
        String text;
        boolean busy;
        synchronized (OUTPUT) {
            text = OUTPUT.toString();
            busy = running;
        }
        boolean passed = !busy && StagingSmoke.passedBefore(nativeDir(),
                getFilesDir().toPath());
        if (text.isEmpty()) {
            text = passed ? "The staging check already passed on this " +
                    "install. You can run it again." : "Not run yet.";
        }
        result.setText(text);
        run.setEnabled(!busy);
        setup.setEnabled(passed);
    }
}
