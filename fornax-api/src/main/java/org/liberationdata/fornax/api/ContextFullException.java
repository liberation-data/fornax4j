package org.liberationdata.fornax.api;

/**
 * A request longer than the context its model was loaded with: a chat's prompt and conversation, or a song's caption
 * and lyrics for its language model, or what that model writes from them, doesn't fit. Nothing is wrong with the model,
 * so the same model takes a shorter request (a conversation trimmed of its oldest turns, say), or, for a chat model, this
 * one once it is loaded with a larger context ({@link Fornax#load(String, int)}, {@link Fornax#pin(String, int)}, up to
 * the window {@link ModelInfo#maxContextLength()} says it was trained for). A caller that tells this apart from the
 * request's other faults can offer either, which a plain {@link IllegalArgumentException} wouldn't let it. A song set's
 * context is its engine's, which no load changes and {@link ModelInfo} doesn't list: the message names it, in tokens,
 * with what shares it (the plan its language model writes, and the song's own tokens, so many a second), so that shorter
 * lyrics or a shorter song are what to offer.
 *
 * <p>In-process, or a Fornax4j Server's 400 with OpenAI's code for a prompt too long, {@code context_length_exceeded},
 * as an error status or as an error event in a streamed chat. Its message is the engine's reason, or the server's. An
 * {@link IllegalArgumentException}, as the request, not the model or the server, is at fault; so a catch of that takes
 * it as before, and not final, so that fornax-core's own (an engine's) is one of these.
 */
public class ContextFullException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    /** @param message the engine's reason, or the server's message */
    public ContextFullException(String message) { super(message); }

    /** With the engine's own failure that said so, as in-process its message keeps the engine's code. */
    public ContextFullException(String message, Throwable cause) { super(message, cause); }
}
