package org.liberationdata.fornax.api;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * A chat's answer: its text, why it ended ({@code stop}, {@code length}, {@code tool_calls}, ...) and the tokens the
 * prompt and the answer took; and, from {@link Chat#chat(ChatRequest, java.util.function.Consumer)}, the model's
 * reasoning, the tools it called, and how long loading its model and the reply took.
 *
 * <p>The times are measured where the call is made, in-process and for a Fornax4j Server alike, as Fornax4j Studio
 * measures them: what an application's user waits for, a server's network included. A call that loads its model
 * ({@link ChatDelta.Kind#LOADED}) is timed in two parts, the wait for the model ({@link #load()}) and then the
 * generation, from when the model is ready: so that the first token's time and the tokens a second say how fast the
 * model answers, the same on its first call as on the next, and the load is told apart. Every time is zero for
 * {@link Chat#chat(java.util.List)}, which streams nothing to time the first piece by; but in-process, its
 * {@link #timing()} is there all the same, as the model pool measures it.
 *
 * @param text             the answer, without the reasoning
 * @param reasoning        what the model reasoned before answering, or empty
 * @param toolCalls        the tools it called, to run and hand back ({@link Message#tool}), or empty
 * @param finishReason     why it ended: {@code stop}, {@code length} (out of tokens), {@code tool_calls}, ...
 * @param promptTokens     the tokens the conversation took, its images' included
 * @param completionTokens the tokens generated, the reasoning's included
 * @param load             from the call until its model was ready, when the call loaded it: the load, and whatever
 *                         came before it (a first download, a server's network); zero when the model was loaded
 *                         already, or when another call loaded it (the wait for that is then in
 *                         {@link #firstToken()}). The load alone, as the engine timed it, is the {@link ChatDelta.Kind#LOADED}
 *                         delta's
 * @param firstToken       from when generating began (the call, or the end of {@link #load()}) to the first piece of
 *                         reasoning or answer (to the end, for a reply with none): the prompt's time
 * @param elapsed          from the call to the end of the reply: the whole wait, {@link #load()} included
 * @param logprobs         for a request with {@link ChatRequest#withLogprobs}, each token of the answer with its
 *                         log-probability and alternatives, in order: their bytes, joined, are the text's UTF-8 bytes,
 *                         and they are the {@link ChatDelta#logprobs()} of the reply's pieces, joined. Empty otherwise,
 *                         and for an answer of tool calls alone
 * @param timing           in-process, where the call's time went as the model pool saw it: the wait for the model
 *                         (its slots in use by other calls, another call loading it) apart from this call's own load
 *                         and the model's time, which {@link #load()} and {@link #firstToken()} don't tell apart; null
 *                         from a Fornax4j Server, which doesn't report it yet
 */
public record Reply(String text, String reasoning, List<ToolCall> toolCalls, String finishReason, int promptTokens,
                    int completionTokens, Duration load, Duration firstToken, Duration elapsed,
                    List<TokenLogprob> logprobs, CallTiming timing) {

    /** A null logprobs is none. */
    public Reply {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(reasoning, "reasoning");
        toolCalls = List.copyOf(toolCalls);
        Objects.requireNonNull(load, "load");
        Objects.requireNonNull(firstToken, "firstToken");
        Objects.requireNonNull(elapsed, "elapsed");
        logprobs = logprobs == null ? List.of() : List.copyOf(logprobs);
    }

    /** A reply with no timing: a server's, or one made otherwise. */
    public Reply(String text, String reasoning, List<ToolCall> toolCalls, String finishReason, int promptTokens,
                 int completionTokens, Duration load, Duration firstToken, Duration elapsed,
                 List<TokenLogprob> logprobs) {
        this(text, reasoning, toolCalls, finishReason, promptTokens, completionTokens, load, firstToken, elapsed,
                logprobs, null);
    }

    /** The same reply, with where its call's time went. */
    public Reply withTiming(CallTiming timing) {
        return new Reply(text, reasoning, toolCalls, finishReason, promptTokens, completionTokens, load, firstToken,
                elapsed, logprobs, timing);
    }

    /** A reply without logprobs, as before they were added. */
    public Reply(String text, String reasoning, List<ToolCall> toolCalls, String finishReason, int promptTokens,
                 int completionTokens, Duration load, Duration firstToken, Duration elapsed) {
        this(text, reasoning, toolCalls, finishReason, promptTokens, completionTokens, load, firstToken, elapsed, null);
    }

    /** An answer of text alone, untimed: what {@link Chat#chat(java.util.List)} gives. */
    public Reply(String text, String finishReason, int promptTokens, int completionTokens) {
        this(text, "", List.of(), finishReason, promptTokens, completionTokens,
                Duration.ZERO, Duration.ZERO, Duration.ZERO);
    }

    /**
     * The model's turn, to add to the conversation before asking again: its text and the tools it called, without
     * its reasoning, which chat templates leave out of the turns before the last.
     */
    public Message message() { return Message.assistant(text, toolCalls); }

    /**
     * Tokens generated a second once the first came, as Fornax4j Studio shows it: the first token's time is the
     * prompt's, and the load's isn't generating, so they and the first token are left out. 0 when there is nothing to
     * measure (one token, or an untimed reply).
     */
    public double tokensPerSecond() {
        double seconds = elapsed.minus(load).minus(firstToken).toNanos() / 1e9;
        return completionTokens > 1 && seconds > 0 ? (completionTokens - 1) / seconds : 0;
    }
}
