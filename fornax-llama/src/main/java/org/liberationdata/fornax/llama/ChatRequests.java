package org.liberationdata.fornax.llama;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.internal.JsonChat;
import org.liberationdata.fornax.llama.LlamaModel.Image;
import org.liberationdata.fornax.llama.LlamaModel.Message;
import org.liberationdata.fornax.llama.LlamaModel.Options;

import java.util.List;
import java.util.function.Consumer;

/** Builds {@link LlamaModel#chatJson} requests from {@link Message}s (apart from LlamaModel, so it needs no native library). */
final class ChatRequests {
    private ChatRequests() {}

    /**
     * The request for {@link LlamaModel#extract}. Adds the messages' images to images and their audio to audio, in the
     * order the request uses them.
     */
    static String extract(List<Message> messages, String jsonSchema, Options o, List<Image> images, List<Audio> audio) {
        return "{\"messages\": " + messages(messages, images, audio) + ", \"json_schema\": " + jsonSchema + sampling(o) + "}";
    }

    /**
     * The request for {@link LlamaModel#chat}, which goes through chatJson: chat's sampling, and the template's
     * thinking off when {@code thinking} is false.
     */
    static String chat(List<Message> messages, Options o, List<Image> images, List<Audio> audio) {
        return chat(messages, o, images, audio, false);
    }

    /** {@link #chat(List, Options, List, List)}, asking the engine to stream the reasoning too when streamReasoning. */
    static String chat(List<Message> messages, Options o, List<Image> images, List<Audio> audio, boolean streamReasoning) {
        return "{\"messages\": " + messages(messages, images, audio) + sampling(o) + (streamReasoning ? ", \"stream_reasoning\": true" : "") + "}";
    }

    /** What the engine streams with "stream_reasoning": a piece of reasoning starts with this, the reply's content doesn't. */
    static final char REASONING_MARK = JsonChat.REASONING_MARK;

    /**
     * One stream into two: reasoning pieces (marked) to onReasoning, without the mark, and the rest to onContent.
     * Null when both are, so the engine streams nothing.
     */
    static Consumer<String> demux(Consumer<String> onContent, Consumer<String> onReasoning) {
        return demux(onContent, onReasoning, null);
    }

    /**
     * {@link #demux(Consumer, Consumer)}, with a tool call's pieces ({@link JsonChat#TOOL_CALL_MARK}, with
     * {@code "stream_tool_calls"}) to onToolCall, without the mark.
     */
    static Consumer<String> demux(Consumer<String> onContent, Consumer<String> onReasoning, Consumer<String> onToolCall) {
        return demux(onContent, onReasoning, onToolCall, null);
    }

    /**
     * {@link #demux(Consumer, Consumer, Consumer)}, with the content's tokens ({@link JsonChat#LOGPROBS_MARK}, with
     * {@code "logprobs": true}) to onLogprobs, without the mark. Null onLogprobs for a request without logprobs: the
     * engine then sends none, and a piece that starts with that byte is content.
     */
    static Consumer<String> demux(Consumer<String> onContent, Consumer<String> onReasoning, Consumer<String> onToolCall,
                                  Consumer<String> onLogprobs) {
        if (onReasoning == null && onToolCall == null && onLogprobs == null) return onContent;
        return piece -> {
            char mark = piece.isEmpty() ? 0 : piece.charAt(0);
            if (mark == REASONING_MARK) { if (onReasoning != null) onReasoning.accept(piece.substring(1)); }
            else if (mark == JsonChat.TOOL_CALL_MARK) { if (onToolCall != null) onToolCall.accept(piece.substring(1)); }
            else if (mark == JsonChat.LOGPROBS_MARK && onLogprobs != null) onLogprobs.accept(piece.substring(1));
            else if (onContent != null) onContent.accept(piece);
        };
    }

    /** A chatJson response as {@link LlamaModel#chat} gives it: the message's content, the token counts and its reasoning. */
    static LlamaModel.Result result(String responseJson) {
        Object r = Json.parse(responseJson);
        Object text = Json.get(r, "message", "content"), reasoning = Json.get(r, "message", "reasoning_content");
        return new LlamaModel.Result(text instanceof String s ? s : "", count(r, "prompt_tokens"), count(r, "completion_tokens"),
                reasoning instanceof String s ? s : "");
    }

    private static int count(Object response, String name) {
        return Json.get(response, "usage", name) instanceof Number n ? n.intValue() : 0;
    }

    // The sampling chat() has always had: no top-k, temperature <= 0 greedy. enable_thinking only when it's off, so a request
    // with thinking on is the same as before there was a switch.
    private static String sampling(Options o) {
        return ", \"max_tokens\": " + o.maxTokens() + ", \"temperature\": " + Math.max(0f, o.temperature())
                + ", \"top_p\": " + o.topP() + ", \"min_p\": " + o.minP() + ", \"top_k\": 0, \"seed\": " + o.seed()
                + (o.thinking() ? "" : ", \"enable_thinking\": false")
                + (o.reasoningEffort() == null ? "" : ", \"reasoning_effort\": " + Json.quote(o.reasoningEffort()));
    }

    /**
     * OpenAI-format messages, with {"type": "image", "index": i} parts for their images (added to images), then
     * {"type": "audio", "index": i} parts for their audio (added to audio), before the text.
     */
    static String messages(List<Message> messages, List<Image> images, List<Audio> audio) {
        StringBuilder b = new StringBuilder("[");
        for (Message m : messages) {
            if (b.length() > 1) b.append(", ");
            b.append("{\"role\": ").append(Json.quote(m.role())).append(", \"content\": ");
            String text = m.content() == null ? "" : m.content();
            if (m.images().isEmpty() && m.audio().isEmpty()) {
                b.append(Json.quote(text));
            } else {
                b.append('[');
                for (Image img : m.images()) {
                    b.append("{\"type\": \"image\", \"index\": ").append(images.size()).append("}, ");
                    images.add(img);
                }
                for (Audio a : m.audio()) {
                    b.append("{\"type\": \"audio\", \"index\": ").append(audio.size()).append("}, ");
                    audio.add(a);
                }
                b.append("{\"type\": \"text\", \"text\": ").append(Json.quote(text)).append("}]");
            }
            b.append('}');
        }
        return b.append(']').toString();
    }
}
