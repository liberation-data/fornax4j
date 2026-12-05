package org.liberationdata.fornax.api;

import org.liberationdata.fornax.api.internal.Json;

import java.util.Objects;

/**
 * A tool the model may call ({@link ChatRequest#withTools}), as OpenAI's chat completions define a function: its name,
 * what it does, and its parameters as a JSON schema. The model answers with {@link ToolCall}s rather than text when it
 * wants one run. The schema is a string, as fornax-api has no JSON type of its own; it is checked to be a JSON object
 * here, and in-process as on a Fornax4j Server for what the engine's grammar can take when it is sent.
 *
 * @param name        what the model calls it by: letters, digits, {@code _} and {@code -}
 * @param description when to call it, for the model to read; null for none
 * @param parameters  a JSON schema object for its arguments, such as
 *                    {@code {"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}
 */
public record Tool(String name, String description, String parameters) {
    public Tool {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(parameters, "parameters");
        if (!name.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("a tool's name is 1 to 64 letters, digits, _ or -, not \"" + name + "\"");
        Object schema;
        try { schema = Json.parse(parameters); }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("tool " + name + "'s parameters aren't JSON: " + e.getMessage());
        }
        if (Json.map(schema) == null)
            throw new IllegalArgumentException("tool " + name + "'s parameters must be a JSON schema object");
    }
}
