package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Chat;
import org.liberationdata.fornax.api.ChatDelta;
import org.liberationdata.fornax.api.ChatRequest;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Message;
import org.liberationdata.fornax.api.Reply;
import org.liberationdata.fornax.api.Tool;
import org.liberationdata.fornax.api.internal.Json;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Gemma 2 2B calls tools through the generic format, in-process as a server runs it: its chat template has no tool-call
 * format (llama.cpp's autoparser finds none), so without it the tools would be dropped. It calls the tool a question
 * needs, with the arguments it asks for; answers a question no tool fits; and answers from a tool's result on the next
 * turn, which the template, insisting that user and assistant take turns, could not hold as a tool message (and on
 * one without tools, it still renders, as it does with the user's own message straight after the result). At
 * temperature 0 with a seed. Skipped when the model isn't in the Hugging Face cache or the native library isn't built.
 */
class GenericToolsIT {
    static final String REPO = "bartowski/gemma-2-2b-it-GGUF", FILE = "gemma-2-2b-it-Q4_K_M.gguf";
    static final List<Tool> TOOLS = List.of(new Tool("get_weather", "The current weather in a city", """
            {"type": "object", "properties": {"city": {"type": "string", "description": "The city's name"}},
             "required": ["city"]}"""));

    static Fornax fornax;
    static Chat chat;

    @BeforeAll
    static void open() {
        String gguf = ChatTemplatesIT.cached(REPO, FILE).toString();
        fornax = Fornax.open(FornaxConfig.local());
        chat = fornax.chat(gguf);
    }

    @AfterAll
    static void close() { if (fornax != null) fornax.close(); }

    static ChatRequest ask(List<Message> messages) {
        return ChatRequest.of(messages).withTools(TOOLS).withTemperature(0).withSeed(1).withMaxTokens(256);
    }

    @Test void itListsToolsThroughTheGenericFormat() {
        assertTrue(chat.capabilities().containsAll(List.of(Capability.TOOLS, Capability.GENERIC_TOOLS)),
                chat.capabilities().toString());
    }

    @Test void itCallsTheToolAQuestionNeedsWithItsArguments() {
        Reply r = chat.chat(ask(List.of(Message.user("What's the weather like in Paris right now?"))), d -> {});
        System.out.println("a call: " + r);
        assertEquals("tool_calls", r.finishReason(), r.toString());
        assertEquals(1, r.toolCalls().size(), r.toString());
        assertEquals("get_weather", r.toolCalls().getFirst().name());
        assertEquals("Paris", Json.get(Json.parse(r.toolCalls().getFirst().arguments()), "city"), r.toString());
        assertEquals("", r.text());
    }

    @Test void itAnswersAQuestionNoToolFits() {
        List<String> streamed = new CopyOnWriteArrayList<>();
        Reply r = chat.chat(ask(List.of(Message.user("What is 7 times 6? Reply with just the number."))), d -> {
            if (d.kind() == ChatDelta.Kind.TEXT) streamed.add(d.text());
        });
        System.out.println("an answer: " + r);
        assertEquals(List.of(), r.toolCalls(), r.toString());
        assertEquals("stop", r.finishReason());
        assertTrue(r.text().contains("42"), r.text());
        assertEquals(List.of(r.text()), streamed, "the answer, whole, at the end");
    }

    @Test void itAnswersFromAToolsResult() {
        var question = Message.user("What's the weather like in Paris right now?");
        Reply call = chat.chat(ask(List.of(question)), d -> {});
        assertEquals(1, call.toolCalls().size(), call.toString());
        Reply r = chat.chat(ask(List.of(question, call.message(),
                Message.tool(call.toolCalls().getFirst().id(), "{\"temperature_c\": 18, \"sky\": \"cloudy\"}"))), d -> {});
        System.out.println("from the result: " + r);
        assertEquals(List.of(), r.toolCalls(), r.toString());
        assertTrue(r.text().contains("18"), r.text());
    }

    /**
     * A turn that calls no tools after one that did is answered, not refused by the template: the earlier call and
     * result still go back as text it holds, through {@code chat(messages)} as through a request. What the model makes
     * of them is its own affair.
     */
    @Test void itAnswersFromAToolsResultOnATurnWithoutTools() {
        var question = Message.user("What's the weather like in Paris right now?");
        Reply call = chat.chat(ask(List.of(question)), d -> {});
        assertEquals(1, call.toolCalls().size(), call.toString());
        Reply r = chat.chat(ChatRequest.of(List.of(question, call.message(),
                Message.tool(call.toolCalls().getFirst().id(), "{\"temperature_c\": 18, \"sky\": \"cloudy\"}")))
                .withTemperature(0).withSeed(1).withMaxTokens(256), d -> {});
        System.out.println("from the result, no tools: " + r);
        assertEquals(List.of(), r.toolCalls(), r.toString());
        assertEquals("stop", r.finishReason(), r.toString());
        assertFalse(r.text().isBlank(), r.toString());
        var history = List.of(question, call.message(),
                Message.tool(call.toolCalls().getFirst().id(), "{\"temperature_c\": 18, \"sky\": \"cloudy\"}"));
        for (Reply plain : List.of(chat.chat(history), chat.chatAsync(history).join())) {
            System.out.println("from the result, chat(messages): " + plain);
            assertFalse(plain.text().isBlank(), plain.toString());
        }
    }

    /**
     * The user's message straight after a tool's result is answered, not refused by the template as a second user turn
     * in a row: the result starts it.
     */
    @Test void itTakesAUserMessageStraightAfterAToolsResult() {
        var question = Message.user("What's the weather like in Paris right now?");
        Reply call = chat.chat(ask(List.of(question)), d -> {});
        assertEquals(1, call.toolCalls().size(), call.toString());
        Reply r = chat.chat(ask(List.of(question, call.message(),
                Message.tool(call.toolCalls().getFirst().id(), "{\"temperature_c\": 18, \"sky\": \"cloudy\"}"),
                Message.user("Is it warm enough for a picnic?"))), d -> {});
        System.out.println("a user message after the result: " + r);
        assertFalse(r.text().isBlank() && r.toolCalls().isEmpty(), r.toString());
    }

    /** A reply cut off by max_tokens before its call is complete fails, saying so, rather than returning raw JSON. */
    @Test void aReplyCutOffByMaxTokensFailsSayingSo() {
        var ask = ask(List.of(Message.user("What's the weather like in Paris right now?"))).withMaxTokens(3);
        var x = assertThrows(IllegalArgumentException.class, () -> chat.chat(ask, d -> {}));
        System.out.println("cut off: " + x.getMessage());
        assertTrue(x.getMessage().startsWith("the reply was cut off at max_tokens (finish_reason \"length\")"), x.getMessage());
    }

    /**
     * {@link LlamaModel#chatJson} on its own takes the generic format too, as Studio's in-process chat calls it: the
     * tools aren't dropped, and a reply cut off by max_tokens fails rather than returning raw JSON.
     */
    @Test void llamaModelsOwnChatJsonCallsTheToolsToo() {
        String tools = """
                [{"type": "function", "function": {"name": "get_weather", "description": "The current weather in a city",
                  "parameters": {"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]}}}]""";
        try (var m = new LlamaModel(ChatTemplatesIT.cached(REPO, FILE).toString(), -1, 2048)) {
            String request = """
                    {"messages": [{"role": "user", "content": "What's the weather like in Paris right now?"}], "tools": %s,
                     "temperature": 0, "seed": 1, "max_tokens": %d}""";
            Object r = Json.parse(m.chatJson(request.formatted(tools, 256), null));
            System.out.println("LlamaModel.chatJson: " + Json.write(r));
            assertEquals("tool_calls", Json.get(r, "finish_reason"));
            assertEquals("get_weather", Json.get(r, "message", "tool_calls", 0, "function", "name"));
            assertEquals("Paris", Json.get(Json.parse((String) Json.get(r, "message", "tool_calls", 0, "function", "arguments")),
                    "city"));
            var x = assertThrows(IllegalStateException.class, () -> m.chatJson(request.formatted(tools, 3), null));
            assertTrue(x.getMessage().contains("the reply was cut off at max_tokens"), x.getMessage());
        }
    }
}
