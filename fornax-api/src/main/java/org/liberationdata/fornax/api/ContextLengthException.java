package org.liberationdata.fornax.api;

/**
 * A load or pin asked for a context a model can't have ({@link Fornax#load(String, int)}, {@link Fornax#pin(String,
 * int)}): more tokens than it was trained for, or a context size at all for a model whose engine takes none (an
 * embedding model, a reranker, an image model). Nothing was loaded for it. In-process, or a Fornax4j Server's 400 on
 * {@code context_length} ({@code context_too_large}, {@code context_length_unsupported}). An
 * {@link IllegalArgumentException}: the size asked for, not the model or the server's state, is why, so the same call
 * with a size the model takes goes through.
 */
public class ContextLengthException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    private final int maxContextLength;

    /**
     * @param maxContextLength the longest context the model takes, in tokens (its trained window); -1 for a model that
     *                         takes no context size
     */
    public ContextLengthException(String message, int maxContextLength) {
        super(message);
        this.maxContextLength = maxContextLength;
    }

    /**
     * The longest context the model takes, in tokens, for a client to offer instead; -1 where it takes no context size
     * at all, or a server didn't say.
     */
    public int maxContextLength() { return maxContextLength; }
}
