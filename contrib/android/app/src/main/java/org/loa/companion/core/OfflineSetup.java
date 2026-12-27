package org.loa.companion.core;

import java.io.IOException;
import java.nio.file.Path;

public final class OfflineSetup {
    public static final class Result {
        public final String summary;
        public final boolean initialized;
        public final boolean existing;

        Result(String summary, boolean initialized, boolean existing) {
            this.summary = summary;
            this.initialized = initialized;
            this.existing = existing;
        }
    }

    private OfflineSetup() {
    }

    public static Result ensureDatabase(CompanionLayout layout,
                                        Path nativeLibDir,
                                        RuntimeAssets.Source assets,
                                        RuntimeAssets.Listener assetListener,
                                        CompanionOperations.CancellationCheck cancellation)
            throws Exception {
        if (layout == null || nativeLibDir == null || assets == null) {
            throw new IOException("OFFLINE_SETUP_ARGUMENT_NULL");
        }
        layout.ensureLayout();
        SetupState.Snapshot before = SetupState.evaluate(layout);
        if (before.dbValid) {
            return new Result(
                    "Private database already initialized; existing data kept.",
                    false, true);
        }
        if (before.dbEvidence) {
            return new Result(
                    "Existing database files detected and left untouched.",
                    false, true);
        }
        checkCancelled(cancellation);
        RuntimeAssets.Result staged = RuntimeAssets.extract(assets,
                layout.runtimeDir(), RuntimeAssets.Limits.DEFAULT,
                assetListener);
        if (staged.cancelled) {
            throw new IOException("RUNTIME_ASSET_CANCELLED completed=" +
                    staged.completed + "/" + staged.totalFiles);
        }
        checkCancelled(cancellation);
        CompanionSettings settings = CompanionSettings.load(layout);
        HelperRunner.Result init = CompanionOperations.initDatabase(
                nativeLibDir.resolve("libcompanion_db.so"), layout,
                nativeLibDir, settings, settings.playerbotsBots);
        if (!init.ok() || !init.stdout.contains("COMPANION_DB_INIT_OK")) {
            throw new IOException("DB_INIT_FAILED " +
                    init.redactedSummary());
        }
        BackendConfig.create(layout, nativeLibDir, settings).write(
                layout.backendConfig());
        SetupState.Snapshot after = SetupState.evaluate(layout);
        if (!after.dbValid) {
            throw new IOException("DB_INIT_VERIFY_FAILED " +
                    after.repairCode);
        }
        try {
            AccountGuide.saveSkipped(layout, false);
        } catch (IOException ignored) {
        }
        checkCancelled(cancellation);
        return new Result(
                "Private database initialized offline from bundles.\n" +
                        "Runtime assets ready (files=" + staged.totalFiles +
                        ", written=" + staged.written + ", skipped=" +
                        staged.skipped + ", reset=" + staged.reset + ")",
                true, false);
    }

    private static void checkCancelled(
            CompanionOperations.CancellationCheck cancellation)
            throws IOException {
        if (cancellation != null) {
            cancellation.check();
        }
    }
}
