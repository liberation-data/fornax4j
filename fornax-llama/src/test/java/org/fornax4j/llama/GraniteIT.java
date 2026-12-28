package org.fornax4j.llama;

import org.fornax4j.Models;
import org.fornax4j.api.Capability;
import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Options;
import org.fornax4j.llama.LlamaModel.Weights;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * IBM's Granite 4.2 8B (#1402), the catalogue's {@code granite-4.2-8b}: a dense model on llama.cpp's {@code granite}
 * architecture, whose template opens a {@code <think>} block unless thinking is off, and takes tools in Qwen3-Coder's
 * XML format. It lists the traits the catalogue declares for it, reasons apart from its answer, answers without
 * reasoning when told to, calls the tool a question needs, and answers in a JSON schema. Skipped unless the model is in
 * the Hugging Face cache and the native library is built.
 */
@Models("granite-4.2-8b")
class GraniteIT {
    static final Weights W = Weights.GRANITE_4_2_8B;
    static final Options GREEDY = Options.DEFAULT.withTemperature(0);
    static final List<Message> SUM = List.of(Message.user("What is 17 + 25? Reply with just the number."));
    static Path gguf;
    static LlamaModel model;

    @BeforeAll
    static void load() {
        gguf = ChatTemplatesIT.cached(W.repo, W.modelFile);   // the native library and the file, or skip
        model = new LlamaModel(W, -1, 4096);
    }

    @AfterAll
    static void close() { if (model != null) model.close(); }

    /** The same reasoning and answer as llama.cpp's own llama-server on the same file ({@code chat/granite-4.2-8b.txt}). */
    @Test void answersAsLlamaServerDoes() { ChatReference.check("granite-4.2-8b", model); }

    /** Its template calls tools in a format of its own and takes thinking, as the catalogue declares. */
    @Test void listsTheTraitsItsTemplateHas() {
        assertEquals(Set.of(Capability.TOOLS, Capability.THINKING), ChatTemplates.SHARED.traits(gguf));
    }

    @Test void reasonsApartFromItsAnswer() {
        var answer = new StringBuilder();
        var reasoning = new StringBuilder();
        var r = model.chat(SUM, GREEDY.withMaxTokens(2048), answer::append, reasoning::append);
        System.out.printf("granite-4.2-8b: %d tokens%n  reasoning: %s%n  answer: %s%n", r.generatedTokens(), r.reasoning(), r.text());
        assertFalse(r.reasoning().isBlank(), "no reasoning: " + r);
        assertFalse(r.text().contains("<think>") || r.text().contains("</think>"), r.text());
        assertTrue(r.text().contains("42"), r.text());
        assertFalse(answer.isEmpty() || reasoning.isEmpty(), r.toString());
    }

    /** Its template closes the {@code <think>} block at once when thinking is off: the answer comes with no reasoning. */
    @Test void answersWithoutReasoningWhenThinkingIsOff() {
        var r = model.chat(SUM, GREEDY.withMaxTokens(256).withThinking(false));
        System.out.printf("granite-4.2-8b, thinking off: %d tokens, %s%n", r.generatedTokens(), r.text());
        assertTrue(r.reasoning().isBlank(), "reasoned: " + r.reasoning());
        assertTrue(r.text().contains("42"), r.text());
    }

    /** Its template takes a low reasoning effort, which asks for briefer reasoning: it reasons less, and still answers. */
    @Test void reasonsLessAtALowEffort() {
        var question = List.of(Message.user("What is 17 * 23? Reply with just the number."));
        var full = model.chat(question, GREEDY.withMaxTokens(4096));
        var low = model.chat(question, GREEDY.withMaxTokens(4096).withReasoningEffort("low"));
        System.out.printf("granite-4.2-8b: %d tokens at the default effort, %d at low%n", full.generatedTokens(), low.generatedTokens());
        assertTrue(full.text().contains("391") && low.text().contains("391"), full.text() + " / " + low.text());
        assertFalse(low.reasoning().isBlank(), "no reasoning at low: " + low);
        assertTrue(low.generatedTokens() < full.generatedTokens(), low.generatedTokens() + " >= " + full.generatedTokens());
    }

    /** It reasons, then calls get_weather for Paris in its template's own format. */
    @Test void callsTheToolAQuestionNeeds() {
        Object r = Json.parse(model.chatJson(GenericToolsIT.WEATHER.formatted(2048), null));
        System.out.println("granite-4.2-8b tools: " + r);
        assertEquals("tool_calls", Json.get(r, "finish_reason"), String.valueOf(r));
        assertEquals("get_weather", Json.get(r, "message", "tool_calls", 0, "function", "name"));
        String city = (String) Json.get(Json.parse((String) Json.get(r, "message", "tool_calls", 0, "function", "arguments")),
                "city");
        assertTrue(city.equalsIgnoreCase("Paris"), city);
    }

    /** A reply constrained to a JSON schema is the object the schema asks for, with thinking on and off. */
    @Test void answersInAJsonSchema() {
        String schema = "{\"type\":\"object\",\"properties\":{\"capital\":{\"type\":\"string\"}},\"required\":[\"capital\"]}";
        for (boolean thinking : List.of(false, true)) {
            String json = model.extract(List.of(Message.user("What is the capital of France?")), schema,
                    GREEDY.withMaxTokens(2048).withThinking(thinking));
            System.out.printf("granite-4.2-8b, thinking %s: %s%n", thinking, json);
            Object capital = Json.get(assertDoesNotThrow(() -> Json.parse(json), json), "capital");
            assertEquals("paris", String.valueOf(capital).strip().toLowerCase(java.util.Locale.ROOT), json);
        }
    }
}
