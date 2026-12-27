package org.loa.companion.core;

import java.io.IOException;
import java.util.function.IntSupplier;

/** Shows the check of the movement maps in its session and keeps it cool. */
public final class TileProgress implements MmapReplay.Listener {
    private final ImportSession session;
    private final IntSupplier temperatureDeciC;
    private final ExtractionThermal thermal = new ExtractionThermal();
    private long started;

    public TileProgress(ImportSession session, IntSupplier temperatureDeciC)
            throws IOException {
        this.session = session;
        this.temperatureDeciC = temperatureDeciC;
        int now = temperatureDeciC.getAsInt();
        if (ExtractionThermal.tooHotToStart(now)) {
            throw new IOException(ExtractionThermal.hotStartReason(now));
        }
    }

    @Override
    public boolean cancelled() {
        return session.cancelled();
    }

    @Override
    public void alive() throws IOException {
        if (session.cancelled()) {
            throw new IOException("IMPORT_CANCELLED");
        }
        int now = temperatureDeciC.getAsInt();
        if (thermal.observe(now, System.nanoTime() / 1_000_000L)) {
            throw new IOException(ExtractionThermal.hotStartReason(now));
        }
    }

    @Override
    public void progress(int done, int total) {
        if (started == 0L) {
            started = System.nanoTime();
        }
        session.copy(ImportFeedback.Copy.tiles(done, total,
                (System.nanoTime() - started) / 1_000_000L));
    }
}
