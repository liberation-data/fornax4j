package org.liberationdata.fornax.api;

import java.util.List;
import java.util.Objects;

/**
 * One turn of a chat: who said it ({@code system}, {@code user}, {@code assistant} or {@code tool}) and what. A user's
 * turn may show the model images ({@link #user(String, List)}, for a model with {@link Capability#VISION}); a model's
 * turn may call tools ({@link Reply#message()}); and a {@code tool} turn hands back what one call answered
 * ({@link #tool}), so that a tool loop can go on with the conversation.
 *
 * @param role       {@code system}, {@code user}, {@code assistant} or {@code tool}
 * @param content    the text; a tool's answer for {@code tool}; may be empty for an assistant's turn that only calls tools
 * @param toolCalls  the tools the model called in an {@code assistant} turn, else empty
 * @param toolCallId the {@link ToolCall#id()} a {@code tool} turn answers, else null
 * @param images     the images a {@code user} turn shows the model, before its text, else empty
 */
public record Message(String role, String content, List<ToolCall> toolCalls, String toolCallId, List<Image> images) {

    public Message {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(content, "content");
        toolCalls = List.copyOf(toolCalls);
        images = List.copyOf(images);
        switch (role) {
            case "system", "user", "assistant", "tool" -> { }
            default -> throw new IllegalArgumentException("role must be system, user, assistant or tool, not " + role);
        }
        if (role.equals("tool") && (toolCallId == null || toolCallId.isBlank()))
            throw new IllegalArgumentException("a tool message needs the id of the call it answers: Message.tool(id, content)");
        if (!role.equals("tool") && toolCallId != null) throw new IllegalArgumentException("only a tool message answers a call");
        if (!role.equals("assistant") && !toolCalls.isEmpty())
            throw new IllegalArgumentException("only an assistant message calls tools");
        if (!role.equals("user") && !images.isEmpty()) throw new IllegalArgumentException("only a user message has images");
    }

    /** A turn of text alone: {@code role} is {@code system}, {@code user} or {@code assistant}. */
    public Message(String role, String content) { this(role, content, List.of(), null, List.of()); }

    /** Instructions that set how the model answers. */
    public static Message system(String content) { return new Message("system", content); }

    /** What the user said or asked. */
    public static Message user(String content) { return new Message("user", content); }

    /**
     * What the user said or asked about these images, which a model with {@link Capability#VISION} sees before the
     * text. Any other model refuses the request ({@link UnsupportedCapabilityException}) before it is sent or loaded.
     */
    public static Message user(String content, List<Image> images) {
        return new Message("user", content, List.of(), null, images);
    }

    /** What the model said before: to carry a conversation on. */
    public static Message assistant(String content) { return new Message("assistant", content); }

    /** What the model said before, with the tools it called: {@link Reply#message()} gives it for a reply. */
    public static Message assistant(String content, List<ToolCall> toolCalls) {
        return new Message("assistant", content, toolCalls, null, List.of());
    }

    /** What the tool call {@code toolCallId} ({@link ToolCall#id()}) answered, to hand back to the model. */
    public static Message tool(String toolCallId, String content) {
        return new Message("tool", content, List.of(), toolCallId, List.of());
    }
}
