package org.liberationdata.fornax.server;

import org.liberationdata.fornax.internal.JsonChat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A reply's {@code logprobs}, as OpenAI's chat completions give them: {@code {"content": [{"token", "logprob", "bytes",
 * "top_logprobs"}, ...], "refusal": null}}, the content's tokens in order (#667). The engine lists them, each with its
 * bytes, the content's own, so that where a token ends in the content is the sum of the bytes up to it. The server's stop
 * sequences ({@link Stops}) may cut the content, and hold back what could start one: a token goes out with the piece of
 * content that reaches its last byte, and one a stop sequence cut goes with what was cut, as llama-server drops a stop's
 * tokens. Streamed, the engine's tokens come just before the content they bring ({@link #add}), and each piece the
 * client is sent takes those it finishes ({@link #sent}).
 */
final class Logprobs {
    private record Queued(Object token, long end) {}

    private final ArrayDeque<Queued> queued = new ArrayDeque<>();
    private long added, sent;   // bytes: of the content the tokens added make, and of the content sent

    /**
     * Whether the engine's piece is tokens ({@link JsonChat#LOGPROBS_MARK}). Only for a request with {@code logprobs:
     * true}: without it the engine sends none, and a piece that starts with that byte is content.
     */
    static boolean marked(String piece) { return !piece.isEmpty() && piece.charAt(0) == JsonChat.LOGPROBS_MARK; }

    /** The engine's next tokens, a JSON array (the piece after {@code JsonChat.LOGPROBS_MARK}). */
    void add(String tokensJson) {
        List<Object> tokens = Json.list(org.liberationdata.fornax.Json.parse(tokensJson));
        if (tokens == null) return;
        for (Object t : tokens) queued.add(new Queued(t, added += bytes(t)));
    }

    /** A piece of the content the client is sent: the tokens it finishes. */
    List<Object> sent(String piece) {
        sent += piece.getBytes(StandardCharsets.UTF_8).length;
        List<Object> out = new ArrayList<>();
        while (!queued.isEmpty() && queued.peek().end() <= sent) out.add(queued.poll().token());
        return out;
    }

    /** Of the engine's tokens (its reply's {@code logprobs}, or null), those whole in the content the client is sent. */
    static List<Object> within(Object tokens, Object content) {
        List<Object> all = Json.list(tokens);
        long length = content instanceof String s ? s.getBytes(StandardCharsets.UTF_8).length : 0, end = 0;
        List<Object> out = new ArrayList<>();
        if (all == null) return out;
        for (Object t : all) {
            if ((end += bytes(t)) > length) break;
            out.add(t);
        }
        return out;
    }

    /** A choice's {@code logprobs}, with these tokens. */
    static Map<String, Object> of(List<Object> tokens) { return Json.obj("content", tokens, "refusal", null); }

    /** A token's bytes, as the engine lists them: what it adds to the content. */
    private static long bytes(Object token) {
        List<Object> b = Json.list(org.liberationdata.fornax.Json.get(token, "bytes"));
        return b == null ? 0 : b.size();
    }
}
