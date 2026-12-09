package org.liberationdata.fornax.api.internal;

import org.liberationdata.fornax.api.TokenLogprob;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * A reply's content's tokens, with their logprobs, lined up with the content by bytes (#667, #683): the engine lists
 * each token as OpenAI's {@code logprobs.content} does, {@code {"token", "logprob", "bytes", "top_logprobs"}}, its bytes
 * the content's own, so that where a token ends in the content is the sum of the bytes up to it. A Fornax4j Server's
 * stop sequences may cut the content, and hold back what could start one: a token goes out with the piece of content
 * that reaches its last byte, and one a stop sequence cut goes with what was cut, as llama-server drops a stop's tokens.
 * Streamed, the engine's tokens come just before the content they bring ({@link #add}), and each piece given on takes
 * those it finishes ({@link #sent}). The server and fornax-api's in-process chat both line them up here, so a reply's
 * tokens are the same from either.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class ContentTokens {
    private record Queued(Object token, long end) {}

    private final ArrayDeque<Queued> queued = new ArrayDeque<>();
    private long added, sent;   // bytes: of the content the tokens added make, and of the content sent
    private int count;          // the tokens added

    /** The engine's next tokens, a JSON array (the piece after the engine's {@code LOGPROBS_MARK}). */
    public void add(String tokensJson) { add(Json.list(Json.parse(tokensJson))); }

    /** The engine's next tokens, parsed; null is none. */
    public void add(List<Object> tokens) {
        if (tokens == null) return;
        for (Object t : tokens) queued.add(new Queued(t, added += bytes(t)));
        count += tokens.size();
    }

    /** How many tokens have been {@link #add}ed: of an engine's whole reply's, those beyond are still to come. */
    public int added() { return count; }

    /** A piece of the content given on: the tokens it finishes. */
    public List<Object> sent(String piece) {
        sent += piece.getBytes(StandardCharsets.UTF_8).length;
        List<Object> out = new ArrayList<>();
        while (!queued.isEmpty() && queued.peek().end() <= sent) out.add(queued.poll().token());
        return out;
    }

    /** Of the engine's tokens (its reply's {@code logprobs}, or null), those whole in the content given on. */
    public static List<Object> within(Object tokens, Object content) {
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

    /**
     * Tokens as OpenAI's {@code logprobs.content} lists them (or null, none), as {@link TokenLogprob}s: each with its
     * {@code top_logprobs}, likeliest first. A server's reply is anyone's: an entry that isn't an object, or has no
     * {@code token} string or {@code logprob} number, is left out, and {@code bytes} that aren't byte values are none.
     */
    public static List<TokenLogprob> of(Object tokens) {
        List<TokenLogprob> out = new ArrayList<>();
        List<Object> all = Json.list(tokens);
        if (all != null) for (Object t : all) {
            TokenLogprob token = token(t, Json.list(Json.get(t, "top_logprobs")));
            if (token != null) out.add(token);
        }
        return out;
    }

    /** One token, with these alternatives (null for none); null for one {@link #of} leaves out. */
    private static TokenLogprob token(Object t, List<Object> top) {
        if (!(Json.get(t, "token") instanceof String text) || !(Json.get(t, "logprob") instanceof Number logprob))
            return null;
        List<TokenLogprob> alternatives = new ArrayList<>();
        if (top != null) for (Object a : top) {
            TokenLogprob alternative = token(a, null);
            if (alternative != null) alternatives.add(alternative);
        }
        return new TokenLogprob(text, logprob.doubleValue(), bytesOf(Json.list(Json.get(t, "bytes"))), alternatives);
    }

    private static byte[] bytesOf(List<Object> list) {
        if (list == null) return new byte[0];
        byte[] b = new byte[list.size()];
        for (int i = 0; i < b.length; i++) {
            if (!(list.get(i) instanceof Long n) || n < 0 || n > 255) return new byte[0];
            b[i] = (byte) n.longValue();
        }
        return b;
    }

    /** A token's bytes, as the engine lists them: what it adds to the content. */
    private static long bytes(Object token) {
        List<Object> b = Json.list(Json.get(token, "bytes"));
        return b == null ? 0 : b.size();
    }
}
