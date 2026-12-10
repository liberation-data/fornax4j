package org.liberationdata.fornax.server;

import org.liberationdata.fornax.api.internal.ContentTokens;

import java.util.List;
import java.util.Map;

/**
 * A reply's {@code logprobs}, as OpenAI's chat completions give them: {@code {"content": [{"token", "logprob", "bytes",
 * "top_logprobs"}, ...], "refusal": null}}, the content's tokens in order (#667). The engine lists them, and they are
 * lined up with the content the client is sent, stop sequences ({@link Stops}) and all, as fornax-api's in-process
 * chat lines them up ({@link ContentTokens}): streamed, the engine's tokens come just before the content they bring,
 * and each piece the client is sent takes those it finishes.
 */
final class Logprobs {
    private Logprobs() {}

    /** A choice's {@code logprobs}, with these tokens. */
    static Map<String, Object> of(List<Object> tokens) { return Json.obj("content", tokens, "refusal", null); }
}
