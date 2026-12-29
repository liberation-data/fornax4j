package org.fornax4j.api;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * What a streamed reply ({@link Chat#chat(ChatRequest, java.util.function.Consumer)}) gives as it goes: a piece of its
 * answer or of its reasoning, a tool call taking shape, or, before them, word that its model is being loaded and then
 * that it is ready. The answer's pieces, joined, are {@link Reply#text()}, and the reasoning's {@link Reply#reasoning()},
 * in-process and from a Fornax4j Server alike.
 *
 * <p>A tool call comes as {@link Kind#TOOL_CALL}s, each with the {@link #call()} so far: its id and name from the
 * first, and its arguments as the model has written them up to then, so the last one's call is the {@link Reply}'s
 * (but for a call with no arguments written, whose last delta has them empty and the reply {@code {}}). One call's
 * deltas all come before the next call's. An engine that writes its calls only once the reply is done
 * (jitllm, or tools in the generic format) gives each in one delta at the end.
 *
 * <p>The load comes through the same callback as the pieces, rather than a second one, so that a caller sees it in
 * order with them (a {@link Kind#LOADING} and a {@link Kind#LOADED} before the first piece, when the call loads its
 * model; neither when the model was loaded already) and handles it with one {@code switch} on {@link #kind()}. A load's
 * {@link #text()} is empty, so a caller that only joins the pieces' text, as one written for the pieces alone does, gets
 * the same text.
 *
 * @param kind what it is
 * @param text the piece, never empty; empty for {@link Kind#LOADING}, {@link Kind#LOADED} and {@link Kind#TOOL_CALL}
 * @param load how long the model took to load, for {@link Kind#LOADED}, as the engine or the server timed it; zero
 *             otherwise
 * @param call for a {@link Kind#TOOL_CALL}, the call so far (its arguments perhaps not yet whole JSON); null otherwise
 * @param logprobs for a {@link Kind#TEXT} piece of a request with {@link ChatRequest#withLogprobs}, the tokens of the
 *             answer this piece finishes, in order, as {@link Reply#logprobs()} has them: a token goes with the piece
 *             that brings its last byte, so a piece may have none (it ends part way through a token) or several, and
 *             the pieces' tokens, joined, are the reply's. Empty otherwise
 * @param loadReport for a {@link Kind#LOADING}, what the load unloaded to make room and about how long it will take
 *             ({@link LoadReport}), where the load says; null otherwise, and from a server from before it
 */
public record ChatDelta(Kind kind, String text, Duration load, ToolCall call, List<TokenLogprob> logprobs,
                        LoadReport loadReport) {

    /** What a {@link ChatDelta} is. */
    public enum Kind {
        /** A piece of the answer. */
        TEXT,
        /** A piece of the model's reasoning. */
        REASONING,
        /** The call's model isn't loaded, and loading it has begun: nothing is generated until it is ready. */
        LOADING,
        /** The model has loaded: {@link #load()} took, and generating begins. */
        LOADED,
        /** A tool call taking shape: {@link #call()} so far. */
        TOOL_CALL
    }

    /**
     * @throws NullPointerException for a null kind, text or load
     * @throws IllegalArgumentException for an empty piece, a {@link Kind#LOADING}, {@link Kind#LOADED} or
     *                                  {@link Kind#TOOL_CALL} with text, a load time on anything but a
     *                                  {@link Kind#LOADED}, or a negative one, or a call on anything but a
     *                                  {@link Kind#TOOL_CALL}, or none on one, or logprobs on anything but a
     *                                  {@link Kind#TEXT}, or a load report on anything but a {@link Kind#LOADING}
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
        if ((kind == Kind.TOOL_CALL) == (call == null))
            throw new IllegalArgumentException(call == null ? "TOOL_CALL has a call" : "only TOOL_CALL has a call");
        logprobs = logprobs == null ? List.of() : List.copyOf(logprobs);
        if (kind != Kind.TEXT && !logprobs.isEmpty()) throw new IllegalArgumentException("only TEXT has logprobs");
        if (kind != Kind.LOADING && loadReport != null)
            throw new IllegalArgumentException("only LOADING has a load report");
    }

    /** A delta without a load report, as before it was added. */
    public ChatDelta(Kind kind, String text, Duration load, ToolCall call, List<TokenLogprob> logprobs) {
        this(kind, text, load, call, logprobs, null);
    }

    /** A delta without logprobs, as before they were added. */
    public ChatDelta(Kind kind, String text, Duration load, ToolCall call) { this(kind, text, load, call, null); }

    /** A piece of the answer or the reasoning, or a load: as before there were tool calls among them. */
    public ChatDelta(Kind kind, String text, Duration load) { this(kind, text, load, null); }

    /** A piece of the answer, or of the reasoning. */
    public ChatDelta(String text, boolean reasoning) {
        this(reasoning ? Kind.REASONING : Kind.TEXT, text, Duration.ZERO);
    }

    /** The model is being loaded. */
    public static ChatDelta loading() { return new ChatDelta(Kind.LOADING, "", Duration.ZERO); }

    /** The model is being loaded, as {@code report} says (null for no report). */
    public static ChatDelta loading(LoadReport report) {
        return new ChatDelta(Kind.LOADING, "", Duration.ZERO, null, null, report);
    }

    /** The model has loaded, in {@code took}. */
    public static ChatDelta loaded(Duration took) { return new ChatDelta(Kind.LOADED, "", took); }

    /** A tool call, {@code soFar}. */
    public static ChatDelta toolCall(ToolCall soFar) {
        return new ChatDelta(Kind.TOOL_CALL, "", Duration.ZERO, Objects.requireNonNull(soFar, "soFar"));
    }

    /** Whether it is a piece of the model's reasoning, rather than of its answer or a load. */
    public boolean reasoning() { return kind == Kind.REASONING; }
}
