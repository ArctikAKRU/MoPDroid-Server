package org.loa.companion.core;

import java.util.List;

/** Pure status/readiness reducer for the visible server headline. */
public final class StatusSummary {
    public static final long DEFAULT_MAX_AGE_MILLIS = 30000L;

    public static final class Item {
        public final String id;
        public final String status;
        public final String code;

        public Item(String id, String status, String code) {
            this.id = id == null ? "" : id;
            this.status = status == null ? "" : status;
            this.code = code == null ? "" : code;
        }
    }

    public final String state;
    public final boolean ready;
    public final String code;
    public final int passed;
    public final int warned;
    public final int failed;
    public final int total;

    private StatusSummary(String state, boolean ready, String code, int passed,
                          int warned, int failed, int total) {
        this.state = state;
        this.ready = ready;
        this.code = code;
        this.passed = passed;
        this.warned = warned;
        this.failed = failed;
        this.total = total;
    }

    /**
     * The check of the game ports has the same id wherever they are offered.
     * Shown is where the running server proved to listen, and without a proof
     * no place at all.
     */
    public static String shownId(String id, boolean passed, String detail) {
        if (!"loopback_only_ports".equals(id)) {
            return id;
        }
        if (!passed) {
            return "game_ports";
        }
        return ("," + detail + ",").contains(",scope=local_network,") ?
                "local_network_ports" : id;
    }

    /**
     * The error to show. Without a supervisor the last error says only that it
     * is gone; what it recorded before it ended is the cause.
     */
    public static String cause(String lastError, String recordedError) {
        String recorded = recordedError == null ||
                "null".equals(recordedError) ? "" : recordedError.trim();
        return !recorded.isEmpty() ? recorded : lastError == null ||
                "null".equals(lastError) ? "" : lastError.trim();
    }

    public static StatusSummary evaluate(String runtimeState, String lastError,
                                         List<Item> items) {
        String state = runtimeState == null ? "" : runtimeState.trim();
        String error = lastError == null ? "" : lastError.trim();
        if ("null".equals(error)) {
            error = "";
        }
        int pass = 0;
        int warn = 0;
        int fail = 0;
        int unknown = 0;
        String firstFail = "";
        String firstWarn = "";
        String firstUnknown = "";
        int total = items == null ? 0 : items.size();
        if (items != null) {
            for (Item item : items) {
                if (item == null) {
                    unknown++;
                    if (firstUnknown.isEmpty()) {
                        firstUnknown = "READINESS_ITEM_INVALID";
                    }
                    continue;
                }
                if ("pass".equals(item.status)) {
                    pass++;
                } else if ("warn".equals(item.status)) {
                    warn++;
                    if (firstWarn.isEmpty()) {
                        firstWarn = item.code.isEmpty() ?
                                "READINESS_WARNING" : item.code;
                    }
                } else if ("fail".equals(item.status)) {
                    fail++;
                    if (firstFail.isEmpty()) {
                        firstFail = item.code.isEmpty() ?
                                "READINESS_FAILED" : item.code;
                    }
                } else {
                    unknown++;
                    if (firstUnknown.isEmpty()) {
                        firstUnknown = "READINESS_STATUS_UNKNOWN";
                    }
                }
            }
        }
        if ("stopped".equals(state)) {
            return new StatusSummary("STOPPED", false,
                    error.isEmpty() ? "OK" : error, pass, warn, fail, total);
        }
        if ("starting".equals(state)) {
            return new StatusSummary("STARTING", false,
                    error.isEmpty() ? "STARTING" : error,
                    pass, warn, fail, total);
        }
        if ("stopping".equals(state)) {
            return new StatusSummary("STOPPING", false,
                    error.isEmpty() ? "STOPPING" : error,
                    pass, warn, fail, total);
        }
        if ("degraded".equals(state)) {
            return new StatusSummary("DEGRADED", false,
                    error.isEmpty() ? "RUNTIME_DEGRADED" : error,
                    pass, warn, fail, total);
        }
        if (!"running".equals(state)) {
            return new StatusSummary("ERROR", false, "RUNTIME_STATE_UNKNOWN",
                    pass, warn, fail, total);
        }
        if (total == 0) {
            return new StatusSummary("NOT_READY", false,
                    "READINESS_ITEMS_EMPTY", pass, warn, fail, total);
        }
        if (unknown > 0) {
            return new StatusSummary("NOT_READY", false, firstUnknown,
                    pass, warn, fail, total);
        }
        if (fail > 0) {
            return new StatusSummary("NOT_READY", false, firstFail,
                    pass, warn, fail, total);
        }
        if (warn > 0) {
            return new StatusSummary("DEGRADED", false, firstWarn,
                    pass, warn, fail, total);
        }
        if (pass == total && total > 0) {
            return new StatusSummary("READY", true, "OK",
                    pass, warn, fail, total);
        }
        return new StatusSummary("NOT_READY", false, "READINESS_FAILED",
                pass, warn, fail, total);
    }

    public String headline() {
        StringBuilder out = new StringBuilder("Overall: ").append(state);
        if ("READY".equals(state)) {
            out.append(" (").append(passed).append("/").append(total)
                    .append(" checks passed)");
        } else if ("NOT_READY".equals(state) && total > 0) {
            out.append(" (failed ").append(failed).append(", passed ")
                    .append(passed).append(", code=").append(code)
                    .append(")");
        } else if ("DEGRADED".equals(state) && total > 0) {
            out.append(" (warned ").append(warned).append(", failed ")
                    .append(failed).append(", code=").append(code)
                    .append(")");
        } else if (!"OK".equals(code) && !code.isEmpty()) {
            out.append(" (code=").append(code).append(")");
        }
        return out.toString();
    }

    public static boolean stale(long nowMillis, long checkedMillis,
                                long maxAgeMillis) {
        long maxAge = maxAgeMillis <= 0 ? DEFAULT_MAX_AGE_MILLIS :
                maxAgeMillis;
        if (checkedMillis <= 0) {
            return true;
        }
        if (nowMillis < checkedMillis) {
            return true;
        }
        return nowMillis - checkedMillis > maxAge;
    }
}
