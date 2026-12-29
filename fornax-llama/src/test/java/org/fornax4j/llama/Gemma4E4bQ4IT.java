package org.fornax4j.llama;

import org.fornax4j.HfCache;
import org.fornax4j.Models;
import org.fornax4j.api.internal.Json;
import org.fornax4j.hub.ModelCatalog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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

    /**
     * With thinking off it never thinks before a schema's answer (#1392). Gemma 4's template only turns thinking on:
     * off, its generation prompt ({@code <|turn>model\n}) leaves the thought channel unopened but not closed, and
     * llama.cpp's Gemma 4 grammar allows a whole thought before the JSON, so E4B often opens {@code <|channel>thought}
     * by itself: 11 of 20 seeds asked by the user alone, about one in three behind a long system message. The default
     * temperature, as a server's clients send it, over 20 seeds each.
     */
    @Test
    void neverThinksBeforeASchemaWithThinkingOff() {
        assertNoThought(List.of(Map.of("role", "user", "content", THREAD)));
    }

    /** The same behind a long system message, with a strict schema of several fields, as a mail client sends it. */
    @Test
    void neverThinksBeforeASchemaBehindASystemMessage() {
        assertNoThought(List.of(Map.of("role", "system", "content", SUMMARISER), Map.of("role", "user", "content", THREAD)));
    }

    static final String THREAD = """
            Summarise this email thread.
            From: Ana <ana@example.org> To: Ben <ben@example.org> Subject: Venue for the March offsite
            Ben, the hotel in Leeds can hold 40 of us on the 12th and 13th, but they want a deposit of 2,000 pounds by \
            Friday. The other option, the conference centre in York, is cheaper but only has the 19th free. Which do you \
            prefer? I need to tell finance today.
            From: Ben To: Ana
            Leeds, if finance agrees to the deposit. The 19th clashes with the release. Can you also ask whether the \
            hotel does a vegetarian lunch? Priya asked last time.
            From: Ana To: Ben
            Finance agreed. Deposit paid this morning, and the hotel says yes to vegetarian lunches. I'll send the \
            agenda next week.""";

    static final String SUMMARISER = """
            You are an assistant that summarises email threads for a busy reader. You read the whole thread, oldest \
            message first, and write what the reader needs to know without opening it.

            Write the summary in plain English, in the third person, in at most three sentences. Name people by their \
            first names. Keep figures, dates and amounts exactly as the thread gives them. Do not invent facts that \
            the thread does not state, and do not give advice.

            Then say what, if anything, the reader must do next, in one short sentence, or "Nothing" when the thread \
            asks nothing of them. Finally give the thread a status: "open" while a question in it is unanswered, \
            "decided" once it settles something, or "info" when it only informs.

            Answer with JSON only, as the schema gives it.""";

    static final Map<String, Object> SUMMARY = Map.of("type", "object", "additionalProperties", false,
            "properties", Map.of("summary", Map.of("type", "string"), "next", Map.of("type", "string"),
                    "status", Map.of("type", "string")),
            "required", List.of("summary", "next", "status"));

    /** Asks with the messages 20 times, one seed each, and fails on any reply that thought or isn't the schema's JSON. */
    static void assertNoThought(List<Map<String, String>> messages) {
        List<String> thought = new ArrayList<>();
        for (int seed = 1; seed <= 20; seed++) {
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("messages", messages);
            req.put("json_schema", SUMMARY);
            req.put("seed", seed);
            req.put("max_tokens", 1536);
            Object r = chat(Json.write(req), false);
            assertEquals("stop", Json.get(r, "finish_reason"), String.valueOf(r));
            if (Json.get(r, "message", "reasoning_content") != null) thought.add("seed " + seed);
            Object answer = Json.parse((String) Json.get(r, "message", "content"));
            assertInstanceOf(String.class, Json.get(answer, "summary"), String.valueOf(r));
        }
        assertEquals(List.of(), thought, "thought with thinking off");
    }
}
