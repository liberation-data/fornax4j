package org.liberationdata.fornax.api;

import java.util.Objects;

/**
 * Which tools a {@link ChatRequest}'s model may or must call ({@link ChatRequest#withToolChoice}), as OpenAI's
 * {@code tool_choice} says it: {@link #AUTO} (it chooses, the default), {@link #NONE} (the tools stay in the prompt, but
 * it calls none), {@link #REQUIRED} (it calls at least one) or {@link #of} (it calls that one). {@code REQUIRED} and a
 * named tool are kept to by the engine's grammar, not asked for in the prompt.
 *
 * @param mode whether it may, may not or must call a tool
 * @param tool the tool it must call, or null for any of them
 */
public record ToolChoice(Mode mode, String tool) {
    /** Whether the model may, may not or must call a tool. */
    public enum Mode { AUTO, NONE, REQUIRED }

    /** The model chooses whether to call a tool, and which: as when none is given. */
    public static final ToolChoice AUTO = new ToolChoice(Mode.AUTO, null);
    /** The model calls no tool, though they stay in its prompt (a conversation's earlier calls read as they were). */
    public static final ToolChoice NONE = new ToolChoice(Mode.NONE, null);
    /** The model calls at least one of the tools; a request with none is refused. */
    public static final ToolChoice REQUIRED = new ToolChoice(Mode.REQUIRED, null);

    /**
     * @throws IllegalArgumentException for a tool named with a mode other than {@code REQUIRED}, or a blank name
     */
    public ToolChoice {
        Objects.requireNonNull(mode, "mode");
        if (tool != null && (mode != Mode.REQUIRED || tool.isBlank()))
            throw new IllegalArgumentException("a named tool is a required one, with a name");
    }

    /** The model calls this tool, which must be among the request's: {@code {"type":"function","function":{"name":...}}}. */
    public static ToolChoice of(String tool) { return new ToolChoice(Mode.REQUIRED, Objects.requireNonNull(tool, "tool")); }
}
