package org.fornax4j.server;

import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.helpers.ChatCompletionAccumulator;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import dev.langchain4j.model.output.FinishReason;
import io.micrometer.observation.ObservationRegistry;
import org.fornax4j.http.TestHttpServers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.setup.OpenAiSetup;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.fornax4j.Json.quote;

/**
 * A streamed reply's tool calls, as the OpenAI clients Java applications use read them (#392): OpenAI's SDK (with its
 * accumulator), Spring AI's OpenAiChatModel (Embabel's) and LangChain4j's OpenAiStreamingChatModel. Each call's
 * arguments come in several deltas, and each reader must put them back together under the call's id and name.
 */
class ClientReadersTest {
    private static final String KEY = "not-needed", MODEL = "qwen3-4b";
    private static final Call WEATHER = new Call(null, "get_weather", "{\"city\": \"Oslo\"}");
    private static final Call TIME = new Call(null, "get_time", "{\"timezone\": \"Asia/Tokyo\"}");

    private final StubEngines engines = new StubEngines();
    private FornaxServer server;

    /** A call as a reader gives it back, and the reply's finish reason in OpenAI's words. */
    record Call(String id, String name, String arguments) {}
    record Reply(List<Call> calls, String finish) {}

    interface Reader { Reply read(String baseUrl) throws Exception; }

    @BeforeEach void start() throws Exception {
        server = FornaxServer.builder().port(0).engines(engines).log(s -> {}).build().start();
    }

    @AfterEach void stop() { server.close(); }

    private String baseUrl() { return "http://127.0.0.1:" + server.port() + "/v1"; }

    @Test void openAisSdkReadsStreamedCalls() throws Exception { readsStreamedCalls(ClientReadersTest::openAi); }

    @Test void springAiReadsStreamedCalls() throws Exception { readsStreamedCalls(ClientReadersTest::springAi); }

    @Test void langChain4jReadsStreamedCalls() throws Exception { readsStreamedCalls(ClientReadersTest::langChain4j); }

    /** One call, then two, each call's arguments over several engine pieces. */
    private void readsStreamedCalls(Reader reader) throws Exception {
        engines.pieces = List.of();
        engines.finish = "tool_calls";
        stream(List.of(WEATHER), List.of(
                piece(0, "get_weather", "{\"ci"), piece(0, null, "ty\": \"Os"), piece(0, null, "lo\"}")));
        assertCalls(List.of(WEATHER), reader.read(baseUrl()));

        stream(List.of(WEATHER, TIME), List.of(
                piece(0, "get_weather", "{\"ci"), piece(0, null, "ty\": \"Os"), piece(0, null, "lo\"}"),
                piece(1, "get_time", ""), piece(1, null, "{\"timezone\": "), piece(1, null, "\"Asia/"),
                piece(1, null, "Tokyo\"}")));
        assertCalls(List.of(WEATHER, TIME), reader.read(baseUrl()));
    }

    /** The engine's pieces, and its whole message's tool_calls, which agree with them. */
    private void stream(List<Call> calls, List<String> pieces) {
        engines.toolPieces = pieces;
        engines.toolCalls = calls.stream().map(c -> "{\"id\": \"call_0\", \"type\": \"function\", \"function\": {\"name\": "
                + quote(c.name()) + ", \"arguments\": " + quote(c.arguments()) + "}}").toList().toString();
    }

    private static String piece(int index, String name, String arguments) {
        return "{\"index\": " + index + (name == null ? "" : ", \"name\": " + quote(name)) + ", \"arguments\": " + quote(arguments) + "}";
    }

    /** The names and the whole arguments, in order, each under an id of the server's, a different one for each call. */
    private static void assertCalls(List<Call> expected, Reply reply) {
        assertEquals("tool_calls", reply.finish());
        assertEquals(expected.size(), reply.calls().size(), reply.toString());
        var ids = new HashSet<String>();
        for (int i = 0; i < expected.size(); i++) {
            Call got = reply.calls().get(i);
            assertEquals(expected.get(i).name(), got.name(), reply.toString());
            assertEquals(expected.get(i).arguments(), got.arguments(), reply.toString());
            assertTrue(got.id() != null && got.id().matches("call_[0-9a-f]{24}"), reply.toString());
            ids.add(got.id());
        }
        assertEquals(expected.size(), ids.size(), "an id for each call: " + reply);
    }

    /**
     * The calls interleaved, as some servers stream them: each call's opening delta, then their arguments by turns.
     * OpenAI's API doesn't, and LangChain4j's reader can't take it: going back to index 0 it starts a new call, with no
     * name. That is why StreamedCalls ends each call before the next begins.
     */
    @Test void langChain4jRefusesInterleavedCalls() throws Exception {
        List<String> deltas = List.of(
                "{\"role\": \"assistant\", \"content\": \"\"}",
                "{\"tool_calls\": [{\"index\": 0, \"id\": \"call_a\", \"type\": \"function\", \"function\": {\"name\": \"get_weather\", \"arguments\": \"\"}}]}",
                "{\"tool_calls\": [{\"index\": 1, \"id\": \"call_b\", \"type\": \"function\", \"function\": {\"name\": \"get_time\", \"arguments\": \"\"}}]}",
                "{\"tool_calls\": [{\"index\": 0, \"function\": {\"arguments\": " + quote(WEATHER.arguments()) + "}}]}",
                "{\"tool_calls\": [{\"index\": 1, \"function\": {\"arguments\": " + quote(TIME.arguments()) + "}}]}");
        StringBuilder sse = new StringBuilder();
        for (String d : deltas) sse.append(event(d, null));
        sse.append(event("{}", "tool_calls")).append("data: [DONE]\n\n");
        HttpServer interleaving = TestHttpServers.create(new InetSocketAddress("127.0.0.1", 0));
        interleaving.createContext("/v1/chat/completions", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] body = sse.toString().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, body.length);
            try (var out = ex.getResponseBody()) { out.write(body); }
        });
        interleaving.start();
        try {
            String base = "http://127.0.0.1:" + interleaving.getAddress().getPort() + "/v1";
            var failed = assertThrows(ExecutionException.class, () -> langChain4j(base));
            assertTrue(String.valueOf(failed.getCause().getMessage()).contains("name cannot be null or blank"), failed.getCause().toString());
        } finally {
            TestHttpServers.stop(interleaving);
        }
    }

    private static String event(String delta, String finish) {
        return "data: {\"id\": \"chatcmpl-1\", \"object\": \"chat.completion.chunk\", \"created\": 1, \"model\": \"" + MODEL
                + "\", \"choices\": [{\"index\": 0, \"delta\": " + delta + ", \"finish_reason\": "
                + (finish == null ? "null" : quote(finish)) + "}]}\n\n";
    }

    private static Reply openAi(String baseUrl) {
        var client = OpenAIOkHttpClient.builder().baseUrl(baseUrl).apiKey(KEY).maxRetries(0).timeout(Duration.ofSeconds(10)).build();
        try {
            var params = ChatCompletionCreateParams.builder().model(MODEL).addUserMessage("Weather in Oslo, time in Tokyo?").build();
            var accumulator = ChatCompletionAccumulator.create();
            try (var stream = client.chat().completions().createStreaming(params)) {
                stream.stream().forEach(accumulator::accumulate);
            }
            var choice = accumulator.chatCompletion().choices().getFirst();
            var calls = new ArrayList<Call>();
            for (var c : choice.message().toolCalls().orElseThrow())
                calls.add(new Call(c.asFunction().id(), c.asFunction().function().name(), c.asFunction().function().arguments()));
            return new Reply(calls, choice.finishReason().equals(ChatCompletion.Choice.FinishReason.TOOL_CALLS)
                    ? "tool_calls" : choice.finishReason().toString());
        } finally {
            client.close();
        }
    }

    /** Spring AI 2 leaves running the tools to its callers (ToolCallAdvisor), so the model gives the calls back. */
    private static Reply springAi(String baseUrl) {
        var sync = OpenAiSetup.setupSyncClient(baseUrl, KEY, null, null, null, null, false, false, MODEL,
                Duration.ofSeconds(10), 0, null, Map.of(), ObservationRegistry.NOOP, null, List.of());
        var async = OpenAiSetup.setupAsyncClient(baseUrl, KEY, null, null, null, null, false, false, MODEL,
                Duration.ofSeconds(10), 0, null, Map.of(), ObservationRegistry.NOOP, null, List.of());
        try {
            var model = OpenAiChatModel.builder().openAiClient(sync).openAiClientAsync(async)
                    .options(OpenAiChatOptions.builder().model(MODEL).build()).build();
            var responses = model.stream(new Prompt("Weather in Oslo, time in Tokyo?")).collectList().block(Duration.ofSeconds(15));
            var last = responses.stream().filter(r -> r.getResult() != null && r.getResult().getOutput().hasToolCalls())
                    .reduce((a, b) -> b).orElseThrow(() -> new AssertionError("no tool calls in " + responses));
            var calls = last.getResult().getOutput().getToolCalls().stream().map(c -> new Call(c.id(), c.name(), c.arguments())).toList();
            String finish = last.getResult().getMetadata().getFinishReason();
            return new Reply(calls, "TOOL_CALLS".equals(finish) ? "tool_calls" : finish);
        } finally {
            try { async.close(); } finally { sync.close(); }
        }
    }

    /** Its failure, as the handler is given it, is the ExecutionException's cause. */
    private static Reply langChain4j(String baseUrl) throws Exception {
        var model = OpenAiStreamingChatModel.builder().baseUrl(baseUrl).apiKey(KEY).modelName(MODEL)
                .timeout(Duration.ofSeconds(10)).build();
        var done = new CompletableFuture<dev.langchain4j.model.chat.response.ChatResponse>();
        model.chat(dev.langchain4j.model.chat.request.ChatRequest.builder()
                .messages(UserMessage.from("Weather in Oslo, time in Tokyo?")).build(), new StreamingChatResponseHandler() {
                    @Override public void onCompleteResponse(dev.langchain4j.model.chat.response.ChatResponse r) { done.complete(r); }
                    @Override public void onError(Throwable error) { done.completeExceptionally(error); }
                });
        var response = done.get(15, TimeUnit.SECONDS);
        var calls = response.aiMessage().toolExecutionRequests().stream().map(c -> new Call(c.id(), c.name(), c.arguments())).toList();
        return new Reply(calls, response.finishReason() == FinishReason.TOOL_EXECUTION ? "tool_calls" : String.valueOf(response.finishReason()));
    }
}
