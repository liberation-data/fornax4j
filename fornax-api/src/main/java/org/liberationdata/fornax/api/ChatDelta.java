package org.liberationdata.fornax.api;

import java.util.Objects;

/**
 * A piece of a reply as it is generated ({@link Chat#chat(ChatRequest, java.util.function.Consumer)}): of its answer, or
 * of its reasoning when the model thinks first. The answer's pieces, joined, are {@link Reply#text()}, and the
 * reasoning's {@link Reply#reasoning()}, in-process and from a Fornax4j Server alike. Tool calls aren't streamed: they
 * come whole in the {@link Reply}, as the engine writes them only once the reply is done.
 *
 * @param text      the piece, never empty
 * @param reasoning true for a piece of the model's reasoning, false for one of its answer
 */
public record ChatDelta(String text, boolean reasoning) {
    public ChatDelta {
        Objects.requireNonNull(text, "text");
    }
}
