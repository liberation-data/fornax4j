package org.liberationdata.fornax.api;

import java.util.Objects;

/**
 * A tool the model called in its reply ({@link Reply#toolCalls()}): run it, and hand back what it answered as
 * {@link Message#tool(String, String)} with this id. The arguments are the model's JSON as it wrote it, a string rather
 * than parsed, as OpenAI's are: fornax-api has no JSON type of its own, and a model can write arguments that don't fit
 * the tool's schema, which only the caller knows what to do with.
 *
 * @param id        what the {@code tool} message that answers it names; unique in a conversation, so that answers
 *                  to a second round of calls aren't taken for the first's
 * @param name      the {@link Tool#name()} called
 * @param arguments its arguments, a JSON object as the model wrote it ({@code "{}"} for none)
 */
public record ToolCall(String id, String name, String arguments) {
    public ToolCall {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(arguments, "arguments");
    }
}
