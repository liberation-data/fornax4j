package org.liberationdata.fornax.server;

import org.liberationdata.fornax.api.internal.Requests;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A {@code POST /v1/chat/completions} body, checked, and turned into the request {@code LlamaModel.chatJson} takes:
 * the same messages and tools (llama.cpp parses them as llama-server does), with OpenAI's {@code response_format},
 * {@code max_completion_tokens}, a {@code tool_choice} naming one function, {@code chat_template_kwargs} (passed to
 * the template, and its {@code enable_thinking} mapped to what the engine calls it) and {@code reasoning_effort} ("none"
 * or "minimal" turning thinking off when the request has no enable_thinking of its own), and OpenAI's
 * {@code frequency_penalty}, {@code presence_penalty} and {@code logit_bias} for llama.cpp's sampler, and its
 * {@code logprobs} and {@code top_logprobs} ({@link #topLogprobs}). {@code stop} sequences are applied by the server
 * ({@link Stops}).
 * A streamed request asks the engine for its reasoning as it comes too ({@code stream_reasoning}), to stream as
 * {@code reasoning_content} deltas, and for its tool calls as they are written ({@code stream_tool_calls}), to stream
 * as {@code tool_calls} deltas ({@link StreamedCalls}).
 *
 * @param model        the model asked for
 * @param engineJson   the request for chatJson
 * @param stream       whether to stream the reply as server-sent events
 * @param includeUsage {@code stream_options.include_usage}: a last chunk with the token counts
 * @param stops        the stop sequences, possibly none
 * @param images       whether a message has an image (the model must take them)
 * @param tools        whether the model may call tools: some given, and a tool_choice other than "none" (the model must
 *                     list {@code tools}, or they are refused rather than dropped)
 * @param logprobs     {@code logprobs: true}: the reply's tokens with their log-probabilities ({@link Logprobs})
 */
record ChatRequest(String model, String engineJson, boolean stream, boolean includeUsage, List<String> stops, boolean images,
                   boolean tools, boolean logprobs) {

    /** Message content part types the engine reads. */
    private static final Set<String> PARTS = Set.of("text", "image_url");
    /**
     * OpenAI's reasoning_effort values; a template that takes it (gpt-oss: low, medium, high) gets it as a variable.
     * "none" and "minimal" also turn thinking off, where the request doesn't say itself with enable_thinking
     * ({@link org.liberationdata.fornax.llama.ChatThinking}).
     */
    private static final Set<String> EFFORTS = new java.util.TreeSet<>(Set.of("none", "minimal", "low", "medium", "high"));
    /**
     * The most pixels a request's images may have in all (8192 x 8192): the engine decodes each to RGB before scaling it
     * down, and a small compressed image can say it is enormous. fornax-api's, so that in-process and remote refuse
     * the same images.
     */
    static final long MAX_PIXELS = Requests.MAX_CHAT_PIXELS;

    /**
     * OpenAI's chat parameters the engine doesn't do yet, refused when a request asks for them rather than ignored, as
     * a client would otherwise take a reply made without them for one made with them (#393). Their values that ask for
     * nothing pass, as SDKs send them by default: {@code modalities: ["text"]}, a null {@code audio}.
     */
    static void refuseWhatIsNotDone(Map<String, Object> body) {
        Object modalities = body.get("modalities");
        if (modalities != null && !List.of("text").equals(modalities))
            throw ApiError.badRequest("modalities must be [\"text\"]: a chat reply is text (speech is /v1/audio/speech)", "modalities");
        if (body.get("audio") != null)
            throw ApiError.badRequest("a chat reply is text: for speech, /v1/audio/speech", "audio");
    }

    /**
     * OpenAI's {@code logprobs} and {@code top_logprobs}: the alternatives to list for each token, 0 to 20, or -1 for no
     * logprobs. Without {@code logprobs: true}, a {@code top_logprobs} of 0 asks for nothing and passes, as SDKs may send
     * it by default (#393); one above 0 is refused, as OpenAI refuses it: the client expects alternatives, and would read
     * none as the model having had none to give. The number is checked as fornax-api checks its own
     * ({@link Requests#topLogprobs}).
     */
    static int topLogprobs(Map<String, Object> body) {
        Object on = body.get("logprobs");
        if (on != null && !(on instanceof Boolean)) throw ApiError.badRequest("logprobs must be true or false", "logprobs");
        Object top = body.get("top_logprobs");
        if (top == null) return Boolean.TRUE.equals(on) ? 0 : -1;
        int n;
        try { n = Requests.topLogprobs(top); }
        catch (IllegalArgumentException e) { throw ApiError.badRequest(e.getMessage(), "top_logprobs"); }
        if (Boolean.TRUE.equals(on)) return n;
        if (n == 0) return -1;
        throw ApiError.badRequest("top_logprobs needs logprobs: true", "top_logprobs");
    }

    /** {@code body} as a request for chatJson; {@code defaultModel} (or null) when it names none. */
    static ChatRequest of(Map<String, Object> body, String defaultModel) {
        String model = model(body, defaultModel);
        List<Object> messages = Json.list(body.get("messages"));
        if (messages == null || messages.isEmpty()) throw ApiError.badRequest("messages must be a non-empty array", "messages");
        long[] pixels = {0};
        for (Object m : messages) {
            Map<String, Object> msg = Json.map(m);
            if (msg == null || !(msg.get("role") instanceof String)) throw ApiError.badRequest("each message needs a role", "messages");
            images(msg, pixels);
        }
        boolean images = pixels[0] > 0;
        Object n = body.get("n");
        if (n != null && !(n instanceof Long l && l == 1)) throw ApiError.badRequest("n must be 1: Fornax makes one choice a request", "n");
        refuseWhatIsNotDone(body);

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("messages", messages);
        Requests.ToolsChosen chosen;
        try { chosen = Requests.toolChoice(body.get("tool_choice"), Json.list(body.get("tools"))); }
        catch (IllegalArgumentException e) { throw ApiError.badRequest(e.getMessage(), "tool_choice"); }
        chosen.into(req);
        if (req.get("tools") != null) buildable(req.get("tools"), "tools");
        Object parallel = body.get("parallel_tool_calls");
        if (parallel != null && !(parallel instanceof Boolean)) throw ApiError.badRequest("parallel_tool_calls must be true or false", "parallel_tool_calls");
        if (parallel != null) req.put("parallel_tool_calls", parallel);
        Object schema = schema(body.get("response_format"));
        if (schema != null) req.put("json_schema", buildable(schema, "response_format"));
        number(body, "temperature", 0, 2, req, "temperature");
        number(body, "top_p", 0, 1, req, "top_p");
        number(body, "min_p", 0, 1, req, "min_p");
        // OpenAI's penalties and logit_bias, for llama.cpp's sampler (fornax-api's checks, so in-process refuses alike);
        // a token id the model hasn't got the engine refuses, once it is loaded (#666)
        number(body, "frequency_penalty", -Requests.MAX_PENALTY, Requests.MAX_PENALTY, req, "frequency_penalty");
        number(body, "presence_penalty", -Requests.MAX_PENALTY, Requests.MAX_PENALTY, req, "presence_penalty");
        Map<String, Object> bias;
        try { bias = Requests.logitBias(body.get("logit_bias")); }
        catch (IllegalArgumentException e) { throw ApiError.badRequest(e.getMessage(), "logit_bias"); }
        if (bias != null) req.put("logit_bias", bias);
        int top = topLogprobs(body);
        if (top >= 0) {   // the engine lists the content's tokens (#667)
            req.put("logprobs", true);
            req.put("top_logprobs", top);
        }
        Object topK = body.get("top_k");
        if (topK != null) req.put("top_k", whole(topK, "top_k", 0, Integer.MAX_VALUE));
        Object seed = body.get("seed");
        if (seed != null) req.put("seed", whole(seed, "seed", Long.MIN_VALUE));
        Object max = body.get("max_completion_tokens") != null ? body.get("max_completion_tokens") : body.get("max_tokens");
        if (max != null) req.put("max_tokens", whole(max, body.get("max_completion_tokens") != null ? "max_completion_tokens" : "max_tokens", 1, Integer.MAX_VALUE));
        Boolean thinking = org.liberationdata.fornax.llama.ChatThinking.of(body);   // the request's own, else the effort's
        if (thinking != null) req.put("enable_thinking", thinking);
        Object kwargs = body.get("chat_template_kwargs");
        if (kwargs != null) {
            if (!(kwargs instanceof Map<?, ?>)) throw ApiError.badRequest("chat_template_kwargs must be an object", "chat_template_kwargs");
            req.put("chat_template_kwargs", kwargs);
        }
        Object effort = body.get("reasoning_effort");
        if (effort != null) {
            if (!(effort instanceof String e) || !EFFORTS.contains(e))
                throw ApiError.badRequest("reasoning_effort must be one of " + EFFORTS, "reasoning_effort");
            req.put("reasoning_effort", effort);
        }

        boolean stream = body.get("stream") instanceof Boolean b && b;
        if (stream) {
            req.put("stream_reasoning", true);   // the reasoning as it comes, marked apart (JsonChat.REASONING_MARK)
            req.put("stream_tool_calls", true);  // and the tool calls (JsonChat.TOOL_CALL_MARK)
        }
        boolean usage = Boolean.TRUE.equals(org.liberationdata.fornax.Json.get(body.get("stream_options"), "include_usage"));
        boolean callsTools = req.get("tools") != null && !"none".equals(req.get("tool_choice"));
        return new ChatRequest(model, Json.write(req), stream, usage, stops(body.get("stop")), images, callsTools, top >= 0);
    }

    /** The model the body names, else the default, else a 400. */
    static String model(Map<String, Object> body, String defaultModel) {
        Object m = body.get("model");
        if (m != null && !(m instanceof String)) throw ApiError.badRequest("model must be a string", "model");
        String model = m == null || ((String) m).isBlank() ? defaultModel : ((String) m).strip();
        if (model == null) throw ApiError.badRequest("model is required (this server has no default model)", "model");
        return model;
    }

    /** Checks the message's content parts are ones the engine reads, adding its images' pixels to {@code pixels[0]}. */
    private static void images(Map<String, Object> msg, long[] pixels) {
        List<Object> parts = Json.list(msg.get("content"));
        if (parts == null) return;
        for (Object p : parts) {
            Object type = org.liberationdata.fornax.Json.get(p, "type");
            if (!(type instanceof String t) || !PARTS.contains(t))
                throw ApiError.badRequest("content parts must be text or image_url" + (type instanceof String t ? ", not " + t : ""), "messages");
            if (t.equals("image_url")) {
                Object url = org.liberationdata.fornax.Json.get(p, "image_url", "url");
                if (!(url instanceof String u) || !u.startsWith("data:") || !u.contains(";base64,"))
                    throw ApiError.badRequest("image_url must be a base64 data: URI (data:image/png;base64,...); the server doesn't fetch URLs", "messages");
                pixels[0] += pixels(u.substring(u.indexOf(";base64,") + 8));
                if (pixels[0] > MAX_PIXELS)
                    throw ApiError.badRequest("the images can have at most " + MAX_PIXELS / 1_000_000 + " megapixels in all; scale them down", "messages");
            }
        }
    }

    /**
     * An image_url's width times height, read from its header (it isn't decoded here); a 400 for one that isn't a PNG,
     * JPEG, GIF or BMP.
     */
    static long pixels(String base64) {
        byte[] bytes = base64(base64, "an image_url's data isn't valid base64", "messages");
        try (var in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = in == null ? null : ImageIO.getImageReaders(in);
            if (readers != null && readers.hasNext()) {
                ImageReader r = readers.next();
                try {
                    // ImageIO reads TIFF and WBMP too, which the engine can't decode: only what the message names
                    if (!DECODED.contains(r.getFormatName().toLowerCase(java.util.Locale.ROOT))) return refuseImage();
                    r.setInput(in, true, true);
                    long px = Math.max((long) r.getWidth(0) * r.getHeight(0), screen(bytes));
                    if (px > 0) return px;
                } finally { r.dispose(); }
            }
        } catch (IOException | RuntimeException e) { /* not an image it can read: said below */ }
        return refuseImage();
    }

    /**
     * A GIF's screen, which the engine allocates whatever size its first frame (the size ImageIO gives) is; else 0. Its
     * width and height are the two little-endian 16-bit numbers after the six letters it starts with.
     */
    private static long screen(byte[] b) {
        if (b.length < 10 || b[0] != 'G' || b[1] != 'I' || b[2] != 'F') return 0;
        return (long) (b[6] & 0xff | (b[7] & 0xff) << 8) * (b[8] & 0xff | (b[9] & 0xff) << 8);
    }

    /**
     * The bytes of an image a request sends as base64, standard or URL-safe, whitespace ignored: a 400 on {@code param},
     * saying {@code refused}, for what isn't base64.
     */
    static byte[] base64(String base64, String refused, String param) {
        try { return Base64.getDecoder().decode(base64.replaceAll("\\s", "").replace('-', '+').replace('_', '/')); }
        catch (IllegalArgumentException e) { throw ApiError.badRequest(refused, param); }
    }

    /** The image formats the engine decodes (stb_image) that ImageIO can read the size of, by ImageIO's names. */
    private static final java.util.Set<String> DECODED = java.util.Set.of("png", "jpeg", "jpg", "gif", "bmp");

    private static long refuseImage() {
        throw ApiError.badRequest("an image_url isn't a PNG, JPEG, GIF or BMP image", "messages");
    }

    /** schemas, refused here with a 400 if the engine's grammar couldn't take them (see Schemas). */
    private static Object buildable(Object schemas, String param) {
        try { org.liberationdata.fornax.llama.Schemas.requireBuildable(schemas, param); }
        catch (IllegalArgumentException e) { throw ApiError.badRequest(e.getMessage(), param); }
        return schemas;
    }

    /** response_format as the engine's json_schema, or null for plain text. */
    private static Object schema(Object format) {
        if (format == null) return null;
        Object type = org.liberationdata.fornax.Json.get(format, "type");
        if ("text".equals(type)) return null;
        if ("json_object".equals(type)) return Json.obj("type", "object");
        if ("json_schema".equals(type)) {
            Object schema = org.liberationdata.fornax.Json.get(format, "json_schema", "schema");
            if (Json.map(schema) == null) throw ApiError.badRequest("response_format.json_schema.schema must be a JSON schema object", "response_format");
            return schema;
        }
        throw ApiError.badRequest("response_format.type must be text, json_object or json_schema", "response_format");
    }

    /** The most stop sequences a request may give, as OpenAI's. */
    static final int MAX_STOPS = 4;
    /**
     * The longest a stop sequence may be, in characters: a stream holds back as much as the longest, less one, and
     * each piece of the reply is searched for each.
     */
    static final int MAX_STOP_LENGTH = 256;

    static List<String> stops(Object stop) {
        if (stop == null) return List.of();
        List<Object> l = stop instanceof String s ? List.of(s) : Json.list(stop);
        if (l == null) throw ApiError.badRequest("stop must be a string or an array of strings", "stop");
        if (l.size() > MAX_STOPS) throw ApiError.badRequest("stop can have at most " + MAX_STOPS + " sequences", "stop");
        List<String> out = new ArrayList<>();
        for (Object o : l) {
            if (!(o instanceof String s)) throw ApiError.badRequest("stop must be a string or an array of strings", "stop");
            if (s.length() > MAX_STOP_LENGTH)
                throw ApiError.badRequest("a stop sequence can be at most " + MAX_STOP_LENGTH + " characters", "stop");
            out.add(s);
        }
        return out;
    }

    private static void number(Map<String, Object> body, String key, double min, double max, Map<String, Object> req, String to) {
        Object v = body.get(key);
        if (v == null) return;
        if (!(v instanceof Number n) || !(n.doubleValue() >= min && n.doubleValue() <= max))
            throw ApiError.badRequest(key + " must be a number from " + fmt(min) + " to " + fmt(max), key);
        req.put(to, n);
    }

    static long whole(Object v, String key, long min) {
        if (!(v instanceof Long l) || l < min)
            throw ApiError.badRequest(key + " must be a whole number" + (min == 0 ? " (0 or more)" : min == 1 ? " (1 or more)" : ""), key);
        return l;
    }

    /** {@link #whole}, and at most {@code max}: the engine keeps some of these in 32 bits, where 2^32 + 1 is 1. */
    static long whole(Object v, String key, long min, long max) {
        long n = whole(v, key, min);
        if (n > max) throw ApiError.badRequest(key + " can be at most " + max, key);
        return n;
    }

    private static String fmt(double d) { return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d); }
}
