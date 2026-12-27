package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

public final class PowerState {
    private PowerState() {
    }

    public static void write(Path path, long seq, boolean plugged, int level,
                             boolean powerSave) throws IOException {
        if (seq < 0 || seq > 9_000_000_000_000_000_000L) {
            throw new IOException("INVALID_POWER_SEQ");
        }
        if (level < 0 || level > 100) {
            throw new IOException("INVALID_BATTERY_LEVEL");
        }
        FileModes.requireNotSymlink(path);
        String text = "version=1\nseq=" + seq + "\nplugged=" + (plugged ? 1 : 0) +
                "\nlevel=" + level + "\npower_save=" + (powerSave ? 1 : 0) + "\n";
        FileModes.writeAtomic(path, text);
    }

    public static void writeActivity(Path path, long seq) throws IOException {
        if (seq < 0) {
            throw new IOException("INVALID_ACTIVITY_SEQ");
        }
        FileModes.requireNotSymlink(path);
        FileModes.writeAtomic(path, "seq=" + seq + "\n");
    }

    public static long readSeq(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        FileModes.requireNotSymlink(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("STATE_NOT_REGULAR");
        }
        if (Files.size(path) > 256) {
            throw new IOException("STATE_TOO_LARGE");
        }
        long seq = 0;
        for (String raw : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            String line = raw.trim();
            if (line.startsWith("seq=")) {
                String value = line.substring(4);
                if (!value.matches("[0-9]{1,19}")) {
                    throw new IOException("INVALID_SEQ");
                }
                try {
                    seq = Long.parseLong(value);
                } catch (NumberFormatException exc) {
                    throw new IOException("INVALID_SEQ", exc);
                }
            }
        }
        return seq;
    }
}
