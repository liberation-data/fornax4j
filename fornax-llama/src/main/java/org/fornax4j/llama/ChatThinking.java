package org.fornax4j.llama;

import java.util.Set;

/**
 * Whether a {@link LlamaModel#chatJson} request, as an OpenAI client sends it, asks for thinking: one reading for
 * fornax-server and jitllm, so the two engines behind the server agree. The request's own boolean
 * {@code enable_thinking} wins, then {@code chat_template_kwargs}' one; without either, a {@code reasoning_effort} of
 * "none" or "minimal" turns thinking off, for an OpenAI client that can send an effort but not llama.cpp's
 * {@code enable_thinking}. An {@code enable_thinking} that isn't a boolean says nothing. {@link LlamaModel#chatJson}
 * itself doesn't read the effort this way: a caller passes it the answer as {@code enable_thinking}, as the server does.
 */
public final class ChatThinking {
    /** OpenAI's reasoning efforts that mean "don't reason". */
    private static final Set<String> NO_THINKING = Set.of("none", "minimal");

    private ChatThinking() {}

    /** true or false as the parsed request asks, or null when it leaves thinking to the template. */
    public static Boolean of(Object request) {
        Object thinking = Json.get(request, "enable_thinking");
        if (!(thinking instanceof Boolean)) thinking = Json.get(request, "chat_template_kwargs", "enable_thinking");
        if (thinking instanceof Boolean b) return b;
        return Json.get(request, "reasoning_effort") instanceof String effort && NO_THINKING.contains(effort) ? false : null;
    }
}
