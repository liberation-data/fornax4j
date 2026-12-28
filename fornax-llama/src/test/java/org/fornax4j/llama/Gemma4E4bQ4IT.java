package org.fornax4j.llama;

import org.fornax4j.HfCache;
import org.fornax4j.Models;
import org.fornax4j.api.internal.Json;
import org.fornax4j.hub.ModelCatalog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Gemma 4 E4B as Q4_0, text only (#1403): the catalogue's {@code gemma4-e4b-q4}, gemma4-e4b's smaller build without its
 * mmproj. Each request goes as the catalogue sends it ({@link LlamaProvider#forCatalogue}): it chats, calls a tool,
 * and answers to a JSON schema, each with {@code enable_thinking: false}, as an app that wants no thinking sends it; and
 * with thinking on, it keeps its thought in {@code reasoning_content}, apart from the answer, as THINKING declares.
 * Skipped unless the model is in the Hugging Face cache and the native library is built.
 */
@Models("gemma4-e4b-q4")
class Gemma4E4bQ4IT {
    static final String ID = "gemma4-e4b-q4";
    static LlamaModel model;

    @BeforeAll
    static void load() {
        var gguf = HfCache.find(ModelCatalog.require(ID).part("gguf").orElseThrow().primary());
        assumeTrue(gguf.isPresent(), "model not downloaded: fornax pull " + ID);
        model = new LlamaModel(gguf.map(Path::toString).orElseThrow(), -1, 4096);
    }

    @AfterAll
    static void close() { if (model != null) model.close(); }

    /** The request, with {@code enable_thinking} as given, as the catalogue sends it, and the engine's reply. */
    static Object chat(String request, boolean thinking) {
        Map<String, Object> req = new LinkedHashMap<>(Json.map(Json.parse(request)));
        req.put("enable_thinking", thinking);
        Object r = Json.parse(model.chatJson(LlamaProvider.forCatalogue(ID, Json.write(req)), null));
        System.out.println(ID + ": " + Json.write(r));
        return r;
    }

    @Test
    void takesNoImages() {
        assertFalse(model.supportsVision());
        assertFalse(model.supportsAudio());
    }

    static final String CAPITAL = """
            {"messages": [{"role": "user", "content": "What is the capital of France? Answer in one word."}],
             "temperature": 0, "seed": 1, "max_tokens": %d}""";

    @Test
    void answersAChat() {
        Object r = chat(CAPITAL.formatted(256), false);
        assertEquals("stop", Json.get(r, "finish_reason"), String.valueOf(r));
        String text = (String) Json.get(r, "message", "content");
        assertTrue(text.toLowerCase(Locale.ROOT).contains("paris"), text);
        assertNull(Json.get(r, "message", "reasoning_content"), "thought with thinking off: " + r);
    }

    /** A question it thinks about: asked something trivial with thinking on, Gemma 4 answers without a thought. */
    static final String PUZZLE = """
            {"messages": [{"role": "user", "content": "A bat and a ball cost $1.10 in total. The bat costs $1.00 more \
            than the ball. How much does the ball cost?"}],
             "temperature": 0, "seed": 1, "max_tokens": %d}""";

    @Test
    void keepsItsThoughtApartFromTheAnswer() {
        Object r = chat(PUZZLE.formatted(2048), true);
        assertEquals("stop", Json.get(r, "finish_reason"), String.valueOf(r));
        String text = (String) Json.get(r, "message", "content");
        assertTrue(text.contains("0.05") || text.contains("5 cents"), text);
        assertFalse(text.contains("<|channel>") || text.contains("<channel|>"), "its thought in the answer: " + text);
        Object reasoning = Json.get(r, "message", "reasoning_content");
        assertTrue(reasoning instanceof String t && !t.isBlank(), "no reasoning_content: " + r);
    }

    @Test
    void callsTheToolAQuestionNeeds() {
        Object r = chat(GenericToolsIT.WEATHER.formatted(512), false);
        assertEquals("tool_calls", Json.get(r, "finish_reason"), String.valueOf(r));
        assertEquals("get_weather", Json.get(r, "message", "tool_calls", 0, "function", "name"));
        assertEquals("Paris", Json.get(Json.parse((String) Json.get(r, "message", "tool_calls", 0, "function", "arguments")),
                "city"));
    }

    @Test
    void answersToAJsonSchema() {
        Object r = chat("""
                {"messages": [{"role": "user", "content": "Name the capital of France, and the country."}],
                 "json_schema": {"type": "object", "properties": {"city": {"type": "string"}, "country": {"type": "string"}},
                   "required": ["city", "country"]},
                 "temperature": 0, "seed": 1, "max_tokens": 256}""", false);
        assertEquals("stop", Json.get(r, "finish_reason"), String.valueOf(r));
        Object answer = Json.parse((String) Json.get(r, "message", "content"));
        assertEquals("paris", ((String) Json.get(answer, "city")).toLowerCase(Locale.ROOT));
        assertEquals("france", ((String) Json.get(answer, "country")).toLowerCase(Locale.ROOT));
    }
}
