package org.liberationdata.fornax.api;

import java.time.Duration;
import java.util.Objects;

/**
 * What a streamed reply ({@link Chat#chat(ChatRequest, java.util.function.Consumer)}) gives as it goes: a piece of its
 * answer or of its reasoning, or, before them, word that its model is being loaded and then that it is ready. The
 * answer's pieces, joined, are {@link Reply#text()}, and the reasoning's {@link Reply#reasoning()}, in-process and from
 * a Fornax4j Server alike. Tool calls aren't streamed: they come whole in the {@link Reply}, as the engine writes them
 * only once the reply is done.
 *
 * <p>The load comes through the same callback as the pieces, rather than a second one, so that a caller sees it in
 * order with them (a {@link Kind#LOADING} and a {@link Kind#LOADED} before the first piece, when the call loads its
 * model; neither when the model was loaded already) and handles it with one {@code switch} on {@link #kind()}. A load's
 * {@link #text()} is empty, so a caller that only joins the pieces' text, as one written for the pieces alone does, gets
 * the same text.
 *
 * @param kind what it is
 * @param text the piece, never empty; empty for {@link Kind#LOADING} and {@link Kind#LOADED}
 * @param load how long the model took to load, for {@link Kind#LOADED}, as the engine or the server timed it; zero
 *             otherwise
 */
public record ChatDelta(Kind kind, String text, Duration load) {

    /** What a {@link ChatDelta} is. */
    public enum Kind {
        /** A piece of the answer. */
        TEXT,
        /** A piece of the model's reasoning. */
        REASONING,
        /** The call's model isn't loaded, and loading it has begun: nothing is generated until it is ready. */
        LOADING,
        /** The model has loaded: {@link #load()} took, and generating begins. */
        LOADED
    }

    /**
     * @throws IllegalArgumentException for an empty piece, a {@link Kind#LOADING} or {@link Kind#LOADED} with text, or
     *                                  a load time on anything but a {@link Kind#LOADED}, or a negative one
     */
    public ChatDelta {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(load, "load");
        boolean piece = kind == Kind.TEXT || kind == Kind.REASONING;
        if (piece == text.isEmpty())
            throw new IllegalArgumentException(piece ? "a piece can't be empty" : kind + " has no text");
        if (load.isNegative()) throw new IllegalArgumentException("load can't be negative");
        if (kind != Kind.LOADED && !load.isZero()) throw new IllegalArgumentException("only LOADED has a load time");
    }

    /** A piece of the answer, or of the reasoning. */
    public ChatDelta(String text, boolean reasoning) {
        this(reasoning ? Kind.REASONING : Kind.TEXT, text, Duration.ZERO);
    }

    /** The model is being loaded. */
    public static ChatDelta loading() { return new ChatDelta(Kind.LOADING, "", Duration.ZERO); }

    /** The model has loaded, in {@code took}. */
    public static ChatDelta loaded(Duration took) { return new ChatDelta(Kind.LOADED, "", took); }

    /** Whether it is a piece of the model's reasoning, rather than of its answer or a load. */
    public boolean reasoning() { return kind == Kind.REASONING; }
}
