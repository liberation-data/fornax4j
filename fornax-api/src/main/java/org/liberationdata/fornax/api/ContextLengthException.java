package org.liberationdata.fornax.api;

import java.util.Locale;
import java.util.Objects;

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

    /**
     * Which of the two refusals it is, each the code a server says it by. Carried apart from
     * {@link #maxContextLength()}, rather than read from whether that is known, so that a size too large for a model
     * whose window isn't known (a header that gives none, or a proxy that drops the field) isn't taken for a model that
     * takes no size: a client offers a smaller size for the one, and none for the other.
     */
    public enum Reason {
        /** The size is past the context the model was trained for ({@code context_too_large}). */
        CONTEXT_TOO_LARGE,
        /** The model takes no context size at all: it is loaded without one ({@code context_length_unsupported}). */
        CONTEXT_LENGTH_UNSUPPORTED;

        /** The code a server says it by: {@code context_too_large}, {@code context_length_unsupported}. */
        public String code() { return name().toLowerCase(Locale.ROOT); }

        /** The reason a server's code names, or null for a code that isn't one of these. */
        public static Reason of(String code) {
            for (Reason r : values()) if (r.code().equals(code)) return r;
            return null;
        }
    }

    private final Reason reason;
    private final int maxContextLength;

    /**
     * @param reason           which refusal it is
     * @param maxContextLength the longest context the model takes, in tokens (its trained window); -1 where it takes no
     *                         context size, or where it isn't known
     */
    public ContextLengthException(String message, Reason reason, int maxContextLength) {
        super(message);
        this.reason = Objects.requireNonNull(reason, "reason");
        this.maxContextLength = maxContextLength;
    }

    /** Which refusal it is: a size too large for the model, or a model that takes no size. */
    public Reason reason() { return reason; }

    /**
     * The longest context the model takes, in tokens, for a client to offer instead; -1 where it takes no context size
     * at all, or a server didn't say ({@link #reason()} tells which).
     */
    public int maxContextLength() { return maxContextLength; }
}
