package org.fornax4j.llama;

import org.fornax4j.EngineFailure;
import org.fornax4j.api.internal.Json;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Tool calls for a model whose chat template has no tool-call format, which llama.cpp would otherwise drop
 * ({@link ChatTemplates#NO_TOOL_FORMAT}): Fornax4j's generic format. The request's tools become a JSON schema the reply
 * is held to, through the engine's {@code json_schema}, one branch per tool and one for an answer:
 * <pre>
 * oneOf [ {"tool_call": {"name": "get_weather", "arguments": &lt;get_weather's parameters&gt;}}, ..., {"answer": "..."} ]
 * </pre>
 * with a system note that lists the tools. The answer's branch is left out when a call is required. A {@code tool_call}
 * reply is turned back into the message's {@code tool_calls}, finish reason {@code tool_calls}, and an {@code answer}
 * into its content, so the caller sees what a template with a format of its own gives.
 *
 * <p>The template has no roles for tool calls and results, and some (Gemma's) insist that user and assistant take
 * turns, so earlier turns' calls are written back as the same JSON in the assistant's message, and the results that
 * follow them as one user message (the start of the user's own, when one comes next); in a request that calls no tools
 * too ({@code tool_choice} {@code none}), whose history has them.
 *
 * <p>What it can't do: one tool call a turn; the answer comes whole at the end rather than streamed, as it is JSON until
 * the reply is complete; and a response schema can't be sent with tools, as the tools are the schema.
 */
final class GenericTools {
    private GenericTools() {}

    /**
     * The request the engine is sent instead for this model, or null for the request as it is: {@link #request} for one
     * that calls tools, {@link #history} for one that only has earlier calls and results, on a GGUF whose template has
     * no tool-call format ({@link ChatTemplates#generic}). Tools to one whose template can't be read are refused, as
     * llama.cpp would drop them. Nothing is read for a request with neither tools nor earlier calls.
     *
     * @param model the model's name, for a refusal
     * @throws IllegalArgumentException naming the model, for tools to a template that can't be read, or with a
     *                                  response schema on this format
     */
    static String forModel(String model, Path gguf, ChatTemplates templates, String requestJson) {
        boolean calls = callsTools(requestJson);
        if (!calls && !hasToolTurns(requestJson)) return null;
        if (calls) templates.checkTools(model, gguf);
        if (!templates.generic(gguf)) return null;
        return calls ? request(model, requestJson) : history(requestJson);
    }

    /** Whether this engine request asks for tools to be called: it has some, and {@code tool_choice} isn't {@code none}. */
    static boolean callsTools(String requestJson) {
        Object req = parsed(requestJson);
        List<Object> tools = Json.list(Json.get(req, "tools"));
        return tools != null && !tools.isEmpty() && !"none".equals(Json.get(req, "tool_choice"));
    }

    /**
     * Whether this engine request's messages hold tool calls or results: earlier rounds through this format, which the
     * template can't render as they are, so a request that calls no tools still has them written as text
     * ({@link #history}).
     */
    static boolean hasToolTurns(String requestJson) {
        List<Object> messages = Json.list(Json.get(parsed(requestJson), "messages"));
        return messages != null && messages.stream().anyMatch(m -> "tool".equals(Json.get(m, "role"))
                || Json.list(Json.get(m, "tool_calls")) instanceof List<Object> calls && !calls.isEmpty());
    }

    /**
     * The request parsed, or null for one that isn't JSON: that calls no tools and has no tool turns, so it goes on to
     * the engine as it is, which refuses it as it always has.
     */
    private static Object parsed(String requestJson) {
        try {
            return Json.parse(requestJson);
        } catch (IllegalArgumentException notJson) {
            return null;   // the engine reports it, not this format
        }
    }

    /**
     * A request that calls no tools ({@code tool_choice} {@code none}, or none given) with its earlier calls and results
     * written as text, as {@link #request} writes them, and no note or schema; a response schema it has is kept.
     */
    static String history(String requestJson) {
        Map<String, Object> req = new LinkedHashMap<>(Json.map(Json.parse(requestJson)));
        req.remove("tools");
        req.remove("tool_choice");
        req.remove("parallel_tool_calls");
        req.put("messages", messages(Json.list(req.get("messages")), null));
        return Json.write(req);
    }

    /**
     * The request with its tools taken out and the schema and the note in their place, earlier calls and results
     * written as text. {@code tool_choice} {@code required} leaves the answer out; a server sends a function named
     * there as that tool alone, required.
     *
     * @param model the model's name, for the refusal
     * @throws IllegalArgumentException for a request with a response schema too ({@code json_schema}), or with
     *                                  {@code logprobs}: the tokens generated are the format's JSON, not the answer's
     *                                  text alone, so their logprobs would be for text the client never sees
     */
    static String request(String model, String requestJson) {
        Map<String, Object> req = new LinkedHashMap<>(Json.map(Json.parse(requestJson)));
        if (req.get("json_schema") != null)
            throw new IllegalArgumentException(model + " can't take tools and a response schema together: its chat "
                    + "template has no tool-call format, so its tools are called through a response schema of their own");
        if (Boolean.TRUE.equals(req.get("logprobs")))
            throw new IllegalArgumentException(model + " can't return logprobs with tools: its chat template has no "
                    + "tool-call format, so its answer is written inside JSON of Fornax4j's own");
        List<Object> tools = Json.list(req.remove("tools"));
        boolean required = "required".equals(req.remove("tool_choice"));
        req.remove("parallel_tool_calls");   // one call a turn
        req.put("json_schema", schema(tools, required));
        req.put("messages", messages(Json.list(req.get("messages")), note(tools, required)));
        return Json.write(req);
    }

    /**
     * One branch per tool, its name a const and its arguments that tool's parameters; then the answer, unless required.
     * A tool's {@code $ref}s point into its own parameters, and llama.cpp resolves them from the root of the schema it
     * is given, so they are rewritten to where those parameters now sit.
     */
    static Map<String, Object> schema(List<Object> tools, boolean required) {
        List<Object> branches = new ArrayList<>();
        boolean alone = required && tools.size() == 1;   // its branch is the whole schema
        for (Object t : tools) {
            Object params = Json.get(t, "function", "parameters");
            String at = (alone ? "#" : "#/oneOf/" + branches.size()) + "/properties/tool_call/properties/arguments";
            Map<String, Object> call = Json.obj("type", "object",
                    "properties", Json.obj("name", Json.obj("const", Json.get(t, "function", "name")),
                            "arguments", params != null ? rebased(params, at) : Json.obj("type", "object")),
                    "required", List.of("name", "arguments"), "additionalProperties", false);
            branches.add(only("tool_call", call));
        }
        if (!required) branches.add(only("answer", Json.obj("type", "string")));
        return branches.size() == 1 ? Json.map(branches.getFirst()) : Json.obj("oneOf", branches);
    }

    /** A schema with each of its own references ({@code #...}) moved under {@code at}; values (enum, const, ...) kept. */
    private static Object rebased(Object schema, String at) {
        if (schema instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put((String) k, "$ref".equals(k) && v instanceof String r && r.startsWith("#")
                    ? at + r.substring(1) : VALUES.contains(k) ? v
                    : NAMED.contains(k) && v instanceof Map<?, ?> named ? schemas(named, at) : rebased(v, at)));
            return out;
        }
        if (schema instanceof List<?> l) return l.stream().map(v -> rebased(v, at)).toList();
        return schema;
    }

    /** Named schemas, each rebased: a name here ({@code default}, {@code enum}) is a parameter's, not a keyword. */
    private static Map<String, Object> schemas(Map<?, ?> named, String at) {
        Map<String, Object> out = new LinkedHashMap<>();
        named.forEach((k, v) -> out.put((String) k, rebased(v, at)));
        return out;
    }

    /** What holds values rather than schemas, where a {@code "$ref"} is data. */
    private static final Set<String> VALUES = Set.of("enum", "const", "default", "example", "examples");

    /** What holds schemas by name, whose names are anything a tool's author chose. */
    private static final Set<String> NAMED = Set.of("properties", "patternProperties", "$defs", "definitions",
            "dependentSchemas");

    /** An object with this one property, required. */
    private static Map<String, Object> only(String name, Map<String, Object> schema) {
        return Json.obj("type", "object", "properties", Json.obj(name, schema), "required", List.of(name),
                "additionalProperties", false);
    }

    /** The system note: each tool, what it is for and its arguments, and the reply's form. */
    static String note(List<Object> tools, boolean required) {
        String list = tools.stream().map(t -> {
            Object d = Json.get(t, "function", "description"), p = Json.get(t, "function", "parameters");
            return "- " + Json.get(t, "function", "name") + (d instanceof String s ? ": " + s : "")
                    + (p != null ? "\n  arguments: " + Json.write(p) : "");
        }).collect(Collectors.joining("\n"));
        String how = required
                ? "Reply with JSON only: {\"tool_call\": {\"name\": <tool name>, \"arguments\": {...}}}."
                : """
                  Reply with JSON only, one of:
                  {"tool_call": {"name": <tool name>, "arguments": {...}}} to call a tool, when you need what it gives to answer;
                  {"answer": "<your reply>"} to answer directly, when no tool is needed or a tool's result is already given.""";
        return "You have these tools:\n" + list + "\n\n" + how;
    }

    /**
     * The messages with the note added to the first system message (or one of its own first), each assistant's tool
     * calls as the JSON it would have replied with, and the tool results after them as one user message, or at the
     * start of the user's message that follows them, so that user and assistant still take turns.
     *
     * @param note the note, or null for none ({@link #history})
     */
    static List<Object> messages(List<Object> in, String note) {
        List<Object> out = new ArrayList<>();
        List<String> results = new ArrayList<>();   // tool results not yet written: one user message for a run of them
        boolean noted = false;
        for (Object o : in) {
            Map<String, Object> m = new LinkedHashMap<>(Json.map(o));
            Object role = m.get("role");
            if ("tool".equals(role)) {
                results.add(text(m.get("content")));
                continue;
            }
            if ("user".equals(role) && !results.isEmpty()) {   // two user turns in a row would break the turn-taking
                m.put("content", afterResults(results, m.get("content")));
                results.clear();
            }
            flush(results, out);
            if (!noted && note != null && ("system".equals(role) || "developer".equals(role))) {
                m.put("role", "system");
                m.put("content", withNote(m.get("content"), note));
                noted = true;
            } else if ("assistant".equals(role) && Json.list(m.get("tool_calls")) instanceof List<Object> calls
                    && !calls.isEmpty()) {
                m.remove("tool_calls");
                m.put("content", calls.stream().map(GenericTools::asReply).collect(Collectors.joining("\n")));
            }
            out.add(m);
        }
        flush(results, out);
        if (!noted && note != null) out.addFirst(Json.obj("role", "system", "content", note));
        return out;
    }

    /** A system message's content with the note after it: a text part more, for content given as parts. */
    private static Object withNote(Object content, String note) {
        if (content instanceof String s) return s.isEmpty() ? note : s + "\n\n" + note;
        if (Json.list(content) instanceof List<Object> parts) {
            List<Object> more = new ArrayList<>(parts);
            more.add(Json.obj("type", "text", "text", note));
            return more;
        }
        return note;
    }

    /** An earlier tool call as the JSON the model would have replied with. */
    private static String asReply(Object call) {
        Object args = Json.get(call, "function", "arguments");
        if (args instanceof String s) {
            try { args = s.isBlank() ? Json.obj() : Json.parse(s); }
            catch (IllegalArgumentException e) { /* not JSON: kept as the string it was */ }
        }
        return Json.write(Json.obj("tool_call", Json.obj("name", Json.get(call, "function", "name"), "arguments", args)));
    }

    /** A tool result's content as text: a string, or its text parts joined. */
    private static String text(Object content) {
        if (content instanceof String s) return s;
        if (Json.list(content) instanceof List<Object> parts)
            return parts.stream().map(p -> Json.get(p, "text") instanceof String s ? s : Json.write(p))
                    .collect(Collectors.joining("\n"));
        return content == null ? "" : Json.write(content);
    }

    /** The tool results gathered so far as one user message, if there are any. */
    private static void flush(List<String> results, List<Object> out) {
        if (results.isEmpty()) return;
        out.add(Json.obj("role", "user", "content", asText(results)));
        results.clear();
    }

    /** A user message's content with the tool results before it, a text part first for content given as parts. */
    private static Object afterResults(List<String> results, Object content) {
        String text = asText(results);
        if (content instanceof String s) return s.isEmpty() ? text : text + "\n\n" + s;
        if (Json.list(content) instanceof List<Object> parts) {
            List<Object> more = new ArrayList<>();
            more.add(Json.obj("type", "text", "text", text));
            more.addAll(parts);
            return more;
        }
        return text;
    }

    /** Tool results as the text of the user's turn. */
    private static String asText(List<String> results) {
        return results.stream().map(r -> "Tool result: " + r).collect(Collectors.joining("\n\n"));
    }

    /**
     * The engine's reply to a {@link #request} as the caller asked for it: a {@code tool_call} as one entry of
     * {@code tool_calls} (finish reason {@code tool_calls}), an {@code answer} as the content, given to {@code onContent}
     * whole. A reply that isn't that JSON is a failure rather than JSON passed off as an answer: there is no call or
     * answer to give. Cut off by {@code max_tokens} (finish reason {@code length}) the request caused it; ended otherwise,
     * the model did ({@link #incomplete}). One that was stopped (cancelled, or a client that has gone) is a cancellation
     * instead, as the request didn't cause it.
     *
     * @param onContent the content's stream, or null
     * @param stopped   whether the call was asked to stop
     * @throws IllegalStateException with the engine's code: for a reply cut off by {@code max_tokens} the request's
     *                               (a server's 400, in-process an {@code IllegalArgumentException}), for one that ended
     *                               otherwise the model's ({@link EngineFailure#REPLY_UNREADABLE}, a server's 500)
     * @throws CancellationException for a reply that isn't complete because the call was stopped
     */
    static String reply(String responseJson, Consumer<String> onContent, boolean stopped) {
        Map<String, Object> res = new LinkedHashMap<>(Json.map(Json.parse(responseJson)));
        Map<String, Object> msg = new LinkedHashMap<>(Json.map(res.get("message")));
        Object parsed = null;
        if (msg.get("content") instanceof String s) {
            try { parsed = Json.parse(s); }
            catch (IllegalArgumentException e) { /* not JSON: cut off, refused below */ }
        }
        if (Json.get(parsed, "tool_call") instanceof Map<?, ?> call) {
            msg.put("content", "");
            msg.put("tool_calls", List.of(Json.obj("id", "call_0", "type", "function", "function",
                    Json.obj("name", call.get("name"), "arguments", Json.write(call.get("arguments"))))));
            if ("stop".equals(res.get("finish_reason"))) res.put("finish_reason", "tool_calls");
        } else if (Json.get(parsed, "answer") instanceof String answer) {
            msg.put("content", answer);
        } else if (stopped) {
            throw new CancellationException("stopped before its tool call or answer was complete");
        } else {
            throw incomplete(res.get("finish_reason"));
        }
        res.put("message", msg);
        if (onContent != null && msg.get("content") instanceof String c && !c.isEmpty()) onContent.accept(c);
        return Json.write(res);
    }

    /** The engine's code for bad input, which a caller reads as the request's fault ({@code EngineFailure}). */
    static final int BAD_INPUT = 7;

    /**
     * A reply that ended, with this finish reason, before its tool call or answer was complete. Cut off by
     * {@code max_tokens} (finish reason {@code length}), the request's fault, which a larger {@code max_tokens} mends;
     * ended otherwise (the model ended its turn, or wrote what isn't the JSON asked for), the model's: its code is
     * {@link EngineFailure#REPLY_UNREADABLE}, a server's 500, as the same request may succeed when sent again (#1059).
     */
    static IllegalStateException incomplete(Object finishReason) {
        if ("length".equals(finishReason))
            return LlamaModel.failure("chat", BAD_INPUT, "the reply was cut off at max_tokens (finish_reason \"length\") "
                    + "before its tool call or answer was complete: raise max_tokens");
        return LlamaModel.failure("chat", EngineFailure.REPLY_UNREADABLE, "the model's reply ended (finish_reason \""
                + finishReason + "\") before its tool call or answer was complete; the request may succeed if sent again");
    }
}
