package org.liberationdata.fornax;

/**
 * A request an engine's language model can't take: its prompt (the caption or style and the lyrics, for a song engine)
 * is longer than the model's context, or what it writes from the prompt would fill it. The request's fault, as an
 * {@link IllegalArgumentException} is, so a server answers it with a 400 ({@code context_length_exceeded}, OpenAI's code
 * for a prompt too long) and an in-process caller can tell it from a failure of the engine. The message is the
 * engine's reason; a song engine's provider adds the limit the request ran into (its LM's context, in tokens, and what
 * shares it), with the engine's own as the cause.
 * <p>
 * It is fornax-api's {@link org.liberationdata.fornax.api.ContextFullException}, so that fornax-api's callers get the
 * same type in-process as from a server's 400, whichever engine's model it is; a catch of this type, or of
 * {@link IllegalArgumentException}, takes it as before. Not final, as fornax-api's isn't, so that an engine module can
 * say more of its own.
 */
public class ContextFullException extends org.liberationdata.fornax.api.ContextFullException {
    private static final long serialVersionUID = 1L;

    public ContextFullException(String message) { super(message); }

    /** With the engine's failure that said so, which keeps its code (a chat's {@code rc=2}). */
    public ContextFullException(String message, Throwable cause) { super(message, cause); }
}
