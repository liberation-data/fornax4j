package org.liberationdata.fornax;

/**
 * A request an engine's language model can't take: its prompt (the caption or style and the lyrics, for a song engine)
 * is longer than the model's context, or what it writes from the prompt would fill it. The request's fault, as an
 * {@link IllegalArgumentException} is, so a server answers it with a 400 ({@code context_length_exceeded}, OpenAI's code
 * for a prompt too long) and an in-process caller can tell it from a failure of the engine. The message is the
 * engine's reason.
 */
public final class ContextFullException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    public ContextFullException(String message) { super(message); }
}
