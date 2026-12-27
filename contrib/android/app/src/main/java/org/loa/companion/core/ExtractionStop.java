package org.loa.companion.core;

import java.util.concurrent.atomic.AtomicInteger;

public final class ExtractionStop {
    public static final int NONE = 0;
    public static final int PAUSE = 1;
    public static final int CANCEL = 2;

    private final AtomicInteger value = new AtomicInteger(NONE);

    public void reset() {
        value.set(NONE);
    }

    public boolean pause() {
        return value.compareAndSet(NONE, PAUSE);
    }

    public void cancel() {
        value.set(CANCEL);
    }

    public int reason() {
        return value.get();
    }

    public boolean pauseRequested() {
        return value.get() == PAUSE;
    }

    public boolean cancelRequested() {
        return value.get() == CANCEL;
    }

    public boolean stopRequested() {
        return value.get() != NONE;
    }
}
