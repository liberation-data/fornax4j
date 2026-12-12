package org.liberationdata.fornax.studio;

import org.liberationdata.fornax.api.Chat;
import org.liberationdata.fornax.api.ChatDelta;
import org.liberationdata.fornax.api.ChatRequest;
import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.Message;
import org.liberationdata.fornax.api.Reply;
import org.liberationdata.fornax.api.Tool;
import org.liberationdata.fornax.api.ToolCall;
import org.liberationdata.fornax.llama.LlamaModel;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * A chat or vision model on a Fornax4j Server, as the studio's engines ({@link Engines.Chat}, {@link Engines.Seer}),
 * through fornax-api's {@link Chat}: the same requests and replies as a model here, so the routes run either alike.
 * The studio's requests are llama.cpp's (LlamaModel's messages and options, and {@code chatJson}'s OpenAI-style JSON);
 * they are made into a {@link ChatRequest}, and its {@link Reply} back into what the engine would have answered.
 *
 * <p>One per request: it keeps the replies it had ({@link #replies}), whose times the route reports in place of its
 * own, as the model's load happens inside the call, and tells its {@code onLoad} the server's
 * {@link ChatDelta.Kind#LOADING} and {@link ChatDelta.Kind#LOADED}, which the route streams as a local load's status.
 */
final class RemoteChat implements Engines.Chat, Engines.Seer {
    private final Chat chat;
    private final Consumer<ChatDelta> onLoad;
    private final UnaryOperator<RuntimeException> failure;
    private final List<Reply> replies = new ArrayList<>();

    /** failure: what a call's exception is reported as ({@link Placement#failure}). */
    RemoteChat(Chat chat, Consumer<ChatDelta> onLoad, UnaryOperator<RuntimeException> failure) {
        this.chat = chat;
        this.onLoad = onLoad;
        this.failure = failure;
    }

    /** The replies so far, in order, for their times ({@link Reply#load()}, {@link Reply#firstToken()}). */
    List<Reply> replies() { return List.copyOf(replies); }

    @Override public LlamaModel.Result chat(List<LlamaModel.Message> messages, LlamaModel.Options o, Consumer<String> onPiece,
                                            Consumer<String> onReasoning) {
        List<Message> conversation = new ArrayList<>();
        for (var m : messages) conversation.add(new Message(m.role(), m.content()));
        var request = ChatRequest.of(conversation).withMaxTokens(o.maxTokens()).withTemperature(o.temperature())
                .withTopP(o.topP()).withMinP(o.minP());
        if (o.seed() >= 0) request = request.withSeed(o.seed());
        if (!o.thinking()) request = request.withThinking(false);   // true leaves it to the template, as LlamaModel does
        Reply r = ask(request, onPiece, onReasoning);
        return new LlamaModel.Result(r.text(), r.promptTokens(), r.completionTokens(), r.reasoning());
    }

    /** OpenAI's request as {@code chatJson} takes it: messages (tool calls and answers too), tools, max_tokens, ... */
    @Override public String chatJson(String requestJson, Consumer<String> onContent) {
        return answer(ask(request(Json.object(requestJson), List.of()), onContent, null));
    }

    /** {"type": "image", "index": i} parts stand for {@code images}; "json_schema" constrains the reply. */
    @Override public String look(String requestJson, List<LlamaModel.Image> images, Consumer<String> onContent) {
        List<Image> pngs = new ArrayList<>();
        for (var i : images) pngs.add(png(i));
        return answer(ask(request(Json.object(requestJson), pngs), onContent, null));
    }

    @Override public void close() {}

    private Reply ask(ChatRequest request, Consumer<String> onPiece, Consumer<String> onReasoning) {
        Reply r;
        try {
            r = chat.chat(request, d -> {
                switch (d.kind()) {
                    case TEXT -> { if (onPiece != null) onPiece.accept(d.text()); }
                    case REASONING -> { if (onReasoning != null) onReasoning.accept(d.text()); }
                    case LOADING, LOADED -> onLoad.accept(d);
                }
            });
        } catch (RuntimeException e) {
            throw failure.apply(e);
        }
        replies.add(r);
        return r;
    }

    /** A chatJson or look request as a {@link ChatRequest}: its messages, tools, schema, thinking and sampling. */
    @SuppressWarnings("unchecked")
    static ChatRequest request(Map<String, Object> req, List<Image> images) {
        List<Message> conversation = new ArrayList<>();
        for (Object o : Json.list(req, "messages")) conversation.add(message((Map<String, Object>) o, images));
        List<Tool> tools = new ArrayList<>();
        for (Object t : Json.list(req, "tools")) {
            var fn = (Map<String, Object>) ((Map<String, Object>) t).getOrDefault("function", Map.of());
            tools.add(new Tool(Json.str(fn, "name", ""), (String) fn.get("description"),
                    Json.write(fn.getOrDefault("parameters", Json.obj("type", "object")))));
        }
        var r = ChatRequest.of(conversation).withTools(tools);
        if (req.get("json_schema") != null) r = r.withResponseSchema(Json.write(req.get("json_schema")));
        if (Boolean.FALSE.equals(req.get("enable_thinking"))) r = r.withThinking(false);
        if (req.get("max_tokens") instanceof Number n) r = r.withMaxTokens(n.intValue());
        if (req.get("temperature") instanceof Number n) r = r.withTemperature(n.doubleValue());
        if (req.get("seed") instanceof Number n && n.longValue() >= 0) r = r.withSeed(n.longValue());
        if (req.get("frequency_penalty") instanceof Number n) r = r.withFrequencyPenalty(n.doubleValue());
        return r;
    }

    /** One OpenAI-style message: its text (alone, or its parts'), the images its parts name, its tool calls or answer. */
    @SuppressWarnings("unchecked")
    private static Message message(Map<String, Object> m, List<Image> images) {
        String role = Json.str(m, "role", "user");
        List<Image> shown = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        if (m.get("content") instanceof List<?> parts) {
            for (Object p : parts) {
                var part = (Map<String, Object>) p;
                if ("image".equals(part.get("type"))) {
                    long i = Json.num(part, "index", -1);
                    if (i < 0 || i >= images.size()) throw new IllegalArgumentException("an image part names no image");
                    shown.add(images.get((int) i));
                } else if ("text".equals(part.get("type"))) {
                    text.append(text.isEmpty() ? "" : "\n").append(Json.str(part, "text", ""));
                }
            }
        } else {
            text.append(Json.str(m, "content", ""));
        }
        List<ToolCall> calls = new ArrayList<>();
        for (Object c : Json.list(m, "tool_calls")) {
            var call = (Map<String, Object>) c;
            var fn = (Map<String, Object>) call.getOrDefault("function", Map.of());
            Object args = fn.get("arguments");
            calls.add(new ToolCall(Json.str(call, "id", ""), Json.str(fn, "name", ""),
                    args == null ? "{}" : args instanceof String s ? s : Json.write(args)));
        }
        return switch (role) {
            case "tool" -> Message.tool(Json.str(m, "tool_call_id", ""), text.toString());
            case "assistant" -> Message.assistant(text.toString(), calls);
            case "user" -> Message.user(text.toString(), shown);
            default -> new Message(role, text.toString());
        };
    }

    /** A reply as {@code chatJson} answers: {"message": {role, content, reasoning_content, tool_calls}, finish_reason, usage}. */
    static String answer(Reply r) {
        var message = Json.obj("role", "assistant", "content", r.text());
        if (!r.reasoning().isEmpty()) message.put("reasoning_content", r.reasoning());
        if (!r.toolCalls().isEmpty()) {
            List<Object> calls = new ArrayList<>();
            for (ToolCall c : r.toolCalls())
                calls.add(Json.obj("id", c.id(), "type", "function", "function", Json.obj("name", c.name(), "arguments", c.arguments())));
            message.put("tool_calls", calls);
        }
        return Json.write(Json.obj("message", message, "finish_reason", r.finishReason(),
                "usage", Json.obj("prompt_tokens", (long) r.promptTokens(), "completion_tokens", (long) r.completionTokens())));
    }

    /** An image as llama.cpp takes it (packed RGB) as fornax-api sends it: a PNG. */
    static Image png(LlamaModel.Image i) {
        var img = new BufferedImage(i.width(), i.height(), BufferedImage.TYPE_INT_RGB);
        byte[] rgb = i.rgb();
        int[] row = new int[i.width()];
        for (int y = 0, o = 0; y < i.height(); y++) {
            for (int x = 0; x < i.width(); x++, o += 3) row[x] = (rgb[o] & 0xff) << 16 | (rgb[o + 1] & 0xff) << 8 | rgb[o + 2] & 0xff;
            img.setRGB(0, y, i.width(), 1, row, 0, i.width());
        }
        return png(img);
    }

    /** A picture as fornax-api sends one: a PNG's bytes (a chat's images, and an image edit's references). */
    static Image png(BufferedImage img) {
        var out = new ByteArrayOutputStream();
        try { ImageIO.write(img, "png", out); }
        catch (IOException e) { throw new UncheckedIOException(e); }
        return Image.of(out.toByteArray());
    }
}
