package org.liberationdata.fornax.api;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * One token of a reply's answer with its log-probability, and the likeliest tokens in its place, as OpenAI's
 * {@code logprobs.content} lists them: what {@link ChatRequest#withLogprobs} asks for, in {@link Reply#logprobs()} and
 * each {@link ChatDelta#logprobs()}, in-process and from a Fornax4j Server alike.
 *
 * <p>The probabilities are the model's own: a softmax over every token's logit, before the sampler's temperature,
 * truncation ({@code topP}, {@code minP}), penalties and logit biases, as OpenAI's and llama.cpp's server's are. So the
 * token chosen may be less likely than an alternative when the reply is sampled. Only the answer's tokens are listed,
 * not the reasoning's or a tool call's.
 *
 * <p>A token may hold part of a character (an emoji is often several tokens): its {@code token} is then its text without
 * the bytes of a character it doesn't finish, and U+FFFD for bytes an earlier token began, as llama.cpp's server writes
 * it. Its {@code bytes} are always its own, so the tokens' bytes, joined, are the answer's UTF-8 bytes, where their
 * {@code token}s may not be its text. Bytes that aren't UTF-8 are the exception: the answer has U+FFFD for them, and
 * leaves out a character it ends inside of (with its tokens).
 *
 * <p>The bytes are copied in and out, so a record can't be changed through them, and compared by their content:
 * two tokens are equal when their text, log-probability, bytes and alternatives are.
 *
 * @param token   the token's text, U+FFFD for bytes of a character an earlier token began
 * @param logprob its natural log-probability, 0 or less
 * @param bytes   its own bytes, raw: part of a character's, where the token holds part of one. Empty where a server
 *                gave none
 * @param top     the likeliest tokens in its place, likeliest first, as many as asked for (fewer where the model has
 *                fewer); each with an empty {@code top} of its own. Empty for an alternative, and when none were asked for
 */
public record TokenLogprob(String token, double logprob, byte[] bytes, List<TokenLogprob> top) {

    /** A null top is none. */
    public TokenLogprob {
        Objects.requireNonNull(token, "token");
        bytes = Objects.requireNonNull(bytes, "bytes").clone();
        top = top == null ? List.of() : List.copyOf(top);
    }

    /** An alternative, with none of its own. */
    public TokenLogprob(String token, double logprob, byte[] bytes) { this(token, logprob, bytes, List.of()); }

    /** Its own bytes, a copy. */
    @Override public byte[] bytes() { return bytes.clone(); }

    @Override public boolean equals(Object o) {
        return o instanceof TokenLogprob t && token.equals(t.token) && Double.compare(logprob, t.logprob) == 0
                && Arrays.equals(bytes, t.bytes) && top.equals(t.top);
    }

    @Override public int hashCode() {
        return Objects.hash(token, logprob, Arrays.hashCode(bytes), top);
    }

    @Override public String toString() {
        return "TokenLogprob[token=" + token + ", logprob=" + logprob + ", bytes=" + HexFormat.of().formatHex(bytes)
                + ", top=" + top + "]";
    }
}
