package org.liberationdata.fornax.server;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.List;
import java.util.zip.CRC32;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.liberationdata.fornax.Json.get;

/** An OpenAI chat request, as the request chatJson takes. */
class ChatRequestTest {
    static final String MSG = "\"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]";

    static ChatRequest of(String body) { return ChatRequest.of(Json.object(body), "default-model"); }

    static Object engine(String body) { return org.liberationdata.fornax.Json.parse(of(body).engineJson()); }

    @Test void messagesAndSamplingPassThrough() {
        Object e = engine("{" + MSG + ", \"temperature\": 0, \"top_p\": 0.9, \"top_k\": 20, \"min_p\": 0.1, \"seed\": 42, \"max_tokens\": 64}");
        assertEquals("user", get(e, "messages", 0, "role"));
        assertEquals(0L, get(e, "temperature"));
        assertEquals(0.9, get(e, "top_p"));
        assertEquals(20L, get(e, "top_k"));
        assertEquals(0.1, get(e, "min_p"));
        assertEquals(42L, get(e, "seed"));
        assertEquals(64L, get(e, "max_tokens"));
        assertNull(get(e, "json_schema"));
        assertEquals("default-model", of("{" + MSG + "}").model());
        assertEquals("qwen3-4b", of("{" + MSG + ", \"model\": \" qwen3-4b \"}").model());
    }

    @Test void maxCompletionTokensIsTheNewName() {
        assertEquals(9L, get(engine("{" + MSG + ", \"max_tokens\": 5, \"max_completion_tokens\": 9}"), "max_tokens"));
        assertNull(get(engine("{" + MSG + "}"), "max_tokens"), "until the model stops");
    }

    @Test void responseFormatIsTheEnginesJsonSchema() {
        String schema = "{\"type\": \"object\", \"properties\": {\"total\": {\"type\": \"number\"}}}";
        Object e = engine("{" + MSG + ", \"response_format\": {\"type\": \"json_schema\", \"json_schema\": {\"name\": \"x\", \"strict\": true, \"schema\": " + schema + "}}}");
        assertEquals("number", get(e, "json_schema", "properties", "total", "type"));
        assertEquals(Map.of("type", "object"), get(engine("{" + MSG + ", \"response_format\": {\"type\": \"json_object\"}}"), "json_schema"));
        assertNull(get(engine("{" + MSG + ", \"response_format\": {\"type\": \"text\"}}"), "json_schema"));
        assertThrows(ApiError.class, () -> of("{" + MSG + ", \"response_format\": {\"type\": \"json_schema\", \"json_schema\": {}}}"));
    }

    @Test void aToolChoiceNamingOneFunctionRequiresThatOne() {
        String tools = "[{\"type\": \"function\", \"function\": {\"name\": \"a\"}}, {\"type\": \"function\", \"function\": {\"name\": \"b\"}}]";
        Object e = engine("{" + MSG + ", \"tools\": " + tools + ", \"tool_choice\": {\"type\": \"function\", \"function\": {\"name\": \"b\"}}}");
        assertEquals("required", get(e, "tool_choice"));
        assertEquals(1, ((List<?>) get(e, "tools")).size());
        assertEquals("b", get(e, "tools", 0, "function", "name"));
        assertEquals("auto", get(engine("{" + MSG + ", \"tools\": " + tools + ", \"tool_choice\": \"auto\"}"), "tool_choice"));
        assertEquals(false, get(engine("{" + MSG + ", \"tools\": " + tools + ", \"parallel_tool_calls\": false}"), "parallel_tool_calls"));
        assertThrows(ApiError.class, () -> of("{" + MSG + ", \"tools\": " + tools + ", \"tool_choice\": {\"type\": \"function\", \"function\": {\"name\": \"c\"}}}"));
        assertThrows(ApiError.class, () -> of("{" + MSG + ", \"tool_choice\": \"sometimes\"}"));
        assertNull(get(engine("{" + MSG + ", \"tools\": []}"), "tools"));
    }

    /**
     * tool_choice and parallel_tool_calls as OpenAI's Java SDK 4.49.0 writes them, which Spring AI 2.0.1 (and so Embabel)
     * sends through, captured from the SDK as it serializes a request: the named function with its "function" first,
     * and allowed_tools, which keeps to its mode with its tools alone (#390, #391).
     */
    @Test void toolChoiceAsTheOpenAiJavaSdkWritesIt() {
        String tools = "[{\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"parameters\":{\"type\":\"object\"}}},"
                + "{\"type\":\"function\",\"function\":{\"name\":\"get_time\",\"parameters\":{\"type\":\"object\"}}}]";
        for (String s : List.of("auto", "none", "required")) {
            Object e = engine("{" + MSG + ", \"tools\": " + tools + ", \"tool_choice\": \"" + s + "\", \"parallel_tool_calls\": false}");
            assertEquals(s, get(e, "tool_choice"));
            assertEquals(2, ((List<?>) get(e, "tools")).size());
            assertEquals(false, get(e, "parallel_tool_calls"));
        }
        Object named = engine("{" + MSG + ", \"tools\": " + tools + ", \"tool_choice\": {\"function\":{\"name\":\"get_weather\"},\"type\":\"function\"}}");
        assertEquals("required", get(named, "tool_choice"));
        assertEquals(List.of("get_weather"), ((List<?>) get(named, "tools")).stream().map(t -> get(t, "function", "name")).toList());
        for (String mode : List.of("auto", "required")) {
            Object allowed = engine("{" + MSG + ", \"tools\": " + tools + ", \"tool_choice\": {\"allowed_tools\":{\"mode\":\"" + mode
                    + "\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"get_time\"}}]},\"type\":\"allowed_tools\"}}");
            assertEquals(mode, get(allowed, "tool_choice"));
            assertEquals(List.of("get_time"), ((List<?>) get(allowed, "tools")).stream().map(t -> get(t, "function", "name")).toList());
        }
        var unknown = assertThrows(ApiError.class, () -> of("{" + MSG + ", \"tools\": " + tools + ", \"tool_choice\": {\"allowed_tools\":"
                + "{\"mode\":\"auto\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"get_news\"}}]},\"type\":\"allowed_tools\"}}"));
        assertTrue(unknown.getMessage().contains("get_news"), unknown.getMessage());
        assertThrows(ApiError.class, () -> of("{" + MSG + ", \"tools\": " + tools + ", \"tool_choice\": {\"type\":\"custom\",\"custom\":{\"name\":\"x\"}}}"));
        assertThrows(ApiError.class, () -> of("{" + MSG + ", \"tools\": " + tools + ", \"tool_choice\": {\"allowed_tools\":{\"mode\":\"none\",\"tools\":[]},\"type\":\"allowed_tools\"}}"));
        assertThrows(ApiError.class, () -> of("{" + MSG + ", \"tools\": " + tools + ", \"parallel_tool_calls\": \"false\"}"));
        Object twice = engine("{" + MSG + ", \"tools\": " + tools + ", \"tool_choice\": {\"type\":\"allowed_tools\",\"allowed_tools\":{\"mode\":\"auto\","
                + "\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"get_time\"}},{\"type\":\"function\",\"function\":{\"name\":\"get_time\"}}]}}}");
        assertEquals(1, ((List<?>) get(twice, "tools")).size(), "a tool allowed twice goes to the engine once");
        // with no tools the engine would drop the required call and answer in words: a 400, not a reply that breaks it
        var noTools = assertThrows(ApiError.class, () -> of("{" + MSG + ", \"tool_choice\": \"required\"}"));
        assertTrue(noTools.getMessage().contains("required"), noTools.getMessage());
        assertThrows(ApiError.class, () -> of("{" + MSG + ", \"tools\": [], \"tool_choice\": \"required\"}"));
        assertThrows(ApiError.class, () -> of("{" + MSG + ", \"tool_choice\": {\"type\":\"function\",\"function\":{\"name\":\"get_time\"}}}"));
        assertEquals("none", get(engine("{" + MSG + ", \"tool_choice\": \"none\"}"), "tool_choice"), "auto and none need no tools");
        assertNull(get(engine("{" + MSG + ", \"tools\": " + tools + "}"), "parallel_tool_calls"), "left to the engine, which allows several");
    }

    @Test void thinkingCanBeTurnedOff() {
        assertEquals(false, get(engine("{" + MSG + ", \"chat_template_kwargs\": {\"enable_thinking\": false}}"), "enable_thinking"));
        assertEquals(false, get(engine("{" + MSG + ", \"enable_thinking\": false}"), "enable_thinking"));
        assertNull(get(engine("{" + MSG + "}"), "enable_thinking"));
    }

    /**
     * reasoning_effort "none" or "minimal" turns thinking off when the request has no enable_thinking of its own, for an
     * OpenAI client that can't send one; the effort still goes to the template, and other efforts leave thinking alone.
     */
    @Test void anEffortOfNoneOrMinimalTurnsThinkingOff() {
        for (String effort : List.of("none", "minimal")) {
            Object e = engine("{" + MSG + ", \"reasoning_effort\": \"" + effort + "\"}");
            assertEquals(false, get(e, "enable_thinking"), effort);
            assertEquals(effort, get(e, "reasoning_effort"), effort);
            assertEquals(true, get(engine("{" + MSG + ", \"reasoning_effort\": \"" + effort + "\", \"enable_thinking\": true}"), "enable_thinking"));
            assertEquals(true, get(engine("{" + MSG + ", \"reasoning_effort\": \"" + effort + "\", \"chat_template_kwargs\": {\"enable_thinking\": true}}"),
                    "enable_thinking"));
        }
        for (String effort : List.of("low", "medium", "high"))
            assertNull(get(engine("{" + MSG + ", \"reasoning_effort\": \"" + effort + "\"}"), "enable_thinking"), effort);
        // an enable_thinking that isn't a boolean says nothing: chat_template_kwargs', then the effort, decide
        assertEquals(true, get(engine("{" + MSG + ", \"enable_thinking\": \"yes\", \"chat_template_kwargs\": {\"enable_thinking\": true}, "
                + "\"reasoning_effort\": \"none\"}"), "enable_thinking"));
        assertEquals(false, get(engine("{" + MSG + ", \"enable_thinking\": \"yes\", \"reasoning_effort\": \"none\"}"), "enable_thinking"));
    }

    @Test void templateVariablesAndReasoningEffortGoToTheTemplate() {
        Object e = engine("{" + MSG + ", \"chat_template_kwargs\": {\"enable_thinking\": false, \"style\": \"terse\"}, \"reasoning_effort\": \"low\"}");
        assertEquals("terse", get(e, "chat_template_kwargs", "style"));
        assertEquals("low", get(e, "reasoning_effort"));
        assertNull(get(engine("{" + MSG + "}"), "reasoning_effort"));
        assertThrows(ApiError.class, () -> of("{" + MSG + ", \"reasoning_effort\": \"extreme\"}"));
        assertThrows(ApiError.class, () -> of("{" + MSG + ", \"reasoning_effort\": 2}"));
        assertThrows(ApiError.class, () -> of("{" + MSG + ", \"chat_template_kwargs\": [1]}"));
    }

    /** Whether the model may call tools: some given, and a tool_choice other than "none" (a named one included). */
    @Test void whetherTheModelMayCallTools() {
        String tools = "\"tools\": [{\"type\": \"function\", \"function\": {\"name\": \"f\", \"parameters\": {\"type\": \"object\"}}}]";
        assertFalse(of("{" + MSG + "}").tools());
        assertFalse(of("{" + MSG + ", \"tools\": []}").tools(), "none given");
        assertTrue(of("{" + MSG + ", " + tools + "}").tools());
        assertTrue(of("{" + MSG + ", " + tools + ", \"tool_choice\": \"required\"}").tools());
        assertTrue(of("{" + MSG + ", " + tools + ", \"tool_choice\": {\"type\": \"function\", \"function\": {\"name\": \"f\"}}}").tools());
        assertFalse(of("{" + MSG + ", " + tools + ", \"tool_choice\": \"none\"}").tools(), "none may be called");
    }

    @Test void streamingStopsAndImages() {
        var r = of("{" + MSG + ", \"stream\": true, \"stream_options\": {\"include_usage\": true}, \"stop\": \"\\n\\n\"}");
        assertTrue(r.stream());
        assertTrue(r.includeUsage());
        assertEquals(List.of("\n\n"), r.stops());
        assertEquals(List.of("a", "b"), of("{" + MSG + ", \"stop\": [\"a\", \"b\"]}").stops());
        assertEquals(List.of(), of("{" + MSG + ", \"stop\": null}").stops());
        assertFalse(of("{" + MSG + "}").images());
        assertTrue(of("{\"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"text\", \"text\": \"?\"}, "
                + "{\"type\": \"image_url\", \"image_url\": {\"url\": \"data:image/png;base64," + png(2, 2) + "\"}}]}]}").images());
        assertThrows(ApiError.class, () -> of("{\"messages\": [{\"role\": \"user\", \"content\": [{\"type\": \"input_audio\"}]}]}"));
    }

    @Test void mistakes() {
        for (String bad : List.of("{}", "{\"messages\": {}}", "{" + MSG + ", \"n\": 3}", "{" + MSG + ", \"temperature\": -1}",
                "{" + MSG + ", \"top_p\": \"high\"}", "{" + MSG + ", \"seed\": 1.5}", "{" + MSG + ", \"max_tokens\": -5}",
                "{" + MSG + ", \"stop\": [1]}", "{" + MSG + ", \"model\": 4}")) {
            ApiError e = assertThrows(ApiError.class, () -> of(bad), bad);
            assertEquals(400, e.status, bad);
        }
        assertDoesNotThrow(() -> of("{" + MSG + ", \"n\": 1}"));
        ApiError none = assertThrows(ApiError.class, () -> ChatRequest.of(Json.object("{" + MSG + "}"), null));
        assertEquals("model", none.param);
    }

    /** What the engine doesn't do yet is refused, naming the parameter, not ignored; what asks for nothing passes (#393). */
    @Test void parametersNotDoneYetAreRefusedNotIgnored() {
        for (String[] bad : new String[][] {
                {"\"modalities\": [\"text\", \"audio\"]", "modalities"}, {"\"audio\": {\"voice\": \"alloy\"}", "audio"}}) {
            ApiError e = assertThrows(ApiError.class, () -> of("{" + MSG + ", " + bad[0] + "}"), bad[0]);
            assertEquals(400, e.status, bad[0]);
            assertEquals(bad[1], e.param, bad[0]);
        }
        for (String fine : List.of("\"logprobs\": false", "\"logprobs\": null", "\"top_logprobs\": null", "\"top_logprobs\": 0",
                "\"logprobs\": false, \"top_logprobs\": 0", "\"frequency_penalty\": 0",
                "\"presence_penalty\": 0.0", "\"logit_bias\": {}", "\"modalities\": [\"text\"]", "\"audio\": null", "\"user\": \"u1\""))
            assertDoesNotThrow(() -> of("{" + MSG + ", " + fine + "}"), fine);
    }

    /** logprobs: true asks the engine for the content's tokens, with top_logprobs alternatives each, 0 unless given (#667). */
    @Test void logprobsReachTheEngine() {
        Object on = engine("{" + MSG + ", \"logprobs\": true}");
        assertEquals(true, get(on, "logprobs"));
        assertEquals(0L, get(on, "top_logprobs"));
        assertTrue(of("{" + MSG + ", \"logprobs\": true}").logprobs());
        Object top = engine("{" + MSG + ", \"logprobs\": true, \"top_logprobs\": 20}");
        assertEquals(20L, get(top, "top_logprobs"));
        for (String none : List.of("", ", \"logprobs\": false", ", \"logprobs\": null, \"top_logprobs\": null",
                ", \"top_logprobs\": 0", ", \"logprobs\": false, \"top_logprobs\": 0")) {
            Object e = engine("{" + MSG + none + "}");
            assertNull(get(e, "logprobs"), none);
            assertNull(get(e, "top_logprobs"), none);
            assertFalse(of("{" + MSG + none + "}").logprobs(), none);
        }
    }

    /**
     * logprobs must be a boolean, and top_logprobs a whole number from 0 to 20, above 0 only with logprobs: true, as
     * OpenAI's (a 400 otherwise; 0 alone asks for nothing, #393): network input, checked before any model is asked (#667).
     */
    @Test void logprobsOutOfRangeAreRefused() {
        for (String[] bad : new String[][] {
                {"\"logprobs\": 1", "logprobs", "logprobs must be true or false"},
                {"\"logprobs\": \"true\"", "logprobs", "logprobs must be true or false"},
                {"\"logprobs\": true, \"top_logprobs\": 21", "top_logprobs", "top_logprobs can be at most 20"},
                {"\"logprobs\": true, \"top_logprobs\": -1", "top_logprobs", "top_logprobs must be a whole number (0 or more)"},
                {"\"logprobs\": true, \"top_logprobs\": 2.5", "top_logprobs", "top_logprobs must be a whole number (0 or more)"},
                {"\"logprobs\": true, \"top_logprobs\": \"5\"", "top_logprobs", "top_logprobs must be a whole number (0 or more)"},
                {"\"logprobs\": true, \"top_logprobs\": 1e30", "top_logprobs", "top_logprobs must be a whole number (0 or more)"},
                {"\"top_logprobs\": 5", "top_logprobs", "top_logprobs needs logprobs: true"},
                {"\"top_logprobs\": 1", "top_logprobs", "top_logprobs needs logprobs: true"},
                {"\"top_logprobs\": 21", "top_logprobs", "top_logprobs can be at most 20"},
                {"\"logprobs\": false, \"top_logprobs\": 3", "top_logprobs", "top_logprobs needs logprobs: true"}}) {
            ApiError e = assertThrows(ApiError.class, () -> of("{" + MSG + ", " + bad[0] + "}"), bad[0]);
            assertEquals(400, e.status, bad[0]);
            assertEquals(bad[1], e.param, bad[0]);
            assertEquals(bad[2], e.getMessage(), bad[0]);
        }
    }

    /** OpenAI's penalties and logit_bias reach the engine's sampler as given (#666); none, or {}, sends nothing. */
    @Test void penaltiesAndLogitBiasReachTheEngine() {
        Object e = engine("{" + MSG + ", \"frequency_penalty\": 0.5, \"presence_penalty\": -2, \"logit_bias\": {\"15\": -100, \"9454\": 2.5}}");
        assertEquals(0.5, get(e, "frequency_penalty"));
        assertEquals(-2L, get(e, "presence_penalty"));
        assertEquals(-100L, get(e, "logit_bias", "15"));
        assertEquals(2.5, get(e, "logit_bias", "9454"));
        Object none = engine("{" + MSG + ", \"logit_bias\": {}}");
        for (String key : List.of("frequency_penalty", "presence_penalty", "logit_bias")) assertNull(get(none, key), key);
        assertNull(get(engine("{" + MSG + ", \"logit_bias\": null}"), "logit_bias"));
    }

    /** Out of OpenAI's ranges, or not a token id, is a 400 naming the parameter, before any model is asked (#666). */
    @Test void penaltiesAndLogitBiasOutOfRangeAreRefused() {
        for (String[] bad : new String[][] {
                {"\"frequency_penalty\": 2.01", "frequency_penalty", "frequency_penalty must be a number from -2 to 2"},
                {"\"frequency_penalty\": \"high\"", "frequency_penalty", "frequency_penalty must be a number from -2 to 2"},
                {"\"presence_penalty\": -3", "presence_penalty", "presence_penalty must be a number from -2 to 2"},
                {"\"logit_bias\": []", "logit_bias", "logit_bias must be an object from token ids to biases"},
                {"\"logit_bias\": 5", "logit_bias", "logit_bias must be an object from token ids to biases"},
                {"\"logit_bias\": {\"hello\": 5}", "logit_bias", "logit_bias's keys must be token ids (whole numbers, 0 or more), not hello"},
                {"\"logit_bias\": {\"-1\": 5}", "logit_bias", "logit_bias's keys must be token ids (whole numbers, 0 or more), not -1"},
                {"\"logit_bias\": {\"1.5\": 5}", "logit_bias", "logit_bias's keys must be token ids (whole numbers, 0 or more), not 1.5"},
                {"\"logit_bias\": {\"7\": 100, \"007\": 100}", "logit_bias", "logit_bias's keys must be token ids (whole numbers, 0 or more), not 007"},
                {"\"logit_bias\": {\"+7\": 5}", "logit_bias", "logit_bias's keys must be token ids (whole numbers, 0 or more), not +7"},
                {"\"logit_bias\": {\" 7\": 5}", "logit_bias", "logit_bias's keys must be token ids (whole numbers, 0 or more), not  7"},
                {"\"logit_bias\": {\"15\": 1e400}", "logit_bias", "logit_bias's values must be numbers from -100 to 100"},
                {"\"frequency_penalty\": -1e400", "frequency_penalty", "frequency_penalty must be a number from -2 to 2"},
                {"\"logit_bias\": {\"2147483648\": 5}", "logit_bias", "logit_bias's keys must be token ids (whole numbers, 0 or more), not 2147483648"},
                {"\"logit_bias\": {\"15\": 101}", "logit_bias", "logit_bias's values must be numbers from -100 to 100"},
                {"\"logit_bias\": {\"15\": -100.5}", "logit_bias", "logit_bias's values must be numbers from -100 to 100"},
                {"\"logit_bias\": {\"15\": false}", "logit_bias", "logit_bias's values must be numbers from -100 to 100"},
                {"\"logit_bias\": {\"15\": \"5\"}", "logit_bias", "logit_bias's values must be numbers from -100 to 100"}}) {
            ApiError e = assertThrows(ApiError.class, () -> of("{" + MSG + ", " + bad[0] + "}"), bad[0]);
            assertEquals(400, e.status, bad[0]);
            assertEquals(bad[1], e.param, bad[0]);
            assertEquals(bad[2], e.getMessage(), bad[0]);
        }
        for (String fine : List.of("\"frequency_penalty\": -2", "\"presence_penalty\": 2", "\"logit_bias\": {\"0\": -100, \"2147483647\": 100}"))
            assertDoesNotThrow(() -> of("{" + MSG + ", " + fine + "}"), fine);
    }

    @Test void aToolMessagesNameReachesTheTemplate() {
        Object e = engine("{\"messages\": [{\"role\": \"user\", \"content\": \"Time?\"}, {\"role\": \"tool\", \"name\": \"get_time\","
                + " \"tool_call_id\": \"c1\", \"content\": \"12:00\"}]}");
        assertEquals("get_time", get(e, "messages", 1, "name"), "as llama-server passes it");
    }

    /** Formats ImageIO reads but the engine can't decode are refused by their header, as a non-image is. */
    @Test void onlyTheFormatsTheEngineDecodesPass() {
        for (String format : List.of("png", "jpeg", "gif", "bmp"))
            assertEquals(12, ChatRequest.pixels(encoded(format, BufferedImage.TYPE_INT_RGB)), format);
        for (String format : List.of("tiff", "wbmp")) {
            ApiError e = assertThrows(ApiError.class, () -> ChatRequest.pixels(encoded(format, BufferedImage.TYPE_BYTE_BINARY)), format);
            assertTrue(e.getMessage().contains("PNG, JPEG, GIF or BMP"), e.getMessage());
        }
    }

    /** A 4 x 3 image in this ImageIO format, as base64. */
    static String encoded(String format, int type) {
        var out = new ByteArrayOutputStream();
        try { assertTrue(ImageIO.write(new BufferedImage(4, 3, type), format, out), "no writer for " + format); }
        catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    /** A real PNG this size, as base64. */
    static String png(int w, int h) {
        var out = new ByteArrayOutputStream();
        try { ImageIO.write(new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB), "png", out); }
        catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    /** A PNG's signature and header alone, saying it is this size: a few bytes that would decode to w x h pixels. */
    static String pngHeader(int w, int h) {
        ByteBuffer ihdr = ByteBuffer.allocate(17).put("IHDR".getBytes()).putInt(w).putInt(h).put(new byte[]{8, 2, 0, 0, 0});
        CRC32 crc = new CRC32();
        crc.update(ihdr.array());
        ByteBuffer b = ByteBuffer.allocate(8 + 4 + 17 + 4).put(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'})
                .putInt(13).put(ihdr.array()).putInt((int) crc.getValue());
        return Base64.getEncoder().encodeToString(b.array());
    }

    static String withImages(String... base64) {
        var parts = new StringBuilder("{\"type\": \"text\", \"text\": \"?\"}");
        for (String b : base64) parts.append(", {\"type\": \"image_url\", \"image_url\": {\"url\": \"data:image/png;base64,").append(b).append("\"}}");
        return "{\"messages\": [{\"role\": \"user\", \"content\": [" + parts + "]}]}";
    }

    @Test void imagesAreCheckedBeforeTheEngineDecodesThem() {
        assertTrue(of(withImages(png(4, 3))).images());
        assertTrue(of(withImages(pngHeader(4096, 4096))).images(), "the header is enough");
        String mime = png(4, 3).replaceAll("(.{8})", "$1\\\\n");   // line breaks, as a MIME encoder writes it
        assertTrue(of(withImages(mime)).images());
        for (String bad : List.of("%%%%", Base64.getEncoder().encodeToString("not an image".getBytes()))) {
            ApiError e = assertThrows(ApiError.class, () -> of(withImages(bad)), bad);
            assertEquals(400, e.status);
            assertEquals("messages", e.param);
        }
        ApiError huge = assertThrows(ApiError.class, () -> of(withImages(pngHeader(9000, 9000))));
        assertTrue(huge.getMessage().contains("megapixels"), huge.getMessage());
        assertThrows(ApiError.class, () -> of(withImages(pngHeader(6000, 6000), pngHeader(6000, 6000))), "the pixels of all of them count");
    }

    /** As OpenAI: at most 4 stop sequences. Each is searched for in every piece of the reply, and a stream holds back the longest. */
    @Test void stopSequencesAreLimited() {
        assertEquals(List.of("a", "b", "c", "d"), of("{" + MSG + ", \"stop\": [\"a\", \"b\", \"c\", \"d\"]}").stops());
        String longest = "x".repeat(ChatRequest.MAX_STOP_LENGTH);
        assertEquals(List.of(longest), of("{" + MSG + ", \"stop\": \"" + longest + "\"}").stops());
        for (String bad : List.of("[\"a\", \"b\", \"c\", \"d\", \"e\"]", "\"" + longest + "x\"", "[\"a\", \"" + longest + "x\"]")) {
            ApiError e = assertThrows(ApiError.class, () -> of("{" + MSG + ", \"stop\": " + bad + "}"), bad);
            assertEquals(400, e.status);
            assertEquals("stop", e.param);
        }
    }

    /** An object schema with n optional properties. */
    static String optional(int n) {
        var props = new StringBuilder();
        for (int i = 0; i < n; i++) props.append(i == 0 ? "" : ", ").append("\"p").append(i).append("\": {\"type\": \"string\"}");
        return "{\"type\": \"object\", \"properties\": {" + props + "}}";
    }

    @Test void aSchemaTheGrammarCantTakeIsA400NamingItsParameter() {
        String format = "{" + MSG + ", \"response_format\": {\"type\": \"json_schema\", \"json_schema\": {\"name\": \"x\", \"schema\": %s}}}";
        assertNotNull(engine(format.formatted(optional(256))));
        ApiError e = assertThrows(ApiError.class, () -> of(format.formatted(optional(5000))));
        assertEquals(400, e.status);
        assertTrue(e.getMessage().contains("5000 optional properties"), e.getMessage());
        assertEquals("response_format", e.param);

        String tools = "{" + MSG + ", \"tools\": [{\"type\": \"function\", \"function\": {\"name\": \"f\", \"parameters\": %s}}]}";
        ApiError t = assertThrows(ApiError.class, () -> of(tools.formatted(optional(300))));
        assertEquals("tools", t.param);
    }

    /** The engine allocates a GIF's screen, whatever the size of its first frame, which is all ImageIO tells. */
    @Test void aGifCountsAsItsScreen() throws Exception {
        for (int[] screen : new int[][] {{4, 3}, {1, 1}, {65535, 2000}, {65535, 65535}, {256, 1}, {1, 256}}) {
            byte[] gif = Base64.getDecoder().decode(encoded("gif", BufferedImage.TYPE_INT_RGB));
            gif[6] = (byte) screen[0];
            gif[7] = (byte) (screen[0] >> 8);
            gif[8] = (byte) screen[1];
            gif[9] = (byte) (screen[1] >> 8);
            assertEquals(Math.max(12, (long) screen[0] * screen[1]), ChatRequest.pixels(Base64.getEncoder().encodeToString(gif)), screen[0] + "x" + screen[1]);
        }
    }

    /** On both sides of what the engine's 32 bits hold. */
    @Test void countsTheEngineCantHoldAreRefused() {
        for (String key : List.of("max_tokens", "max_completion_tokens", "top_k")) {
            assertDoesNotThrow(() -> of("{" + MSG + ", \"" + key + "\": 2147483647}"), key);
            for (String n : List.of("2147483648", "4294967295", "4294967296", "4294967297", "9223372036854775807")) {
                ApiError e = assertThrows(ApiError.class, () -> of("{" + MSG + ", \"" + key + "\": " + n + "}"), key + " " + n);
                assertEquals(400, e.status);
                assertEquals(key, e.param);
            }
        }
    }
}
