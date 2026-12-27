package org.loa.companion.core;

import java.util.Locale;

/** Pure sustained-battery-temperature pause policy for on-phone extraction. */
public final class ExtractionThermal {
    public static final int PAUSE_DEVI_C = 450;
    public static final int START_BLOCK_DEVI_C = 420;
    public static final long SUSTAINED_MS = 15000L;
    public static final String PAUSE_PREFIX =
            "Paused because battery temperature reached ";
    public static final String REASON_PREFIX = "thermal:";
    private static final int MIN_VALID_DEVI_C = -800;
    private static final int MAX_VALID_DEVI_C = 1500;

    private long highSinceMs = -1L;
    private boolean latched = false;

    public void reset() {
        highSinceMs = -1L;
        latched = false;
    }

    public boolean latched() {
        return latched;
    }

    public boolean observe(int temperatureDeciC, long nowMonoMillis) {
        if (latched) {
            return true;
        }
        if (!validTemperature(temperatureDeciC)) {
            highSinceMs = -1L;
            return false;
        }
        long now = Math.max(0L, nowMonoMillis);
        if (temperatureDeciC < PAUSE_DEVI_C) {
            highSinceMs = -1L;
            return false;
        }
        if (highSinceMs < 0L || now < highSinceMs) {
            highSinceMs = now;
            return false;
        }
        if (now - highSinceMs >= SUSTAINED_MS) {
            latched = true;
            return true;
        }
        return false;
    }

    public static boolean validTemperature(int temperatureDeciC) {
        return temperatureDeciC != ExtractionProgress.UNKNOWN_TEMPERATURE &&
                temperatureDeciC >= MIN_VALID_DEVI_C &&
                temperatureDeciC <= MAX_VALID_DEVI_C;
    }

    public static String pauseMessage(int temperatureDeciC) {
        if (!validTemperature(temperatureDeciC)) {
            return PAUSE_PREFIX + (PAUSE_DEVI_C / 10) +
                    " \u00b0C. Let the phone cool, then Resume extraction.";
        }
        int abs = Math.abs(temperatureDeciC);
        return String.format(Locale.US,
                PAUSE_PREFIX +
                        "%d.%d \u00b0C. Let the phone cool, then Resume " +
                        "extraction.",
                temperatureDeciC / 10, abs % 10);
    }

    public static String pauseFailureMessage(int temperatureDeciC) {
        return pauseMessage(temperatureDeciC) +
                " Pause could not be saved; extraction stopped.";
    }

    public static String encodedReason(int temperatureDeciC) {
        return validTemperature(temperatureDeciC) ?
                REASON_PREFIX + temperatureDeciC : "";
    }

    public static int parseReason(String reason) {
        if (reason == null || !reason.startsWith(REASON_PREFIX)) {
            return ExtractionProgress.UNKNOWN_TEMPERATURE;
        }
        try {
            int temperature = Integer.parseInt(
                    reason.substring(REASON_PREFIX.length()));
            return validTemperature(temperature) ?
                    temperature : ExtractionProgress.UNKNOWN_TEMPERATURE;
        } catch (NumberFormatException exc) {
            return ExtractionProgress.UNKNOWN_TEMPERATURE;
        }
    }

    public static String pauseMessageForReason(String reason) {
        int temperature = parseReason(reason);
        return validTemperature(temperature) ?
                pauseMessage(temperature) : "";
    }

    public static boolean tooHotToStart(int temperatureDeciC) {
        return validTemperature(temperatureDeciC) &&
                temperatureDeciC >= START_BLOCK_DEVI_C;
    }

    public static String hotStartReason(int temperatureDeciC) {
        if (!validTemperature(temperatureDeciC)) {
            return String.format(Locale.US,
                    "EXTRACTION_THERMAL_HOT limit=%.1f C",
                    START_BLOCK_DEVI_C / 10.0);
        }
        int abs = Math.abs(temperatureDeciC);
        return String.format(Locale.US,
                "EXTRACTION_THERMAL_HOT battery=%d.%d C limit=%.1f C",
                temperatureDeciC / 10, abs % 10,
                START_BLOCK_DEVI_C / 10.0);
    }
}
