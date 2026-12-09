package io.github.russianranger.esteria.core.companion;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A strict, bounded JSON reader for the companion add-on's messages (Companion.lua's encoder): objects
 * become maps, arrays lists, numbers doubles, and true/false/null themselves. Nothing else is accepted,
 * nesting is limited and the whole text must be one value.
 */
public final class CompanionJson {
    private static final int MAX_DEPTH = 24;
    private final String text, label;
    private int at;

    private CompanionJson(String text, String label) { this.text = text; this.label = label; }

    public static Object parse(String text) throws IOException {
        if (text == null || text.length() > CompanionWire.MAX_MESSAGE) throw new IOException("Companion message out of bounds");
        return parse(text, CompanionWire.MAX_MESSAGE, "Companion JSON");
    }

    /** The same strict reader for another bounded document (a build kit manifest); errors name {@code label}. */
    public static Object parse(String text, int maxChars, String label) throws IOException {
        if (text == null || text.length() > maxChars) throw new IOException(label + ": document out of bounds");
        CompanionJson reader = new CompanionJson(text, label);
        reader.space();
        Object value = reader.value(0);
        reader.space();
        if (reader.at != text.length()) throw reader.error("text after the value");
        return value;
    }

    /** The message as an object, or an error. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(String text) throws IOException {
        Object value = parse(text);
        if (!(value instanceof Map)) throw new IOException("Companion message is not an object");
        return (Map<String, Object>) value;
    }

    private IOException error(String what) { return new IOException(label + ": " + what + " at " + at); }

    private void space() {
        while (at < text.length()) {
            char c = text.charAt(at);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') return;
            at++;
        }
    }

    private Object value(int depth) throws IOException {
        if (depth > MAX_DEPTH) throw error("nesting too deep");
        if (at >= text.length()) throw error("end of text");
        char c = text.charAt(at);
        switch (c) {
            case '{': return object(depth);
            case '[': return array(depth);
            case '"': return string();
            case 't': word("true"); return Boolean.TRUE;
            case 'f': word("false"); return Boolean.FALSE;
            case 'n': word("null"); return null;
            default:
                if (c == '-' || (c >= '0' && c <= '9')) return number();
                throw error("unexpected character");
        }
    }

    private void word(String expected) throws IOException {
        if (!text.startsWith(expected, at)) throw error("unexpected word");
        at += expected.length();
    }

    private Map<String, Object> object(int depth) throws IOException {
        Map<String, Object> map = new LinkedHashMap<>();
        at++;
        space();
        if (at < text.length() && text.charAt(at) == '}') { at++; return map; }
        while (true) {
            space();
            if (at >= text.length() || text.charAt(at) != '"') throw error("expected a key");
            String key = string();
            space();
            if (at >= text.length() || text.charAt(at) != ':') throw error("expected ':'");
            at++;
            space();
            map.put(key, value(depth + 1));
            space();
            if (at >= text.length()) throw error("end of text in an object");
            char c = text.charAt(at++);
            if (c == '}') return map;
            if (c != ',') throw error("expected ',' or '}'");
        }
    }

    private List<Object> array(int depth) throws IOException {
        List<Object> list = new ArrayList<>();
        at++;
        space();
        if (at < text.length() && text.charAt(at) == ']') { at++; return list; }
        while (true) {
            space();
            list.add(value(depth + 1));
            space();
            if (at >= text.length()) throw error("end of text in an array");
            char c = text.charAt(at++);
            if (c == ']') return list;
            if (c != ',') throw error("expected ',' or ']'");
        }
    }

    private String string() throws IOException {
        StringBuilder out = new StringBuilder();
        at++;
        while (true) {
            if (at >= text.length()) throw error("end of text in a string");
            char c = text.charAt(at++);
            if (c == '"') return out.toString();
            if (c < 32) throw error("control character in a string");
            if (c != '\\') { out.append(c); continue; }
            if (at >= text.length()) throw error("end of text in an escape");
            char e = text.charAt(at++);
            switch (e) {
                case '"': out.append('"'); break;
                case '\\': out.append('\\'); break;
                case '/': out.append('/'); break;
                case 'b': out.append('\b'); break;
                case 'f': out.append('\f'); break;
                case 'n': out.append('\n'); break;
                case 'r': out.append('\r'); break;
                case 't': out.append('\t'); break;
                case 'u':
                    if (at + 4 > text.length()) throw error("short \\u escape");
                    int code = 0;
                    for (int i = 0; i < 4; i++) {
                        int digit = Character.digit(text.charAt(at++), 16);
                        if (digit < 0) throw error("bad \\u escape");
                        code = code * 16 + digit;
                    }
                    out.append((char) code);
                    break;
                default: throw error("unknown escape");
            }
        }
    }

    private Double number() throws IOException {
        int start = at;
        if (text.charAt(at) == '-') at++;
        if (at >= text.length() || !Character.isDigit(text.charAt(at))) throw error("bad number");
        if (text.charAt(at) == '0') at++;
        else while (at < text.length() && Character.isDigit(text.charAt(at))) at++;
        if (at < text.length() && text.charAt(at) == '.') {
            at++;
            if (at >= text.length() || !Character.isDigit(text.charAt(at))) throw error("bad fraction");
            while (at < text.length() && Character.isDigit(text.charAt(at))) at++;
        }
        if (at < text.length() && (text.charAt(at) == 'e' || text.charAt(at) == 'E')) {
            at++;
            if (at < text.length() && (text.charAt(at) == '+' || text.charAt(at) == '-')) at++;
            if (at >= text.length() || !Character.isDigit(text.charAt(at))) throw error("bad exponent");
            while (at < text.length() && Character.isDigit(text.charAt(at))) at++;
        }
        double value = Double.parseDouble(text.substring(start, at));
        if (Double.isNaN(value) || Double.isInfinite(value)) throw error("number out of range");
        return value;
    }

    // Typed reads with a fallback for a missing or differently typed field.

    public static String string(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value instanceof String ? (String) value : "";
    }

    public static double number(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value instanceof Double ? (Double) value : 0;
    }

    public static int integer(Map<String, Object> map, String key) {
        double value = number(map, key);
        return value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE ? (int) value : 0;
    }

    public static long whole(Map<String, Object> map, String key) {
        double value = number(map, key);
        return value >= -9e15 && value <= 9e15 ? (long) value : 0;
    }

    public static boolean bool(Map<String, Object> map, String key) {
        return Boolean.TRUE.equals(map.get(key));
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> objects(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (!(value instanceof List)) return Collections.emptyList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : (List<Object>) value) if (item instanceof Map) out.add((Map<String, Object>) item);
        return out;
    }
}
