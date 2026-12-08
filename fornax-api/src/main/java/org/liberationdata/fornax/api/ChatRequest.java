package org.liberationdata.fornax.api;

import java.util.List;

/**
 * What to ask a {@link Chat} ({@link Chat#chat(ChatRequest, java.util.function.Consumer)}): the conversation, and what
 * a Fornax4j Server's {@code /v1/chat/completions} takes beyond it that an application needs: tools the model may
 * call, a JSON schema the reply must follow, thinking on or off, and sampling. {@link #of} leaves everything else to the
 * model: its template's thinking, and its own sampling.
 *
 * <p>The values are checked when it is sent, before anything is sent or loaded, as a server checks them, so the two
 * refuse a request alike: see {@link Chat#chat(ChatRequest, java.util.function.Consumer)}.
 *
 * @param messages       the conversation so far, oldest first
 * @param tools          the tools the model may call, or empty
 * @param responseSchema a JSON schema object the reply's text must follow, or null for free text
 * @param thinking       false to have the model answer without reasoning first, where its chat template can turn it off
 *                       (Qwen3's, Qwen3.5's); true to ask for it; null to leave it to the template
 * @param temperature    from 0 (always the likeliest token) to 2, or null for the model's own
 * @param topP           from 0 to 1, or null for the model's own
 * @param minP           from 0 to 1, or null for the model's own
 * @param maxTokens      the most tokens to generate (1 or more), the reasoning's included, or null for as many as the
 *                       context has room for
 * @param seed           the sampling's seed, so that the same request gives the same answer, or null for a random one
 * @param toolChoice     which tools the model may or must call ({@link ToolChoice}), or null to let it choose
 * @param parallelToolCalls false to have the model make at most one tool call a turn; true or null to let it make
 *                       several, where its template can
 */
public record ChatRequest(List<Message> messages, List<Tool> tools, String responseSchema, Boolean thinking,
                          Double temperature, Double topP, Double minP, Integer maxTokens, Long seed,
                          ToolChoice toolChoice, Boolean parallelToolCalls) {

    public ChatRequest {
        messages = List.copyOf(messages);
        tools = List.copyOf(tools);
    }

    /** A request without a tool choice or a parallel calls setting, as before they were added. */
    public ChatRequest(List<Message> messages, List<Tool> tools, String responseSchema, Boolean thinking,
                       Double temperature, Double topP, Double minP, Integer maxTokens, Long seed) {
        this(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, null, null);
    }

    /** These messages, everything else left to the model. */
    public static ChatRequest of(List<Message> messages) {
        return new ChatRequest(messages, List.of(), null, null, null, null, null, null, null, null, null);
    }

    /** The same request for another conversation: the one a tool loop has grown, with the model's turn and the answers. */
    public ChatRequest withMessages(List<Message> messages) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls);
    }

    /** Tools the model may call: it answers with {@link Reply#toolCalls()} when it wants them run. */
    public ChatRequest withTools(List<Tool> tools) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls);
    }

    /** A JSON schema object the reply must follow: the reply's text is then JSON that does. */
    public ChatRequest withResponseSchema(String jsonSchema) {
        return new ChatRequest(messages, tools, jsonSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls);
    }

    /** false: answer without reasoning first, where the model's template can turn it off; true: reason first. */
    public ChatRequest withThinking(boolean thinking) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls);
    }

    /** How freely it samples: from 0 (always the likeliest token) to 2. */
    public ChatRequest withTemperature(double temperature) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls);
    }

    /** Samples only from the likeliest tokens that together have this much of the probability: from 0 to 1. */
    public ChatRequest withTopP(double topP) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls);
    }

    /** Leaves out tokens less likely than this fraction of the likeliest one: from 0 to 1. */
    public ChatRequest withMinP(double minP) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls);
    }

    /** The most tokens to generate, the reasoning's included: 1 or more. */
    public ChatRequest withMaxTokens(int maxTokens) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls);
    }

    /** The sampling's seed: the same request and seed give the same answer on the same model and hardware. */
    public ChatRequest withSeed(long seed) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls);
    }

    /** Which tools the model may or must call: {@link ToolChoice#NONE}, {@link ToolChoice#REQUIRED}, a named one, ... */
    public ChatRequest withToolChoice(ToolChoice toolChoice) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls);
    }

    /** false: at most one tool call a turn; true: as many as the model makes in one turn, where its template can. */
    public ChatRequest withParallelToolCalls(boolean parallelToolCalls) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls);
    }
}
