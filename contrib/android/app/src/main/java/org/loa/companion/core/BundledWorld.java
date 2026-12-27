package org.loa.companion.core;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

/**
 * The server database content inside the app, prepared and checked by
 * tools/android_world_seed.py. It only ever fills an empty world database;
 * accounts, characters and a filled world database are never touched.
 */
public final class BundledWorld {
    public static final String INFO_NAME = "seed.json";
    public static final String ARCHIVE_NAME = "world-seed.zip";
    public static final String STORAGE_LOW = "WORLD_STORAGE_LOW";
    private static final String SCHEMA = "loa-world-seed/v1";
    private static final int MAX_INFO_BYTES = 16 * 1024;

    /** Files of the app; FileNotFoundException if this build has none. */
    public interface Source {
        InputStream open(String name) throws IOException;
    }

    private final Source source;
    public final String id;
    public final long archiveBytes;
    public final long worldBytes;
    public final String worldSha256;
    private final long databaseBytes;

    private BundledWorld(Source source, Map<?, ?> info) throws IOException {
        this.source = source;
        id = text(info, "id", "[a-z0-9-]{1,64}");
        archiveBytes = count(info, "archive_bytes");
        worldBytes = count(info, "world_bytes");
        worldSha256 = text(info, "world_sha256", "[0-9a-f]{64}");
        databaseBytes = count(info, "database_bytes");
    }

    /**
     * Null when this build has no content, or none this version can read:
     * then the owner's database package is asked for.
     */
    public static BundledWorld load(Source source) {
        try (InputStream in = source.open(INFO_NAME)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                out.write(buffer, 0, read);
                if (out.size() > MAX_INFO_BYTES) {
                    throw new IOException("WORLD_SEED_INFO_INVALID");
                }
            }
            Object parsed = Json.parse(new String(out.toByteArray(),
                    StandardCharsets.UTF_8), "WORLD_SEED_INFO_INVALID");
            if (!(parsed instanceof Map) || !SCHEMA.equals(
                    ((Map<?, ?>) parsed).get("schema"))) {
                return null;
            }
            return new BundledWorld(source, (Map<?, ?>) parsed);
        } catch (IOException | RuntimeException exc) {
            return null;
        }
    }

    /**
     * True when the server database needs content and this is the right one:
     * nothing is imported yet, or its own import was interrupted. Another
     * package's unfinished import is the owner's to continue or give up.
     */
    public boolean fits(SetupState.Snapshot setup) {
        return setup != null && setup.dbValid && !setup.repairRequired &&
                (WorldContent.MISSING.equals(setup.worldBlocker) ||
                        (WorldContent.INCOMPLETE.equals(setup.worldBlocker) &&
                                worldSha256.equals(setup.worldDigest)));
    }

    /** Unpacks world.sql, unless an interrupted import left it there. */
    public Path unpack(CompanionLayout layout,
                       DatabasePackage.Listener listener) throws IOException {
        if (WorldContent.unfinishedImport(layout) != null &&
                worldSha256.equals(WorldContent.unfinishedDigest(layout))) {
            return WorldContent.unpackedSql(layout);
        }
        requireSpace(ExtractionStorage.usableSpace(layout.dbTmpDir()));
        try (InputStream in = source.open(ARCHIVE_NAME)) {
            return DatabasePackage.extractWorldSql(in, layout.dbTmpDir(),
                    listener, worldSha256);
        } catch (FileNotFoundException exc) {
            throw new IOException("DB_PACKAGE_OPEN_FAILED", exc);
        }
    }

    /** The unpacked file and the filled database exist at the same time. */
    void requireSpace(long usableBytes) throws IOException {
        long needed = worldBytes + databaseBytes +
                ExtractionStorage.MIN_FREE_BYTES;
        if (usableBytes < needed) {
            throw new IOException(STORAGE_LOW + " required=" + needed +
                    " available=" + usableBytes);
        }
    }

    private static String text(Map<?, ?> info, String key, String pattern)
            throws IOException {
        Object value = info.get(key);
        if (!(value instanceof String) ||
                !((String) value).matches(pattern)) {
            throw new IOException("WORLD_SEED_INFO_INVALID");
        }
        return (String) value;
    }

    private static long count(Map<?, ?> info, String key) throws IOException {
        Object value = info.get(key);
        if (!(value instanceof Number) || ((Number) value).longValue() <= 0L) {
            throw new IOException("WORLD_SEED_INFO_INVALID");
        }
        return ((Number) value).longValue();
    }
}
