package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class FailureRecord {
    public static final int MAX_DETAIL_LENGTH = 160;
    private static final int MAX_FILE_BYTES = 4096;
    private static final Pattern CODE_IN_MESSAGE = Pattern.compile(
            "(?:code=)?\\b([A-Z][A-Z0-9_]{2,60})\\b");
    private static final Pattern SAFE_DETAIL = Pattern.compile(
            "\\[stage=[a-z0-9_]{1,70}(?: errno=[A-Z0-9_]{1,24})?" +
                    "(?: numeric=[0-9]{1,5})?\\]");
    private static final Pattern VALID_CODE =
            Pattern.compile("[A-Z][A-Z0-9_]{2,60}");

    private final String code;
    private final String detail;
    private final long recordedAtMillis;
    private final String retryCode;
    private final String retryDetail;
    private final boolean open;

    private FailureRecord(String code, String detail, long recordedAtMillis) {
        this(code, detail, recordedAtMillis, "", "", false);
    }

    private FailureRecord(String code, String detail, long recordedAtMillis,
                          String retryCode, String retryDetail, boolean open) {
        this.code = code == null ? "" : code;
        this.detail = detail == null ? "" : detail;
        this.recordedAtMillis = recordedAtMillis < 0 ? 0 : recordedAtMillis;
        this.retryCode = retryCode == null ? "" : retryCode;
        this.retryDetail = retryDetail == null ? "" : retryDetail;
        this.open = open;
    }

    public static FailureRecord empty() {
        return new FailureRecord("", "", 0);
    }

    public static FailureRecord fromMessage(String message,
                                            long recordedAtMillis) {
        String text = message == null ? "" : message;
        String code = "";
        Matcher codeMatcher = Pattern.compile(
                "code=([A-Z][A-Z0-9_]{2,60})").matcher(text);
        if (codeMatcher.find()) {
            code = codeMatcher.group(1);
        } else {
            Matcher token = CODE_IN_MESSAGE.matcher(text);
            if (token.find()) {
                code = token.group(1);
            }
        }
        String detail = "";
        Matcher safe = SAFE_DETAIL.matcher(text);
        if (safe.find()) {
            detail = safe.group();
        }
        return create(code, detail, recordedAtMillis);
    }

    public static FailureRecord create(String code, String detail,
                                        long recordedAtMillis) {
        String cleanCode = sanitizeCode(code);
        String cleanDetail = sanitizeDetail(detail);
        if (cleanCode.isEmpty() && cleanDetail.isEmpty()) {
            return empty();
        }
        return new FailureRecord(cleanCode, cleanDetail, recordedAtMillis);
    }

    public static String sanitizeCode(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return VALID_CODE.matcher(trimmed).matches() ? trimmed : "";
    }

    public static String sanitizeDetail(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_DETAIL_LENGTH) {
            return "";
        }
        Matcher matcher = SAFE_DETAIL.matcher(trimmed);
        if (!matcher.matches()) {
            return "";
        }
        return trimmed;
    }

    /**
     * Keeps this failure as the cause and adds the failure of a later attempt.
     * A repeat of the same failure adds nothing.
     */
    public FailureRecord followedBy(FailureRecord later) {
        if (later == null || !later.hasFailure()) {
            return this;
        }
        if (!hasFailure()) {
            return later;
        }
        boolean same = code.equals(later.code) && detail.equals(later.detail);
        return new FailureRecord(code, detail, recordedAtMillis,
                same ? "" : later.code, same ? "" : later.detail, open);
    }

    /** An open failure stays visible until a later start succeeds. */
    public FailureRecord withOpen(boolean value) {
        return new FailureRecord(code, detail, recordedAtMillis, retryCode,
                retryDetail, value);
    }

    public boolean isOpen() {
        return open && hasFailure();
    }

    public boolean hasRetry() {
        return !retryCode.isEmpty() || !retryDetail.isEmpty();
    }

    public String retryCode() {
        return retryCode;
    }

    public String retryDetail() {
        return retryDetail;
    }

    public boolean hasFailure() {
        return !code.isEmpty() || !detail.isEmpty();
    }

    public String code() {
        return code;
    }

    public String detail() {
        return detail;
    }

    public long recordedAtMillis() {
        return recordedAtMillis;
    }

    public String diagnosticValue() {
        return code + detail + (hasRetry() ?
                "; retry " + retryCode + retryDetail : "");
    }

    public String timestampUtc() {
        return utc(recordedAtMillis);
    }

    static String utc(long millis) {
        if (millis <= 0) {
            return "unknown";
        }
        SimpleDateFormat format = new SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date(millis));
    }

    public String historicalLabel() {
        if (!hasFailure()) {
            return "";
        }
        return "previous failure at " + timestampUtc() + ": " +
                diagnosticValue();
    }

    public String serialize() {
        return "format=loa-failure-record/v1\n" +
                "recorded_at_millis=" + recordedAtMillis + "\n" +
                "code=" + code + "\n" +
                "detail=" + detail + "\n" +
                (hasRetry() ? "retry_code=" + retryCode + "\n" +
                        "retry_detail=" + retryDetail + "\n" : "") +
                (open ? "open=yes\n" : "");
    }

    public static FailureRecord parseSerialized(String text) {
        if (text == null) {
            return empty();
        }
        String format = "";
        long timestamp = 0;
        String code = "";
        String detail = "";
        String retryCode = "";
        String retryDetail = "";
        boolean open = false;
        for (String line : text.split("\\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = line.substring(0, eq);
            String value = line.substring(eq + 1);
            if ("format".equals(key)) {
                format = value;
            } else if ("recorded_at_millis".equals(key)) {
                try {
                    timestamp = Long.parseLong(value);
                } catch (NumberFormatException exc) {
                    return empty();
                }
            } else if ("code".equals(key)) {
                code = value;
            } else if ("detail".equals(key)) {
                detail = value;
            } else if ("retry_code".equals(key)) {
                retryCode = value;
            } else if ("retry_detail".equals(key)) {
                retryDetail = value;
            } else if ("open".equals(key)) {
                open = "yes".equals(value);
            }
        }
        if (!"loa-failure-record/v1".equals(format) || timestamp < 0) {
            return empty();
        }
        return create(code, detail, timestamp)
                .followedBy(create(retryCode, retryDetail, timestamp))
                .withOpen(open);
    }

    public static Path defaultPath(Path stateDir) {
        return stateDir.resolve("last-failure.txt");
    }

    public static FailureRecord load(Path file) {
        if (file == null || Files.isSymbolicLink(file) ||
                !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return empty();
        }
        try {
            long size = Files.size(file);
            if (size <= 0 || size > MAX_FILE_BYTES) {
                return empty();
            }
            return parseSerialized(new String(Files.readAllBytes(file),
                    StandardCharsets.UTF_8));
        } catch (IOException exc) {
            return empty();
        }
    }

    public void store(Path file) throws IOException {
        if (file == null) {
            throw new IOException("FAILURE_RECORD_PATH_NULL");
        }
        Path parent = file.getParent();
        if (parent == null) {
            throw new IOException("FAILURE_RECORD_PARENT_NULL");
        }
        FileModes.ensurePrivateDir(parent);
        if (Files.isSymbolicLink(file)) {
            throw new IOException("FAILURE_RECORD_SYMLINK");
        }
        FileModes.writeAtomic(file, serialize());
    }
}
