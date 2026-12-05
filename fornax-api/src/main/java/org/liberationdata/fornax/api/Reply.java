package org.liberationdata.fornax.api;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * A chat's answer: its text, why it ended ({@code stop}, {@code length}, {@code tool_calls}, ...) and the tokens the
 * prompt and the answer took; and, from {@link Chat#chat(ChatRequest, java.util.function.Consumer)}, the model's
 * reasoning, the tools it called, and how long the reply took.
 *
 * <p>The times are measured where the call is made, from the call to the first piece and to the end, in-process and
 * for a Fornax4j Server alike: what an application's user waits for, a model's loading and a server's network
 * included. They are zero for {@link Chat#chat(java.util.List)}, which streams nothing to time the first piece by.
 *
 * @param text             the answer, without the reasoning
 * @param reasoning        what the model reasoned before answering, or empty
 * @param toolCalls        the tools it called, to run and hand back ({@link Message#tool}), or empty
 * @param finishReason     why it ended: {@code stop}, {@code length} (out of tokens), {@code tool_calls}, ...
 * @param promptTokens     the tokens the conversation took, its images' included
 * @param completionTokens the tokens generated, the reasoning's included
 * @param firstToken       from the call to the first piece of reasoning or answer (to the end, for a reply with none)
 * @param elapsed          from the call to the end of the reply
 */
public record Reply(String text, String reasoning, List<ToolCall> toolCalls, String finishReason, int promptTokens,
                    int completionTokens, Duration firstToken, Duration elapsed) {

    public Reply {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(reasoning, "reasoning");
        toolCalls = List.copyOf(toolCalls);
        Objects.requireNonNull(firstToken, "firstToken");
        Objects.requireNonNull(elapsed, "elapsed");
    }

    /** An answer of text alone, untimed: what {@link Chat#chat(java.util.List)} gives. */
    public Reply(String text, String finishReason, int promptTokens, int completionTokens) {
        this(text, "", List.of(), finishReason, promptTokens, completionTokens, Duration.ZERO, Duration.ZERO);
    }

    /**
     * The model's turn, to add to the conversation before asking again: its text and the tools it called, without
     * its reasoning, which chat templates leave out of the turns before the last.
     */
    public Message message() { return Message.assistant(text, toolCalls); }

    /**
     * Tokens generated a second once the first came, as Fornax4j Studio shows it: the first token's time is the
     * prompt's, so it and its token are left out. 0 when there is nothing to measure (one token, or an untimed reply).
     */
    public double tokensPerSecond() {
        double seconds = elapsed.minus(firstToken).toNanos() / 1e9;
        return completionTokens > 1 && seconds > 0 ? (completionTokens - 1) / seconds : 0;
    }
}
