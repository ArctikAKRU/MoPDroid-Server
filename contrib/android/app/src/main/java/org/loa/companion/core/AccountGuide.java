package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

public final class AccountGuide {
    public static final String FILE_NAME = "account-guide.conf";
    public static final String FORMAT = "loa-account-guide/v1";

    public static final String ACTION_NONE = "none";
    public static final String ACTION_CREATE_FIRST = "create_first";
    public static final String ACTION_CHECK_AGAIN = "check_again";

    private static final long MAX_BYTES = 256L;

    private AccountGuide() {
    }

    public static String action(boolean skipped, boolean ready, Integer count) {
        if (skipped || !ready) {
            return ACTION_NONE;
        }
        if (count == null) {
            return ACTION_CHECK_AGAIN;
        }
        if (count.intValue() < 0) {
            return ACTION_CHECK_AGAIN;
        }
        return count.intValue() == 0 ? ACTION_CREATE_FIRST : ACTION_NONE;
    }

    public static Path path(CompanionLayout layout) throws IOException {
        if (layout == null) {
            throw new IOException("ACCOUNT_GUIDE_LAYOUT_NULL");
        }
        return layout.stateDir().resolve(FILE_NAME);
    }

    public static boolean loadSkipped(CompanionLayout layout)
            throws IOException {
        Path path = path(layout);
        FileModes.requireNotSymlink(path);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(path) > MAX_BYTES) {
            throw new IOException("ACCOUNT_GUIDE_UNSAFE");
        }
        String text = new String(Files.readAllBytes(path),
                StandardCharsets.UTF_8);
        String[] lines = text.split("\n", -1);
        boolean formatSeen = false;
        boolean skipped = false;
        boolean skippedSeen = false;
        int count = 0;
        for (String line : lines) {
            if (line.isEmpty()) {
                continue;
            }
            count++;
            if (count > 2) {
                throw new IOException("ACCOUNT_GUIDE_INVALID");
            }
            if (("format=" + FORMAT).equals(line)) {
                formatSeen = true;
            } else if ("skipped=1".equals(line)) {
                skipped = true;
                skippedSeen = true;
            } else if ("skipped=0".equals(line)) {
                skipped = false;
                skippedSeen = true;
            } else {
                throw new IOException("ACCOUNT_GUIDE_INVALID");
            }
        }
        if (!formatSeen || !skippedSeen) {
            throw new IOException("ACCOUNT_GUIDE_INVALID");
        }
        return skipped;
    }

    public static void saveSkipped(CompanionLayout layout, boolean skipped)
            throws IOException {
        Path path = path(layout);
        FileModes.requireNotSymlink(path);
        FileModes.writeAtomic(path, ("format=" + FORMAT + "\nskipped=" +
                (skipped ? "1" : "0") + "\n")
                .getBytes(StandardCharsets.UTF_8));
    }
}
