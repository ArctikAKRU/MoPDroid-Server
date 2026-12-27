package org.loa.companion.core;

/**
 * Determines whether a saved import may skip earlier stages.
 *
 * A durable progress record alone never authorizes skipping copy or cleanup:
 * staged data, the private archive copy or the persisted verification proof
 * must independently validate. If not, the record is rewound to the earliest
 * safe stage with an explanation instead of reporting completion.
 */
public final class ImportRecovery {
    public interface Evidence {
        boolean stagedDataValid();

        boolean tempSourcePresent();

        boolean privateSourcePresent();

        boolean persistedSourceValid();
    }

    public static final class Decision {
        public final String stage;
        public final String reason;

        Decision(String stage, String reason) {
            this.stage = stage;
            this.reason = reason;
        }

        public boolean rewinds() {
            return stage != null;
        }
    }

    private static final Decision KEEP = new Decision(null, "");

    private ImportRecovery() {
    }

    public static Decision evaluate(ImportProgress progress,
                                    Evidence evidence) {
        if (progress == null || evidence == null ||
                !ImportProgress.STATE_RUNNING.equals(progress.state)) {
            return KEEP;
        }
        if (ImportProgress.ROUTE_DATA.equals(progress.route)) {
            if (progress.stageComplete(ImportProgress.STAGE_CLEANUP) &&
                    !evidence.stagedDataValid()) {
                return new Decision(ImportProgress.STAGE_COPY,
                        "Saved staged game data is missing or invalid; " +
                                "copy the source again");
            }
            if (progress.stageComplete(ImportProgress.STAGE_STAGE) &&
                    !evidence.stagedDataValid()) {
                if (evidence.tempSourcePresent()) {
                    return new Decision(ImportProgress.STAGE_STAGE,
                            "Staged game data failed validation; stage it " +
                                    "again from the private copy");
                }
                return new Decision(ImportProgress.STAGE_COPY,
                        "Private game-data copy is missing; copy the " +
                                "source again");
            }
            if (progress.stageComplete(ImportProgress.STAGE_COPY) &&
                    !progress.stageComplete(ImportProgress.STAGE_STAGE) &&
                    !evidence.tempSourcePresent()) {
                return new Decision(ImportProgress.STAGE_COPY,
                        "Copied game data is missing; copy the source again");
            }
            return KEEP;
        }
        if (ImportProgress.ROUTE_ORIGINAL.equals(progress.route)) {
            if (progress.stageComplete(ImportProgress.STAGE_PERSIST) &&
                    !evidence.persistedSourceValid() &&
                    !evidence.privateSourcePresent()) {
                return new Decision(ImportProgress.STAGE_COPY,
                        "Private copy of original archives is missing; " +
                                "copy the source again");
            }
            if (progress.stageComplete(ImportProgress.STAGE_PERSIST) &&
                    !evidence.persistedSourceValid()) {
                return new Decision(ImportProgress.STAGE_VERIFY,
                        "Saved verification record is missing or invalid; " +
                                "verify the private copy again");
            }
            if (progress.stageComplete(ImportProgress.STAGE_RECHECK) &&
                    !evidence.privateSourcePresent()) {
                return new Decision(ImportProgress.STAGE_COPY,
                        "Private copy of original archives is missing; " +
                                "copy the source again");
            }
            if (progress.stageComplete(ImportProgress.STAGE_COPY) &&
                    !evidence.privateSourcePresent()) {
                return new Decision(ImportProgress.STAGE_COPY,
                        "Copied original archives are missing; copy the " +
                                "source again");
            }
        }
        return KEEP;
    }
}
