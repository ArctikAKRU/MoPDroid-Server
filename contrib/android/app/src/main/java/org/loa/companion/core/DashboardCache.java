package org.loa.companion.core;

/**
 * Per-metric last-good cache scoped to one verified runtime session.
 * Samples are only replaced on fresh observations; elapsed timestamps make
 * cached readings explicitly stale and never live.
 */
public final class DashboardCache {
    public static final class Entry {
        public final boolean available;
        public final long value;
        public final String source;
        public final long ageSeconds;

        Entry(boolean available, long value, String source, long ageSeconds) {
            this.available = available;
            this.value = value;
            this.source = source == null ? "" : source;
            this.ageSeconds = ageSeconds;
        }
    }

    public static final class Snapshot {
        public final Entry uptime;
        public final Entry memory;
        public final Entry players;
        public final Entry activeBots;

        Snapshot(Entry uptime, Entry memory, Entry players, Entry activeBots) {
            this.uptime = uptime;
            this.memory = memory;
            this.players = players;
            this.activeBots = activeBots;
        }

        public boolean anyAvailable() {
            return uptime.available || memory.available ||
                    players.available || activeBots.available;
        }
    }

    private String sessionId = "";
    private long uptimeValue;
    private String uptimeSource = "";
    private boolean uptimeAvailable;
    private long uptimeElapsed;

    private long memoryValue;
    private String memorySource = "";
    private boolean memoryAvailable;
    private long memoryElapsed;

    private long playersValue;
    private boolean playersAvailable;
    private long playersElapsed;

    private long botsValue;
    private boolean botsAvailable;
    private long botsElapsed;

    public synchronized String sessionId() {
        return sessionId;
    }

    public synchronized boolean hasSamples() {
        return uptimeAvailable || memoryAvailable || playersAvailable ||
                botsAvailable;
    }

    public synchronized void clear() {
        sessionId = "";
        uptimeAvailable = false;
        memoryAvailable = false;
        playersAvailable = false;
        botsAvailable = false;
        uptimeSource = "";
        memorySource = "";
    }

    /**
     * Selects the active session. A different session id clears every sample;
     * a non-live state (stopped/starting/stopping) also clears the cache.
     */
    public synchronized void observeSession(String id, boolean liveState) {
        String next = id == null ? "" : id;
        if (!liveState || next.isEmpty()) {
            clear();
            return;
        }
        if (!next.equals(sessionId)) {
            clear();
            sessionId = next;
        }
    }

    public synchronized void observeUptime(long nowElapsed, Long value) {
        if (value == null || value < 0L) {
            return;
        }
        uptimeValue = value;
        uptimeElapsed = nowElapsed;
        uptimeAvailable = true;
    }

    public synchronized void observeMemory(long nowElapsed, Long kb,
                                           String source) {
        if (kb == null || kb < 0L) {
            return;
        }
        memoryValue = kb;
        memorySource = source == null ? "" : source;
        memoryElapsed = nowElapsed;
        memoryAvailable = true;
    }

    public synchronized void observePlayers(long nowElapsed, Long value) {
        if (value == null || value < 0L) {
            return;
        }
        playersValue = value;
        playersElapsed = nowElapsed;
        playersAvailable = true;
    }

    public synchronized void observeActiveBots(long nowElapsed, Long value) {
        if (value == null || value < 0L) {
            return;
        }
        botsValue = value;
        botsElapsed = nowElapsed;
        botsAvailable = true;
    }

    private static Entry entry(boolean available, long value, String source,
                               long observedElapsed, long nowElapsed) {
        long age = -1L;
        if (available && observedElapsed > 0L && nowElapsed >= observedElapsed) {
            age = (nowElapsed - observedElapsed) / 1000L;
        }
        return new Entry(available, value, source, age);
    }

    public synchronized Snapshot snapshot(long nowElapsed) {
        return new Snapshot(
                entry(uptimeAvailable, uptimeValue, uptimeSource,
                        uptimeElapsed, nowElapsed),
                entry(memoryAvailable, memoryValue, memorySource,
                        memoryElapsed, nowElapsed),
                entry(playersAvailable, playersValue, "",
                        playersElapsed, nowElapsed),
                entry(botsAvailable, botsValue, "",
                        botsElapsed, nowElapsed));
    }
}
