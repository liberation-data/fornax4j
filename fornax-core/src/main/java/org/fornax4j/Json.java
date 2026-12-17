package org.fornax4j;

/**
 * Just enough JSON for building requests, reading the replies of {@code LlamaModel.chatJson} and the Hub's API, so Fornax needs no
 * JSON library. {@link #parse} gives {@code Map<String, Object>} (in order), {@code List<Object>}, {@code String},
 * {@code Double} or {@code Long} (an integer too big for a long is a Double), {@code Boolean} and {@code null}.
 *
 * <p>The one implementation is fornax-api's ({@code org.fornax4j.api.internal.Json}); this class keeps
 * the API applications have used since 0.1.
 */
public final class Json {
    private Json() {}

    /** s as a JSON string literal, quotes included. */
    public static String quote(String s) { return org.fornax4j.api.internal.Json.quote(s); }

    /**
     * The deepest {@link #parse} nests arrays and objects. The parser recurses, a few stack frames a level, so without
     * a limit a deep enough document would end in a StackOverflowError rather than an IllegalArgumentException. 128
     * is as deep as llama.cpp takes a JSON schema, and as fornax-server takes a request body.
     */
    public static final int MAX_DEPTH = org.fornax4j.api.internal.Json.MAX_DEPTH;

    /**
     * Parses a JSON document. Throws IllegalArgumentException on malformed input, and on arrays and objects nested
     * more than {@value #MAX_DEPTH} deep.
     */
    public static Object parse(String json) { return org.fornax4j.api.internal.Json.parse(json); }

    /** The value at a path of object keys and list indexes, or null if any step is missing: get(doc, "message", "content"). */
    public static Object get(Object doc, Object... path) { return org.fornax4j.api.internal.Json.get(doc, path); }
}
