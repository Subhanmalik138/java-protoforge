package com.subhanmalik.protoforge;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal JSON reader/writer. Objects keep insertion order; integral numbers become
 *  Long (or BigInteger when they overflow), fractional numbers become Double. */
public final class Json {
    private Json() {}

    public static Object parse(String text) {
        Parser p = new Parser(text);
        Object v = p.value();
        p.ws();
        if (!p.eof()) throw p.error("trailing characters after JSON value");
        return v;
    }

    private static final class Parser {
        private final String s;
        private int i;
        Parser(String s) { this.s = s; }
        boolean eof() { return i >= s.length(); }
        RuntimeException error(String msg) {
            return new IllegalArgumentException(msg + " (at character " + i + ")");
        }
        void ws() { while (!eof() && Character.isWhitespace(s.charAt(i))) i++; }
        char peek() { ws(); if (eof()) throw error("unexpected end of JSON"); return s.charAt(i); }

        Object value() {
            char c = peek();
            return switch (c) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }
        Object literal(String word, Object v) {
            if (!s.startsWith(word, i)) throw error("invalid literal");
            i += word.length();
            return v;
        }
        Map<String, Object> object() {
            Map<String, Object> out = new LinkedHashMap<>();
            i++; // {
            if (peek() == '}') { i++; return out; }
            while (true) {
                if (peek() != '"') throw error("expected object key");
                String key = string();
                if (peek() != ':') throw error("expected ':' in object");
                i++;
                out.put(key, value());
                char c = peek();
                if (c == '}') { i++; return out; }
                if (c != ',') throw error("expected ',' or '}' in object");
                i++;
            }
        }
        List<Object> array() {
            List<Object> out = new ArrayList<>();
            i++; // [
            if (peek() == ']') { i++; return out; }
            while (true) {
                out.add(value());
                char c = peek();
                if (c == ']') { i++; return out; }
                if (c != ',') throw error("expected ',' or ']' in array");
                i++;
            }
        }
        String string() {
            StringBuilder sb = new StringBuilder();
            i++; // opening quote
            while (true) {
                if (eof()) throw error("unterminated string");
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c != '\\') { sb.append(c); continue; }
                if (eof()) throw error("unterminated escape");
                char e = s.charAt(i++);
                switch (e) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        int cp = hex4();
                        if (Character.isHighSurrogate((char) cp)
                                && i + 1 < s.length() && s.charAt(i) == '\\' && s.charAt(i + 1) == 'u') {
                            i += 2;
                            int lo = hex4();
                            sb.appendCodePoint(Character.toCodePoint((char) cp, (char) lo));
                        } else sb.append((char) cp);
                    }
                    default -> throw error("invalid escape \\" + e);
                }
            }
        }
        int hex4() {
            if (i + 4 > s.length()) throw error("truncated \\u escape");
            int v = Integer.parseInt(s.substring(i, i + 4), 16);
            i += 4;
            return v;
        }
        Object number() {
            int start = i;
            while (!eof() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            if (start == i) throw error("unexpected character '" + s.charAt(i) + "'");
            String text = s.substring(start, i);
            try {
                if (text.matches("-?\\d+")) {
                    try { return Long.parseLong(text); }
                    catch (NumberFormatException overflow) { return new BigInteger(text); }
                }
                return new BigDecimal(text).doubleValue();
            } catch (NumberFormatException e) {
                throw error("invalid number '" + text + "'");
            }
        }
    }

    public static String write(Object value) { return write(value, false); }

    public static String write(Object value, boolean pretty) {
        StringBuilder sb = new StringBuilder();
        writeInto(sb, value, pretty, 0);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void writeInto(StringBuilder sb, Object v, boolean pretty, int depth) {
        if (v == null) { sb.append("null"); return; }
        if (v instanceof String str) { writeString(sb, str); return; }
        if (v instanceof Boolean || v instanceof BigInteger) { sb.append(v); return; }
        if (v instanceof Double d) {
            if (d.isNaN()) sb.append("\"NaN\"");
            else if (d.isInfinite()) sb.append(d > 0 ? "\"Infinity\"" : "\"-Infinity\"");
            else sb.append(BigDecimal.valueOf(d).stripTrailingZeros().toPlainString());
            return;
        }
        if (v instanceof Float f) { writeInto(sb, f.doubleValue(), pretty, depth); return; }
        if (v instanceof Number n) { sb.append(n); return; }
        if (v instanceof Map<?, ?> map) {
            if (map.isEmpty()) { sb.append("{}"); return; }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                newline(sb, pretty, depth + 1);
                writeString(sb, String.valueOf(e.getKey()));
                sb.append(pretty ? ": " : ":");
                writeInto(sb, e.getValue(), pretty, depth + 1);
            }
            newline(sb, pretty, depth);
            sb.append('}');
            return;
        }
        if (v instanceof List<?> list) {
            if (list.isEmpty()) { sb.append("[]"); return; }
            sb.append('[');
            boolean first = true;
            for (Object item : list) {
                if (!first) sb.append(',');
                first = false;
                newline(sb, pretty, depth + 1);
                writeInto(sb, item, pretty, depth + 1);
            }
            newline(sb, pretty, depth);
            sb.append(']');
            return;
        }
        writeString(sb, String.valueOf(v));
    }

    private static void newline(StringBuilder sb, boolean pretty, int depth) {
        if (pretty) sb.append('\n').append("  ".repeat(depth));
    }

    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }
}
