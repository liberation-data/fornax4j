package org.fornax4j.server;

import java.util.List;
import java.util.Map;

/**
 * JSON for the server's requests and replies, so it needs nothing beyond the JDK: {@link org.fornax4j.Json}
 * reads, and this writes. Objects read as {@code Map<String, Object>} (in order), arrays as {@code List<Object>},
 * numbers as {@code Long} when whole and {@code Double} otherwise.
 */
final class Json {
    private Json() {}

    /**
     * The deepest a request body's arrays and objects may nest, {@link org.fornax4j.Json#MAX_DEPTH}. A
     * request needs a few levels (a JSON schema a few dozen); it is checked before parsing because the engine's parser
     * recurses too.
     */
    static final int MAX_DEPTH = org.fornax4j.Json.MAX_DEPTH;

    /** A request body as a JSON object, or a 400 saying why it isn't one. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> object(String s) {
        if (tooDeep(s)) throw ApiError.badRequest("the body's JSON is nested more than " + MAX_DEPTH + " levels deep", null);
        Object v;
        try { v = org.fornax4j.Json.parse(s); }
        catch (IllegalArgumentException e) { throw ApiError.badRequest("the body isn't JSON: " + e.getMessage(), null); }
        if (!(v instanceof Map)) throw ApiError.badRequest("the body must be a JSON object", null);
        return (Map<String, Object>) v;
    }

    /** Whether s nests arrays and objects deeper than {@link #MAX_DEPTH} (brackets in strings aside). */
    static boolean tooDeep(String s) { return org.fornax4j.llama.Schemas.depth(s) > MAX_DEPTH; }

    static String write(Object v) { return org.fornax4j.api.internal.Json.write(v); }

    /** An ordered map from alternating keys and values, for writing replies: {@code Json.obj("a", 1, "b", "x")}. */
    static Map<String, Object> obj(Object... kv) { return org.fornax4j.api.internal.Json.obj(kv); }

    static Map<String, Object> map(Object v) { return org.fornax4j.api.internal.Json.map(v); }

    static List<Object> list(Object v) { return org.fornax4j.api.internal.Json.list(v); }
}
