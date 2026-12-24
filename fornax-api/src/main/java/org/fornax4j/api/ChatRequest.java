package org.fornax4j.api;

import java.util.List;
import java.util.Map;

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
 * @param frequencyPenalty OpenAI's {@code frequency_penalty}, from -2 to 2: taken from a token's logit for each time it
 *                       has been generated, so that above 0 the model repeats itself less; 0 for none. As
 *                       llama.cpp's server, over the last 64 tokens generated. null for the model's own default, where
 *                       its catalogue entry has one and the reply is free text (MedGemma's 0.3; none with a
 *                       {@code responseSchema} or tools), else none: a model's default applies only when the request
 *                       sets none, and an explicit 0 means off
 * @param presencePenalty OpenAI's {@code presence_penalty}, from -2 to 2: taken once from the logit of a token generated
 *                       at all, so that above 0 the model moves to new words; null (or 0) for none, over the same 64
 * @param logitBias      OpenAI's {@code logit_bias}: a number from -100 to 100 added to the logit of a token, by its id
 *                       in the model's vocabulary (its tokenizer's); -100 all but bans it, 100 all but forces it. Empty
 *                       (or null) for none. A token id the model hasn't got is refused when the model is asked, rather
 *                       than dropped: in-process an {@link IllegalArgumentException}, on a server a 400
 * @param logprobs       OpenAI's {@code logprobs} and {@code top_logprobs}: how many of the likeliest tokens in each
 *                       token's place to list with it, from 0 to 20, for {@link Reply#logprobs()} (and each
 *                       {@link ChatDelta#logprobs()}) to give each token of the answer with its log-probability; null
 *                       for none. Not every engine keeps them: jitllm refuses them, and so does a model whose template
 *                       has no tool-call format, with tools
 */
public record ChatRequest(List<Message> messages, List<Tool> tools, String responseSchema, Boolean thinking,
                          Double temperature, Double topP, Double minP, Integer maxTokens, Long seed,
                          ToolChoice toolChoice, Boolean parallelToolCalls, Double frequencyPenalty,
                          Double presencePenalty, Map<Integer, Double> logitBias, Integer logprobs) {

    /** A null logitBias is none. */
    public ChatRequest {
        messages = List.copyOf(messages);
        tools = List.copyOf(tools);
        logitBias = logitBias == null ? Map.of() : Map.copyOf(logitBias);
    }

    /** A request without logprobs, as before they were added. */
    public ChatRequest(List<Message> messages, List<Tool> tools, String responseSchema, Boolean thinking,
                       Double temperature, Double topP, Double minP, Integer maxTokens, Long seed,
                       ToolChoice toolChoice, Boolean parallelToolCalls, Double frequencyPenalty,
                       Double presencePenalty, Map<Integer, Double> logitBias) {
        this(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice,
                parallelToolCalls, frequencyPenalty, presencePenalty, logitBias, null);
    }

    /** A request without penalties, logit biases or logprobs, as before they were added. */
    public ChatRequest(List<Message> messages, List<Tool> tools, String responseSchema, Boolean thinking,
                       Double temperature, Double topP, Double minP, Integer maxTokens, Long seed,
                       ToolChoice toolChoice, Boolean parallelToolCalls) {
        this(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice,
                parallelToolCalls, null, null, null, null);
    }

    /** A request without a tool choice or a parallel calls setting, as before they were added. */
    public ChatRequest(List<Message> messages, List<Tool> tools, String responseSchema, Boolean thinking,
                       Double temperature, Double topP, Double minP, Integer maxTokens, Long seed) {
        this(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, null, null, null, null,
                null, null);
    }

    /** These messages, everything else left to the model. */
    public static ChatRequest of(List<Message> messages) {
        return new ChatRequest(messages, List.of(), null, null, null, null, null, null, null, null, null, null, null,
                null, null);
    }

    /** The same request for another conversation: the one a tool loop has grown, with the model's turn and the answers. */
    public ChatRequest withMessages(List<Message> messages) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }

    /** Tools the model may call: it answers with {@link Reply#toolCalls()} when it wants them run. */
    public ChatRequest withTools(List<Tool> tools) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }

    /** A JSON schema object the reply must follow: the reply's text is then JSON that does. */
    public ChatRequest withResponseSchema(String jsonSchema) {
        return new ChatRequest(messages, tools, jsonSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }

    /** false: answer without reasoning first, where the model's template can turn it off; true: reason first. */
    public ChatRequest withThinking(boolean thinking) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }

    /** How freely it samples: from 0 (always the likeliest token) to 2. */
    public ChatRequest withTemperature(double temperature) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }

    /** Samples only from the likeliest tokens that together have this much of the probability: from 0 to 1. */
    public ChatRequest withTopP(double topP) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }

    /** Leaves out tokens less likely than this fraction of the likeliest one: from 0 to 1. */
    public ChatRequest withMinP(double minP) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }

    /** The most tokens to generate, the reasoning's included: 1 or more. */
    public ChatRequest withMaxTokens(int maxTokens) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }

    /** The sampling's seed: the same request and seed give the same answer on the same model and hardware. */
    public ChatRequest withSeed(long seed) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }

    /** Repeats less above 0, more below: OpenAI's {@code frequency_penalty}, from -2 to 2 (see {@link #frequencyPenalty()}). */
    public ChatRequest withFrequencyPenalty(double frequencyPenalty) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }

    /** Moves to new tokens above 0: OpenAI's {@code presence_penalty}, from -2 to 2 (see {@link #presencePenalty()}). */
    public ChatRequest withPresencePenalty(double presencePenalty) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }

    /**
     * Makes tokens likelier or less likely, by their ids in the model's vocabulary: OpenAI's {@code logit_bias}, each
     * bias from -100 to 100 (see {@link #logitBias()}).
     */
    public ChatRequest withLogitBias(Map<Integer, Double> logitBias) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }

    /**
     * Each token of the answer with its log-probability and the {@code top} likeliest tokens in its place, from 0 to
     * 20, in {@link Reply#logprobs()} and each {@link ChatDelta#logprobs()}: OpenAI's {@code logprobs: true} and
     * {@code top_logprobs} (see {@link #logprobs()}).
     */
    public ChatRequest withLogprobs(int top) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, top);
    }

    /** Which tools the model may or must call: {@link ToolChoice#NONE}, {@link ToolChoice#REQUIRED}, a named one, ... */
    public ChatRequest withToolChoice(ToolChoice toolChoice) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }

    /** false: at most one tool call a turn; true: as many as the model makes in one turn, where its template can. */
    public ChatRequest withParallelToolCalls(boolean parallelToolCalls) {
        return new ChatRequest(messages, tools, responseSchema, thinking, temperature, topP, minP, maxTokens, seed, toolChoice, parallelToolCalls,
                frequencyPenalty, presencePenalty, logitBias, logprobs);
    }
}
