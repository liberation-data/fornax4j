package org.fornax4j.api.internal;

import org.fornax4j.api.Capability;
import org.fornax4j.api.ChatRequest;
import org.fornax4j.api.DecideRequest;
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Image;
import org.fornax4j.api.ImageEditRequest;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.Message;
import org.fornax4j.api.SongRequest;
import org.fornax4j.api.Tool;
import org.fornax4j.api.ToolCall;
import org.fornax4j.api.ToolChoice;
import org.fornax4j.api.Track;
import org.fornax4j.api.VideoRequest;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * What every side of a capability interface refuses before it calls anything, and the request it builds, so a call
 * that fails in-process fails the same way on a Fornax4j Server, with the same exception and message: the client
 * refuses it before sending it, and the in-process providers before loading a model. A Fornax4j Server checks a
 * request with these too, where it has the same check, so its 400 says the same; a message names the server's field
 * ({@code n}, {@code cfg_scale}, {@code size}), which the Java API's names follow or (for a size) make plain.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class Requests {
    private Requests() {}

    /**
     * The sample rates audio to transcribe may have: telephone audio's to studio audio's. It is resampled to whisper's
     * 16 kHz, so the rate sizes the work: 1 Hz would be 16000 times the samples.
     */
    public static final int MIN_SAMPLE_RATE = 8000, MAX_SAMPLE_RATE = 384_000;

    /**
     * A chat's messages as OpenAI's chat completions (and the engine's {@code chatJson}) take them.
     *
     * @throws IllegalArgumentException for no messages
     */
    public static List<Object> messages(List<Message> messages) {
        if (messages.isEmpty()) throw new IllegalArgumentException("messages can't be empty");
        List<Object> out = new ArrayList<>();
        for (Message m : messages) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("role", m.role());
            if (m.images().isEmpty()) o.put("content", m.content());
            else {   // the images before the text, as LlamaModel's own messages have them
                List<Object> parts = new ArrayList<>();
                for (Image i : m.images())
                    parts.add(Json.obj("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,"
                            + Base64.getEncoder().encodeToString(i.png()))));
                parts.add(Json.obj("type", "text", "text", m.content()));
                o.put("content", parts);
            }
            if (!m.toolCalls().isEmpty()) {
                List<Object> calls = new ArrayList<>();
                for (ToolCall c : m.toolCalls())
                    calls.add(Json.obj("id", c.id(), "type", "function",
                            "function", Json.obj("name", c.name(), "arguments", c.arguments())));
                o.put("tool_calls", calls);
            }
            if (m.toolCallId() != null) o.put("tool_call_id", m.toolCallId());
            out.add(o);
        }
        return out;
    }

    // ---- chat ----

    /**
     * The most pixels a request's images may have in all (8192 x 8192), as a Fornax4j Server takes them: the engine
     * decodes each to RGB before scaling it down.
     */
    public static final long MAX_CHAT_PIXELS = 1L << 26;

    /**
     * A chat request, checked as a server checks it, so that in-process and remote refuse it alike, before anything is
     * sent or loaded. What only the engine knows (a schema its grammar can't take) the in-process side checks once it
     * has the engine's code, as the server does.
     *
     * @throws IllegalArgumentException for the first value refused
     */
    public static ChatRequest chat(ChatRequest r) {
        if (r.messages().isEmpty()) throw new IllegalArgumentException("messages can't be empty");
        range(r.temperature(), "temperature", 2);
        range(r.topP(), "top_p", 1);
        range(r.minP(), "min_p", 1);
        range(r.frequencyPenalty(), "frequency_penalty", -MAX_PENALTY, MAX_PENALTY);
        range(r.presencePenalty(), "presence_penalty", -MAX_PENALTY, MAX_PENALTY);
        for (var bias : r.logitBias().entrySet()) {
            if (bias.getKey() < 0) throw new IllegalArgumentException(LOGIT_BIAS_KEYS + ", not " + bias.getKey());
            bias(bias.getValue());
        }
        if (r.logprobs() != null) topLogprobs(r.logprobs());
        if (r.maxTokens() != null && r.maxTokens() < 1)
            throw new IllegalArgumentException("max_tokens must be a whole number (1 or more)");
        if (r.responseSchema() != null) schema(r.responseSchema());
        if (r.toolChoice() != null) toolChoice(toolChoice(r.toolChoice()), tools(r.tools()));   // a named tool is among them
        chatImages(r.messages().stream().flatMap(m -> m.images().stream()).toList());
        return r;
    }

    /**
     * Images a request shows a model, checked as a server checks its {@code image_url}s: each a PNG, at most
     * {@link #MAX_CHAT_PIXELS} in all. A chat's, and a decision's input's.
     *
     * @throws IllegalArgumentException for an image that isn't a PNG's bytes, or more pixels than that in all
     */
    public static void chatImages(List<Image> images) {
        long pixels = 0;
        for (Image i : images) {
            // the size its header gives, as a server reads it and the engine decodes it, not the Image's own, which a
            // caller can set to anything: only a PNG is sent as one
            Image header;
            try { header = Image.of(i.png()); }
            catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("an image must be a PNG's bytes (Image.of reads one)");
            }
            pixels += (long) header.width() * header.height();
            if (pixels > MAX_CHAT_PIXELS)
                throw new IllegalArgumentException("the images can have at most " + MAX_CHAT_PIXELS / 1_000_000
                        + " megapixels in all; scale them down");
        }
    }

    /** The most a {@code frequency_penalty} or {@code presence_penalty} may be either way, as OpenAI's. */
    public static final int MAX_PENALTY = 2;
    /** The most a {@code logit_bias} may add to or take from a token's logit, as OpenAI's. */
    public static final int MAX_LOGIT_BIAS = 100;
    private static final String LOGIT_BIAS_KEYS = "logit_bias's keys must be token ids (whole numbers, 0 or more)";
    /** Digits without a leading 0, as the engine takes them: "007" and "7" would be two keys for one token, adding up. */
    private static final Pattern TOKEN_ID = Pattern.compile("0|[1-9]\\d{0,9}");

    /**
     * A request's {@code logit_bias} as OpenAI's takes it, an object from token ids (as strings: JSON's keys are) to
     * biases from -100 to 100, checked as a Fornax4j Server checks it; empty or null is none. Whether an id is in the
     * model's vocabulary only the engine knows, once the model is loaded: it refuses one that isn't.
     *
     * @return the biases, or null for none
     * @throws IllegalArgumentException for another value, a key that isn't a whole number (without a leading 0) from 0 to
     *                                  {@link Integer#MAX_VALUE}, or a bias that isn't a number in range
     */
    public static Map<String, Object> logitBias(Object bias) {
        if (bias == null) return null;
        Map<String, Object> map = Json.map(bias);
        if (map == null) throw new IllegalArgumentException("logit_bias must be an object from token ids to biases");
        if (map.isEmpty()) return null;
        for (var e : map.entrySet()) {
            if (!TOKEN_ID.matcher(e.getKey()).matches() || Long.parseLong(e.getKey()) > Integer.MAX_VALUE)
                throw new IllegalArgumentException(LOGIT_BIAS_KEYS + ", not " + e.getKey());
            if (!(e.getValue() instanceof Number n)) throw new IllegalArgumentException(LOGIT_BIAS_VALUES);
            bias(n.doubleValue());
        }
        return map;
    }

    private static final String LOGIT_BIAS_VALUES = "logit_bias's values must be numbers from -" + MAX_LOGIT_BIAS + " to " + MAX_LOGIT_BIAS;

    private static void bias(double b) {
        if (!(b >= -MAX_LOGIT_BIAS && b <= MAX_LOGIT_BIAS)) throw new IllegalArgumentException(LOGIT_BIAS_VALUES);
    }

    /** The most alternatives a token's logprobs may list, as OpenAI's {@code top_logprobs}. */
    public static final int MAX_TOP_LOGPROBS = 20;

    /**
     * A request's {@code top_logprobs}, the alternatives to list with each token, checked as a Fornax4j Server checks
     * it: a whole number from 0 to 20, as OpenAI's (#667, #683).
     *
     * @return it, as an int
     * @throws IllegalArgumentException for another value (a JSON number with a fraction, a string), or one out of range
     */
    public static int topLogprobs(Object top) {
        if (!(top instanceof Long || top instanceof Integer) || ((Number) top).longValue() < 0)
            throw new IllegalArgumentException("top_logprobs must be a whole number (0 or more)");
        long n = ((Number) top).longValue();
        if (n > MAX_TOP_LOGPROBS) throw new IllegalArgumentException("top_logprobs can be at most " + MAX_TOP_LOGPROBS);
        return (int) n;
    }

    /**
     * {@link #chat(ChatRequest)} on a model's handle, in-process or remote, so that each side refuses a chat in the same
     * order: a model without {@code CHAT}, then the request, then images to a model without {@code VISION}. For a
     * conversation alone too ({@code ChatRequest.of(messages)}), as its messages may show the model images.
     *
     * @param need the handle's own refusal of a trait its model lacks
     * @throws IllegalArgumentException for the first value refused
     */
    public static ChatRequest chat(ChatRequest r, Consumer<Capability> need) {
        need.accept(Capability.CHAT);
        chat(r);
        if (hasImages(r)) need.accept(Capability.VISION);
        return r;
    }

    /** Whether a message of the request shows the model images: it then needs {@code VISION}. */
    public static boolean hasImages(ChatRequest r) {
        return r.messages().stream().anyMatch(m -> !m.images().isEmpty());
    }

    /**
     * The request as OpenAI's {@code /v1/chat/completions} takes it, streamed with its usage: what fornax-api sends a
     * Fornax4j Server. Thinking goes as {@code chat_template_kwargs.enable_thinking}, as llama-server takes it.
     */
    public static Map<String, Object> chatCompletion(String model, ChatRequest r) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", messages(r.messages()));
        body.put("stream", true);
        body.put("stream_options", Map.of("include_usage", true));
        if (!r.tools().isEmpty()) body.put("tools", tools(r.tools()));
        if (r.toolChoice() != null) body.put("tool_choice", toolChoice(r.toolChoice()));
        if (r.parallelToolCalls() != null) body.put("parallel_tool_calls", r.parallelToolCalls());
        if (r.responseSchema() != null)
            body.put("response_format", Json.obj("type", "json_schema",
                    "json_schema", Json.obj("name", "reply", "schema", schema(r.responseSchema()))));
        if (r.thinking() != null) body.put("chat_template_kwargs", Map.of("enable_thinking", r.thinking()));
        sampling(r, body);
        return body;
    }

    /**
     * The request as an engine's {@code chatJson} takes it in-process: what a Fornax4j Server makes of
     * {@link #chatCompletion}'s body ({@code json_schema}, {@code enable_thinking}), and the reasoning streamed apart
     * from the answer ({@code stream_reasoning}), and the tool calls as they come ({@code stream_tool_calls}), as the
     * server streams them.
     */
    public static Map<String, Object> engineChat(ChatRequest r) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("messages", messages(r.messages()));
        ToolsChosen chosen = toolChoice(r.toolChoice() == null ? null : toolChoice(r.toolChoice()), tools(r.tools()));
        chosen.into(req);
        if (r.parallelToolCalls() != null) req.put("parallel_tool_calls", r.parallelToolCalls());
        if (r.responseSchema() != null) req.put("json_schema", schema(r.responseSchema()));
        sampling(r, req);
        if (r.thinking() != null) req.put("enable_thinking", r.thinking());
        req.put("stream_reasoning", true);
        req.put("stream_tool_calls", true);
        return req;
    }

    /**
     * The tools an engine is given and the {@code tool_choice} it keeps to ({@code auto}, {@code none} or
     * {@code required}, or null for its default, auto), from a request's: see {@link #toolChoice(Object, List)}.
     */
    public record ToolsChosen(List<Object> tools, String choice) {
        /** Puts them into an engine request: the tools, if any, and the choice, if one was given. */
        public void into(Map<String, Object> req) {
            if (tools != null && !tools.isEmpty()) req.put("tools", tools);
            if (choice != null) req.put("tool_choice", choice);
        }
    }

    /**
     * A request's {@code tool_choice} as an engine keeps to it, the one rule for a server's request, streamed or not,
     * and fornax-api's in-process: {@code "auto"}, {@code "none"} or {@code "required"} as given, with every tool; a
     * function ({@code {"type":"function","function":{"name":...}}}) as {@code required} with that tool alone; and
     * {@code {"type":"allowed_tools","allowed_tools":{"mode":"auto"|"required","tools":[...]}}}, the form OpenAI's Java
     * SDK (and so Spring AI) also writes, as its mode with those tools alone. Null leaves the tools and the engine's
     * default (#390).
     *
     * @throws IllegalArgumentException for another value, a tool named that isn't among {@code tools}, or
     *                                  {@code required} with no tools
     */
    public static ToolsChosen toolChoice(Object choice, List<Object> tools) {
        if (choice == null) return new ToolsChosen(tools, null);
        if (choice instanceof String s) {
            if (!CHOICES.contains(s)) throw new IllegalArgumentException(CHOICE_VALUES);
            // the engine would answer in words, the required call dropped with no tools to call
            if (s.equals("required") && (tools == null || tools.isEmpty()))
                throw new IllegalArgumentException("tool_choice required needs tools to call");
            return new ToolsChosen(tools, s);
        }
        Object type = Json.get(choice, "type");
        if ("allowed_tools".equals(type)) {
            Object mode = Json.get(choice, "allowed_tools", "mode");
            List<Object> allowed = Json.list(Json.get(choice, "allowed_tools", "tools"));
            if (!("auto".equals(mode) || "required".equals(mode)) || allowed == null || allowed.isEmpty())
                throw new IllegalArgumentException("tool_choice's allowed_tools needs a mode, auto or required, and its tools");
            // by name, so that many tools and many allowed take time in proportion, not their product
            Map<String, List<Object>> byName = byName(tools);
            List<Object> kept = new ArrayList<>();
            Set<String> seen = new java.util.HashSet<>();
            for (Object t : allowed) {   // each tool once, though allowed_tools names it twice
                Object name = Json.get(t, "function", "name");
                List<Object> named = named(name, byName);
                if (seen.add((String) name)) kept.addAll(named);
            }
            return new ToolsChosen(kept, (String) mode);
        }
        if (type != null && !"function".equals(type)) throw new IllegalArgumentException(CHOICE_VALUES);
        return new ToolsChosen(named(Json.get(choice, "function", "name"), byName(tools)), "required");
    }

    private static final Set<String> CHOICES = Set.of("auto", "none", "required");
    private static final String CHOICE_VALUES = "tool_choice must be auto, none, required, a function or allowed_tools";

    /** {@code tools} (or null) by their names, each name's in their order. */
    private static Map<String, List<Object>> byName(List<Object> tools) {
        Map<String, List<Object>> byName = new java.util.HashMap<>();
        if (tools != null) for (Object t : tools)
            if (Json.get(t, "function", "name") instanceof String n) byName.computeIfAbsent(n, k -> new ArrayList<>()).add(t);
        return byName;
    }

    /** The tools called {@code name}, alone; refused when it isn't one of theirs. */
    private static List<Object> named(Object name, Map<String, List<Object>> byName) {
        if (!(name instanceof String n) || n.isBlank()) throw new IllegalArgumentException(CHOICE_VALUES);
        List<Object> named = byName.get(n);
        if (named == null) throw new IllegalArgumentException("tool_choice names " + n + ", which isn't among the tools");
        return named;
    }

    /** A tool choice as OpenAI's {@code tool_choice} says it: a string, or a function by name. */
    static Object toolChoice(ToolChoice c) {
        if (c.tool() != null) return Json.obj("type", "function", "function", Json.obj("name", c.tool()));
        return c.mode().name().toLowerCase(Locale.ROOT);
    }

    private static List<Object> tools(List<Tool> tools) {
        List<Object> out = new ArrayList<>();
        for (Tool t : tools) {
            Map<String, Object> f = Json.obj("name", t.name());
            if (t.description() != null) f.put("description", t.description());
            f.put("parameters", Json.parse(t.parameters()));
            out.add(Json.obj("type", "function", "function", f));
        }
        return out;
    }

    private static void sampling(ChatRequest r, Map<String, Object> to) {
        if (r.temperature() != null) to.put("temperature", r.temperature());
        if (r.topP() != null) to.put("top_p", r.topP());
        if (r.minP() != null) to.put("min_p", r.minP());
        if (r.maxTokens() != null) to.put("max_tokens", r.maxTokens());
        if (r.seed() != null) to.put("seed", r.seed());
        if (r.frequencyPenalty() != null) to.put("frequency_penalty", r.frequencyPenalty());
        if (r.presencePenalty() != null) to.put("presence_penalty", r.presencePenalty());
        if (!r.logitBias().isEmpty()) {   // JSON's keys are strings: the ids as text, in order, so a request reads the same each time
            Map<String, Object> bias = new LinkedHashMap<>();
            new java.util.TreeMap<>(r.logitBias()).forEach((id, b) -> bias.put(String.valueOf(id), b));
            to.put("logit_bias", bias);
        }
        if (r.logprobs() != null) {   // as OpenAI's, which the server passes on to the engine as it is (#667)
            to.put("logprobs", true);
            to.put("top_logprobs", r.logprobs());
        }
    }

    /** A response schema, parsed: a JSON object, as a server takes one. */
    private static Map<String, Object> schema(String json) {
        Object schema;
        try { schema = Json.parse(json); }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("the response schema isn't JSON: " + e.getMessage());
        }
        if (Json.map(schema) == null) throw new IllegalArgumentException("the response schema must be a JSON schema object");
        return Json.map(schema);
    }

    /** A number from 0 to {@code max}, or null; the message a server's 400 gives, by its field's name. */
    private static void range(Double v, String name, int max) {
        range(v, name, 0, max);
    }

    /** A number from {@code min} to {@code max}, or null; the message a server's 400 gives, by its field's name. */
    private static void range(Double v, String name, int min, int max) {
        if (v != null && !(v >= min && v <= max))
            throw new IllegalArgumentException(name + " must be a number from " + min + " to " + max);
    }

    /**
     * The id a tool call is handed back with: an engine numbers the calls a template gives no id ({@code call_0},
     * {@code call_1}), the same in every reply, so a conversation's second round of calls would repeat its first's ids,
     * which clients that key tool results by id across a conversation mix up. Such a call, or one with none, gets a
     * random id, as OpenAI's and llama-server's do; any other id is kept.
     */
    public static String toolCallId(String id) {
        if (id != null && !id.isEmpty() && !ENGINE_CALL_ID.matcher(id).matches()) return id;
        byte[] b = new byte[12];
        ThreadLocalRandom.current().nextBytes(b);
        return "call_" + HexFormat.of().formatHex(b);
    }

    private static final Pattern ENGINE_CALL_ID = Pattern.compile("call_\\d+");

    /**
     * Texts to embed, refused as a Fornax4j Server refuses them: an empty string has no tokens to embed, and an engine
     * takes a C string, which a NUL would cut short.
     *
     * @throws IllegalArgumentException for no texts, or an empty one, or one with a NUL in it
     */
    public static List<String> texts(List<String> texts) {
        if (texts.isEmpty()) throw new IllegalArgumentException("texts can't be empty");
        for (String t : texts) {
            if (t.isEmpty()) throw new IllegalArgumentException("texts can't have an empty string: it has no tokens to embed");
            if (t.indexOf('\0') >= 0) throw new IllegalArgumentException("texts can't have a NUL character in them");
        }
        return List.copyOf(texts);
    }

    // ---- reranking ----

    /**
     * The most documents one reranking scores: Cohere's cap, so a client written for Cohere never meets this one. Fewer
     * than a server's embedding inputs, as each document is read with the query, so costs more than a text to embed.
     */
    public static final int MAX_RERANK_DOCUMENTS = 1000;

    /**
     * The longest query a reranking takes, in characters (UTF-16 units). It bounds the work done before the engine's
     * own check against the context, which needs the query tokenized first: a byte-level BPE vocab (Qwen3-Reranker's)
     * makes at most 3 tokens of a UTF-16 unit, so the engine tokenizes at most about 98k tokens of query. It isn't tied
     * to the context: a query is a question or a passage, read with every document, and this is about 8k tokens of
     * English, so with a context raised far past that a longer query that would fit is still refused, and is to be
     * shortened.
     */
    public static final int MAX_RERANK_QUERY = 32768;

    /**
     * A reranking's query, refused as a Fornax4j Server refuses its {@code query}.
     *
     * @throws IllegalArgumentException for a blank query (null too), one longer than {@link #MAX_RERANK_QUERY}, or one
     *         with a NUL in it
     */
    public static String rerankQuery(String query) {
        if (query == null || query.isBlank()) throw new IllegalArgumentException("query must be a non-empty string");
        if (query.length() > MAX_RERANK_QUERY)
            throw new IllegalArgumentException("query can be at most " + MAX_RERANK_QUERY + " characters");
        noNul(query, "query");
        return query;
    }

    /**
     * A reranking's documents, refused as a Fornax4j Server refuses its {@code documents}: an empty one is scored (its
     * pair with the query has tokens to read), a NUL would cut the engine's C string short.
     *
     * @throws IllegalArgumentException for no documents, more than {@link #MAX_RERANK_DOCUMENTS}, or one with a NUL in it
     */
    public static List<String> documents(List<String> documents) {
        if (documents.isEmpty()) throw new IllegalArgumentException("documents can't be empty");
        if (documents.size() > MAX_RERANK_DOCUMENTS)
            throw new IllegalArgumentException("documents can have at most " + MAX_RERANK_DOCUMENTS
                    + " items; split it into several requests");
        for (String d : documents) noNul(d, "documents");
        return List.copyOf(documents);
    }

    // ---- deciding ----

    /**
     * The longest instruction, input or system prompt a decision takes, in characters (UTF-16 units): as a reranking's
     * query ({@link #MAX_RERANK_QUERY}), it bounds the work done before the engine's own check against the context,
     * which needs the prompt tokenized first.
     */
    public static final int MAX_DECIDE_TEXT = 32768;

    /** The fewest and most labels a decision chooses among: the engine's own bounds. */
    public static final int MIN_DECIDE_LABELS = 2, MAX_DECIDE_LABELS = 64;

    /**
     * The longest label, in characters. The engine refuses one of more than 64 tokens once the model is loaded; this
     * refuses a label that could never fit before anything is sent, and bounds what is tokenized to find out.
     */
    public static final int MAX_DECIDE_LABEL = 256;

    /** The most requests one call decides: the engine's bound for one batch. */
    public static final int MAX_DECIDE_REQUESTS = 256;

    /**
     * A decision's instruction, refused as a Fornax4j Server refuses its {@code instruction}.
     *
     * @throws IllegalArgumentException for a blank instruction (null too), one longer than {@link #MAX_DECIDE_TEXT}, or
     *         one with a NUL in it
     */
    public static String decideInstruction(String instruction) { return decideText(instruction, "instruction"); }

    /**
     * A decision's input, refused as a Fornax4j Server refuses its {@code input}: blank, there is nothing to decide about.
     *
     * @throws IllegalArgumentException for a blank input (null too), one longer than {@link #MAX_DECIDE_TEXT}, or one
     *         with a NUL in it
     */
    public static String decideInput(String input) { return decideText(input, "input"); }

    /**
     * A decision's system prompt, refused as a Fornax4j Server refuses its {@code system}; null is none.
     *
     * @throws IllegalArgumentException for a blank one, one longer than {@link #MAX_DECIDE_TEXT}, or one with a NUL in it
     */
    public static String decideSystem(String system) { return system == null ? null : decideText(system, "system"); }

    private static String decideText(String text, String name) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException(name + " must be a non-empty string");
        if (text.length() > MAX_DECIDE_TEXT)
            throw new IllegalArgumentException(name + " can be at most " + MAX_DECIDE_TEXT + " characters");
        noNul(text, name);
        return text;
    }

    /**
     * A decision's labels, refused as a Fornax4j Server refuses its {@code labels}: two are the least a choice has, and
     * a label given twice would split its own probability.
     *
     * @throws IllegalArgumentException for fewer than {@link #MIN_DECIDE_LABELS} or more than {@link #MAX_DECIDE_LABELS},
     *         one given twice, or one that is blank (null too), longer than {@link #MAX_DECIDE_LABEL} or has a NUL in it
     */
    public static List<String> decideLabels(List<String> labels) {
        if (labels == null || labels.size() < MIN_DECIDE_LABELS || labels.size() > MAX_DECIDE_LABELS)
            throw new IllegalArgumentException("labels must be an array of " + MIN_DECIDE_LABELS + " to "
                    + MAX_DECIDE_LABELS + " strings");
        Set<String> seen = new java.util.HashSet<>();
        for (String l : labels) {
            if (l == null || l.isBlank()) throw new IllegalArgumentException("labels can't have an empty label");
            if (l.length() > MAX_DECIDE_LABEL)
                throw new IllegalArgumentException("a label can be at most " + MAX_DECIDE_LABEL + " characters");
            noNul(l, "labels");
            if (!seen.add(l)) throw new IllegalArgumentException("labels has " + l + " twice: each label is given once");
        }
        return List.copyOf(labels);
    }

    /**
     * How many requests one call decides, refused as a Fornax4j Server refuses its {@code inputs}.
     *
     * @throws IllegalArgumentException for none, or more than {@link #MAX_DECIDE_REQUESTS}
     */
    public static int decideCount(int n) {
        if (n < 1) throw new IllegalArgumentException("inputs can't be empty");
        if (n > MAX_DECIDE_REQUESTS)
            throw new IllegalArgumentException("inputs can have at most " + MAX_DECIDE_REQUESTS
                    + " items; split it into several requests");
        return n;
    }

    /**
     * A decision's request, checked as a server checks it, so that in-process and remote refuse it alike, before
     * anything is sent or loaded: the instruction, the input, the labels, the system prompt, then the images
     * ({@link #chatImages}).
     *
     * @throws IllegalArgumentException for the first value refused
     */
    public static DecideRequest decide(DecideRequest r) {
        decideInstruction(r.instruction());
        decideInput(r.input());
        decideLabels(r.labels());
        decideSystem(r.system());
        chatImages(r.images());
        return r;
    }

    /**
     * {@link #decide(DecideRequest)} for each request of a call on a model's handle, in-process or remote, so that each
     * side refuses it in the same order: a model without {@code DECIDE}, then the requests (their number first), then
     * images to a model without {@code VISION}.
     *
     * @param need the handle's own refusal of a trait its model lacks
     * @throws IllegalArgumentException for the first value refused
     */
    public static List<DecideRequest> decide(List<DecideRequest> requests, Consumer<Capability> need) {
        need.accept(Capability.DECIDE);
        decideCount(requests.size());
        for (DecideRequest r : requests) decide(r);
        if (requests.stream().anyMatch(r -> !r.images().isEmpty())) need.accept(Capability.VISION);
        return List.copyOf(requests);
    }

    /**
     * Audio to transcribe, refused before it is sent or resampled. A sample no sound has (NaN, infinite, or past 2^32,
     * the engines' own bound) is refused here: in-process the engine refuses it, while the client's 16-bit WAV would
     * clip it to a number the server transcribes.
     *
     * @throws IllegalArgumentException for no samples, one no sound has, or a rate outside {@link #MIN_SAMPLE_RATE} to
     *         {@link #MAX_SAMPLE_RATE}
     */
    public static void audio(float[] samples, int sampleRate) {
        if (samples.length == 0) throw new IllegalArgumentException("samples can't be empty");
        for (int i = 0; i < samples.length; i++)
            if (!(Math.abs(samples[i]) <= 0x1p32f))   // false of NaN
                throw new IllegalArgumentException("sample " + i + " of the audio is " + samples[i]
                        + ", which is no sound: samples are numbers, from -1 to 1");
        sampleRate(sampleRate);
    }

    /**
     * The rate of audio to transcribe, whole or live.
     *
     * @throws IllegalArgumentException for a rate outside {@link #MIN_SAMPLE_RATE} to {@link #MAX_SAMPLE_RATE}
     */
    public static int sampleRate(int sampleRate) {
        if (sampleRate < MIN_SAMPLE_RATE || sampleRate > MAX_SAMPLE_RATE)
            throw new IllegalArgumentException("sampleRate must be from " + MIN_SAMPLE_RATE + " to " + MAX_SAMPLE_RATE
                    + " Hz, not " + sampleRate);
        return sampleRate;
    }

    /**
     * The most characters a live transcription's vocabulary has, its terms together: it goes in Whisper's prompt, which
     * holds about 220 tokens, and earlier text shares it.
     */
    public static final int MAX_VOCABULARY = 500;

    /**
     * Words a live transcription is to spell as given, copied: none blank, none with a NUL (which would cut the
     * engine's C string short), and at most {@link #MAX_VOCABULARY} characters in all.
     *
     * @throws IllegalArgumentException for a term that is blank or has a NUL, or too many characters
     */
    public static List<String> vocabulary(List<String> vocabulary) {
        List<String> terms = List.copyOf(vocabulary);   // null terms refused too
        int length = 0;
        for (String t : terms) {
            if (t.isBlank()) throw new IllegalArgumentException("vocabulary can't have a blank term");
            noNul(t, "vocabulary");
            length += t.length();
        }
        if (length > MAX_VOCABULARY)
            throw new IllegalArgumentException("vocabulary can have at most " + MAX_VOCABULARY
                    + " characters in all, not " + length + ": keep the terms the audio is likely to have");
        return terms;
    }

    /**
     * The language to transcribe in, stripped, or null to detect it: blank is null, as a server's form field is.
     *
     * @throws IllegalArgumentException for one with a NUL in it, which would cut the engine's C string short
     */
    public static String language(String language) {
        if (language == null || language.isBlank()) return null;
        noNul(language, "language");
        return language.strip();
    }

    // ---- images ----

    /** The most images one request draws, as OpenAI's {@code n}. */
    public static final int MAX_IMAGES = 8;
    /** The most steps an image may take (Fornax's own setting; the models need 4 to 50). */
    public static final int MAX_STEPS = 100;
    /** The most pixels an image may have (4 megapixels: 2048 x 2048, or 4096 x 1024), the most the image models make well. */
    public static final int MAX_IMAGE_PIXELS = 2048 * 2048;
    /**
     * The longest image prompt, in characters (UTF-16 units), as OpenAI's for its image models. The image models encode
     * a prompt with a language model that takes it whole, and the engine builds an attention mask on the host whose size
     * grows with the square of the prompt's tokens: at no more than 3 tokens a character (one a UTF-8 byte), this keeps
     * that mask under about 550 MiB, where an unbounded prompt could ask for tens of gigabytes. fornax-sd's
     * {@code DiffusionModel} holds every prompt and negative prompt it gives the engine, a video's too, to this.
     */
    public static final int MAX_IMAGE_PROMPT = 4000;

    /**
     * An image request, checked as a server checks it: every check below, and its {@link #textEncoder} if it names one.
     *
     * @throws IllegalArgumentException for the first value refused
     */
    public static ImageRequest image(ImageRequest r) {
        imagePrompt(r.prompt());
        imageSize(r.width(), r.height());
        imageCount(r.n());
        if (r.steps() != null) steps(r.steps());
        if (r.cfgScale() != null) cfgScale(r.cfgScale());
        if (r.seed() != null) seed(r.seed());
        if (r.textEncoder() != null) textEncoder(r.textEncoder());
        return r;
    }

    /**
     * The longest text encoder name a request may give, in characters: a path, at most Linux's {@code PATH_MAX}, or a
     * reference, which is far shorter.
     */
    public static final int MAX_TEXT_ENCODER = 4096;

    /**
     * Another text encoder for an image model, as a request names it ({@code text_encoder}): a path or a reference, not
     * blank, at most {@link #MAX_TEXT_ENCODER} characters, with no control character in it (a NUL would cut a path short
     * where the engine takes it as a C string, and a line break would forge a line in the log that names it). Whether it
     * is on disk, and of the model's shape, is the model's to check.
     *
     * @throws IllegalArgumentException for a blank name, one too long, or one with a control character in it
     */
    public static String textEncoder(String textEncoder) {
        if (textEncoder.isBlank())
            throw new IllegalArgumentException("text_encoder must not be blank: leave it out for the model's own");
        if (textEncoder.length() > MAX_TEXT_ENCODER)
            throw new IllegalArgumentException("text_encoder can be at most " + MAX_TEXT_ENCODER + " characters");
        if (textEncoder.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("text_encoder has a control character in it");
        return textEncoder;
    }

    /**
     * A prompt to draw. The engine takes a C string, which a NUL would cut short.
     *
     * @throws IllegalArgumentException for a blank prompt, or one with a NUL in it
     */
    public static String prompt(String prompt) {
        if (prompt == null || prompt.isBlank()) throw new IllegalArgumentException("prompt is required");
        noNul(prompt, "prompt");
        return prompt;
    }

    /**
     * A prompt to draw: a {@link #prompt}, at most {@link #MAX_IMAGE_PROMPT} characters long.
     *
     * @throws IllegalArgumentException for a blank prompt, one with a NUL in it, or one too long
     */
    public static String imagePrompt(String prompt) {
        return imagePromptLength(prompt(prompt), "prompt");
    }

    /**
     * Text an image or video engine encodes whole, as a prompt or a negative prompt: at most {@link #MAX_IMAGE_PROMPT}
     * characters, whatever else it may be. {@code name} names it in the message.
     *
     * @throws IllegalArgumentException for text too long
     */
    public static String imagePromptLength(String text, String name) {
        if (text.length() > MAX_IMAGE_PROMPT)
            throw new IllegalArgumentException(name + " can be at most " + MAX_IMAGE_PROMPT + " characters");
        return text;
    }

    /**
     * An image's size: the diffusion models work in 16-pixel patches, and the pixels size the memory a run takes.
     *
     * @throws IllegalArgumentException for a side outside 64 to 4096 or not a multiple of 16, or more than
     *         {@link #MAX_IMAGE_PIXELS}
     */
    public static void imageSize(int width, int height) {
        if (width < 64 || height < 64 || width > 4096 || height > 4096 || width % 16 != 0 || height % 16 != 0)
            throw new IllegalArgumentException("size must be from 64 to 4096 a side, in multiples of 16");
        if ((long) width * height > MAX_IMAGE_PIXELS)
            throw new IllegalArgumentException("size can be at most " + MAX_IMAGE_PIXELS / (1 << 20)
                    + " megapixels (2048x2048, or 4096x1024)");
    }

    /** @throws IllegalArgumentException for fewer than 1 image or more than {@link #MAX_IMAGES} */
    public static void imageCount(long n) {
        if (n < 1) throw new IllegalArgumentException("n must be a whole number (1 or more)");
        if (n > MAX_IMAGES) throw new IllegalArgumentException("n can be at most " + MAX_IMAGES);
    }

    /** @throws IllegalArgumentException for fewer than 1 step or more than {@link #MAX_STEPS} */
    public static void steps(long steps) {
        if (steps < 1) throw new IllegalArgumentException("steps must be a whole number (1 or more)");
        if (steps > MAX_STEPS) throw new IllegalArgumentException("steps can be at most " + MAX_STEPS);
    }

    /**
     * An infinite scale is refused too: JSON has no infinity, so a client would send it as null, which a server takes as
     * the model's own, while in-process it would reach the engine.
     *
     * @throws IllegalArgumentException for a negative scale, NaN, or an infinite one
     */
    public static void cfgScale(double cfg) {
        if (!(cfg >= 0)) throw new IllegalArgumentException("cfg_scale must be 0 or more");
        if (Double.isInfinite(cfg)) throw new IllegalArgumentException("cfg_scale must be finite");
    }

    /**
     * A seed as a server takes it (its JSON seed is a whole number, 0 or more), so that a negative one isn't drawn
     * in-process when a server would refuse it.
     *
     * @throws IllegalArgumentException for a negative seed
     */
    public static void seed(long seed) {
        if (seed < 0) throw new IllegalArgumentException("seed must be a whole number (0 or more)");
    }

    // ---- image edits ----

    /**
     * The largest image to edit, in bytes: OpenAI's own limit for an image to edit, so a client written for OpenAI never
     * meets a Fornax4j Server's first.
     */
    public static final int MAX_EDIT_IMAGE_BYTES = 50 << 20;

    /**
     * The most pixels an image to edit may have: 16 megapixels (4096 x 4096), read from its header before it is decoded,
     * as the bytes don't bound it: a PNG of one colour is a few KB at any size. Past {@link #MAX_IMAGE_PIXELS} it is
     * scaled down to that before the engine encodes it, as the models make nothing larger.
     */
    public static final long MAX_EDIT_IMAGE_PIXELS = 4096L * 4096;

    /**
     * An image edit's request, checked as a server checks it: the prompt first, as a server checks it before it reads any
     * image; then each image, at least one; then the rest as {@link #image} checks a draw's, a size of 0 by 0 (the first
     * image's) aside. How many images the model takes is the model's to check.
     *
     * @throws IllegalArgumentException for the first value refused
     */
    public static ImageEditRequest imageEdit(ImageEditRequest r) {
        imagePrompt(r.prompt());
        if (r.images().isEmpty()) throw new IllegalArgumentException("image is required: the image to edit");
        for (Image i : r.images()) {
            editImageBytes("image", i.png().length);
            Image header;
            try { header = Image.of(i.png()); }
            catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("an image must be a PNG's bytes (Image.of reads one)");
            }
            editImagePixels("image", header.width(), header.height());
        }
        if (r.width() != 0 || r.height() != 0) imageSize(r.width(), r.height());
        imageCount(r.n());
        if (r.steps() != null) steps(r.steps());
        if (r.cfgScale() != null) cfgScale(r.cfgScale());
        if (r.seed() != null) seed(r.seed());
        if (r.textEncoder() != null) textEncoder(r.textEncoder());
        return r;
    }

    /**
     * An image file to edit of this many bytes, named {@code name} in the message.
     *
     * @throws IllegalArgumentException for more than {@link #MAX_EDIT_IMAGE_BYTES}
     */
    public static void editImageBytes(String name, long bytes) { imageBytes(name, bytes, "an image to edit"); }

    /**
     * An image of this many bytes, named {@code name} in the message and {@code what} ("an image to edit") in its limit:
     * the one byte limit of the images a request sends to be read, edited or searched.
     *
     * @throws IllegalArgumentException for more than {@link #MAX_EDIT_IMAGE_BYTES}
     */
    private static void imageBytes(String name, long bytes, String what) {
        if (bytes > MAX_EDIT_IMAGE_BYTES)
            throw new IllegalArgumentException(name + " is " + bytes + " bytes; " + what + " can be at most "
                    + MAX_EDIT_IMAGE_BYTES / (1 << 20) + " MB");
    }

    /**
     * An image to edit of this size, as its header gives it, named {@code name} in the message.
     *
     * @throws IllegalArgumentException for more than {@link #MAX_EDIT_IMAGE_PIXELS}
     */
    public static void editImagePixels(String name, int width, int height) {
        imagePixels(name, width, height, "an image to edit");
    }

    /**
     * An image of this size, as its header gives it, named as {@link #imageBytes} names it: the one pixel limit of the
     * images a request sends, as the bytes don't bound it.
     *
     * @throws IllegalArgumentException for more than {@link #MAX_EDIT_IMAGE_PIXELS}
     */
    private static void imagePixels(String name, int width, int height, String what) {
        if ((long) width * height > MAX_EDIT_IMAGE_PIXELS)
            throw new IllegalArgumentException(name + " is " + width + "x" + height + "; " + what + " can have at most "
                    + MAX_EDIT_IMAGE_PIXELS / 1_000_000 + " megapixels (4096x4096): scale it down first");
    }

    // ---- detection ----

    /**
     * The most labels one detection looks for. Grounding DINO runs once for each, with the image prepared once, so a
     * request's work grows with them: 64 is more than a scene has kinds of things worth naming, and a list longer than
     * that is a vocabulary to split over several requests.
     */
    public static final int MAX_DETECT_LABELS = 64;

    /**
     * The longest label, in characters: a bound on the text tokenized before the model's own check, as a label is a word
     * or a short phrase, and Grounding DINO's text encoder reads at most 256 tokens of a prompt anyway.
     */
    public static final int MAX_DETECT_LABEL = 256;

    /** What an image to detect in is called in a limit's message, as {@link #editImageBytes}' is "an image to edit". */
    private static final String DETECT_IMAGE = "an image to detect in";

    /**
     * A detection's request, checked as a server checks it: the labels first, as they cost nothing to check; then the
     * image, by its bytes and the size its header gives, before it is decoded ({@link #detectImage}); then the
     * threshold, the cap and the overlap. What the model takes (labels or none, a threshold or none) and what its
     * tokenizer can't read of a label are the model's to check.
     *
     * @throws IllegalArgumentException for the first value refused
     */
    public static DetectRequest detect(DetectRequest r) {
        detectLabels(r.labels());
        detectImage(r.image());
        if (r.threshold() != null) share(r.threshold(), "threshold");
        if (r.maxDetections() != null && r.maxDetections() < 1)
            throw new IllegalArgumentException("max_detections must be a whole number (1 or more)");
        if (r.nmsIou() != null) share(r.nmsIou(), "nms_iou");
        return r;
    }

    /**
     * The labels a detection looks for, as a server refuses its {@code labels}: a NUL would cut the tokenizer's text
     * short, and a blank label names nothing to find. None is a request too, for a model that names what it finds
     * itself (Florence-2): whether the model takes labels, or needs them, is checked where the model is
     * known (fornax-onnx's provider, in-process or on a server), before it is loaded.
     *
     * @throws IllegalArgumentException for more than {@link #MAX_DETECT_LABELS}, or one that is blank, longer than
     *         {@link #MAX_DETECT_LABEL} or has a NUL in it
     */
    public static List<String> detectLabels(List<String> labels) {
        if (labels.size() > MAX_DETECT_LABELS)
            throw new IllegalArgumentException("labels can have at most " + MAX_DETECT_LABELS
                    + " items; split it into several requests");
        for (String l : labels) {
            if (l.isBlank()) throw new IllegalArgumentException("labels can't have a blank label: it names nothing to find");
            if (l.length() > MAX_DETECT_LABEL)
                throw new IllegalArgumentException("labels can have at most " + MAX_DETECT_LABEL + " characters each");
            noNul(l, "labels");
        }
        return List.copyOf(labels);
    }

    /**
     * An image to detect in, as a server checks its {@code image}: a PNG or a JPEG by its first bytes, under the byte
     * and pixel limits of an image to edit, the size read from its header (a PNG's IHDR, a JPEG's frame header) before
     * anything decodes it, as a small file can be a vast image. A JPEG's EXIF orientation turns it a quarter at most,
     * which leaves its pixels as many. WebP is refused here as a server's image edits refuse it: the JDK reads none.
     *
     * @throws IllegalArgumentException for another type, more than {@link #MAX_EDIT_IMAGE_BYTES}, a header that doesn't
     *         read, or more than {@link #MAX_EDIT_IMAGE_PIXELS}
     */
    public static void detectImage(byte[] image) {
        imageBytes("image", image.length, DETECT_IMAGE);
        int[] size = pngSize(image);
        if (size == null) size = jpegSize(image);
        if (size == null) {
            boolean webp = image.length >= 12 && new String(image, 0, 4, StandardCharsets.ISO_8859_1).equals("RIFF")
                    && new String(image, 8, 4, StandardCharsets.ISO_8859_1).equals("WEBP");
            throw new IllegalArgumentException("image must be a PNG or JPEG file" + (webp ? ", not WebP, which isn't read"
                    + " here yet: convert it first, e.g. ffmpeg -i in.webp in.png" : ", whose header gives its size"));
        }
        imagePixels("image", size[0], size[1], DETECT_IMAGE);
    }

    /** A PNG's width and height from its header ({@link Image#of}), or null for bytes that aren't a PNG's. */
    private static int[] pngSize(byte[] b) {
        try {
            Image i = Image.of(b);
            return new int[] {i.width(), i.height()};
        } catch (IllegalArgumentException notAPng) { return null; }
    }

    /**
     * A JPEG's width and height from its frame header (a SOF marker, which comes before the scan), or null for bytes that
     * aren't a JPEG's or whose markers end before one: the markers are walked as {@code ExifOrientation} walks them.
     */
    private static int[] jpegSize(byte[] b) {
        if (b.length < 4 || (b[0] & 255) != 0xFF || (b[1] & 255) != 0xD8) return null;
        for (int at = 2; at + 4 <= b.length && (b[at] & 255) == 0xFF; ) {
            int marker = b[at + 1] & 255;
            if (marker == 0xFF) { at++; continue; }   // a fill byte
            if (marker == 0x01 || marker >= 0xD0 && marker <= 0xD7) { at += 2; continue; }   // no length
            int length = (b[at + 2] & 255) << 8 | b[at + 3] & 255;
            if (marker == 0xDA || length < 2) return null;   // the scan, with no frame header before it
            // SOF0 to SOF15, but DHT (C4), JPG (C8) and DAC (CC), which share the range: precision, height, width
            if (marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                if (at + 9 > b.length) return null;
                int height = (b[at + 5] & 255) << 8 | b[at + 6] & 255, width = (b[at + 7] & 255) << 8 | b[at + 8] & 255;
                return width > 0 && height > 0 ? new int[] {width, height} : null;
            }
            at += 2 + length;
        }
        return null;
    }

    /**
     * A share, as {@code threshold} and {@code nms_iou} are: above 0 (a threshold of 0 keeps every one of the model's
     * 900 queries, an overlap of 0 merges any two boxes that touch) and at most 1.
     *
     * @throws IllegalArgumentException for one outside that, NaN among them
     */
    private static void share(float v, String name) {
        if (!(v > 0 && v <= 1)) throw new IllegalArgumentException(name + " must be a number above 0 and at most 1");
    }

    // ---- video ----

    /** A video's sides, the draft's: from this to {@link #MAX_VIDEO_SIDE}, in multiples of 16. */
    public static final int MIN_VIDEO_SIDE = 128, MAX_VIDEO_SIDE = 1536;
    /** The fewest frames a clip has: LTX's latent is the first frame and then packs of 8, so 8n + 1 of them. */
    public static final int MIN_VIDEO_FRAMES = 9;
    /**
     * The most frames a clip has: Endless Country's 13 s clips (313 frames at 24 fps), the longest Fornax4j has rendered
     * and checked. LTX itself sets no limit; past this, how a clip turns out is untried.
     */
    public static final int MAX_VIDEO_FRAMES = 313;
    /**
     * The most a clip's draft may take as width x height x frames: the largest draft at Studio's default length,
     * 1536x1536 at 49 frames (672x448 reaches {@link #MAX_VIDEO_FRAMES} under it). Every frame is held whole, at the
     * clip's size (twice the draft's for two-stage), before the mp4 is made, and the engine's work grows with it too,
     * while a set's memory in the pool's budget is measured at the default clip: this keeps a request from taking far
     * more than that.
     */
    public static final long MAX_VIDEO_VOLUME = 1536L * 1536 * 49;
    /** The highest frame rate a clip may ask for. */
    public static final int MAX_VIDEO_FPS = 60;
    /** A first or end frame's shortest side: below it a picture has too little in it for a clip. */
    public static final int MIN_FIRST_FRAME_SIDE = 64;
    /**
     * How many times longer than the other a first or end frame's longer side may be: past it, most of what is in the
     * picture would be cut off, whatever the clip's shape.
     */
    public static final double MAX_FIRST_FRAME_RATIO = 2.4;

    /** How a refusal names a clip's first frame ({@link #keyframeSize}). */
    public static final String FIRST_FRAME = "the first frame";
    /** How a refusal names a clip's end frame, its last ({@link #keyframeSize}). */
    public static final String END_FRAME = "the end frame";

    /**
     * A video request, checked as a server checks it: its prompt as an image's ({@link #imagePrompt}), its size, frames
     * and rate, steps, cfg scale and seed as an image's, and its first and end frames, if any, each as a
     * {@link #keyframe}. How a set takes the cfg scale is the set's to check.
     *
     * @throws IllegalArgumentException for the first value refused
     */
    public static VideoRequest video(VideoRequest r) {
        imagePrompt(r.prompt());
        videoSize(r.width(), r.height());
        videoFrames(r.frames());
        videoVolume(r.width(), r.height(), r.frames());
        videoFps(r.fps());
        if (r.steps() != null) steps(r.steps());
        if (r.cfgScale() != null) cfgScale(r.cfgScale());
        if (r.seed() != null) seed(r.seed());
        if (r.image() != null) keyframe("image", FIRST_FRAME, r.image());
        if (r.endImage() != null) keyframe("endImage", END_FRAME, r.endImage());
        return r;
    }

    /**
     * A picture a clip's frame is pinned to, checked as an image to edit is (a PNG, its bytes and pixels), then by its
     * shape ({@link #keyframeSize}). The first and end frames are checked alike: the engine fits each to the clip the
     * same way. {@code name} is the field's, {@code frame} the frame's as a refusal of its shape names it.
     *
     * @throws IllegalArgumentException for one that isn't a PNG, is too large, or is of a shape no clip is made from
     */
    public static void keyframe(String name, String frame, Image image) {
        editImageBytes(name, image.png().length);
        Image header;
        try { header = Image.of(image.png()); }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(name + " must be a PNG's bytes (Image.of reads one)");
        }
        editImagePixels(name, header.width(), header.height());
        keyframeSize(frame, header.width(), header.height());
    }

    /** @throws IllegalArgumentException for a side that isn't a multiple of 16 from 128 to 1536 */
    public static void videoSize(int width, int height) {
        if (width % 16 != 0 || height % 16 != 0 || width < MIN_VIDEO_SIDE || height < MIN_VIDEO_SIDE
                || width > MAX_VIDEO_SIDE || height > MAX_VIDEO_SIDE)
            throw new IllegalArgumentException("width and height are multiples of 16, from " + MIN_VIDEO_SIDE + " to "
                    + MAX_VIDEO_SIDE);
    }

    /** @throws IllegalArgumentException for frames that aren't 8n + 1, from 9 to {@link #MAX_VIDEO_FRAMES} */
    public static void videoFrames(int frames) {
        if (frames < MIN_VIDEO_FRAMES || frames > MAX_VIDEO_FRAMES || frames % 8 != 1)
            throw new IllegalArgumentException("frames are 8n + 1, from " + MIN_VIDEO_FRAMES + " to " + MAX_VIDEO_FRAMES);
    }

    /** @throws IllegalArgumentException for a draft whose width x height x frames is past {@link #MAX_VIDEO_VOLUME} */
    public static void videoVolume(int width, int height, int frames) {
        if ((long) width * height * frames > MAX_VIDEO_VOLUME)
            throw new IllegalArgumentException("a clip of " + width + "x" + height + " and " + frames + " frames is too "
                    + "large: width x height x frames is at most " + MAX_VIDEO_VOLUME + " (" + MAX_VIDEO_SIDE + "x"
                    + MAX_VIDEO_SIDE + " at 49 frames). Make it smaller or shorter");
    }

    /** @throws IllegalArgumentException for a rate outside 1 to {@link #MAX_VIDEO_FPS} */
    public static void videoFps(int fps) {
        if (fps < 1 || fps > MAX_VIDEO_FPS) throw new IllegalArgumentException("fps is from 1 to " + MAX_VIDEO_FPS);
    }

    /**
     * A first frame's shape ({@link #keyframeSize} of {@link #FIRST_FRAME}).
     *
     * @throws IllegalArgumentException for a side under {@link #MIN_FIRST_FRAME_SIDE}, or a longer side more than
     *         {@link #MAX_FIRST_FRAME_RATIO} times the other
     */
    public static void firstFrameSize(int width, int height) { keyframeSize(FIRST_FRAME, width, height); }

    /**
     * A keyframe's shape, as it is seen (a photo turned upright first): it is cropped about its centre to the clip's
     * shape, so a sliver of a picture would leave nothing. {@code frame} names it in the refusal
     * ({@link #FIRST_FRAME}, {@link #END_FRAME}).
     *
     * @throws IllegalArgumentException for a side under {@link #MIN_FIRST_FRAME_SIDE}, or a longer side more than
     *         {@link #MAX_FIRST_FRAME_RATIO} times the other
     */
    public static void keyframeSize(String frame, int width, int height) {
        if (Math.min(width, height) < MIN_FIRST_FRAME_SIDE)
            throw new IllegalArgumentException(frame + " is too small: " + width + "x" + height
                    + ", and each side is at least " + MIN_FIRST_FRAME_SIDE);
        if (Math.max(width, height) > MAX_FIRST_FRAME_RATIO * Math.min(width, height))
            throw new IllegalArgumentException(frame + " is too long for its width: " + width + "x" + height
                    + ", and the longer side is at most " + MAX_FIRST_FRAME_RATIO + " times the other. Crop it first");
    }

    // ---- speech ----

    /** The most characters one request speaks, as OpenAI's: speech is one request's text, not a book's. */
    public static final int MAX_SPEECH_INPUT = 4096;
    /** The speeds a speech may be asked for, as OpenAI's; 0 (the Java API's "not asked") is the model's own pace. */
    public static final float MIN_SPEED = 0.25f, MAX_SPEED = 4f;
    /** OpenAI's voice names, which its clients send by default: each gets the model's own default voice. */
    public static final Set<String> OPENAI_VOICES = Set.of("alloy", "ash", "ballad", "coral", "echo", "fable", "nova",
            "onyx", "sage", "shimmer", "verse", "marin", "cedar");

    /**
     * Text to speak, under the name its caller gives it ({@code text} in Java, a server's {@code input}).
     *
     * @throws IllegalArgumentException for blank text, more than {@link #MAX_SPEECH_INPUT} characters (code points), or
     *         a NUL in it
     */
    public static String speechText(String text, String name) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException(name + " is required");
        if (text.codePointCount(0, text.length()) > MAX_SPEECH_INPUT)
            throw new IllegalArgumentException(name + " can be at most " + MAX_SPEECH_INPUT + " characters; split longer text");
        noNul(text, name);
        return text;
    }

    /** The sample rates speech can be asked for in: telephony's 8 kHz up to 48 kHz, a browser's audio context's. */
    public static final int MIN_SPEECH_RATE = 8000, MAX_SPEECH_RATE = 48000;

    /** @throws IllegalArgumentException for a rate outside {@link #MIN_SPEECH_RATE} to {@link #MAX_SPEECH_RATE}, other than 0 */
    public static int speechRate(int rate) {
        if (rate != 0 && (rate < MIN_SPEECH_RATE || rate > MAX_SPEECH_RATE))
            throw new IllegalArgumentException("sample_rate must be from " + MIN_SPEECH_RATE + " to " + MAX_SPEECH_RATE);
        return rate;
    }

    /** @throws IllegalArgumentException for a speed outside {@link #MIN_SPEED} to {@link #MAX_SPEED}, other than 0 */
    public static float speed(float speed) {
        if (speed != 0 && !(speed >= MIN_SPEED && speed <= MAX_SPEED))
            throw new IllegalArgumentException("speed must be from 0.25 to 4");
        return speed;
    }

    /**
     * A voice as a request names it, checked before anything is looked up or loaded: fornax-tts reads {@code @<path>} as
     * a clip on this machine to speak like, which a caller (a server's client above all) has no business naming.
     *
     * @throws IllegalArgumentException for one with a NUL in it, or one that starts with {@code @}
     */
    public static String voice(String voice) {
        if (voice == null) return null;
        noNul(voice, "voice");
        if (voice.startsWith("@")) throw new IllegalArgumentException("voice must be the name of a voice, not a file");
        return voice;
    }

    /**
     * The voice to give the engine, once the model is loaded and its voices known: the model's own by that name, its
     * first for none or one of {@link #OPENAI_VOICES}, null if it has none. Nothing else gets through
     * ({@link #voice(String)}), not even a voice of the model's own that is named like a file.
     *
     * @throws IllegalArgumentException for a voice the model hasn't, naming those it has
     */
    public static String voice(String model, List<String> voices, String voice) {
        boolean byDefault = voice == null || OPENAI_VOICES.contains(voice.toLowerCase(Locale.ROOT)) && !voices.contains(voice);
        if (voices.isEmpty()) {
            if (!byDefault) throw new IllegalArgumentException(model + " has no voices: leave voice out");
            return null;
        }
        String v = byDefault ? voices.get(0) : voice;
        if (!voices.contains(v))
            throw new IllegalArgumentException(model + " has no voice " + v + "; its voices: " + String.join(", ", voices));
        return voice(v);
    }

    // ---- songs ----

    /**
     * The longest song a request asks for, in seconds: 10 minutes, acestep.cpp's own limit. The song providers size a
     * set's working memory for a song this long.
     */
    public static final int MAX_SONG_SECONDS = 600;

    /**
     * The most lyrics a song takes, in characters ({@link String#length}: UTF-16 units): a long song's words several
     * times over. The ACE-Step provider sizes its lyric encoder's working memory for lyrics this long.
     */
    public static final int MAX_LYRICS = 8192;

    /**
     * The longest style a song takes, in characters ({@link String#length}: UTF-16 units): a style several paragraphs
     * long. The song providers' working memory is sized for every text that feeds an encoder: ACE-Step's text encoder
     * (Qwen3-Embedding: 1024 wide, a 3072-wide feed-forward) takes the caption whole, and its tokenizer, byte-level BPE,
     * makes at most 3 tokens of a UTF-16 unit, so at most 6144 tokens and the template around them, a few hundred MiB of
     * the encoder's working memory. YuE2 puts the style in its LM's prompt, inside the LM's 24576-token context.
     */
    public static final int MAX_SONG_PROMPT = 2048;

    /** The largest song seed: yue2.cpp seeds its noise with 32 bits of it, so a larger one would make another's song. */
    public static final long MAX_SONG_SEED = 0xffff_ffffL;

    /**
     * A song request, checked as a server checks it: the prompt ({@link #songPrompt}), the lyrics ({@link #lyrics}), and
     * the length, seed and steps, each named as the server's field ({@code duration}, {@code seed}, {@code steps}).
     *
     * @throws IllegalArgumentException for the first value refused
     */
    public static SongRequest song(SongRequest r) {
        songPrompt(r.prompt());
        lyrics(r.lyrics());
        songSeconds(r.seconds());
        if (r.seed() != null) {
            seed(r.seed());
            if (r.seed() > MAX_SONG_SEED) throw new IllegalArgumentException("seed can be at most " + MAX_SONG_SEED);
        }
        if (r.steps() != null) steps(r.steps());
        return r;
    }

    /**
     * A song's style: a {@link #prompt}, at most {@link #MAX_SONG_PROMPT} characters long.
     *
     * @throws IllegalArgumentException {@link #prompt}'s, or "prompt can be at most 2048 characters"
     */
    public static String songPrompt(String prompt) {
        prompt(prompt);
        if (prompt.length() > MAX_SONG_PROMPT)
            throw new IllegalArgumentException("prompt can be at most " + MAX_SONG_PROMPT + " characters");
        return prompt;
    }

    /**
     * A song's lyrics, refused as the prompt is; null, the set's own, is taken.
     *
     * @throws IllegalArgumentException "lyrics can be at most 8192 characters", or "lyrics has a NUL character in it"
     */
    public static String lyrics(String lyrics) {
        if (lyrics == null) return null;
        if (lyrics.length() > MAX_LYRICS)
            throw new IllegalArgumentException("lyrics can be at most " + MAX_LYRICS + " characters");
        noNul(lyrics, "lyrics");
        return lyrics;
    }

    /**
     * A song's length in seconds, named as the server's field, {@code duration}.
     *
     * @throws IllegalArgumentException for a length outside 1 to {@link #MAX_SONG_SECONDS}
     */
    public static int songSeconds(long seconds) {
        if (seconds < 1) throw new IllegalArgumentException("duration must be a whole number (1 or more)");
        if (seconds > MAX_SONG_SECONDS) throw new IllegalArgumentException("duration can be at most " + MAX_SONG_SECONDS);
        return (int) seconds;
    }

    /** A seed for a song that asks for none: from 0 to {@link #MAX_SONG_SEED}, as a server picks one. */
    public static long randomSongSeed() { return ThreadLocalRandom.current().nextLong(MAX_SONG_SEED + 1); }

    // ---- stems ----

    /**
     * The longest song separated into stems, in seconds: 15 minutes. A song's stems are held whole (as floats: a
     * 15-minute stereo song's four are about 1.3 GB at 44.1 kHz) until they are handed back, and a server's are sent as
     * base64 WAVs over 5 times the 16-bit input's size, so the bound is on what a request makes, not only what it sends.
     * A longer one is split first.
     */
    public static final int MAX_STEMS_SECONDS = 15 * 60;

    /**
     * The most frames (samples a side) separated into stems: {@link #MAX_STEMS_SECONDS} at 48 kHz. The stems come back
     * at the song's rate, so what a song makes grows with its frames, not its seconds: a song above 48 kHz is bounded as
     * one at 48 kHz is, by its frames.
     */
    public static final long MAX_STEMS_FRAMES = MAX_STEMS_SECONDS * 48_000L;

    /**
     * A song to separate into stems, refused before it is sent or loaded: a rate outside {@link #MIN_SAMPLE_RATE} to
     * {@link #MAX_SAMPLE_RATE} (as a Fornax4j Server refuses its {@code file}'s), no samples, one no sound has (as for
     * {@link #audio}), or past {@link #MAX_STEMS_SECONDS} or {@link #MAX_STEMS_FRAMES}.
     *
     * @throws IllegalArgumentException for the first refused
     */
    public static Track stems(Track song) {
        if (song.sampleRate() < MIN_SAMPLE_RATE || song.sampleRate() > MAX_SAMPLE_RATE)
            throw new IllegalArgumentException("sampleRate must be from " + MIN_SAMPLE_RATE + " to " + MAX_SAMPLE_RATE
                    + " Hz, not " + song.sampleRate());
        stemsLength(song.left().length, song.sampleRate());
        for (float[] side : List.of(song.left(), song.right()))
            for (int i = 0; i < side.length; i++)
                if (!(Math.abs(side[i]) <= 0x1p32f))   // false of NaN
                    throw new IllegalArgumentException("sample " + i + " of the song is " + side[i]
                            + ", which is no sound: samples are numbers, from -1 to 1");
        return song;
    }

    /**
     * A song of this many frames at this rate to separate into stems: as a Fornax4j Server checks its {@code file}.
     *
     * @throws IllegalArgumentException for none, longer than {@link #MAX_STEMS_SECONDS}, or more frames than
     *         {@link #MAX_STEMS_FRAMES}, naming the limit
     */
    public static void stemsLength(long frames, int rate) {
        if (frames == 0) throw new IllegalArgumentException("the song has no samples to separate");
        double seconds = (double) frames / rate;
        if (seconds > MAX_STEMS_SECONDS)
            throw new IllegalArgumentException(String.format(Locale.ROOT, "the song is %.1f minutes long; stems are "
                    + "separated from at most %d minutes of audio: split it first", seconds / 60, MAX_STEMS_SECONDS / 60));
        if (frames > MAX_STEMS_FRAMES)
            throw new IllegalArgumentException(String.format(Locale.ROOT, "the song has %d samples a side; stems are "
                    + "separated from at most %d (%d minutes at 48 kHz): split it, or resample it to 48 kHz first", frames,
                    MAX_STEMS_FRAMES, MAX_STEMS_SECONDS / 60));
    }

    // ---- context sizes ----

    /**
     * The most context sizes one estimate asks about ({@code Fornax.estimate}, a server's
     * {@code GET /v1/models/{id}/estimate}): a picker's few choices, not a sweep, as each is a KV cache sized.
     */
    public static final int MAX_CONTEXT_ESTIMATES = 16;

    /**
     * A context size asked for by a load, a pin or an estimate, checked as a server checks its {@code context_length}.
     *
     * @throws IllegalArgumentException for a size below 1
     */
    public static int contextLength(long tokens) {
        if (tokens < 1) throw new IllegalArgumentException("context_length must be a whole number (1 or more)");
        if (tokens > Integer.MAX_VALUE)
            throw new IllegalArgumentException("context_length can be at most " + Integer.MAX_VALUE);
        return (int) tokens;
    }

    /**
     * The sizes an estimate asks about, each checked ({@link #contextLength}).
     *
     * @throws IllegalArgumentException for none, more than {@link #MAX_CONTEXT_ESTIMATES}, or a size below 1
     */
    public static List<Integer> contextLengths(List<? extends Number> tokens) {
        if (tokens.isEmpty())
            throw new IllegalArgumentException("context_length is required: at least one size to estimate");
        if (tokens.size() > MAX_CONTEXT_ESTIMATES)
            throw new IllegalArgumentException("context_length can be given at most " + MAX_CONTEXT_ESTIMATES + " times");
        List<Integer> out = new ArrayList<>();
        for (Number n : tokens) out.add(contextLength(n.longValue()));
        return List.copyOf(out);
    }

    private static void noNul(String text, String name) {
        if (text.indexOf('\0') >= 0) throw new IllegalArgumentException(name + " has a NUL character in it");
    }
}
