package org.loa.companion.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Durable receipt store for resumable on-phone extraction. */
public final class ExtractionState {
    public static final String SCHEMA = "loa-extraction-state/v2";
    private static final long MAX_STATE_BYTES = 64L * 1024L * 1024L;

    public static final class FileRecord {
        public final String path;
        public final long size;
        public final String sha256;

        public FileRecord(String path, long size, String sha256) {
            this.path = path;
            this.size = size;
            this.sha256 = sha256;
        }
    }

    public static final class Receipt {
        public final String key;
        public final String signature;
        public final Map<String, FileRecord> files;

        Receipt(String key, String signature, Map<String, FileRecord> files) {
            this.key = key;
            this.signature = signature;
            this.files = Collections.unmodifiableMap(
                    new TreeMap<>(files));
        }
    }

    private final Path path;
    private final String sourceFingerprint;
    private final Map<String, Receipt> receipts = new LinkedHashMap<>();

    private ExtractionState(Path path, String sourceFingerprint) {
        this.path = path;
        this.sourceFingerprint = sourceFingerprint;
    }

    public static ExtractionState open(Path path, boolean resume,
                                       String sourceFingerprint)
            throws IOException {
        if (path == null || sourceFingerprint == null ||
                !sourceFingerprint.matches("[0-9a-f]{64}")) {
            throw new IOException("EXTRACTION_STATE_INVALID_ARGUMENT");
        }
        ExtractionState state = new ExtractionState(path,
                sourceFingerprint);
        if (Files.isSymbolicLink(path)) {
            throw new IOException("EXTRACTION_STATE_UNSAFE");
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (resume) {
                throw new IOException("EXTRACTION_STATE_MISSING");
            }
            return state;
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("EXTRACTION_STATE_UNSAFE");
        }
        if (!resume) {
            Files.delete(path);
            FileModes.fsyncDir(path.getParent());
            return state;
        }
        state.load();
        return state;
    }

    public static boolean exists(Path path) {
        return path != null && Files.isRegularFile(path,
                LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path);
    }

    private void load() throws IOException {
        long size = Files.size(path);
        if (size > MAX_STATE_BYTES) {
            throw new IOException("EXTRACTION_STATE_UNSAFE");
        }
        List<String> lines = Files.readAllLines(path,
                StandardCharsets.UTF_8);
        if (lines.isEmpty() || !SCHEMA.equals(lines.get(0))) {
            throw new IOException("EXTRACTION_STATE_SCHEMA_INVALID");
        }
        String storedSource = null;
        int index = 1;
        while (index < lines.size()) {
            String line = lines.get(index++);
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("source ")) {
                if (storedSource != null) {
                    throw new IOException("EXTRACTION_STATE_INVALID");
                }
                storedSource = line.substring("source ".length());
                if (!storedSource.matches("[0-9a-f]{64}")) {
                    throw new IOException("EXTRACTION_STATE_INVALID");
                }
                continue;
            }
            if (!line.startsWith("stage ")) {
                throw new IOException("EXTRACTION_STATE_INVALID");
            }
            String[] parts = line.split(" ");
            if (parts.length != 4) {
                throw new IOException("EXTRACTION_STATE_INVALID");
            }
            String key = parts[1];
            String signature = parts[2];
            int count;
            try {
                count = Integer.parseInt(parts[3]);
            } catch (NumberFormatException exc) {
                throw new IOException("EXTRACTION_STATE_INVALID");
            }
            if (!validToken(key) || !validToken(signature) ||
                    count < 0 || count > 1000000 ||
                    receipts.containsKey(key)) {
                throw new IOException("EXTRACTION_STATE_INVALID");
            }
            if (index + count > lines.size()) {
                throw new IOException("EXTRACTION_STATE_INVALID");
            }
            Map<String, FileRecord> files = new TreeMap<>();
            for (int i = 0; i < count; i++) {
                String fileLine = lines.get(index++);
                FileRecord record = parseFileLine(fileLine);
                if (files.put(record.path, record) != null) {
                    throw new IOException("EXTRACTION_STATE_INVALID");
                }
            }
            receipts.put(key, new Receipt(key, signature, files));
        }
        if (storedSource == null ||
                !storedSource.equals(sourceFingerprint)) {
            throw new IOException("EXTRACTION_STATE_STALE");
        }
    }

    private static FileRecord parseFileLine(String line) throws IOException {
        String[] parts = line.split(" ");
        if (parts.length != 4 || !"file".equals(parts[0])) {
            throw new IOException("EXTRACTION_STATE_INVALID");
        }
        String path = decodeHex(parts[1]);
        if (!validRelativePath(path) ||
                !parts[2].matches("[0-9a-f]{64}")) {
            throw new IOException("EXTRACTION_STATE_INVALID");
        }
        long size;
        try {
            size = Long.parseLong(parts[3]);
        } catch (NumberFormatException exc) {
            throw new IOException("EXTRACTION_STATE_INVALID");
        }
        if (size < 0) {
            throw new IOException("EXTRACTION_STATE_INVALID");
        }
        return new FileRecord(path, size, parts[2]);
    }

    private static boolean validToken(String token) {
        if (token == null || token.isEmpty() || token.length() > 128) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                    (c >= '0' && c <= '9') || c == '_' || c == '-' ||
                    c == ':' || c == '.')) {
                return false;
            }
        }
        return true;
    }

    private static boolean validRelativePath(String path) {
        if (path == null || path.isEmpty() || path.startsWith("/") ||
                path.indexOf('\\') >= 0) {
            return false;
        }
        String[] parts = path.split("/");
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < 0x20 || c == 0x7f) {
                    return false;
                }
            }
        }
        return true;
    }

    public Receipt receipt(String key) {
        return receipts.get(key);
    }

    public boolean matches(String key, String signature) {
        Receipt receipt = receipts.get(key);
        return receipt != null && receipt.signature.equals(signature);
    }

    public void mark(String key, String signature,
                     Map<String, FileRecord> files) throws IOException {
        if (!validToken(key) || !validToken(signature) || files == null) {
            throw new IOException("EXTRACTION_STATE_INVALID");
        }
        Map<String, FileRecord> copy = new TreeMap<>();
        for (Map.Entry<String, FileRecord> entry : files.entrySet()) {
            FileRecord record = entry.getValue();
            if (record == null || !validRelativePath(record.path) ||
                    !record.path.equals(entry.getKey()) ||
                    !record.sha256.matches("[0-9a-f]{64}") ||
                    record.size < 0) {
                throw new IOException("EXTRACTION_STATE_INVALID");
            }
            copy.put(entry.getKey(), record);
        }
        receipts.put(key, new Receipt(key, signature, copy));
        persist();
    }

    public void remove(String key) throws IOException {
        if (receipts.remove(key) != null) {
            persist();
        }
    }

    private void persist() throws IOException {
        StringBuilder out = new StringBuilder();
        out.append(SCHEMA).append('\n');
        out.append("source ").append(sourceFingerprint).append('\n');
        for (Receipt receipt : receipts.values()) {
            out.append("stage ").append(receipt.key).append(' ')
                    .append(receipt.signature).append(' ')
                    .append(receipt.files.size()).append('\n');
            for (FileRecord record : receipt.files.values()) {
                out.append("file ").append(encodeHex(record.path))
                        .append(' ').append(record.sha256).append(' ')
                        .append(record.size).append('\n');
            }
        }
        FileModes.writeAtomic(path,
                out.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String encodeHex(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length * 2);
        final char[] digits = "0123456789abcdef".toCharArray();
        for (byte valueByte : bytes) {
            int v = valueByte & 0xff;
            out.append(digits[v >>> 4]).append(digits[v & 0x0f]);
        }
        return out.toString();
    }

    private static String decodeHex(String value) throws IOException {
        if (value == null || value.length() % 2 != 0 ||
                value.length() > 8192) {
            throw new IOException("EXTRACTION_STATE_INVALID");
        }
        byte[] bytes = new byte[value.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            int hi = Character.digit(value.charAt(i * 2), 16);
            int lo = Character.digit(value.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IOException("EXTRACTION_STATE_INVALID");
            }
            bytes[i] = (byte) ((hi << 4) | lo);
        }
        try {
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (RuntimeException exc) {
            throw new IOException("EXTRACTION_STATE_INVALID");
        }
    }
}
