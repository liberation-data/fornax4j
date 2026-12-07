package org.liberationdata.fornax.studio;

import java.util.List;
import java.util.Map;

/**
 * Just enough JSON for the studio's requests and replies, so the server needs nothing beyond the JDK.
 * Objects read as {@code Map<String, Object>} (in order), arrays as {@code List<Object>}, numbers as {@code Long}
 * when whole and {@code Double} otherwise.
 */
final class Json {
    private Json() {}

    static Object parse(String s) { return org.liberationdata.fornax.api.internal.Json.parse(s); }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(String s) {
        Object v = parse(s);
        if (!(v instanceof Map)) throw new IllegalArgumentException("expected a JSON object");
        return (Map<String, Object>) v;
    }

    /** What is at {@code path} in {@code doc} (keys of objects, indexes of arrays), or null where there is nothing. */
    static Object get(Object doc, Object... path) { return org.liberationdata.fornax.api.internal.Json.get(doc, path); }

    static String write(Object v) { return org.liberationdata.fornax.api.internal.Json.write(v); }

    /** An ordered map from alternating keys and values, for writing replies: {@code Json.obj("a", 1, "b", "x")}. */
    static Map<String, Object> obj(Object... kv) { return org.liberationdata.fornax.api.internal.Json.obj(kv); }

    // ---- reading values out of a parsed request ----

    static String str(Map<String, Object> m, String k, String dflt) {
        Object v = m.get(k);
        return v == null ? dflt : v.toString();
    }

    static long num(Map<String, Object> m, String k, long dflt) {
        return m.get(k) instanceof Number n ? n.longValue() : dflt;
    }

    static double dbl(Map<String, Object> m, String k, double dflt) {
        return m.get(k) instanceof Number n ? n.doubleValue() : dflt;
    }

    static boolean bool(Map<String, Object> m, String k, boolean dflt) {
        return m.get(k) instanceof Boolean b ? b : dflt;
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Map<String, Object> m, String k) {
        return m.get(k) instanceof List<?> l ? (List<Object>) l : List.of();
    }

    /** JSON already written (for example by an engine), put into a reply as it is. */
    static org.liberationdata.fornax.api.internal.Json.Raw raw(String json) { return new org.liberationdata.fornax.api.internal.Json.Raw(json); }
}
