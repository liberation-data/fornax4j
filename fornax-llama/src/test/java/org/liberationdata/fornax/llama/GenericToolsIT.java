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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Gemma 2 2B calls tools through the generic format, in-process as a server runs it, and through
 * {@link LlamaModel#chatJson} on its own (isolated too): its chat template has no tool-call format (llama.cpp's
 * autoparser finds none), so without it the tools would be dropped. It calls the tool a question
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

    /** An engine request for the weather in Paris with get_weather as its tool, and max_tokens to fill in. */
    static final String WEATHER = """
            {"messages": [{"role": "user", "content": "What's the weather like in Paris right now?"}],
             "tools": [{"type": "function", "function": {"name": "get_weather", "description": "The current weather in a city",
               "parameters": {"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]}}}],
             "temperature": 0, "seed": 1, "max_tokens": %d}""";

    /**
     * {@link LlamaModel#chatJson} on its own takes the generic format too, as Studio's in-process chat calls it: the
     * tools aren't dropped, a reply cut off by max_tokens fails rather than returning raw JSON, and the call and its
     * result go back as text on a turn without tools.
     */
    @Test void llamaModelsOwnChatJsonCallsTheToolsToo() {
        try (var m = new LlamaModel(ChatTemplatesIT.cached(REPO, FILE).toString(), -1, 2048)) {
            assertCallsTheToolAndCutOffFails(m);
        }
    }

    /**
     * An isolated model's worker takes the generic format, and this JVM never loads the engine library to read the
     * template, as it loads none for an isolated model. In a JVM of its own, where nothing else has loaded it; Linux,
     * for {@code /proc/self/maps}.
     */
    @Test void anIsolatedModelsWorkerCallsTheToolsAndThisJvmLoadsNoLibrary() throws Exception {
        String gguf = ChatTemplatesIT.cached(REPO, FILE).toString();
        assumeTrue(Files.isReadable(Path.of("/proc/self/maps")), "Linux only");
        List<String> cmd = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Dfornax.library.path=" + System.getProperty("fornax.library.path"),
                "-Dfornax.allowCpu=true", "-cp", System.getProperty("java.class.path"), Isolated.class.getName(), gguf);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(5, TimeUnit.MINUTES), "the child ended");
        System.out.println(out);
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("library=false"), "the template was read in the worker: " + out);
    }

    /** Runs {@link #assertCallsTheToolAndCutOffFails} on the GGUF in args[0], isolated, and says what this JVM loaded. */
    static final class Isolated {
        public static void main(String[] args) throws Exception {
            try (var m = LlamaModel.isolated(args[0], null, -1, 2048)) { assertCallsTheToolAndCutOffFails(m); }
            boolean loaded = Files.readString(Path.of("/proc/self/maps")).contains(System.mapLibraryName("fornax_llama"));
            System.out.println("library=" + loaded);
        }
    }

    static void assertCallsTheToolAndCutOffFails(LlamaModel m) {
        Object r = Json.parse(m.chatJson(WEATHER.formatted(256), null));
        System.out.println("LlamaModel.chatJson: " + Json.write(r));
        assertEquals("tool_calls", Json.get(r, "finish_reason"));
        assertEquals("get_weather", Json.get(r, "message", "tool_calls", 0, "function", "name"));
        assertEquals("Paris", Json.get(Json.parse((String) Json.get(r, "message", "tool_calls", 0, "function", "arguments")),
                "city"));
        var x = assertThrows(IllegalStateException.class, () -> m.chatJson(WEATHER.formatted(3), null));
        assertTrue(x.getMessage().contains("the reply was cut off at max_tokens"), x.getMessage());
        // the call and its result on a turn without tools: written as text, which the template, insisting that user
        // and assistant take turns, would refuse as a tool message
        Object call = Json.get(r, "message", "tool_calls", 0);
        String history = """
                {"messages": [{"role": "user", "content": "What's the weather like in Paris right now?"},
                  {"role": "assistant", "content": "", "tool_calls": [%s]},
                  {"role": "tool", "tool_call_id": "%s", "content": "{\\"temperature_c\\": 18, \\"sky\\": \\"cloudy\\"}"}],
                 "temperature": 0, "seed": 1, "max_tokens": 256}""".formatted(Json.write(call), Json.get(call, "id"));
        Object answer = Json.parse(m.chatJson(history, null));
        System.out.println("LlamaModel.chatJson, from the result without tools: " + Json.write(answer));
        assertEquals("stop", Json.get(answer, "finish_reason"), Json.write(answer));
        assertFalse(((String) Json.get(answer, "message", "content")).isBlank(), Json.write(answer));
    }
}
