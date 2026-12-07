package org.liberationdata.fornax.server;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The texts a request gives a pooled model, {@code /v1/embeddings}' {@code input} and {@code /v1/rerank}'s
 * {@code documents}, checked alike before any engine runs, and the usage both answer with. One place, so that the two
 * routes refuse a request the same way: the same cap on how many (a body of short strings would otherwise be a vector
 * or a score each, without bound), the same refusal of a NUL, and the same error shape.
 */
final class Texts {
    private Texts() {}

    /**
     * The strings in a request's array, each taken from its item by {@code text}.
     *
     * @param value the request's value: a JSON array
     * @param param the field it is, for the errors' {@code param}
     * @param max   the most items it may have
     * @param shape what the field must be, a sentence: the error for a value that isn't a non-empty array, or an item
     *              {@code text} gives null for
     * @param text  an item's text, or null for an item that isn't one
     * @throws ApiError a 400 on {@code param}: not an array, empty, more than {@code max} items, an item that isn't a
     *                  text, or a text with a NUL in it
     */
    static List<String> of(Object value, String param, int max, String shape, Function<Object, String> text) {
        List<Object> items = Json.list(value);
        if (items == null || items.isEmpty()) throw ApiError.badRequest(shape, param);
        if (items.size() > max)
            throw ApiError.badRequest(param + " can have at most " + max + " items; split it into several requests", param);
        List<String> out = new ArrayList<>(items.size());
        for (Object item : items) {
            String t = text.apply(item);
            if (t == null) throw ApiError.badRequest(shape, param);
            noNul(t, param);
            out.add(t);
        }
        return out;
    }

    /** Engines take C strings, which a NUL ends: refused, rather than answered for the part before it. */
    static void noNul(String text, String param) {
        if (text != null && text.indexOf('\0') >= 0) throw ApiError.badRequest(param + " has a NUL character in it", param);
    }

    /** OpenAI's usage for a call that reads and generates nothing: its prompt tokens are all its tokens. */
    static Map<String, Object> usage(int promptTokens) {
        return Json.obj("prompt_tokens", promptTokens, "total_tokens", promptTokens);
    }
}
