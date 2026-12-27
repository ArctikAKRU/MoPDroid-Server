package org.loa.companion.core;

/**
 * Generation-keyed cache for full readiness results. A result is only reused
 * while the data fingerprint, runtime session and runtime state still match.
 * Successful verdicts expire; inconclusive failures are not cached as negative
 * readiness and use bounded retry backoff. All methods are synchronized because
 * routine polls and the dedicated readiness executor run on different threads.
 */
public final class ReadinessCache {
    public static final long SUCCESS_TTL_MILLIS = 60000L;
    public static final long FAILURE_BASE_MILLIS = 15000L;
    public static final long FAILURE_MAX_MILLIS = 120000L;

    public static final class Snapshot {
        public final boolean available;
        public final boolean ok;
        public final String stdout;
        public final String summary;
        public final boolean historical;
        public final boolean lastSuccess;
        public final String lastSuccessStdout;
        public final String lastSuccessSummary;

        Snapshot(boolean available, boolean ok, String stdout, String summary,
                 boolean historical) {
            this(available, ok, stdout, summary, historical, false, "", "");
        }

        Snapshot(boolean available, boolean ok, String stdout, String summary,
                 boolean historical, boolean lastSuccess,
                 String lastSuccessStdout, String lastSuccessSummary) {
            this.available = available;
            this.ok = ok;
            this.stdout = stdout == null ? "" : stdout;
            this.summary = summary == null ? "" : summary;
            this.historical = historical;
            this.lastSuccess = lastSuccess;
            this.lastSuccessStdout = lastSuccessStdout == null ? "" :
                    lastSuccessStdout;
            this.lastSuccessSummary = lastSuccessSummary == null ? "" :
                    lastSuccessSummary;
        }

        static Snapshot miss(String summary, boolean historical) {
            return new Snapshot(false, false, "", summary, historical);
        }
    }

    public static final class Decision {
        public final long token;
        public final Snapshot snapshot;
        public final boolean pending;

        Decision(long token, Snapshot snapshot, boolean pending) {
            this.token = token;
            this.snapshot = snapshot;
            this.pending = pending;
        }
    }

    private long generation;
    private boolean pending;
    private String pendingKey = "";
    private boolean available;
    private boolean ok;
    private String key = "";
    private String stdout = "";
    private String summary = "";
    private long retryAtMillis;
    private int failures;
    private boolean historical;
    private boolean hasLastSuccess;
    private String lastSuccessKey = "";
    private String lastSuccessStdout = "";
    private String lastSuccessSummary = "";

    private static String composite(String fingerprint, String session,
                                    String generation, String state) {
        return clean(fingerprint) + "\n" + clean(session) + "\n" +
                clean(generation) + "\n" + clean(state);
    }

    private static String clean(String value) {
        return value == null ? "" : value;
    }

    private long start(String next) {
        generation++;
        pending = true;
        pendingKey = next;
        historical = key.equals(next) && available && ok;
        available = false;
        ok = false;
        stdout = "";
        summary = "";
        return generation;
    }

    private Snapshot snapshotLocked(String next, boolean live) {
        boolean hadSuccess = historical || (available && ok);
        boolean last = hasLastSuccess && lastSuccessKey.equals(next);
        if (!live || !key.equals(next)) {
            return new Snapshot(false, false, "", "",
                    hadSuccess && key.equals(next), last,
                    last ? lastSuccessStdout : "",
                    last ? lastSuccessSummary : "");
        }
        if (!available) {
            return new Snapshot(false, false, "", summary, historical, last,
                    last ? lastSuccessStdout : "",
                    last ? lastSuccessSummary : "");
        }
        return new Snapshot(true, ok, stdout, summary, false, last,
                last ? lastSuccessStdout : "",
                last ? lastSuccessSummary : "");
    }

    public synchronized Decision decide(String fingerprint, String session,
                                        String runtimeGeneration, String state,
                                        boolean force, boolean live, long now) {
        String next = composite(fingerprint, session, runtimeGeneration, state);
        boolean joined = pending && next.equals(pendingKey);
        boolean sameKey = next.equals(key);
        boolean due = !sameKey || now >= retryAtMillis;
        long ticket = 0L;
        if (!joined && live && (force || due)) {
            if (force || !sameKey) {
                failures = 0;
                retryAtMillis = 0L;
            }
            ticket = start(next);
        }
        boolean isPending = pending && next.equals(pendingKey);
        return new Decision(ticket, snapshotLocked(next, live), isPending);
    }

    public synchronized boolean commit(long token, String fingerprint,
                                       String session, String runtimeGeneration,
                                       String state, boolean ok, String stdout,
                                       String summary, long now) {
        if (token <= 0L || token != generation || !pending) {
            return false;
        }
        String next = composite(fingerprint, session, runtimeGeneration, state);
        if (!next.equals(pendingKey)) {
            return false;
        }
        pending = false;
        pendingKey = "";
        key = next;
        if (ok) {
            available = true;
            this.ok = true;
            this.stdout = clean(stdout);
            this.summary = clean(summary);
            historical = false;
            failures = 0;
            hasLastSuccess = true;
            lastSuccessKey = next;
            lastSuccessStdout = this.stdout;
            lastSuccessSummary = this.summary;
            retryAtMillis = now + SUCCESS_TTL_MILLIS;
        } else {
            available = false;
            this.ok = false;
            this.stdout = "";
            this.summary = clean(summary).isEmpty() ? "check failed" :
                    clean(summary);
            historical = false;
            failures = Math.min(failures + 1, 8);
            long delay = FAILURE_BASE_MILLIS *
                    (1L << Math.min(failures - 1, 3));
            retryAtMillis = now + Math.min(delay, FAILURE_MAX_MILLIS);
        }
        return true;
    }

    public synchronized void invalidate() {
        generation++;
        pending = false;
        pendingKey = "";
        available = false;
        ok = false;
        key = "";
        stdout = "";
        summary = "";
        retryAtMillis = 0L;
        failures = 0;
        historical = false;
        hasLastSuccess = false;
        lastSuccessKey = "";
        lastSuccessStdout = "";
        lastSuccessSummary = "";
    }

    public synchronized boolean isCurrent(long token) {
        return pending && token > 0L && token == generation;
    }

    public synchronized void abandon(long token) {
        if (token <= 0L || token != generation || !pending) {
            return;
        }
        generation++;
        pending = false;
        pendingKey = "";
        retryAtMillis = 0L;
    }
}
