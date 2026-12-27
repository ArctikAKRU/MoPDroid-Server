package org.loa.companion.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class Json {
    private static final int MAX_DEPTH = 32;

    private final String text;
    private int pos;

    private Json(String text) {
        this.text = text;
    }

    static Object parse(String text, String error) throws IOException {
        if (text == null || text.isEmpty()) {
            throw new IOException(error);
        }
        Json parser = new Json(text);
        try {
            Object value = parser.value(0);
            parser.skipSpace();
            if (parser.pos != text.length()) {
                throw new IOException(error);
            }
            return value;
        } catch (NumberFormatException exc) {
            throw new IOException(error, exc);
        }
    }

    private Object value(int depth) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new IOException("JSON_DEPTH");
        }
        skipSpace();
        if (pos >= text.length()) {
            throw new IOException("JSON_EOF");
        }
        char ch = text.charAt(pos);
        if (ch == '{') {
            return object(depth);
        }
        if (ch == '[') {
            return array(depth);
        }
        if (ch == '"') {
            return string();
        }
        if (ch == '-' || (ch >= '0' && ch <= '9')) {
            return number();
        }
        if (text.startsWith("true", pos)) {
            pos += 4;
            return Boolean.TRUE;
        }
        if (text.startsWith("false", pos)) {
            pos += 5;
            return Boolean.FALSE;
        }
        if (text.startsWith("null", pos)) {
            pos += 4;
            return null;
        }
        throw new IOException("JSON_VALUE");
    }

    private Map<String, Object> object(int depth) throws IOException {
        pos++;
        Map<String, Object> out = new LinkedHashMap<>();
        skipSpace();
        if (pos < text.length() && text.charAt(pos) == '}') {
            pos++;
            return out;
        }
        while (true) {
            skipSpace();
            if (pos >= text.length() || text.charAt(pos) != '"') {
                throw new IOException("JSON_KEY");
            }
            String key = string();
            if (out.containsKey(key)) {
                throw new IOException("JSON_DUPLICATE_KEY");
            }
            skipSpace();
            if (pos >= text.length() || text.charAt(pos) != ':') {
                throw new IOException("JSON_COLON");
            }
            pos++;
            out.put(key, value(depth + 1));
            skipSpace();
            if (pos >= text.length()) {
                throw new IOException("JSON_EOF");
            }
            char ch = text.charAt(pos++);
            if (ch == '}') {
                return out;
            }
            if (ch != ',') {
                throw new IOException("JSON_OBJECT");
            }
        }
    }

    private List<Object> array(int depth) throws IOException {
        pos++;
        List<Object> out = new ArrayList<>();
        skipSpace();
        if (pos < text.length() && text.charAt(pos) == ']') {
            pos++;
            return out;
        }
        while (true) {
            out.add(value(depth + 1));
            skipSpace();
            if (pos >= text.length()) {
                throw new IOException("JSON_EOF");
            }
            char ch = text.charAt(pos++);
            if (ch == ']') {
                return out;
            }
            if (ch != ',') {
                throw new IOException("JSON_ARRAY");
            }
        }
    }

    private String string() throws IOException {
        pos++;
        StringBuilder out = new StringBuilder();
        while (pos < text.length()) {
            char ch = text.charAt(pos++);
            if (ch == '"') {
                return out.toString();
            }
            if (ch < 0x20 || ch == 0x7f) {
                throw new IOException("JSON_CONTROL");
            }
            if (ch != '\\') {
                out.append(ch);
                continue;
            }
            if (pos >= text.length()) {
                throw new IOException("JSON_ESCAPE");
            }
            char esc = text.charAt(pos++);
            switch (esc) {
                case '"': out.append('"'); break;
                case '\\': out.append('\\'); break;
                case '/': out.append('/'); break;
                case 'b': out.append('\b'); break;
                case 'f': out.append('\f'); break;
                case 'n': out.append('\n'); break;
                case 'r': out.append('\r'); break;
                case 't': out.append('\t'); break;
                case 'u':
                    if (pos + 4 > text.length()) {
                        throw new IOException("JSON_UNICODE");
                    }
                    int value = 0;
                    for (int i = 0; i < 4; i++) {
                        int digit = Character.digit(text.charAt(pos++), 16);
                        if (digit < 0) {
                            throw new IOException("JSON_UNICODE");
                        }
                        value = (value << 4) | digit;
                    }
                    out.append((char) value);
                    break;
                default:
                    throw new IOException("JSON_ESCAPE");
            }
        }
        throw new IOException("JSON_EOF");
    }

    private Long number() throws IOException {
        int start = pos;
        if (text.charAt(pos) == '-') {
            pos++;
        }
        if (pos >= text.length()) {
            throw new IOException("JSON_NUMBER");
        }
        if (text.charAt(pos) == '0') {
            pos++;
        } else if (text.charAt(pos) >= '1' && text.charAt(pos) <= '9') {
            while (pos < text.length() &&
                    Character.isDigit(text.charAt(pos))) {
                pos++;
            }
        } else {
            throw new IOException("JSON_NUMBER");
        }
        if (pos < text.length()) {
            char next = text.charAt(pos);
            if (next == '.' || next == 'e' || next == 'E') {
                throw new IOException("JSON_NUMBER");
            }
        }
        return Long.parseLong(text.substring(start, pos));
    }

    private void skipSpace() {
        while (pos < text.length()) {
            char ch = text.charAt(pos);
            if (ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t') {
                pos++;
            } else {
                return;
            }
        }
    }
}
