package org.liberationdata.fornax.api.internal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fornax's one JSON reader and writer, so no module needs a JSON library: building requests, reading the engines' and
 * the Hub's replies, a Fornax4j Server's routes. {@link #parse} gives {@code Map<String, Object>} (in order),
 * {@code List<Object>}, {@code String}, {@code Double} or {@code Long} (an integer too big for a long is a Double),
 * {@code Boolean} and {@code null}.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release. Applications use
 * {@code org.liberationdata.fornax.Json} (fornax-core), which stays.
 */
public final class Json {
    private Json() {}

    /** s as a JSON string literal, quotes included. */
    public static String quote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }

    /** How deep a document may nest: fornax-core's {@code Json.MAX_DEPTH}, which says why. */
    public static final int MAX_DEPTH = 128;

    /** Parses a JSON document. Throws IllegalArgumentException on malformed input, or input nested past {@link #MAX_DEPTH}. */
    public static Object parse(String json) {
        Parser p = new Parser(json);
        Object v = p.value();
        p.ws();
        if (p.i != json.length()) throw p.error("trailing characters");
        return v;
    }

    /** The value at a path of object keys and list indexes, or null if any step is missing: get(doc, "message", "content"). */
    public static Object get(Object doc, Object... path) {
        Object v = doc;
        for (Object k : path) {
            if (k instanceof String key && v instanceof Map<?, ?> m) v = m.get(key);
            else if (k instanceof Integer idx && v instanceof List<?> l && idx >= 0 && idx < l.size()) v = l.get(idx);
            else return null;
        }
        return v;
    }

    /**
     * v as JSON: a Map, an Iterable or float[], a String, Number, Boolean, null, or {@link Raw}; NaN and the
     * infinities, which JSON has no form for, as null; anything else as its toString(), quoted.
     */
    public static String write(Object v) {
        StringBuilder b = new StringBuilder();
        write(b, v);
        return b.toString();
    }

    /** JSON already written (for example by an engine), put into a document as it is. */
    public record Raw(String json) {}

    /** An ordered map from alternating keys and values, for writing: {@code Json.obj("a", 1, "b", "x")}. */
    public static Map<String, Object> obj(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private static void write(StringBuilder b, Object v) {
        switch (v) {
            case null -> b.append("null");
            case String s -> b.append(quote(s));
            case Boolean x -> b.append(x);
            case Double d when d.isNaN() || d.isInfinite() -> b.append("null");
            case Float f when f.isNaN() || f.isInfinite() -> b.append("null");
            case Number n -> b.append(n);
            case Raw r -> b.append(r.json());
            case float[] fs -> {
                b.append('[');
                for (int i = 0; i < fs.length; i++) {
                    if (i > 0) b.append(',');
                    if (Float.isFinite(fs[i])) b.append(fs[i]); else b.append("null");
                }
                b.append(']');
            }
            case Map<?, ?> m -> {
                b.append('{');
                boolean first = true;
                for (var e : m.entrySet()) {
                    if (!first) b.append(',');
                    first = false;
                    b.append(quote(String.valueOf(e.getKey()))).append(':');
                    write(b, e.getValue());
                }
                b.append('}');
            }
            case Iterable<?> it -> {
                b.append('[');
                boolean first = true;
                for (Object o : it) {
                    if (!first) b.append(',');
                    first = false;
                    write(b, o);
                }
                b.append(']');
            }
            default -> b.append(quote(v.toString()));
        }
    }

    /** v as an object, or null if it isn't one. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Object v) { return v instanceof Map<?, ?> m ? (Map<String, Object>) m : null; }

    /** v as an array, or null if it isn't one. */
    @SuppressWarnings("unchecked")
    public static List<Object> list(Object v) { return v instanceof List<?> l ? (List<Object>) l : null; }

    /** A JSON number as an int, or 0 for none: counts in an answer (tokens, an index) are read so, a missing one as 0. */
    public static int whole(Object n) { return n instanceof Number x ? x.intValue() : 0; }

    private static final class Parser {
        final String s;
        int i;
        int depth;

        Parser(String s) { this.s = s; }

        IllegalArgumentException error(String what) {
            return new IllegalArgumentException("bad JSON at " + i + ": " + what);
        }

        void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }

        char peek() {
            ws();
            if (i >= s.length()) throw error("unexpected end");
            return s.charAt(i);
        }

        void expect(char c) {
            if (peek() != c) throw error("expected '" + c + "'");
            i++;
        }

        Object value() {
            char c = peek();
            return switch (c) {
                case '{', '[' -> {
                    if (++depth > MAX_DEPTH) throw error("nested more than " + MAX_DEPTH + " levels deep");
                    Object v = c == '{' ? object() : array();
                    depth--;
                    yield v;
                }
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        Object literal(String word, Object v) {
            if (!s.startsWith(word, i)) throw error("expected " + word);
            i += word.length();
            return v;
        }

        Map<String, Object> object() {
            expect('{');
            Map<String, Object> m = new LinkedHashMap<>();
            if (peek() == '}') { i++; return m; }
            while (true) {
                if (peek() != '"') throw error("expected a key");
                String k = string();
                expect(':');
                m.put(k, value());
                char c = peek();
                i++;
                if (c == '}') return m;
                if (c != ',') throw error("expected ',' or '}'");
            }
        }

        List<Object> array() {
            expect('[');
            List<Object> l = new ArrayList<>();
            if (peek() == ']') { i++; return l; }
            while (true) {
                l.add(value());
                char c = peek();
                i++;
                if (c == ']') return l;
                if (c != ',') throw error("expected ',' or ']'");
            }
        }

        String string() {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (true) {
                if (i >= s.length()) throw error("unterminated string");
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') { b.append(c); continue; }
                if (i >= s.length()) throw error("unterminated escape");
                char e = s.charAt(i++);
                switch (e) {
                    case '"', '\\', '/' -> b.append(e);
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        if (i + 4 > s.length()) throw error("short \\u escape");
                        int u = 0;
                        for (int k = 0; k < 4; k++) {   // four hex digits: Integer.parseInt would take a sign too
                            int d = Character.digit(s.charAt(i + k), 16);
                            if (d < 0 || s.charAt(i + k) > 'f') throw error("bad \\u escape");
                            u = u << 4 | d;
                        }
                        b.append((char) u);
                        i += 4;
                    }
                    default -> throw error("bad escape \\" + e);
                }
            }
        }

        /** A number as JSON writes one: -?(0|[1-9][0-9]*)(.[0-9]+)?([eE][+-]?[0-9]+)?. */
        Object number() {
            int start = i;
            if (i < s.length() && s.charAt(i) == '-') i++;
            int intStart = i;
            digits();
            if (i == intStart) throw error(i < s.length() ? "unexpected '" + s.charAt(i) + "'" : "unexpected end");
            if (s.charAt(intStart) == '0' && i - intStart > 1) throw error("a number with a leading 0");
            boolean whole = true;
            if (i < s.length() && s.charAt(i) == '.') {
                i++;
                if (digits() == 0) throw error("a number without digits after its '.'");
                whole = false;
            }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                if (digits() == 0) throw error("a number without digits in its exponent");
                whole = false;
            }
            String n = s.substring(start, i);
            if (whole) {
                try { return Long.parseLong(n); }
                catch (NumberFormatException tooBig) { /* valid JSON, past a long */ }
            }
            return Double.parseDouble(n);
        }

        private int digits() {
            int from = i;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
            return i - from;
        }
    }
}
