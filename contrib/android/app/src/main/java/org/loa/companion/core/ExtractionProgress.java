package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Durable, bounded progress record for on-phone game-data extraction.
 *
 * The record survives service and process death, carries measured stage work
 * and timing, and never reports a credible time estimate until enough work has
 * completed. It is independent of runtime health and never contains file
 * contents, paths, account data or credentials.
 */
public final class ExtractionProgress {
    public static final String FORMAT_PREFIX = "loa-extraction-progress/v";
    public static final String FORMAT = "loa-extraction-progress/v5";
    public static final String LEGACY_V4_FORMAT =
            "loa-extraction-progress/v4";
    public static final String LEGACY_V3_FORMAT =
            "loa-extraction-progress/v3";
    public static final String LEGACY_V2_FORMAT =
            "loa-extraction-progress/v2";
    public static final String LEGACY_FORMAT = "loa-extraction-progress/v1";
    public static final String FILE_NAME = "extraction-progress.txt";

    public static final String STATE_RUNNING = "running";
    public static final String STATE_PAUSED = "paused";
    public static final String STATE_FAILED = "failed";
    public static final String STATE_COMPLETED = "completed";

    public static final String STAGE_VALIDATION = "validation";
    public static final String STAGE_DBC = "dbc";
    public static final String STAGE_MAPS = "maps";
    public static final String STAGE_COVERAGE = "coverage";
    public static final String STAGE_VMAPS = "vmaps";
    public static final String STAGE_MMAPS = "mmaps";
    public static final String STAGE_DATABASE = "database";
    public static final String STAGE_VERIFY = "verify";
    public static final String STAGE_COMPLETE = "complete";

    private static final String[] STAGES = new String[]{
            STAGE_VALIDATION, STAGE_DBC, STAGE_MAPS, STAGE_COVERAGE,
            STAGE_VMAPS, STAGE_MMAPS, STAGE_DATABASE, STAGE_VERIFY,
            STAGE_COMPLETE
    };
    /**
     * Shares of the whole time, as measured on one recent phone with real
     * game folders: everything up to the finished VMaps took 5 min 37 s
     * (enUS, Dec 26 2026), the whole run from 14:39 to 18:04 with one
     * interruption (enGB, Dec 24 2026), so the MMaps between 2 h 45 and
     * 3 h 20. The two last stages have no time of their own on record; an
     * import that copies and checks the same files took less than 11 minutes.
     */
    private static final int[] WEIGHTS = new int[]{
            1, 0, 1, 0, 1, 94, 1, 2, 0
    };

    public static final int UNKNOWN_TEMPERATURE = Integer.MIN_VALUE;
    public static final long UNKNOWN_FREE_BYTES = -1L;
    public static final int UNKNOWN_ETA_SECONDS = -1;
    public static final long CREDIBLE_ETA_ELAPSED_MS = 5000L;
    /** The pace of the MMaps tiles counts once both are reached. */
    public static final long MMAP_SAMPLE_MS = 60_000L;
    public static final int MMAP_SAMPLE_TILES = 20;
    /** No report for that long: the phone slept or the app was frozen. */
    public static final long MMAP_GAP_MS = 120_000L;

    private static final String RECHECKING = "Rechecking ";
    /** How long those take is not known before they begin. */
    private static final String UNTIL_CHECKS = " (without the final checks)";
    private static final long MAX_BYTES = 4096L;
    private static final int MAX_MESSAGE = 160;
    private static final int MAX_STAGE_UNITS = 10000000;
    private static final int MAX_MAP_ID = 1000000;

    public final String runId;
    public final long runSeq;
    public final String state;
    public final String stage;
    public final int stageDone;
    public final int stageTotal;
    public final int overallPercent;
    public final long elapsedMillis;
    public final long updatedAtMillis;
    public final long freeBytes;
    public final int temperatureDeciC;
    public final int etaSeconds;
    public final String message;
    public final long stageElapsedMillis;
    public final int etaTotalSeconds;
    public final int etaMinSeconds;
    public final int etaMaxSeconds;
    public final int mmapMapId;
    public final int mmapMapDone;
    public final int mmapMapTotal;
    public final int mmapMapGenerated;
    public final int mmapMapSkipped;
    public final int mmapMapReused;
    public final int mmapMapsDone;
    public final int mmapMapsTotal;
    public final int mmapTilesDone;
    public final int mmapTilesTotal;
    public final long mmapWorkElapsedMillis;
    public final int mmapReusedTiles;
    private final MmapSample sample;

    /**
     * How long new MMaps tiles take: time and tiles of the same intervals.
     * The clock starts when a new tile is finished and stops while saved work
     * is only checked, so neither that nor a downtime counts. The sample goes
     * on after an interruption, unless the number of workers has changed.
     */
    private static final class MmapSample {
        static final MmapSample NONE =
                new MmapSample(0L, 0, 0, false, false);

        final long millis;
        final int tiles;
        final int workers;
        final boolean resumed;
        /** Of this process only, never stored. */
        final boolean measuring;

        MmapSample(long millis, int tiles, int workers, boolean resumed,
                   boolean measuring) {
            this.millis = millis;
            this.tiles = tiles;
            this.workers = workers;
            this.resumed = resumed;
            this.measuring = measuring;
        }

        MmapSample startRun(int nextWorkers, boolean nextResumed) {
            boolean keep = workers == nextWorkers;
            return new MmapSample(keep ? millis : 0L, keep ? tiles : 0,
                    nextWorkers, nextResumed, false);
        }

        MmapSample stop() {
            return measuring ? new MmapSample(millis, tiles, workers,
                    resumed, false) : this;
        }

        MmapSample add(long deltaMillis, int newTiles) {
            if (deltaMillis > MMAP_GAP_MS || !measuring) {
                return newTiles > 0 ? new MmapSample(millis, tiles, workers,
                        resumed, true) : stop();
            }
            return new MmapSample(addElapsed(millis, deltaMillis),
                    Math.min(MAX_STAGE_UNITS, tiles + Math.max(0, newTiles)),
                    workers, resumed, true);
        }

        boolean reliable() {
            return measuring && millis >= MMAP_SAMPLE_MS &&
                    tiles >= MMAP_SAMPLE_TILES;
        }
    }

    private ExtractionProgress(String runId, long runSeq, String state,
                               String stage, int stageDone,
                               int stageTotal, int overallPercent,
                               long elapsedMillis, long updatedAtMillis,
                               long freeBytes, int temperatureDeciC,
                               int etaSeconds, String message,
                               long stageElapsedMillis,
                               int etaTotalSeconds, int etaMinSeconds,
                               int etaMaxSeconds, int mmapMapId,
                               int mmapMapDone, int mmapMapTotal,
                               int mmapMapGenerated, int mmapMapSkipped,
                               int mmapMapReused, int mmapMapsDone,
                               int mmapMapsTotal, int mmapTilesDone,
                               int mmapTilesTotal, MmapSample sample,
                               int mmapReusedTiles) {
        this.runId = runId;
        this.runSeq = runSeq;
        this.state = state;
        this.stage = stage;
        this.stageDone = stageDone;
        this.stageTotal = stageTotal;
        this.overallPercent = overallPercent;
        this.elapsedMillis = elapsedMillis;
        this.updatedAtMillis = updatedAtMillis;
        this.freeBytes = freeBytes;
        this.temperatureDeciC = temperatureDeciC;
        this.etaSeconds = etaSeconds;
        this.message = message;
        this.stageElapsedMillis = stageElapsedMillis;
        this.etaTotalSeconds = etaTotalSeconds;
        this.etaMinSeconds = etaMinSeconds;
        this.etaMaxSeconds = etaMaxSeconds;
        this.mmapMapId = mmapMapId;
        this.mmapMapDone = mmapMapDone;
        this.mmapMapTotal = mmapMapTotal;
        this.mmapMapGenerated = mmapMapGenerated;
        this.mmapMapSkipped = mmapMapSkipped;
        this.mmapMapReused = mmapMapReused;
        this.mmapMapsDone = mmapMapsDone;
        this.mmapMapsTotal = mmapMapsTotal;
        this.mmapTilesDone = mmapTilesDone;
        this.mmapTilesTotal = mmapTilesTotal;
        this.sample = sample;
        this.mmapWorkElapsedMillis = sample.millis;
        this.mmapReusedTiles = mmapReusedTiles;
    }

    public static ExtractionProgress initial(String runId, long runSeq,
                                             long nowMillis,
                                             long freeBytes) {
        long safeNow = Math.max(0L, nowMillis);
        return new ExtractionProgress(runId, runSeq, STATE_RUNNING,
                STAGE_VALIDATION, 0, -1, -1, 0L, safeNow,
                normalizeFree(freeBytes), UNKNOWN_TEMPERATURE,
                UNKNOWN_ETA_SECONDS, "", 0L, UNKNOWN_ETA_SECONDS,
                UNKNOWN_ETA_SECONDS, UNKNOWN_ETA_SECONDS, -1, -1, -1, 0, 0,
                0, -1, -1, -1, -1, MmapSample.NONE, 0);
    }

    /** For a new record; resumed: saved work exists, but no old record. */
    public ExtractionProgress withWorkers(int workers, boolean resumed) {
        return withSample(sample.startRun(workers, resumed));
    }

    private ExtractionProgress withSample(MmapSample next) {
        return new ExtractionProgress(runId, runSeq, state, stage,
                stageDone, stageTotal, overallPercent, elapsedMillis,
                updatedAtMillis, freeBytes, temperatureDeciC, etaSeconds,
                message, stageElapsedMillis, etaTotalSeconds, etaMinSeconds,
                etaMaxSeconds, mmapMapId, mmapMapDone, mmapMapTotal,
                mmapMapGenerated, mmapMapSkipped, mmapMapReused, mmapMapsDone,
                mmapMapsTotal, mmapTilesDone, mmapTilesTotal, next,
                mmapReusedTiles);
    }

    public boolean legacy() {
        return !ExtractionStatusStore.validRunId(runId) || runSeq <= 0L;
    }

    public ExtractionProgress bind(String nextRunId, long nextRunSeq) {
        return new ExtractionProgress(nextRunId, nextRunSeq, state, stage,
                stageDone, stageTotal, overallPercent, elapsedMillis,
                updatedAtMillis, freeBytes, temperatureDeciC, etaSeconds,
                message, stageElapsedMillis, etaTotalSeconds, etaMinSeconds,
                etaMaxSeconds, mmapMapId, mmapMapDone, mmapMapTotal,
                mmapMapGenerated, mmapMapSkipped, mmapMapReused, mmapMapsDone,
                mmapMapsTotal, mmapTilesDone, mmapTilesTotal,
                sample, mmapReusedTiles);
    }

    public ExtractionProgress advance(String stageKey, int done, int total,
                                      long nowMillis) {
        long now = Math.max(updatedAtMillis, nowMillis);
        return advanceDelta(stageKey, done, total,
                Math.max(0L, now - updatedAtMillis), now);
    }

    public ExtractionProgress advanceDelta(String stageKey, int done,
                                           int total,
                                           long elapsedDeltaMillis,
                                           long nowWallMillis) {
        return advanceDelta(stageKey, done, total, elapsedDeltaMillis,
                nowWallMillis, false);
    }

    public ExtractionProgress advanceDelta(String stageKey, int done,
                                           int total,
                                           long elapsedDeltaMillis,
                                           long nowWallMillis,
                                           boolean reused) {
        String nextStage = normalizeStage(stageKey);
        int safeTotal = total <= 0 ? -1 : Math.min(total, MAX_STAGE_UNITS);
        int safeDone = Math.max(0, Math.min(done, MAX_STAGE_UNITS));
        if (safeTotal > 0) {
            safeDone = Math.min(safeDone, safeTotal);
        }
        long now = Math.max(updatedAtMillis,
                Math.max(0L, nowWallMillis));
        long elapsed = addElapsed(elapsedMillis, elapsedDeltaMillis);
        boolean sameStage = nextStage.equals(stage);
        long nextStageElapsed = sameStage ?
                addElapsed(stageElapsedMillis, elapsedDeltaMillis) : 0L;
        MmapSample nextSample = STAGE_MMAPS.equals(nextStage) && sameStage &&
                !reused ? sample.add(elapsedDeltaMillis, 0) : sample.stop();
        int computed = STAGE_MMAPS.equals(nextStage) ?
                mmapsOverall(safeDone, safeTotal, mmapTilesDone,
                        mmapTilesTotal) :
                overallFor(nextStage, safeDone, safeTotal);
        int overall = computed;
        if (overallPercent >= 0 && computed >= 0) {
            overall = Math.max(overallPercent, computed);
        } else if (overallPercent >= 0) {
            overall = overallPercent;
        }
        if (overall >= 100) {
            overall = 99;
        }
        int mapsDone = mmapMapsDone;
        int mapsTotal = mmapMapsTotal;
        int mapId = mmapMapId;
        int mapDone = mmapMapDone;
        int mapTotal = mmapMapTotal;
        int mapGenerated = mmapMapGenerated;
        int mapSkipped = mmapMapSkipped;
        int mapReused = mmapMapReused;
        if (STAGE_MMAPS.equals(nextStage)) {
            if (safeTotal > 0) {
                mapsTotal = safeTotal;
                mapsDone = mapsDone < 0 ? safeDone :
                        Math.max(mapsDone, safeDone);
            }
            if (!sameStage) {
                mapId = -1;
                mapDone = -1;
                mapTotal = -1;
                mapGenerated = 0;
                mapSkipped = 0;
                mapReused = 0;
            }
        }
        Eta eta = computeEta(STATE_RUNNING, nextStage, safeDone, safeTotal,
                nextStageElapsed, elapsed, mmapTilesDone, mmapTilesTotal,
                nextSample);
        return new ExtractionProgress(runId, runSeq, STATE_RUNNING,
                nextStage, safeDone, safeTotal, overall, elapsed, now,
                freeBytes, temperatureDeciC, eta.seconds, "",
                nextStageElapsed, eta.total, eta.min, eta.max, mapId,
                mapDone, mapTotal, mapGenerated, mapSkipped, mapReused,
                mapsDone, mapsTotal, mmapTilesDone, mmapTilesTotal,
                nextSample, mmapReusedTiles);
    }

    public ExtractionProgress mmapProgress(int mapId, int mapDone,
                                           int mapTotal, int generated,
                                           int skipped, int reused,
                                           int mapsDone, int mapsTotal,
                                           int tilesDone, int tilesTotal,
                                           int reusedTiles,
                                           boolean reusedMap,
                                           long elapsedDeltaMillis,
                                           long nowWallMillis,
                                           long nextFreeBytes,
                                           int nextTemperatureDeciC) {
        int safeMap = Math.max(-1, Math.min(mapId, MAX_MAP_ID));
        int safeMapTotal = mapTotal <= 0 ? -1 :
                Math.min(mapTotal, MAX_STAGE_UNITS);
        int safeMapDone = Math.max(0, Math.min(mapDone, MAX_STAGE_UNITS));
        if (safeMapTotal > 0) {
            safeMapDone = Math.min(safeMapDone, safeMapTotal);
        }
        int safeGenerated = Math.max(0, Math.min(generated, safeMapDone));
        int safeSkipped = Math.max(0, Math.min(skipped,
                safeMapDone - safeGenerated));
        int safeReused = Math.max(0, Math.min(reused,
                safeMapDone - safeGenerated - safeSkipped));
        int safeMapsTotal = mapsTotal <= 0 ? -1 :
                Math.min(mapsTotal, MAX_STAGE_UNITS);
        int safeMapsDone = Math.max(0, Math.min(mapsDone, MAX_STAGE_UNITS));
        if (safeMapsTotal > 0) {
            safeMapsDone = Math.min(safeMapsDone, safeMapsTotal);
        }
        int safeTilesTotal = tilesTotal <= 0 ? -1 :
                Math.min(tilesTotal, MAX_STAGE_UNITS);
        int safeTilesDone = Math.max(0, Math.min(tilesDone,
                MAX_STAGE_UNITS));
        if (safeTilesTotal > 0) {
            safeTilesDone = Math.min(safeTilesDone, safeTilesTotal);
        }
        int safeReusedTiles = Math.max(0, Math.min(reusedTiles,
                safeTilesDone));
        long now = Math.max(updatedAtMillis,
                Math.max(0L, nowWallMillis));
        long elapsed = addElapsed(elapsedMillis, elapsedDeltaMillis);
        boolean sameStage = STAGE_MMAPS.equals(stage);
        long nextStageElapsed = sameStage ?
                addElapsed(stageElapsedMillis, elapsedDeltaMillis) : 0L;
        int nextMapsDone = mmapMapsDone;
        if (safeMapsTotal > 0) {
            nextMapsDone = nextMapsDone < 0 ? safeMapsDone :
                    Math.max(nextMapsDone, safeMapsDone);
        } else {
            nextMapsDone = Math.max(nextMapsDone, safeMapsDone);
        }
        int nextMapId = safeMap;
        int nextMapDone = safeMapDone;
        int nextMapTotal = safeMapTotal;
        int nextMapGenerated = safeGenerated;
        int nextMapSkipped = safeSkipped;
        int nextMapReused = safeReused;
        if (sameStage && !reusedMap && safeMap == mmapMapId &&
                safeMapTotal > 0 && safeMapTotal == mmapMapTotal &&
                mmapMapDone > safeMapDone) {
            nextMapDone = mmapMapDone;
            nextMapGenerated = mmapMapGenerated;
            nextMapSkipped = mmapMapSkipped;
            nextMapReused = mmapMapReused;
        }
        MmapSample nextSample = sample.stop();
        if (!reusedMap) {
            int before = sameStage && safeMap == mmapMapId ?
                    mmapMapGenerated + mmapMapSkipped : 0;
            nextSample = sample.add(elapsedDeltaMillis,
                    nextMapGenerated + nextMapSkipped - before);
        }
        int nextTilesDone = safeTilesDone;
        int nextReusedTiles = safeReusedTiles;
        if (mmapTilesDone >= 0) {
            nextTilesDone = Math.max(nextTilesDone, mmapTilesDone);
            nextReusedTiles = Math.max(nextReusedTiles, mmapReusedTiles);
        }
        if (safeTilesTotal > 0) {
            nextTilesDone = Math.min(nextTilesDone, safeTilesTotal);
        }
        nextReusedTiles = Math.min(nextReusedTiles, nextTilesDone);
        int computed = mmapsOverall(nextMapsDone, safeMapsTotal,
                nextTilesDone, safeTilesTotal);
        int overall = computed;
        if (overallPercent >= 0 && computed >= 0) {
            overall = Math.max(overallPercent, computed);
        } else if (overallPercent >= 0) {
            overall = overallPercent;
        }
        if (overall >= 100) {
            overall = 99;
        }
        Eta eta = computeEta(STATE_RUNNING, STAGE_MMAPS, nextMapsDone,
                safeMapsTotal, nextStageElapsed, elapsed, nextTilesDone,
                safeTilesTotal, nextSample);
        return new ExtractionProgress(runId, runSeq, STATE_RUNNING,
                STAGE_MMAPS, nextMapsDone, safeMapsTotal, overall, elapsed,
                now, normalizeFree(nextFreeBytes), nextTemperatureDeciC,
                eta.seconds, "", nextStageElapsed, eta.total, eta.min,
                eta.max, nextMapId, nextMapDone, nextMapTotal,
                nextMapGenerated, nextMapSkipped, nextMapReused,
                nextMapsDone, safeMapsTotal, nextTilesDone,
                safeTilesTotal, nextSample, nextReusedTiles);
    }

    public ExtractionProgress withMessage(String nextMessage) {
        return new ExtractionProgress(runId, runSeq, state, stage,
                stageDone, stageTotal, overallPercent, elapsedMillis,
                updatedAtMillis, freeBytes, temperatureDeciC, etaSeconds,
                cleanMessage(nextMessage), stageElapsedMillis,
                etaTotalSeconds, etaMinSeconds, etaMaxSeconds, mmapMapId,
                mmapMapDone, mmapMapTotal, mmapMapGenerated, mmapMapSkipped,
                mmapMapReused, mmapMapsDone, mmapMapsTotal, mmapTilesDone,
                mmapTilesTotal, sample, mmapReusedTiles);
    }

    public ExtractionProgress activity(long nowMillis, long nextFreeBytes,
                                       int nextTemperatureDeciC) {
        long now = Math.max(updatedAtMillis, nowMillis);
        return activityDelta(now - updatedAtMillis, now, nextFreeBytes,
                nextTemperatureDeciC);
    }

    public ExtractionProgress activityDelta(long elapsedDeltaMillis,
                                            long nowWallMillis,
                                            long nextFreeBytes,
                                            int nextTemperatureDeciC) {
        long now = Math.max(updatedAtMillis,
                Math.max(0L, nowWallMillis));
        long elapsed = addElapsed(elapsedMillis, elapsedDeltaMillis);
        boolean running = STATE_RUNNING.equals(state);
        long nextStageElapsed = running ?
                addElapsed(stageElapsedMillis, elapsedDeltaMillis) :
                stageElapsedMillis;
        MmapSample nextSample = running && STAGE_MMAPS.equals(stage) ?
                sample.add(elapsedDeltaMillis, 0) : sample;
        int etaSeconds = this.etaSeconds;
        int etaTotal = etaTotalSeconds;
        int etaMin = etaMinSeconds;
        int etaMax = etaMaxSeconds;
        if (running) {
            Eta eta = computeEta(state, stage, stageDone, stageTotal,
                    nextStageElapsed, elapsed, mmapTilesDone,
                    mmapTilesTotal, nextSample);
            etaSeconds = eta.seconds;
            etaTotal = eta.total;
            etaMin = eta.min;
            etaMax = eta.max;
        }
        return new ExtractionProgress(runId, runSeq, state, stage,
                stageDone, stageTotal, overallPercent, elapsed, now,
                normalizeFree(nextFreeBytes), nextTemperatureDeciC,
                etaSeconds, message, nextStageElapsed, etaTotal, etaMin,
                etaMax, mmapMapId, mmapMapDone, mmapMapTotal,
                mmapMapGenerated, mmapMapSkipped, mmapMapReused, mmapMapsDone,
                mmapMapsTotal, mmapTilesDone, mmapTilesTotal, nextSample,
                mmapReusedTiles);
    }

    public ExtractionProgress paused(long nowMillis) {
        long now = Math.max(updatedAtMillis, nowMillis);
        return pausedDelta(now - updatedAtMillis, now);
    }

    public ExtractionProgress pausedDelta(long elapsedDeltaMillis,
                                          long nowWallMillis) {
        return pausedDelta(elapsedDeltaMillis, nowWallMillis, "");
    }

    public ExtractionProgress pausedDelta(long elapsedDeltaMillis,
                                          long nowWallMillis,
                                          String reason) {
        long now = Math.max(updatedAtMillis,
                Math.max(0L, nowWallMillis));
        long elapsed = addElapsed(elapsedMillis, elapsedDeltaMillis);
        long nextStageElapsed = addElapsed(stageElapsedMillis,
                elapsedDeltaMillis);
        return new ExtractionProgress(runId, runSeq, STATE_PAUSED,
                stage, stageDone, stageTotal, overallPercent, elapsed, now,
                freeBytes, temperatureDeciC, etaSeconds,
                cleanMessage(reason), nextStageElapsed, etaTotalSeconds,
                etaMinSeconds, etaMaxSeconds, mmapMapId, mmapMapDone,
                mmapMapTotal, mmapMapGenerated, mmapMapSkipped,
                mmapMapReused, mmapMapsDone, mmapMapsTotal, mmapTilesDone,
                mmapTilesTotal, sample.stop(), mmapReusedTiles);
    }

    public ExtractionProgress resumed(long nowMillis) {
        return resumedRun(runId, runSeq, nowMillis, freeBytes,
                temperatureDeciC, "", sample.workers);
    }

    public ExtractionProgress resumedRun(String nextRunId, long nextRunSeq,
                                         long nowMillis, long nextFreeBytes,
                                         int nextTemperatureDeciC,
                                         String nextMessage, int workers) {
        long now = Math.max(updatedAtMillis,
                Math.max(0L, nowMillis));
        return new ExtractionProgress(nextRunId, nextRunSeq, STATE_RUNNING,
                stage, stageDone, stageTotal, resumedPercent(), elapsedMillis,
                now, normalizeFree(nextFreeBytes), nextTemperatureDeciC,
                UNKNOWN_ETA_SECONDS, cleanMessage(nextMessage),
                stageElapsedMillis, UNKNOWN_ETA_SECONDS, UNKNOWN_ETA_SECONDS,
                UNKNOWN_ETA_SECONDS, mmapMapId, mmapMapDone, mmapMapTotal,
                mmapMapGenerated, mmapMapSkipped, mmapMapReused, mmapMapsDone,
                mmapMapsTotal, mmapTilesDone, mmapTilesTotal,
                sample.startRun(workers, true), mmapReusedTiles);
    }

    public ExtractionProgress failed(long nowMillis, String reason) {
        long now = Math.max(updatedAtMillis, nowMillis);
        return failedDelta(now - updatedAtMillis, now, reason);
    }

    public ExtractionProgress failedDelta(long elapsedDeltaMillis,
                                          long nowWallMillis,
                                          String reason) {
        long now = Math.max(updatedAtMillis,
                Math.max(0L, nowWallMillis));
        long elapsed = addElapsed(elapsedMillis, elapsedDeltaMillis);
        long nextStageElapsed = addElapsed(stageElapsedMillis,
                elapsedDeltaMillis);
        return new ExtractionProgress(runId, runSeq, STATE_FAILED, stage,
                stageDone, stageTotal, overallPercent, elapsed, now,
                freeBytes, temperatureDeciC, UNKNOWN_ETA_SECONDS,
                cleanMessage(reason), nextStageElapsed,
                UNKNOWN_ETA_SECONDS, UNKNOWN_ETA_SECONDS,
                UNKNOWN_ETA_SECONDS, mmapMapId, mmapMapDone, mmapMapTotal,
                mmapMapGenerated, mmapMapSkipped, mmapMapReused,
                mmapMapsDone, mmapMapsTotal, mmapTilesDone, mmapTilesTotal,
                sample.stop(), mmapReusedTiles);
    }

    public ExtractionProgress completed(long nowMillis) {
        long now = Math.max(updatedAtMillis, nowMillis);
        return completedDelta(now - updatedAtMillis, now);
    }

    public ExtractionProgress completedDelta(long elapsedDeltaMillis,
                                             long nowWallMillis) {
        long now = Math.max(updatedAtMillis,
                Math.max(0L, nowWallMillis));
        long elapsed = addElapsed(elapsedMillis, elapsedDeltaMillis);
        int totalSeconds = clampSeconds((elapsed + 999L) / 1000L);
        return new ExtractionProgress(runId, runSeq, STATE_COMPLETED,
                STAGE_COMPLETE, 1, 1, 100, elapsed, now, freeBytes,
                temperatureDeciC, 0, "", 0L, totalSeconds, 0, 0,
                mmapMapId, mmapMapDone, mmapMapTotal, mmapMapGenerated,
                mmapMapSkipped, mmapMapReused, mmapMapsDone, mmapMapsTotal,
                mmapTilesDone, mmapTilesTotal, sample, mmapReusedTiles);
    }

    public boolean running() {
        return STATE_RUNNING.equals(state);
    }

    public boolean paused() {
        return STATE_PAUSED.equals(state);
    }

    public boolean hasTemperature() {
        return temperatureDeciC != UNKNOWN_TEMPERATURE;
    }

    public int stagePercent() {
        if (stageTotal <= 0) {
            return -1;
        }
        return Math.max(0, Math.min(100,
                (int) (stageDone * 100L / stageTotal)));
    }

    public int stageRemaining() {
        return stageTotal <= 0 ? -1 : Math.max(0, stageTotal - stageDone);
    }

    public String stageLabel() {
        switch (stage) {
            case STAGE_VALIDATION:
                return "Validating game data";
            case STAGE_DBC:
                return "Extracting DBC/DB2 tables";
            case STAGE_MAPS:
                return "Extracting maps";
            case STAGE_COVERAGE:
                return "Verifying map coverage";
            case STAGE_VMAPS:
                return "Building VMaps";
            case STAGE_MMAPS:
                return "Generating MMaps";
            case STAGE_DATABASE:
                return "Preparing database";
            case STAGE_VERIFY:
                return "Verifying staged data";
            case STAGE_COMPLETE:
                return "Complete";
            default:
                return "Preparing extraction";
        }
    }

    public String stageDetailText() {
        if (STAGE_MMAPS.equals(stage) && mmapTilesTotal > 0 &&
                mmapTilesDone >= 0) {
            int tilePercent = Math.max(0, Math.min(100,
                    (int) (mmapTilesDone * 100L / mmapTilesTotal)));
            StringBuilder out = new StringBuilder(stageLabel());
            if (mmapMapsTotal > 0) {
                out.append(" - ").append(Math.max(0, mmapMapsDone))
                        .append(" / ").append(mmapMapsTotal)
                        .append(" maps complete");
            }
            out.append(" - tiles ").append(mmapTilesDone).append(" / ")
                    .append(mmapTilesTotal).append(" (")
                    .append(tilePercent).append("%)");
            return out.toString();
        }
        if (stagePercent() < 0) {
            return stageLabel() + " - progress unavailable";
        }
        return stageLabel() + " - " + stageDone + " / " + stageTotal +
                " (" + stagePercent() + "%) - " + stageRemaining() +
                " remaining";
    }

    public String mmapDetailText() {
        if (!STAGE_MMAPS.equals(stage) || mmapMapId < 0 ||
                mmapMapTotal < 0) {
            return "";
        }
        String map = String.format(Locale.US, "%04d", mmapMapId);
        StringBuilder out = new StringBuilder("MMaps: ");
        if (mmapMapsTotal > 0) {
            out.append(Math.max(0, mmapMapsDone)).append(" / ")
                    .append(mmapMapsTotal).append(" maps complete; ");
        }
        out.append("map ").append(map).append(" tile ")
                .append(mmapMapDone).append(" / ").append(mmapMapTotal)
                .append(" (generated ").append(mmapMapGenerated)
                .append(", skipped ").append(mmapMapSkipped)
                .append(", reused ").append(mmapMapReused).append(")");
        if (mmapTilesTotal > 0) {
            out.append("; tiles ").append(Math.max(0, mmapTilesDone))
                    .append(" / ").append(mmapTilesTotal);
        }
        return out.toString();
    }

    public String overallText() {
        if (overallPercent < 0) {
            return "Overall progress calculating...";
        }
        return "Overall " + overallPercent + "%";
    }

    public String elapsedText() {
        long totalSeconds = Math.max(0L, elapsedMillis / 1000L);
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        if (hours > 0) {
            return String.format(java.util.Locale.US, "%d:%02d:%02d",
                    hours, minutes, seconds);
        }
        return String.format(java.util.Locale.US, "%02d:%02d", minutes,
                seconds);
    }

    public String etaText() {
        if (STATE_COMPLETED.equals(state)) {
            return "Finished";
        }
        if (STATE_PAUSED.equals(state)) {
            return "Paused";
        }
        if (STATE_FAILED.equals(state)) {
            return "Stopped";
        }
        if (etaSeconds < 0) {
            return (sample.resumed ? "Recalculating" : "Calculating") +
                    " time remaining... " + etaPendingReason();
        }
        StringBuilder out = new StringBuilder("About ")
                .append(formatDuration(etaSeconds)).append(" remaining");
        if (etaTotalSeconds < 0) {
            out.append(" in this step");
        }
        if (etaMinSeconds >= 0 && etaMaxSeconds >= 0) {
            out.append(" (range ").append(formatDuration(etaMinSeconds))
                    .append(" to ").append(formatDuration(etaMaxSeconds))
                    .append(")");
        }
        if (etaTotalSeconds >= 0) {
            out.append("; total about ")
                    .append(formatDuration(etaTotalSeconds));
        }
        return out.toString();
    }

    private String etaPendingReason() {
        if (STAGE_MMAPS.equals(stage)) {
            if (mmapTilesTotal <= 0 || mmapTilesDone < 0) {
                return "waiting for MMaps tile units";
            }
            if (mmapTilesDone >= mmapTilesTotal) {
                return "finalizing MMaps output";
            }
            if (!sample.measuring) {
                return sample.resumed ? "checking the saved MMaps" :
                        "waiting for the first MMaps tiles";
            }
            return "measuring MMaps throughput (" + formatDuration(
                    (int) Math.min(MMAP_SAMPLE_MS, sample.millis) / 1000) +
                    " of " + formatDuration((int) (MMAP_SAMPLE_MS / 1000L)) +
                    ", " + Math.min(MMAP_SAMPLE_TILES, sample.tiles) +
                    " of " + MMAP_SAMPLE_TILES + " tiles)";
        }
        if (stageTotal > 0 && stageDone > 0 && stageDone < stageTotal &&
                stageElapsedMillis < CREDIBLE_ETA_ELAPSED_MS) {
            return "measuring " + stageLabel() + " throughput (" +
                    formatDuration((int) Math.max(0L, Math.min(
                            Integer.MAX_VALUE / 2L,
                            stageElapsedMillis / 1000L))) +
                    " of " + formatDuration(
                            (int) (CREDIBLE_ETA_ELAPSED_MS / 1000L)) +
                    " sampled)";
        }
        if (stageTotal > 0 && stageDone >= stageTotal) {
            return "waiting for the next extraction stage";
        }
        return "waiting for measured extraction units";
    }

    public String freeSpaceText() {
        if (freeBytes < 0) {
            return "Free space unknown";
        }
        return "Free space " + formatBytes(freeBytes);
    }

    public String temperatureText() {
        if (!hasTemperature()) {
            return "Temperature unavailable";
        }
        int abs = Math.abs(temperatureDeciC);
        return String.format(java.util.Locale.US,
                "Battery %d.%d \u00b0C", temperatureDeciC / 10,
                abs % 10);
    }

    /** All that is measured, for Diagnostics; without the message. */
    public String numbersText() {
        StringBuilder out = new StringBuilder(stageDetailText());
        String mmapDetail = mmapDetailText();
        if (!mmapDetail.isEmpty()) {
            out.append('\n').append(mmapDetail);
        }
        return out.append('\n').append(overallText())
                .append(" - Elapsed ").append(elapsedText())
                .append(" - ").append(etaText()).append('\n')
                .append(freeSpaceText()).append(" - ")
                .append(temperatureText()).toString();
    }

    public String detailText() {
        return numbersText() + (message.isEmpty() ? "" : "\n" + message);
    }

    /**
     * For the screen below the bar: every number once, and only the first is
     * a percentage. The rest of what is known is in detailText().
     *
     * @param status the line above it, which is not said again
     */
    public String screenText(String status) {
        StringBuilder out = new StringBuilder(overallText());
        if (!STATE_COMPLETED.equals(state)) {
            out.append('\n').append(countsText());
            if (STAGE_MMAPS.equals(stage) && mmapMapId >= 0 &&
                    mmapMapTotal >= 0) {
                out.append(String.format(Locale.US,
                        "\nCurrent map %04d: %d / %d tiles", mmapMapId,
                        mmapMapDone, mmapMapTotal));
            }
        }
        out.append("\nElapsed ").append(elapsedText());
        if (running()) {
            out.append('\n').append(estimateText());
        }
        if (hasTemperature()) {
            out.append('\n').append(temperatureText());
        }
        String note = message.startsWith(RECHECKING) ?
                message.split(" \\(|;", 2)[0] : message;
        if (!note.isEmpty() && (status == null || !status.toLowerCase(
                Locale.US).contains(note.toLowerCase(Locale.US)))) {
            out.append('\n').append(note);
        }
        return out.toString();
    }

    private String countsText() {
        if (!STAGE_MMAPS.equals(stage)) {
            return stageLabel() + (stageTotal <= 0 ? "" :
                    ": " + stageDone + " / " + stageTotal);
        }
        return stageLabel() + (mmapMapsTotal <= 0 ? "" : ": " +
                Math.max(0, mmapMapsDone) + " / " + mmapMapsTotal +
                " maps complete") + (mmapTilesTotal <= 0 ||
                mmapTilesDone < 0 ? "" : "\nAll maps: " + mmapTilesDone +
                " / " + mmapTilesTotal + " tiles");
    }

    private String estimateText() {
        if (etaSeconds < 0) {
            return "Estimated remaining: " + (sample.resumed ?
                    "recalculating" : "calculating");
        }
        return "Estimated remaining " + (etaTotalSeconds < 0 ?
                "for this step " + formatDuration(etaSeconds) :
                formatDuration(etaSeconds) + ", total " +
                        formatDuration(etaTotalSeconds) +
                        (STAGE_VERIFY.equals(stage) ? "" : UNTIL_CHECKS));
    }

    /** One line for the notification of a running extraction. */
    public String summaryText() {
        return overallText() + " - " + countsText().replace(
                "\nAll maps: ", " - ");
    }

    public static void write(Path path, ExtractionProgress progress)
            throws IOException {
        if (path == null || progress == null) {
            throw new IOException("EXTRACTION_PROGRESS_NULL");
        }
        if (!ExtractionStatusStore.validRunId(progress.runId) ||
                progress.runSeq <= 0L) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
        if (STAGE_COMPLETE.equals(progress.stage) &&
                !STATE_COMPLETED.equals(progress.state)) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
        if (STATE_COMPLETED.equals(progress.state) &&
                (progress.stageDone != 1 || progress.stageTotal != 1)) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
        FileModes.requireNotSymlink(path);
        StringBuilder out = new StringBuilder();
        out.append("format=").append(FORMAT).append('\n');
        out.append("run_id=").append(progress.runId).append('\n');
        out.append("run_seq=").append(progress.runSeq).append('\n');
        out.append("state=").append(progress.state).append('\n');
        out.append("stage=").append(progress.stage).append('\n');
        out.append("stage_done=").append(progress.stageDone).append('\n');
        out.append("stage_total=").append(progress.stageTotal).append('\n');
        out.append("overall_percent=").append(progress.overallPercent)
                .append('\n');
        out.append("elapsed_ms=").append(progress.elapsedMillis).append('\n');
        out.append("updated_at_ms=").append(progress.updatedAtMillis)
                .append('\n');
        out.append("free_bytes=").append(progress.freeBytes).append('\n');
        out.append("temp_deci_c=").append(progress.temperatureDeciC)
                .append('\n');
        out.append("eta_seconds=").append(progress.etaSeconds).append('\n');
        out.append("message=").append(progress.message).append('\n');
        out.append("stage_elapsed_ms=").append(progress.stageElapsedMillis)
                .append('\n');
        out.append("eta_total_seconds=").append(progress.etaTotalSeconds)
                .append('\n');
        out.append("eta_min_seconds=").append(progress.etaMinSeconds)
                .append('\n');
        out.append("eta_max_seconds=").append(progress.etaMaxSeconds)
                .append('\n');
        out.append("mmap_map_id=").append(progress.mmapMapId).append('\n');
        out.append("mmap_map_done=").append(progress.mmapMapDone)
                .append('\n');
        out.append("mmap_map_total=").append(progress.mmapMapTotal)
                .append('\n');
        out.append("mmap_map_generated=").append(progress.mmapMapGenerated)
                .append('\n');
        out.append("mmap_map_skipped=").append(progress.mmapMapSkipped)
                .append('\n');
        out.append("mmap_map_reused=").append(progress.mmapMapReused)
                .append('\n');
        out.append("mmap_maps_done=").append(progress.mmapMapsDone)
                .append('\n');
        out.append("mmap_maps_total=").append(progress.mmapMapsTotal)
                .append('\n');
        out.append("mmap_tiles_done=").append(progress.mmapTilesDone)
                .append('\n');
        out.append("mmap_tiles_total=").append(progress.mmapTilesTotal)
                .append('\n');
        out.append("mmap_work_elapsed_ms=")
                .append(progress.mmapWorkElapsedMillis).append('\n');
        out.append("mmap_reused_tiles=").append(progress.mmapReusedTiles)
                .append('\n');
        out.append("mmap_work_tiles=").append(progress.sample.tiles)
                .append('\n');
        out.append("mmap_workers=").append(progress.sample.workers)
                .append('\n');
        out.append("resumed=").append(progress.sample.resumed ? 1 : 0)
                .append('\n');
        byte[] data = out.toString().getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_BYTES) {
            throw new IOException("EXTRACTION_PROGRESS_TOO_LARGE");
        }
        FileModes.writeAtomic(path, data);
    }

    public static ExtractionProgress read(Path path) throws IOException {
        if (path == null) {
            throw new IOException("EXTRACTION_PROGRESS_NULL");
        }
        if (Files.isSymbolicLink(path)) {
            throw new IOException("EXTRACTION_PROGRESS_UNSAFE");
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(path) > MAX_BYTES) {
            throw new IOException("EXTRACTION_PROGRESS_UNSAFE");
        }
        String text = new String(Files.readAllBytes(path),
                StandardCharsets.UTF_8);
        int firstEnd = text.indexOf('\n');
        String firstLine = firstEnd < 0 ? text :
                text.substring(0, firstEnd);
        if (firstLine.startsWith("format=" + FORMAT_PREFIX) &&
                !firstLine.equals("format=" + FORMAT) &&
                !firstLine.equals("format=" + LEGACY_V4_FORMAT) &&
                !firstLine.equals("format=" + LEGACY_V3_FORMAT) &&
                !firstLine.equals("format=" + LEGACY_V2_FORMAT) &&
                !firstLine.equals("format=" + LEGACY_FORMAT)) {
            throw new IOException("EXTRACTION_PROGRESS_UNSUPPORTED");
        }
        Map<String, String> fields = new HashMap<>();
        String[] lines = text.split("\n", -1);
        int seen = 0;
        for (String line : lines) {
            if (line.isEmpty()) {
                continue;
            }
            seen++;
            int eq = line.indexOf('=');
            if (eq <= 0) {
                throw new IOException("EXTRACTION_PROGRESS_INVALID");
            }
            String key = line.substring(0, eq);
            String value = line.substring(eq + 1);
            if (fields.put(key, value) != null) {
                throw new IOException("EXTRACTION_PROGRESS_INVALID");
            }
        }
        String format = fields.get("format");
        boolean legacy = LEGACY_FORMAT.equals(format);
        boolean legacyV2 = LEGACY_V2_FORMAT.equals(format);
        boolean legacyV3 = LEGACY_V3_FORMAT.equals(format);
        boolean legacyV4 = LEGACY_V4_FORMAT.equals(format);
        if (!legacy && !legacyV2 && !legacyV3 && !legacyV4 &&
                !FORMAT.equals(format)) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
        int expected = legacy ? 12 : legacyV2 ? 14 : legacyV3 ? 14 :
                legacyV4 ? 30 : 33;
        if (seen != expected) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
        String runId = "";
        long runSeq = 0L;
        if (!legacy) {
            runId = require(fields, "run_id");
            runSeq = parseLong(fields, "run_seq", 1L,
                    Long.MAX_VALUE);
            if (!ExtractionStatusStore.validRunId(runId)) {
                throw new IOException("EXTRACTION_PROGRESS_INVALID");
            }
        }
        String state = require(fields, "state");
        String stage = require(fields, "stage");
        if (!validState(state) || !validStage(stage)) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
        int stageDone = parseInt(fields, "stage_done", 0,
                MAX_STAGE_UNITS);
        int stageTotal = parseInt(fields, "stage_total", -1,
                MAX_STAGE_UNITS);
        if (stageTotal == 0 || (stageTotal > 0 && stageDone > stageTotal)) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
        int overall = parseInt(fields, "overall_percent", -1, 100);
        long elapsed = parseLong(fields, "elapsed_ms", 0L,
                Long.MAX_VALUE / 4L);
        long updatedAt = parseLong(fields, "updated_at_ms", 0L,
                Long.MAX_VALUE / 4L);
        long freeBytes = parseLong(fields, "free_bytes",
                UNKNOWN_FREE_BYTES, Long.MAX_VALUE / 4L);
        int temperature = parseInt(fields, "temp_deci_c",
                Integer.MIN_VALUE, 20000);
        if (temperature != UNKNOWN_TEMPERATURE && temperature < -10000) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
        int eta = parseInt(fields, "eta_seconds", -1,
                Integer.MAX_VALUE / 2);
        String message = cleanMessage(fields.containsKey("message") ?
                fields.get("message") : "");
        long stageElapsed = 0L;
        int etaTotal = UNKNOWN_ETA_SECONDS;
        int etaMin = UNKNOWN_ETA_SECONDS;
        int etaMax = UNKNOWN_ETA_SECONDS;
        int mmapMapId = -1;
        int mmapMapDone = -1;
        int mmapMapTotal = -1;
        int mmapMapGenerated = 0;
        int mmapMapSkipped = 0;
        int mmapMapReused = 0;
        int mmapMapsDone = -1;
        int mmapMapsTotal = -1;
        int mmapTilesDone = -1;
        int mmapTilesTotal = -1;
        MmapSample sample = MmapSample.NONE;
        int mmapReusedTiles = 0;
        if (!legacy && !legacyV2 && !legacyV3) {
            stageElapsed = parseLong(fields, "stage_elapsed_ms", 0L,
                    Long.MAX_VALUE / 4L);
            etaTotal = parseInt(fields, "eta_total_seconds", -1,
                    Integer.MAX_VALUE / 2);
            etaMin = parseInt(fields, "eta_min_seconds", -1,
                    Integer.MAX_VALUE / 2);
            etaMax = parseInt(fields, "eta_max_seconds", -1,
                    Integer.MAX_VALUE / 2);
            mmapMapId = parseInt(fields, "mmap_map_id", -1, MAX_MAP_ID);
            mmapMapDone = parseInt(fields, "mmap_map_done", -1,
                    MAX_STAGE_UNITS);
            mmapMapTotal = parseInt(fields, "mmap_map_total", -1,
                    MAX_STAGE_UNITS);
            mmapMapGenerated = parseInt(fields, "mmap_map_generated", 0,
                    MAX_STAGE_UNITS);
            mmapMapSkipped = parseInt(fields, "mmap_map_skipped", 0,
                    MAX_STAGE_UNITS);
            mmapMapReused = parseInt(fields, "mmap_map_reused", 0,
                    MAX_STAGE_UNITS);
            mmapMapsDone = parseInt(fields, "mmap_maps_done", -1,
                    MAX_STAGE_UNITS);
            mmapMapsTotal = parseInt(fields, "mmap_maps_total", -1,
                    MAX_STAGE_UNITS);
            mmapTilesDone = parseInt(fields, "mmap_tiles_done", -1,
                    MAX_STAGE_UNITS);
            mmapTilesTotal = parseInt(fields, "mmap_tiles_total", -1,
                    MAX_STAGE_UNITS);
            long mmapWorkElapsed = parseLong(fields, "mmap_work_elapsed_ms",
                    0L, Long.MAX_VALUE / 4L);
            mmapReusedTiles = parseInt(fields, "mmap_reused_tiles", 0,
                    MAX_STAGE_UNITS);
            validateV4Fields(stageElapsed, elapsed, eta, etaTotal, etaMin,
                    etaMax, mmapMapId, mmapMapDone, mmapMapTotal,
                    mmapMapGenerated, mmapMapSkipped, mmapMapReused,
                    mmapMapsDone, mmapMapsTotal, mmapTilesDone,
                    mmapTilesTotal, mmapWorkElapsed, mmapReusedTiles);
            if (!legacyV4) {
                // v4 did not say how many tiles that time was for.
                sample = new MmapSample(mmapWorkElapsed, parseInt(fields,
                        "mmap_work_tiles", 0, MAX_STAGE_UNITS), parseInt(
                        fields, "mmap_workers", 0, 64), parseInt(fields,
                        "resumed", 0, 1) == 1, false);
            }
        }
        if (STATE_COMPLETED.equals(state)) {
            boolean consistent = STAGE_COMPLETE.equals(stage) &&
                    overall == 100 && stageDone == 1 && stageTotal == 1;
            if (!consistent) {
                return recheckRequired(runId, runSeq, overall, elapsed,
                        updatedAt, freeBytes, temperature);
            }
        } else if (STAGE_COMPLETE.equals(stage)) {
            if (!legacy && !legacyV2 && !legacyV3) {
                throw new IOException("EXTRACTION_PROGRESS_INVALID");
            }
            return recheckRequired(runId, runSeq, overall, elapsed,
                    updatedAt, freeBytes, temperature);
        } else if ((legacy || legacyV2 || legacyV3) &&
                (overall >= 100 ||
                 (stageTotal > 0 && stageDone >= stageTotal))) {
            return recheckRequired(runId, runSeq, overall, elapsed,
                    updatedAt, freeBytes, temperature);
        }
        return new ExtractionProgress(runId, runSeq, state, stage, stageDone,
                stageTotal, overall, elapsed, updatedAt, freeBytes,
                temperature, eta, message, stageElapsed, etaTotal, etaMin,
                etaMax, mmapMapId, mmapMapDone, mmapMapTotal,
                mmapMapGenerated, mmapMapSkipped, mmapMapReused,
                mmapMapsDone, mmapMapsTotal, mmapTilesDone, mmapTilesTotal,
                sample, mmapReusedTiles);
    }

    private static void validateV4Fields(long stageElapsed, long elapsed,
                                         int eta, int etaTotal, int etaMin,
                                         int etaMax, int mapId, int mapDone,
                                         int mapTotal, int generated,
                                         int skipped, int reused,
                                         int mapsDone, int mapsTotal,
                                         int tilesDone, int tilesTotal,
                                         long workElapsed, int reusedTiles)
            throws IOException {
        if (stageElapsed > elapsed || workElapsed > elapsed) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
        if (eta < 0) {
            if (etaTotal >= 0 || etaMin >= 0 || etaMax >= 0) {
                throw new IOException("EXTRACTION_PROGRESS_INVALID");
            }
        } else if (eta > 0 &&
                // Without a total it is an estimate for the current step.
                ((etaTotal >= 0 && etaTotal < eta) || etaMin < 1 ||
                        etaMin > eta || etaMax < eta)) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
        if (mapId < 0) {
            if (mapDone != -1 || mapTotal != -1 ||
                    generated != 0 || skipped != 0 || reused != 0) {
                throw new IOException("EXTRACTION_PROGRESS_INVALID");
            }
        } else if (mapTotal < 0 || mapDone < 0 || mapDone > mapTotal ||
                generated + skipped + reused != mapDone) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
        if (mapsTotal < 0) {
            if (mapsDone != -1) {
                throw new IOException("EXTRACTION_PROGRESS_INVALID");
            }
        } else if (mapsDone < 0 || mapsDone > mapsTotal) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
        if (tilesTotal < 0) {
            if (tilesDone != -1 || reusedTiles != 0) {
                throw new IOException("EXTRACTION_PROGRESS_INVALID");
            }
        } else if (tilesDone < 0 || tilesDone > tilesTotal ||
                reusedTiles > tilesDone) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
    }

    private static ExtractionProgress recheckRequired(
            String runId, long runSeq, int overall, long elapsed,
            long updatedAt, long freeBytes, int temperature) {
        int capped = overall < 0 ? 99 : Math.min(99, overall);
        return new ExtractionProgress(runId, runSeq, STATE_FAILED,
                STAGE_VERIFY, 0, -1, capped, elapsed, updatedAt, freeBytes,
                temperature, UNKNOWN_ETA_SECONDS,
                "Recheck required: verify saved data before continuing",
                0L, UNKNOWN_ETA_SECONDS, UNKNOWN_ETA_SECONDS,
                UNKNOWN_ETA_SECONDS, -1, -1, -1, 0, 0, 0, -1, -1, -1, -1,
                MmapSample.NONE, 0);
    }

    public static void clear(Path path) throws IOException {
        if (path == null) {
            throw new IOException("EXTRACTION_PROGRESS_NULL");
        }
        if (Files.isSymbolicLink(path)) {
            throw new IOException("EXTRACTION_PROGRESS_UNSAFE");
        }
        Files.deleteIfExists(path);
    }

    private static String require(Map<String, String> fields, String key)
            throws IOException {
        String value = fields.get(key);
        if (value == null || value.isEmpty()) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID");
        }
        return value;
    }

    private static int parseInt(Map<String, String> fields, String key,
                                int min, int max) throws IOException {
        String raw = require(fields, key);
        try {
            int value = Integer.parseInt(raw);
            if (value < min || value > max) {
                throw new IOException("EXTRACTION_PROGRESS_INVALID");
            }
            return value;
        } catch (NumberFormatException exc) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID", exc);
        }
    }

    private static long parseLong(Map<String, String> fields, String key,
                                  long min, long max) throws IOException {
        String raw = require(fields, key);
        try {
            long value = Long.parseLong(raw);
            if (value < min || value > max) {
                throw new IOException("EXTRACTION_PROGRESS_INVALID");
            }
            return value;
        } catch (NumberFormatException exc) {
            throw new IOException("EXTRACTION_PROGRESS_INVALID", exc);
        }
    }

    private static boolean validState(String state) {
        return STATE_RUNNING.equals(state) || STATE_PAUSED.equals(state) ||
                STATE_FAILED.equals(state) || STATE_COMPLETED.equals(state);
    }

    private static boolean validStage(String stage) {
        for (String candidate : STAGES) {
            if (candidate.equals(stage)) {
                return true;
            }
        }
        return false;
    }

    public static String recheckMessage(String stage, int done, int total,
                                        int priorPercent) {
        String label;
        switch (stage == null ? "" : stage) {
            case STAGE_DBC:
                label = "table files";
                break;
            case STAGE_MAPS:
                label = "map files";
                break;
            case STAGE_VMAPS:
                label = "VMap files";
                break;
            case STAGE_MMAPS:
                label = "MMap files";
                break;
            default:
                label = "saved work";
                break;
        }
        StringBuilder out = new StringBuilder(RECHECKING)
                .append(label);
        if (total > 0 && done > 0) {
            out.append(" (").append(Math.min(done, total)).append('/')
                    .append(total).append(" verified)");
        }
        if (priorPercent >= 0) {
            out.append("; earlier progress was ").append(priorPercent)
                    .append('%');
        }
        return out.toString();
    }

    public static String engineEventStage(String raw) {
        if (raw == null) {
            return STAGE_VALIDATION;
        }
        String stage = raw.trim();
        if ("complete".equals(stage)) {
            return null;
        }
        if ("preflight".equals(stage)) {
            return STAGE_VALIDATION;
        }
        if ("tables".equals(stage)) {
            return STAGE_DBC;
        }
        if ("maps".equals(stage)) {
            return STAGE_MAPS;
        }
        if ("coverage".equals(stage)) {
            return STAGE_COVERAGE;
        }
        if ("vmaps".equals(stage)) {
            return STAGE_VMAPS;
        }
        if ("mmaps".equals(stage)) {
            return STAGE_MMAPS;
        }
        if ("database".equals(stage)) {
            return STAGE_DATABASE;
        }
        if ("verify".equals(stage)) {
            return STAGE_VERIFY;
        }
        return STAGE_VALIDATION;
    }

    private static String normalizeStage(String raw) {
        if (raw == null) {
            return STAGE_VALIDATION;
        }
        String stage = raw.trim();
        if (STAGE_VALIDATION.equals(stage) || STAGE_DBC.equals(stage) ||
                STAGE_MAPS.equals(stage) || STAGE_COVERAGE.equals(stage) ||
                STAGE_VMAPS.equals(stage) || STAGE_MMAPS.equals(stage) ||
                STAGE_DATABASE.equals(stage) ||
                STAGE_VERIFY.equals(stage) ||
                STAGE_COMPLETE.equals(stage)) {
            return stage;
        }
        if ("preflight".equals(stage)) {
            return STAGE_VALIDATION;
        }
        if ("tables".equals(stage)) {
            return STAGE_DBC;
        }
        return STAGE_VALIDATION;
    }

    /**
     * Tiles, not maps: a continent has a thousand of them, a dungeon four.
     * The time that is left is estimated from the tiles as well.
     */
    private static int mmapsOverall(int mapsDone, int mapsTotal,
                                    int tilesDone, int tilesTotal) {
        return tilesTotal > 0 && tilesDone >= 0 ?
                overallFor(STAGE_MMAPS, tilesDone, tilesTotal) :
                overallFor(STAGE_MMAPS, mapsDone, mapsTotal);
    }

    /**
     * The percentage never goes back within a run. The one on record may be
     * of an older app that counted differently, and would then stand still
     * for hours; so a run that goes on begins with what is really finished.
     */
    int resumedPercent() {
        List<String> order = Arrays.asList(STAGES);
        boolean mmaps = STAGE_MMAPS.equals(stage) || mmapTilesTotal > 0 &&
                order.indexOf(stage) < order.indexOf(STAGE_MMAPS);
        int computed = mmaps ? mmapsOverall(mmapMapsDone, mmapMapsTotal,
                mmapTilesDone, mmapTilesTotal) :
                overallFor(stage, stageDone, stageTotal);
        return computed < 0 ? overallPercent : Math.min(99, computed);
    }

    private static int overallFor(String stage, int done, int total) {
        int before = 0;
        for (int i = 0; i < STAGES.length; i++) {
            if (STAGES[i].equals(stage)) {
                if (STAGE_COMPLETE.equals(stage)) {
                    return 100;
                }
                if (total <= 0) {
                    return before > 0 ? before : -1;
                }
                int fraction = (int) (WEIGHTS[i] * (long) done / total);
                return Math.max(0, Math.min(100, before + fraction));
            }
            before += WEIGHTS[i];
        }
        return -1;
    }

    private static final class Eta {
        final int seconds;
        final int total;
        final int min;
        final int max;

        Eta(int seconds, int total, int min, int max) {
            this.seconds = seconds;
            this.total = total;
            this.min = min;
            this.max = max;
        }
    }

    private static Eta computeEta(String state, String stage, int stageDone,
                                  int stageTotal, long stageElapsedMillis,
                                  long elapsedMillis, int mmapTilesDone,
                                  int mmapTilesTotal, MmapSample sample) {
        if (!STATE_RUNNING.equals(state) || elapsedMillis < 0L) {
            return unknownEta();
        }
        double estimateSeconds = -1.0;
        int samples = 0;
        boolean includeTotal = false;
        if (STAGE_MMAPS.equals(stage)) {
            if (mmapTilesTotal > 0 && mmapTilesDone >= 0 &&
                    mmapTilesDone < mmapTilesTotal && sample.reliable()) {
                long remainingTiles = (long) mmapTilesTotal - mmapTilesDone;
                estimateSeconds = ((double) remainingTiles *
                        (double) sample.millis) /
                        ((double) sample.tiles * 1000.0);
                samples = sample.tiles;
                includeTotal = true;
            }
        } else if ((STAGE_DBC.equals(stage) || STAGE_MAPS.equals(stage) ||
                STAGE_VMAPS.equals(stage) ||
                STAGE_DATABASE.equals(stage) ||
                STAGE_VERIFY.equals(stage)) &&
                stageTotal > 0 && stageDone > 0 &&
                stageDone < stageTotal &&
                stageElapsedMillis >= CREDIBLE_ETA_ELAPSED_MS) {
            long remaining = (long) stageTotal - stageDone;
            estimateSeconds = ((double) remaining *
                    (double) stageElapsedMillis) /
                    ((double) stageDone * 1000.0);
            samples = stageDone;
            includeTotal = STAGE_DATABASE.equals(stage) ||
                    STAGE_VERIFY.equals(stage);
        }
        if (estimateSeconds <= 0.0 || samples <= 0) {
            return unknownEta();
        }
        int seconds = clampSeconds((long) Math.ceil(estimateSeconds));
        double factor = 1.0 + 1.5 / Math.sqrt((double) Math.max(1,
                samples));
        factor = Math.max(1.15, Math.min(2.0, factor));
        int min = Math.max(1, (int) Math.floor(seconds / factor));
        int max = clampSeconds((long) Math.ceil(seconds * factor));
        min = Math.min(min, seconds);
        max = Math.max(max, seconds);
        long elapsedSeconds = (elapsedMillis + 999L) / 1000L;
        int total = includeTotal ?
                clampSeconds(elapsedSeconds + seconds) :
                UNKNOWN_ETA_SECONDS;
        return new Eta(seconds, total, min, max);
    }

    private static Eta unknownEta() {
        return new Eta(UNKNOWN_ETA_SECONDS, UNKNOWN_ETA_SECONDS,
                UNKNOWN_ETA_SECONDS, UNKNOWN_ETA_SECONDS);
    }

    private static int clampSeconds(long value) {
        if (value <= 0L) {
            return 0;
        }
        if (value > Integer.MAX_VALUE / 2L) {
            return Integer.MAX_VALUE / 2;
        }
        return (int) value;
    }

    static String formatDuration(int seconds) {
        long value = Math.max(0L, seconds);
        long hours = value / 3600L;
        long minutes = (value % 3600L) / 60L;
        long rem = value % 60L;
        if (hours > 0) {
            return String.format(Locale.US, "%dh %02dm", hours, minutes);
        }
        if (minutes > 0) {
            return String.format(Locale.US, "%dm %02ds", minutes, rem);
        }
        return String.format(Locale.US, "%ds", rem);
    }

    private static long addElapsed(long current, long delta) {
        long cap = Long.MAX_VALUE / 4L;
        long safeCurrent = Math.max(0L, Math.min(current, cap));
        long safeDelta = Math.max(0L, delta);
        if (safeDelta >= cap - safeCurrent) {
            return cap;
        }
        return safeCurrent + safeDelta;
    }

    private static long normalizeFree(long value) {
        return value < 0 ? UNKNOWN_FREE_BYTES : value;
    }

    private static String cleanMessage(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.length() > MAX_MESSAGE) {
            trimmed = trimmed.substring(0, MAX_MESSAGE);
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c >= 32 && c != 127) {
                out.append(c);
            }
        }
        return out.toString().trim();
    }

    public static String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(java.util.Locale.US, "%.2f GB",
                    bytes / (1024.0 * 1024.0 * 1024.0));
        }
        if (bytes >= 1024L * 1024L) {
            return String.format(java.util.Locale.US, "%.1f MB",
                    bytes / (1024.0 * 1024.0));
        }
        return String.format(java.util.Locale.US, "%d KB",
                Math.max(0L, bytes / 1024L));
    }
}
