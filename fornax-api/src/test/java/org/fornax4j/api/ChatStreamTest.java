package org.fornax4j.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.internal.ChatAssembly;
import org.fornax4j.api.internal.Json;
import org.fornax4j.api.internal.Requests;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The streamed, tools-capable chat ({@link Chat#chat(ChatRequest, java.util.function.Consumer)}): the request as it is
 * checked and sent, the stream as it is read and put together, and fornax-api's client against a stand-in Fornax4j
 * Server that streams as the real one does (the real one's own test, with fornax-api's client, is fornax-server's
 * ApiChatTest).
 */
class ChatStreamTest {

    HttpServer server;
    URI url;
    final Map<String, String> seen = new ConcurrentHashMap<>();
    final CountDownLatch slowArrived = new CountDownLatch(1), slowAborted = new CountDownLatch(1);

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // its handlers off the dispatcher thread, which stop joins with no timeout (#1290)
        server.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        server.createContext("/", this::handle);
        server.start();
        url = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() { server.stop(0); ((ExecutorService) server.getExecutor()).shutdownNow(); }

    static final String CHUNK = "data: {\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":%s,\"finish_reason\":%s}]}\n\n";

    /** As Fornax4j Server streams a reply with reasoning, then content, then a tool call in two pieces, then usage. */
    static final String STREAM = CHUNK.formatted("{\"role\":\"assistant\",\"content\":\"\"}", "null")
            + CHUNK.formatted("{\"reasoning_content\":\"Weather \"}", "null")
            + CHUNK.formatted("{\"reasoning_content\":\"first.\"}", "null")
            + CHUNK.formatted("{\"content\":\"Let me \"}", "null")
            + CHUNK.formatted("{\"content\":\"look.\"}", "null")
            + CHUNK.formatted("{\"tool_calls\":[{\"index\":0,\"id\":\"call_abc\",\"type\":\"function\",\"function\":{\"name\":\"weather\",\"arguments\":\"{\\\"ci\"}}]}", "null")
            + CHUNK.formatted("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"ty\\\":\\\"Oslo\\\"}\"}}]}", "null")
            + CHUNK.formatted("{}", "\"tool_calls\"")
            + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":9}}\n\n"
            + "data: [DONE]\n\n";

    /** A token as a Fornax4j Server lists one in logprobs.content: its text, logprob and UTF-8 bytes, one alternative. */
    static String token(String text, double logprob) {
        StringBuilder bytes = new StringBuilder();
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) bytes.append(bytes.isEmpty() ? "" : ",").append(b & 0xff);
        return "{\"token\":" + Json.quote(text) + ",\"logprob\":" + logprob + ",\"bytes\":[" + bytes
                + "],\"top_logprobs\":[{\"token\":\"?\",\"logprob\":" + (logprob - 1) + ",\"bytes\":[63]}]}";
    }

    /** A content chunk with these tokens in its logprobs.content, as a Fornax4j Server streams one (#667). */
    static String logprobsChunk(String content, String... tokens) {
        return "data: {\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":"
                + Json.quote(content) + "},\"logprobs\":{\"content\":[" + String.join(",", tokens)
                + "],\"refusal\":null},\"finish_reason\":null}]}\n\n";
    }

    /**
     * As a Fornax4j Server streams a reply with logprobs: reasoning with none, then content whose chunks each have the
     * tokens they finish ("é" split over two tokens, the first a chunk of its own with no content of its own to finish).
     */
    static final String LOGPROBS_STREAM = CHUNK.formatted("{\"role\":\"assistant\",\"content\":\"\"}", "null")
            + CHUNK.formatted("{\"reasoning_content\":\"Hmm.\"}", "null")
            + logprobsChunk("Caf", token("Caf", -0.1))
            + logprobsChunk("", "{\"token\":\"\",\"logprob\":-1.0,\"bytes\":[195],\"top_logprobs\":[]}")
            + logprobsChunk("\u00e9!", "{\"token\":\"\uFFFD\",\"logprob\":-0.5,\"bytes\":[169],\"top_logprobs\":[]}", token("!", -2))
            + CHUNK.formatted("{}", "\"stop\"")
            + "data: [DONE]\n\n";

    private void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        seen.put(path, body);
        if (path.startsWith("/v1/models/")) {
            String id = path.substring(11);
            send(ex, 200, "application/json", "{\"id\":\"" + id + "\",\"capabilities\":[\"chat\"" + (id.equals("seer") ? ",\"vision\"" : "") + "]}");
            return;
        }
        String model = (String) Json.map(Json.parse(body)).get("model");
        switch (model) {
            case "locked" -> send(ex, 401, "application/json", "{\"error\":{\"message\":\"a valid API key is required\","
                    + "\"type\":\"invalid_request_error\",\"code\":\"invalid_api_key\"}}");
            case "slow" -> slow(ex);
            case "midway" -> send(ex, 200, "text/event-stream", CHUNK.formatted("{\"content\":\"Hal\"}", "null")
                    + "data: {\"error\":{\"message\":\"" + ModelFailedException.FAILED + "\",\"type\":\"server_error\",\"code\":\"model_failed\"}}\n\n");
            // a prompt longer than the context, as Fornax4j Server refuses one: a 400, code context_length_exceeded,
            // with its message or (a proxy's trimming, say) without; or, once its stream has begun, an error event
            case "full" -> send(ex, 400, "application/json", "{\"error\":{\"message\":\"" + FULL + "\","
                    + "\"type\":\"invalid_request_error\",\"param\":\"messages\",\"code\":\"context_length_exceeded\"}}");
            case "full-unsaid" -> send(ex, 400, "application/json", "{\"error\":{\"code\":\"context_length_exceeded\"}}");
            case "full-midway" -> send(ex, 200, "text/event-stream", ": fornax loading\n\n"
                    + "data: {\"error\":{\"message\":\"" + FULL + "\",\"type\":\"invalid_request_error\","
                    + "\"param\":\"messages\",\"code\":\"context_length_exceeded\"}}\n\n");
            case "logprobs" -> send(ex, 200, "text/event-stream", LOGPROBS_STREAM);
            case "logprobs-whole" -> send(ex, 200, "application/json", "{\"object\":\"chat.completion\",\"choices\":[{\"index\":0,"
                    + "\"message\":{\"role\":\"assistant\",\"content\":\"Hi!\"},\"logprobs\":{\"content\":[" + token("Hi", -0.5)
                    + "," + token("!", -1) + "],\"refusal\":null},\"finish_reason\":\"stop\"}]}");
            default -> send(ex, 200, "text/event-stream", STREAM);
        }
    }

    /** A reply that goes on piece by piece until the client hangs up, as the server's generation stops then. */
    private void slow(HttpExchange ex) throws IOException {
        slowArrived.countDown();
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.sendResponseHeaders(200, 0);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (var out = ex.getResponseBody()) {
            while (System.nanoTime() < until) {
                out.write(CHUNK.formatted("{\"content\":\"and \"}", "null").getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(20);
            }
        } catch (IOException hungUp) {
            slowAborted.countDown();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void send(HttpExchange ex, int status, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, b.length);
        try (var out = ex.getResponseBody()) { out.write(b); }
    }

    /** The server's words for a prompt longer than the context. */
    static final String FULL = "the prompt is 9000 tokens, longer than the model's context of 8192";

    private Fornax remote() { return Fornax.open(FornaxConfig.builder().server(url, "k1").build()); }

    static final Tool WEATHER = new Tool("weather", "The weather in a city now",
            "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}},\"required\":[\"city\"]}");

    static final List<Message> ASK = List.of(Message.user("Weather in Oslo?"));

    // ---- the request ----

    @Test
    void sendsWhatTheRequestAsksForInOpenAIsShape() {
        byte[] png = FornaxTest.png(4, 2);
        var request = ChatRequest.of(List.of(Message.system("Be brief."), Message.user("What is this?", List.of(Image.of(png))),
                        Message.assistant("", List.of(new ToolCall("call_1", "weather", "{\"city\":\"Oslo\"}"))),
                        Message.tool("call_1", "sunny")))
                .withTools(List.of(WEATHER)).withResponseSchema("{\"type\":\"object\"}").withThinking(false)
                .withTemperature(0.7).withTopP(0.9).withMinP(0.05).withMaxTokens(64).withSeed(-1);
        Map<String, Object> body = Requests.chatCompletion("m", request);
        assertEquals("{\"model\":\"m\",\"messages\":[{\"role\":\"system\",\"content\":\"Be brief.\"},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,"
                + java.util.Base64.getEncoder().encodeToString(png) + "\"}},{\"type\":\"text\",\"text\":\"What is this?\"}]},"
                + "{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
                + "\"function\":{\"name\":\"weather\",\"arguments\":\"{\\\"city\\\":\\\"Oslo\\\"}\"}}]},"
                + "{\"role\":\"tool\",\"content\":\"sunny\",\"tool_call_id\":\"call_1\"}],"
                + "\"stream\":true,\"stream_options\":{\"include_usage\":true},"
                + "\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"weather\",\"description\":\"The weather in a city now\","
                + "\"parameters\":{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}},\"required\":[\"city\"]}}}],"
                + "\"response_format\":{\"type\":\"json_schema\",\"json_schema\":{\"name\":\"reply\",\"schema\":{\"type\":\"object\"}}},"
                + "\"chat_template_kwargs\":{\"enable_thinking\":false},"
                + "\"temperature\":0.7,\"top_p\":0.9,\"min_p\":0.05,\"max_tokens\":64,\"seed\":-1}", Json.write(body));

        Map<String, Object> engine = Requests.engineChat(request);
        assertEquals(body.get("messages"), engine.get("messages"), "the same messages in-process");
        assertEquals(body.get("tools"), engine.get("tools"));
        assertEquals(Map.of("type", "object"), engine.get("json_schema"), "response_format as the server gives the engine it");
        assertEquals(false, engine.get("enable_thinking"));
        assertEquals(true, engine.get("stream_reasoning"), "the reasoning streamed apart, as the server streams it");
        assertEquals(true, engine.get("stream_tool_calls"), "and the tool calls as they are written (#392)");
        assertEquals(List.of("temperature", "top_p", "min_p", "max_tokens", "seed"),
                engine.keySet().stream().filter(body::containsKey).filter(k -> !k.equals("messages") && !k.equals("tools")).toList());
        assertFalse(engine.containsKey("chat_template_kwargs") || engine.containsKey("model") || engine.containsKey("stream"));
    }

    /**
     * A tool choice and the parallel calls setting go to a server as OpenAI's tool_choice and parallel_tool_calls, and
     * in-process as the server gives the engine them: a named tool as required, with it alone (#390, #391).
     */
    @Test
    void toolChoiceAndParallelCallsGoAsTheServerTakesThem() {
        Tool a = new Tool("get_weather", null, "{\"type\":\"object\"}"), b = new Tool("get_time", null, "{\"type\":\"object\"}");
        ChatRequest r = ChatRequest.of(ASK).withTools(List.of(a, b)).withParallelToolCalls(false);
        for (ToolChoice c : List.of(ToolChoice.AUTO, ToolChoice.NONE, ToolChoice.REQUIRED)) {
            String mode = c.mode().name().toLowerCase(java.util.Locale.ROOT);
            assertEquals(mode, Requests.chatCompletion("m", r.withToolChoice(c)).get("tool_choice"));
            Map<String, Object> engine = Requests.engineChat(r.withToolChoice(c));
            assertEquals(mode, engine.get("tool_choice"));
            assertEquals(2, ((List<?>) engine.get("tools")).size());
            assertEquals(false, engine.get("parallel_tool_calls"));
        }
        ChatRequest named = r.withToolChoice(ToolChoice.of("get_time"));
        assertEquals("{\"type\":\"function\",\"function\":{\"name\":\"get_time\"}}", Json.write(Requests.chatCompletion("m", named).get("tool_choice")));
        assertEquals(false, Requests.chatCompletion("m", named).get("parallel_tool_calls"));
        Map<String, Object> engine = Requests.engineChat(named);
        assertEquals("required", engine.get("tool_choice"));
        assertEquals(List.of("get_time"), ((List<?>) engine.get("tools")).stream().map(t -> Json.get(t, "function", "name")).toList());
        var refused = assertThrows(IllegalArgumentException.class, () -> Requests.chat(r.withToolChoice(ToolChoice.of("get_news"))));
        assertTrue(refused.getMessage().contains("get_news"), refused.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Requests.chat(ChatRequest.of(ASK).withToolChoice(ToolChoice.REQUIRED)),
                "required with no tools, which the engine would drop");
        assertThrows(IllegalArgumentException.class, () -> new ToolChoice(ToolChoice.Mode.NONE, "get_time"));
        assertThrows(IllegalArgumentException.class, () -> ToolChoice.of(" "));
        ChatRequest kept = named.withTemperature(0.5).withMessages(ASK);
        assertEquals(ToolChoice.of("get_time"), kept.toolChoice(), "kept by the other withs");
        assertEquals(false, kept.parallelToolCalls());
    }

    /**
     * The penalties and logit biases go to a server as OpenAI's fields and in-process as the server gives the engine
     * them: the biases an object by token id, in order (#666). The other withs keep them.
     */
    @Test
    void penaltiesAndLogitBiasGoAsTheServerTakesThem() {
        ChatRequest r = ChatRequest.of(ASK).withFrequencyPenalty(0.5).withPresencePenalty(-1)
                .withLogitBias(Map.of(9454, -100.0, 15, 2.5));
        Map<String, Object> body = Requests.chatCompletion("m", r);
        assertEquals(List.of("model", "messages", "stream", "stream_options", "frequency_penalty", "presence_penalty", "logit_bias"),
                List.copyOf(body.keySet()));
        assertEquals("{\"15\":2.5,\"9454\":-100.0}", Json.write(body.get("logit_bias")));
        assertEquals(0.5, body.get("frequency_penalty"));
        assertEquals(-1.0, body.get("presence_penalty"));
        Map<String, Object> engine = Requests.engineChat(r);
        for (String key : List.of("frequency_penalty", "presence_penalty", "logit_bias")) assertEquals(body.get(key), engine.get(key), key);
        ChatRequest kept = r.withTemperature(0.2).withMessages(ASK).withTools(List.of(WEATHER));
        assertEquals(0.5, kept.frequencyPenalty());
        assertEquals(-1.0, kept.presencePenalty());
        assertEquals(Map.of(9454, -100.0, 15, 2.5), kept.logitBias());
        assertEquals(Map.of(), ChatRequest.of(ASK).logitBias(), "none, not null");
        assertFalse(Requests.engineChat(ChatRequest.of(ASK).withLogitBias(Map.of())).containsKey("logit_bias"), "empty sends nothing");
    }

    /**
     * withLogprobs goes to a server as OpenAI's logprobs and top_logprobs, and in-process as the server gives the engine
     * them (#683); the other withs keep it, and none is asked for unless it is set.
     */
    @Test
    void logprobsGoAsTheServerTakesThem() {
        ChatRequest r = ChatRequest.of(ASK).withLogprobs(3);
        Map<String, Object> body = Requests.chatCompletion("m", r);
        assertEquals(List.of("model", "messages", "stream", "stream_options", "logprobs", "top_logprobs"), List.copyOf(body.keySet()));
        assertEquals(true, body.get("logprobs"));
        assertEquals(3, body.get("top_logprobs"));
        Map<String, Object> engine = Requests.engineChat(r);
        for (String key : List.of("logprobs", "top_logprobs")) assertEquals(body.get(key), engine.get(key), key);
        assertEquals(3, r.withTemperature(0.2).withMessages(ASK).withTools(List.of(WEATHER)).withLogitBias(Map.of(1, 1.0)).logprobs());
        assertNull(ChatRequest.of(ASK).logprobs(), "none, unless asked");
        assertEquals(0, Requests.chatCompletion("m", ChatRequest.of(ASK).withLogprobs(0)).get("top_logprobs"), "the tokens alone");
        var old = new ChatRequest(ASK, List.of(), null, null, null, null, null, null, null, null, null, 0.5, null, null);
        assertNull(old.logprobs(), "the constructor from before logprobs asks for none");
        assertEquals(0.5, old.frequencyPenalty());
    }

    @Test
    void leavesWhatIsntAskedForToTheModel() {
        Map<String, Object> body = Requests.chatCompletion("m", ChatRequest.of(ASK));
        assertEquals(List.of("model", "messages", "stream", "stream_options"), List.copyOf(body.keySet()));
        assertEquals(List.of("messages", "stream_reasoning", "stream_tool_calls"), List.copyOf(Requests.engineChat(ChatRequest.of(ASK)).keySet()));
        assertEquals(true, Requests.chatCompletion("m", ChatRequest.of(ASK).withThinking(true)).get("chat_template_kwargs")
                instanceof Map<?, ?> k && Boolean.TRUE.equals(k.get("enable_thinking")));
    }

    /** Refused before anything is sent, with the message a server's 400 gives, so both sides refuse alike. */
    @Test
    void refusesWhatAServerWouldBeforeSending() {
        var ok = ChatRequest.of(ASK);
        assertRefused("messages can't be empty", ok.withMessages(List.of()));
        assertRefused("temperature must be a number from 0 to 2", ok.withTemperature(2.5));
        assertRefused("temperature must be a number from 0 to 2", ok.withTemperature(Double.NaN));
        assertRefused("top_p must be a number from 0 to 1", ok.withTopP(-0.1));
        assertRefused("min_p must be a number from 0 to 1", ok.withMinP(1.5));
        assertRefused("max_tokens must be a whole number (1 or more)", ok.withMaxTokens(0));
        assertRefused("the response schema must be a JSON schema object", ok.withResponseSchema("[1]"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Requests.chat(ok.withResponseSchema("{"))).getMessage()
                .startsWith("the response schema isn't JSON"));
        assertRefused("an image must be a PNG's bytes (Image.of reads one)",
                ok.withMessages(List.of(Message.user("look", List.of(new Image("GIF89a..".getBytes(StandardCharsets.UTF_8), 1, 1))))));
        var big = Image.of(header(FornaxTest.png(1, 1), 8192, 8193));
        assertRefused("the images can have at most 67 megapixels in all; scale them down",
                ok.withMessages(List.of(Message.user("look", List.of(big)))));
        // the size its header gives, as the server and the engine read it, whatever the Image says
        var lying = new Image(header(FornaxTest.png(1, 1), 10_000, 10_000), 1, 1);
        assertRefused("the images can have at most 67 megapixels in all; scale them down",
                ok.withMessages(List.of(Message.user("look", List.of(lying)))));
        assertDoesNotThrow(() -> Requests.chat(ok.withMessages(List.of(Message.user("look",
                List.of(new Image(FornaxTest.png(1, 1), 8192, 8193)))))), "a small image that says it is big is small");
        var half = Image.of(header(FornaxTest.png(1, 1), 8192, 4097));   // each under the limit, the two over it
        assertDoesNotThrow(() -> Requests.chat(ok.withMessages(List.of(Message.user("look", List.of(half))))));
        assertRefused("the images can have at most 67 megapixels in all; scale them down",
                ok.withMessages(List.of(Message.user("look", List.of(half)), Message.user("and", List.of(half)))));
        assertRefused("frequency_penalty must be a number from -2 to 2", ok.withFrequencyPenalty(2.5));
        assertRefused("presence_penalty must be a number from -2 to 2", ok.withPresencePenalty(Double.NaN));
        assertRefused("logit_bias's values must be numbers from -100 to 100", ok.withLogitBias(Map.of(15, 100.5)));
        assertRefused("logit_bias's values must be numbers from -100 to 100", ok.withLogitBias(Map.of(15, Double.NEGATIVE_INFINITY)));
        assertRefused("logit_bias's keys must be token ids (whole numbers, 0 or more), not -1", ok.withLogitBias(Map.of(-1, 1.0)));
        assertRefused("top_logprobs can be at most 20", ok.withLogprobs(21));
        assertRefused("top_logprobs must be a whole number (0 or more)", ok.withLogprobs(-1));
        assertDoesNotThrow(() -> Requests.chat(ok.withLogprobs(0)));
        assertDoesNotThrow(() -> Requests.chat(ok.withLogprobs(Requests.MAX_TOP_LOGPROBS)));
        assertDoesNotThrow(() -> Requests.chat(ok.withFrequencyPenalty(-2).withPresencePenalty(2).withLogitBias(Map.of(0, -100.0, 1, 100.0))));
        assertSame(ok, Requests.chat(ok));
        assertDoesNotThrow(() -> Requests.chat(ok.withTemperature(0).withTopP(1).withMinP(0).withMaxTokens(1)));
        assertTrue(Requests.hasImages(ok.withMessages(List.of(Message.user("look", List.of(Image.of(FornaxTest.png(1, 1))))))));
        assertFalse(Requests.hasImages(ok));
    }

    /** A PNG's bytes with its header (IHDR) saying another size: how big an image is, to whoever reads it. */
    private static byte[] header(byte[] png, int width, int height) {
        byte[] out = png.clone();
        java.nio.ByteBuffer.wrap(out).putInt(16, width).putInt(20, height);
        return out;
    }

    private static void assertRefused(String message, ChatRequest r) {
        assertEquals(message, assertThrows(IllegalArgumentException.class, () -> Requests.chat(r)).getMessage());
    }

    @Test
    void messagesHoldWhatTheirRoleCanHave() {
        assertEquals("a tool message needs the id of the call it answers: Message.tool(id, content)",
                assertThrows(IllegalArgumentException.class, () -> new Message("tool", "x")).getMessage());
        assertThrows(IllegalArgumentException.class, () -> Message.tool(" ", "x"));
        assertEquals("only a tool message answers a call",
                assertThrows(IllegalArgumentException.class, () -> new Message("user", "x", List.of(), "call_1", List.of())).getMessage());
        assertEquals("only an assistant message calls tools", assertThrows(IllegalArgumentException.class,
                () -> new Message("user", "x", List.of(new ToolCall("c", "f", "{}")), null, List.of())).getMessage());
        assertEquals("only a user message has images", assertThrows(IllegalArgumentException.class,
                () -> new Message("system", "x", List.of(), null, List.of(new Image(new byte[] {1}, 1, 1)))).getMessage());
        assertEquals("role must be system, user, assistant or tool, not robot",
                assertThrows(IllegalArgumentException.class, () -> new Message("robot", "x")).getMessage());
        assertEquals(new Message("user", "x", List.of(), null, List.of()), Message.user("x"), "the two-part constructor, as before");
    }

    @Test
    void toolsAreNamedAndTheirParametersAreASchemaObject() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new Tool("get weather", null, "{}")).getMessage()
                .startsWith("a tool's name is 1 to 64 letters"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> new Tool("f", null, "{")).getMessage()
                .startsWith("tool f's parameters aren't JSON"));
        assertEquals("tool f's parameters must be a JSON schema object",
                assertThrows(IllegalArgumentException.class, () -> new Tool("f", null, "\"x\"")).getMessage());
        assertFalse(Json.write(Requests.chatCompletion("m", ChatRequest.of(ASK).withTools(List.of(new Tool("f", null, "{}")))))
                .contains("description"), "no description, none sent");
    }

    @Test
    void aPngGivesItsSizeFromItsHeader() {
        Image i = Image.of(FornaxTest.png(32, 16));
        assertEquals(32, i.width());
        assertEquals(16, i.height());
        assertThrows(IllegalArgumentException.class, () -> Image.of("GIF89a not a png at all".getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> Image.of(java.util.Arrays.copyOf(FornaxTest.png(1, 1), 23)), "no IHDR");
        assertThrows(IllegalArgumentException.class, () -> Image.of(header(FornaxTest.png(1, 1), 0, 1)), "no width");
        assertThrows(IllegalArgumentException.class, () -> Image.of(header(FornaxTest.png(1, 1), 1, -1)), "a negative height");
    }

    // ---- the stream ----

    @Test
    void readsReasoningContentAndToolCallsPutTogetherAcrossChunks() throws IOException {
        var server = new RemoteServer(url, null);
        try {
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            Reply r = server.events(stream(": keep-alive\n\nevent: chunk\nid: 1\n" + STREAM), new ChatAssembly(deltas::add));
            assertEquals(List.of(new ChatDelta("Weather ", true), new ChatDelta("first.", true), new ChatDelta("Let me ", false),
                    new ChatDelta("look.", false)), deltas.stream().filter(d -> d.kind() != ChatDelta.Kind.TOOL_CALL).toList(),
                    "in order, the empty role chunk left out");
            List<ToolCall> calls = deltas.stream().filter(d -> d.kind() == ChatDelta.Kind.TOOL_CALL).map(ChatDelta::call).toList();
            assertEquals(r.toolCalls().getFirst(), calls.getLast(), "the call as it took shape, ending as the reply's: " + calls);
            assertEquals("Let me look.", r.text());
            assertEquals("Weather first.", r.reasoning());
            assertEquals(List.of(new ToolCall("call_abc", "weather", "{\"city\":\"Oslo\"}")), r.toolCalls());
            assertEquals("tool_calls", r.finishReason());
            assertEquals(20, r.promptTokens());
            assertEquals(9, r.completionTokens());
            assertFalse(r.firstToken().isNegative() || r.elapsed().compareTo(r.firstToken()) < 0, r.toString());
        } finally { server.close(); }
    }

    /** Several calls at once by index, each with an id of its own; arguments an engine wrote as an object, as JSON. */
    @Test
    void putsSeveralToolCallsTogetherByIndex() throws IOException {
        var server = new RemoteServer(url, null);
        try {
            String calls = CHUNK.formatted("{\"tool_calls\":[{\"index\":1,\"id\":\"call_1\",\"function\":{\"name\":\"b\",\"arguments\":\"{}\"}},"
                    + "{\"index\":0,\"id\":\"call_0\",\"function\":{\"name\":\"a\",\"arguments\":{\"x\":1}}}]}", "\"tool_calls\"")
                    + "data: [DONE]\n\n";
            Reply r = server.events(stream(calls), new ChatAssembly(d -> {}));
            assertEquals(List.of("a", "b"), r.toolCalls().stream().map(ToolCall::name).toList());
            assertEquals("{\"x\":1}", r.toolCalls().getFirst().arguments());
            List<ChatDelta> now = new CopyOnWriteArrayList<>();
            assertEquals("{}", server.events(stream(CHUNK.formatted("{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"now\"}}]}",
                    "\"tool_calls\"") + "data: [DONE]\n\n"), new ChatAssembly(now::add)).toolCalls().getFirst().arguments(),
                    "a call with no arguments written has none");
            assertEquals("", now.getLast().call().arguments(), "its delta has them empty, as ChatDelta says: " + now);
            for (ToolCall c : r.toolCalls()) assertTrue(c.id().matches("call_[0-9a-f]{24}"), "an engine's numbered id replaced: " + c.id());
            assertEquals("", r.text());
            assertTrue(r.firstToken().compareTo(r.elapsed()) <= 0, "a call's first delta is the first token: " + r);
        } finally { server.close(); }
    }

    /**
     * A buggy server's tool call deltas (#392) are read without an exception: a call keeps its first id, an id alone
     * tells the callback nothing, and indexes out of range (negative, past an int) are calls ordered by them.
     */
    @Test
    void aBuggyServersToolCallDeltasAreReadAsTheyCome() throws IOException {
        var server = new RemoteServer(url, null);
        try {
            String calls = CHUNK.formatted("{\"tool_calls\":[{\"index\":0,\"id\":\"call_first\",\"function\":{\"name\":\"a\",\"arguments\":\"{\"}}]}", "null")
                    + CHUNK.formatted("{\"tool_calls\":[{\"index\":0,\"id\":\"call_second\",\"function\":{\"arguments\":\"}\"}}]}", "null")
                    + CHUNK.formatted("{\"tool_calls\":[{\"index\":0,\"id\":\"call_third\"}]}", "null")
                    + CHUNK.formatted("{\"tool_calls\":[{\"index\":-5,\"function\":{\"name\":\"neg\",\"arguments\":\"{}\"}},"
                    + "{\"index\":1e30,\"function\":{\"name\":\"huge\",\"arguments\":\"{}\"}}]}", "\"tool_calls\"")
                    + "data: [DONE]\n\n";
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            Reply r = server.events(stream(calls), new ChatAssembly(deltas::add));
            assertEquals(List.of("neg", "a", "huge"), r.toolCalls().stream().map(ToolCall::name).toList());
            assertEquals(new ToolCall("call_first", "a", "{}"), r.toolCalls().get(1), "the first id kept");
            assertEquals(4, deltas.size(), "two for call 0 (none for an id alone), one each for the others: " + deltas);
        } finally { server.close(); }
    }

    @Test
    void anErrorEventIsTheExceptionItsCodeOrTypeStandsFor() {
        var server = new RemoteServer(url, null);
        try {
            String start = CHUNK.formatted("{\"content\":\"Hal\"}", "null");
            var failed = assertThrows(ModelFailedException.class, () -> server.events(stream(start
                    + "data: {\"error\":{\"message\":\"" + ModelFailedException.FAILED + "\",\"code\":\"model_failed\"}}\n\n"), new ChatAssembly(d -> {})));
            assertEquals(ModelFailedException.FAILED, failed.getMessage());
            var bad = assertThrows(IllegalArgumentException.class, () -> server.events(stream(start
                    + "data: {\"error\":{\"message\":\"bad schema\",\"type\":\"invalid_request_error\"}}\n\n"), new ChatAssembly(d -> {})));
            assertEquals("bad schema", bad.getMessage());
            assertFalse(bad instanceof ContextFullException, "a bad request of another kind isn't one");
            var invalid = assertInstanceOf(ServerInvalidRequestException.class, bad, "the server's refusal, not this client's");
            assertEquals(ServerFailedException.IN_STREAM, invalid.status());
            assertEquals(server.base().toString(), invalid.server());
            assertEquals("bad schema", invalid.serverMessage());
            var unsaid = assertThrows(ServerInvalidRequestException.class, () -> server.events(stream(start
                    + "data: {\"error\":{\"type\":\"invalid_request_error\",\"code\":\"bad_schema\"}}\n\n"), new ChatAssembly(d -> {})));
            assertEquals("an error mid-stream", unsaid.getMessage(), "no words: the message it had before");
            assertEquals("bad_schema", unsaid.code());
            assertNull(unsaid.serverMessage());
            assertEquals(FULL, assertThrows(ContextFullException.class, () -> server.events(stream(start
                    + "data: {\"error\":{\"message\":\"" + FULL + "\",\"type\":\"invalid_request_error\","
                    + "\"code\":\"context_length_exceeded\"}}\n\n"), new ChatAssembly(d -> {}))).getMessage());
            assertEquals("an error mid-stream", assertThrows(ContextFullException.class, () -> server.events(stream(start
                    + "data: {\"error\":{\"code\":\"context_length_exceeded\"}}\n\n"), new ChatAssembly(d -> {}))).getMessage(),
                    "by its code alone: no message, no type");
            var other = assertThrows(ServerFailedException.class, () -> server.events(stream(start
                    + "data: {\"error\":{\"type\":\"server_error\"}}\n\n"), new ChatAssembly(d -> {})));
            assertEquals(server.base() + ": an error mid-stream", other.getMessage());
            assertEquals(ServerFailedException.IN_STREAM, other.status());
            assertNull(other.code());
            assertNull(other.serverMessage(), "it gave no words: the fallback is fornax-api's, not the server's");
            var said = assertThrows(ServerFailedException.class, () -> server.events(stream(start
                    + "data: {\"error\":{\"message\":\"out of memory\",\"type\":\"server_error\",\"code\":\"oom\"}}\n\n"),
                    new ChatAssembly(d -> {})));
            assertEquals(server.base() + ": out of memory", said.getMessage());
            assertEquals("oom", said.code());
            assertEquals("out of memory", said.serverMessage());
            var junk = assertThrows(UnexpectedReplyException.class, () -> server.events(stream("data: <html>\n\n"), new ChatAssembly(d -> {})));
            assertEquals(server.base().toString(), junk.server());
            assertTrue(junk.getMessage().startsWith(server.base() + " streamed something that isn't JSON"), junk.getMessage());
            assertFalse(junk.getMessage().contains("<html>"), "not the body itself");
            assertThrows(IOException.class, () -> server.events(stream(start), new ChatAssembly(d -> {})), "no [DONE]: a lost connection");
            assertEquals("", assertDoesNotThrow(() -> server.events(stream("data: 42\n\ndata: [DONE]\n\n"), new ChatAssembly(d -> {}))).text(),
                    "data that is JSON but no chunk is passed over");
        } finally { server.close(); }
    }

    /** A chat's stream is read up to its cap: an event, or a line, past it is the server's fault, and no more is read. */
    @Test
    void aChatStreamPastItsCapIsTheServersFault() throws IOException {
        var server = new RemoteServer(url, null, FornaxConfig.Timeouts.DEFAULT, 200);
        try {
            String chunk = CHUNK.formatted("{\"content\":\"Hi\"}", "null");
            assertTrue(chunk.length() < 200, "fits: " + chunk.length());
            assertEquals("Hi", server.events(stream(chunk + "data: [DONE]\n\n")).text());
            for (String past : List.of("data: {\"x\":\"" + "y".repeat(200) + "\"}\n\n", ": " + "k".repeat(220) + "\n\n",
                    "data: {\n".repeat(120) + "\n")) {
                var e = assertThrows(UnexpectedReplyException.class, () -> server.events(stream(past + "data: [DONE]\n\n")), past);
                assertTrue(e.getMessage().contains("more than 200 bytes"), e.getMessage());
            }
        } finally { server.close(); }
    }

    private static InputStream stream(String s) { return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)); }

    // ---- put together ----

    /**
     * In-process, an engine's tool-call pieces (#392) go on as TOOL_CALL deltas with the call so far, its id fixed from
     * the first; the whole reply then adds the rest of the last call's arguments, and a call it didn't stream, whole.
     */
    @Test
    void anEnginesToolCallPiecesGoOnAsTheyCome() {
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        var into = new ChatAssembly(deltas::add);
        into.enginePiece("{\"index\":0,\"name\":\"weather\",\"arguments\":\"{\\\"ci\"}");
        into.enginePiece("{\"index\":0,\"arguments\":\"ty\\\":\\\"Oslo\\\"}\"}");
        into.enginePiece("{\"index\":1,\"name\":\"time\",\"arguments\":\"{\"}");
        into.engineReply("{\"message\":{\"content\":\"\",\"tool_calls\":["
                + "{\"id\":\"call_0\",\"type\":\"function\",\"function\":{\"name\":\"weather\",\"arguments\":\"{\\\"city\\\":\\\"Oslo\\\"}\"}},"
                + "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"time\",\"arguments\":\"{}\"}},"
                + "{\"id\":\"call_2\",\"type\":\"function\",\"function\":{\"name\":\"weather\",\"arguments\":\"{}\"}}]},"
                + "\"finish_reason\":\"tool_calls\"}");
        Reply r = into.reply();
        List<ToolCall> calls = r.toolCalls();
        assertEquals(List.of("{\"city\":\"Oslo\"}", "{}", "{}"), calls.stream().map(ToolCall::arguments).toList());
        for (ToolCall c : calls) assertTrue(c.id().matches("call_[0-9a-f]{24}"), c.id());
        assertEquals(List.of(
                ChatDelta.toolCall(new ToolCall(calls.get(0).id(), "weather", "{\"ci")),
                ChatDelta.toolCall(calls.get(0)),
                ChatDelta.toolCall(new ToolCall(calls.get(1).id(), "time", "{")),
                ChatDelta.toolCall(calls.get(1)),
                ChatDelta.toolCall(calls.get(2))), deltas, "the last delta of each call is the reply's call");
        for (ChatDelta d : deltas) assertEquals("", d.text(), "joining the text gives the answer alone");
    }

    /**
     * Of the calls an engine streamed, only the last gets more from its whole reply, as a server's stream gives it, so
     * that one call's deltas stay before the next's; a piece with no call's index, one out of turn and a new call with no
     * name are dropped, and a later piece's name ignored, as the server does.
     */
    @Test
    void onlyTheLastStreamedCallGetsMoreFromTheWholeReply() {
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        var into = new ChatAssembly(deltas::add);
        into.enginePiece("{\"index\":0,\"name\":\"weather\",\"arguments\":\"{}\"}");
        into.enginePiece("{\"index\":\"0\",\"arguments\":\"late\"}");
        into.enginePiece("{\"arguments\":\"late\"}");
        into.enginePiece("{\"index\":1,\"name\":\"time\",\"arguments\":\"{\"}");
        into.enginePiece("{\"index\":0,\"arguments\":\"late\"}");               // out of turn
        into.enginePiece("{\"index\":2,\"arguments\":\"{}\"}");                 // a new call with no name
        into.enginePiece("{\"index\":1,\"name\":\"weather\",\"arguments\":\"\"}");   // a name on a later piece
        into.engineReply("{\"message\":{\"content\":\"\",\"tool_calls\":["
                + "{\"id\":\"call_0\",\"type\":\"function\",\"function\":{\"name\":\"weather\",\"arguments\":\"{} \"}},"
                + "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"time\",\"arguments\":\"{}\"}}]},"
                + "\"finish_reason\":\"tool_calls\"}");
        Reply r = into.reply();
        assertEquals(List.of("{}", "{}"), r.toolCalls().stream().map(ToolCall::arguments).toList());
        assertEquals(List.of("weather", "time"), r.toolCalls().stream().map(ToolCall::name).toList());
        assertEquals(List.of(0, 1, 1), deltas.stream().map(d -> d.call().name().equals("weather") ? 0 : 1).toList(),
                "one call's deltas before the next's: " + deltas);
    }

    /** A callback that throws on a TOOL_CALL stops the reply: the reply throws it, rather than passing as whole. */
    @Test
    void aCallbackThatThrowsOnAToolCallIsTheReplysFailure() {
        var gone = new IllegalStateException("the page has gone");
        var into = new ChatAssembly(d -> { if (d.kind() == ChatDelta.Kind.TOOL_CALL) throw gone; });
        assertSame(gone, assertThrows(IllegalStateException.class,
                () -> into.enginePiece("{\"index\":0,\"name\":\"weather\",\"arguments\":\"{\"}")));
        assertSame(gone, assertThrows(IllegalStateException.class, into::reply));
    }

    /** A TOOL_CALL delta has a call and no text; nothing else has a call. */
    @Test
    void onlyAToolCallDeltaHasACall() {
        var call = new ToolCall("call_a", "weather", "{");
        assertEquals(ChatDelta.Kind.TOOL_CALL, ChatDelta.toolCall(call).kind());
        assertThrows(IllegalArgumentException.class, () -> new ChatDelta(ChatDelta.Kind.TOOL_CALL, "", java.time.Duration.ZERO, null));
        assertThrows(IllegalArgumentException.class, () -> new ChatDelta(ChatDelta.Kind.TOOL_CALL, "x", java.time.Duration.ZERO, call));
        assertThrows(IllegalArgumentException.class, () -> new ChatDelta(ChatDelta.Kind.TEXT, "x", java.time.Duration.ZERO, call));
        assertNull(new ChatDelta("x", false).call());
    }

    /** In-process, the engine's whole reply after its pieces: what it has beyond them, and its reasoning if none came. */
    @Test
    void anEnginesWholeReplyAddsWhatItsPiecesDidnt() {
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        var into = new ChatAssembly(deltas::add);
        into.content("Sun");
        into.engineReply("{\"message\":{\"role\":\"assistant\",\"content\":\"Sunny.\",\"reasoning_content\":\"Look outside.\","
                + "\"tool_calls\":[{\"id\":\"call_0\",\"type\":\"function\",\"function\":{\"name\":\"weather\",\"arguments\":\"{}\"}}]},"
                + "\"finish_reason\":\"tool_calls\",\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":4}}");
        Reply r = into.reply();
        assertEquals(List.of(new ChatDelta("Sun", false), new ChatDelta("ny.", false), new ChatDelta("Look outside.", true),
                ChatDelta.toolCall(r.toolCalls().getFirst())), deltas, "a call the engine didn't stream, whole");
        assertEquals("Sunny.", r.text());
        assertEquals("Look outside.", r.reasoning());
        assertEquals("weather", r.toolCalls().getFirst().name());
        assertNotEquals("call_0", r.toolCalls().getFirst().id());
        assertEquals(new Reply("Sunny.", "tool_calls", 5, 4).finishReason(), r.finishReason());

        var streamed = new ChatAssembly(d -> {});
        streamed.reasoning("Hm.");
        streamed.engineReply("{\"message\":{\"content\":\"\",\"reasoning_content\":\"Hm.\"}}");
        assertEquals("Hm.", streamed.reply().reasoning(), "streamed reasoning isn't given twice");

        List<ChatDelta> seen = new CopyOnWriteArrayList<>();
        var other = new ChatAssembly(seen::add);
        other.content(" Sunny");
        other.engineReply("{\"message\":{\"content\":\"Sunny.\"}}");
        assertEquals(" Sunny", other.reply().text(), "a whole reply that doesn't go on from the pieces adds nothing");
        assertEquals(List.of(new ChatDelta(" Sunny", false)), seen);
    }

    @Test
    void aCallbacksExceptionIsKeptAndNothingGoesOnOnceCancelled() {
        var boom = new IllegalStateException("the page has gone");
        var into = new ChatAssembly(d -> { throw boom; });
        assertSame(boom, assertThrows(IllegalStateException.class, () -> into.content("a")));
        assertSame(boom, assertThrows(IllegalStateException.class, into::reply), "kept, for an engine that swallowed it");

        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        var cancelled = new ChatAssembly(deltas::add);
        cancelled.content("a");
        cancelled.cancel();
        cancelled.content("b");
        cancelled.reasoning("c");
        assertEquals(List.of(new ChatDelta("a", false)), deltas);
    }

    @Test
    void aReplysSpeedLeavesOutItsFirstTokenAndItsLoad() {
        var r = new Reply("x", "", List.of(), "stop", 10, 11, Duration.ZERO, Duration.ofSeconds(1), Duration.ofSeconds(3));
        assertEquals(5.0, r.tokensPerSecond(), 1e-9);
        var loaded = new Reply("x", "", List.of(), "stop", 10, 11, Duration.ofSeconds(4), Duration.ofSeconds(1), Duration.ofSeconds(7));
        assertEquals(5.0, loaded.tokensPerSecond(), 1e-9, "the same model, the same speed, its load apart");
        assertEquals(0, new Reply("x", "stop", 1, 11).tokensPerSecond(), "untimed");
        assertEquals(Message.assistant("x"), r.message());
        var calls = List.of(new ToolCall("call_1", "f", "{}"));
        assertEquals(calls, new Reply("", "", calls, "tool_calls", 1, 1, Duration.ZERO, Duration.ZERO, Duration.ZERO).message().toolCalls());
    }

    /**
     * A reply's and a delta's logprobs: none unless given (the constructors from before them give none), copied, and
     * only on a piece of the answer (#683).
     */
    @Test
    void logprobsAreNoneUnlessGivenAndOnlyOnTheAnswer() {
        var hi = new TokenLogprob("Hi", -0.5, new byte[] {'H', 'i'}, List.of(new TokenLogprob("Hey", -1.5, new byte[] {'H', 'e', 'y'})));
        var tokens = new java.util.ArrayList<>(List.of(hi));
        var r = new Reply("Hi", "", List.of(), "stop", 1, 1, Duration.ZERO, Duration.ZERO, Duration.ZERO, tokens);
        tokens.clear();
        assertEquals(List.of(hi), r.logprobs(), "copied");
        assertEquals(List.of(), new Reply("Hi", "", List.of(), "stop", 1, 1, Duration.ZERO, Duration.ZERO, Duration.ZERO).logprobs());
        assertEquals(List.of(), new Reply("Hi", "", List.of(), "stop", 1, 1, Duration.ZERO, Duration.ZERO, Duration.ZERO, null).logprobs());
        assertEquals(List.of(), new Reply("Hi", "stop", 1, 1).logprobs());

        var piece = new ChatDelta(ChatDelta.Kind.TEXT, "Hi", Duration.ZERO, null, List.of(hi));
        assertEquals(List.of(hi), piece.logprobs());
        assertEquals(new ChatDelta("Hi", false), new ChatDelta(ChatDelta.Kind.TEXT, "Hi", Duration.ZERO, null, null), "null is none");
        assertEquals(List.of(), new ChatDelta(ChatDelta.Kind.TEXT, "Hi", Duration.ZERO, null).logprobs());
        assertEquals(List.of(), ChatDelta.loading().logprobs());
        assertEquals("only TEXT has logprobs", assertThrows(IllegalArgumentException.class,
                () -> new ChatDelta(ChatDelta.Kind.REASONING, "Hm", Duration.ZERO, null, List.of(hi))).getMessage());
    }

    /** A token's bytes are copied in and out, and compared by what they hold, as its alternatives are (#683). */
    @Test
    void aTokensBytesAreItsOwnAndComparedByContent() {
        byte[] bytes = {(byte) 0xc3};
        var t = new TokenLogprob("", -1, bytes, null);
        bytes[0] = 'x';
        assertArrayEquals(new byte[] {(byte) 0xc3}, t.bytes(), "copied in");
        t.bytes()[0] = 'y';
        assertArrayEquals(new byte[] {(byte) 0xc3}, t.bytes(), "copied out");
        assertEquals(List.of(), t.top(), "a null top is none");
        var same = new TokenLogprob("", -1, new byte[] {(byte) 0xc3});
        assertEquals(t, same);
        assertEquals(t.hashCode(), same.hashCode());
        assertNotEquals(t, new TokenLogprob("", -1, new byte[] {(byte) 0xc4}));
        assertNotEquals(t, new TokenLogprob("", -1.5, new byte[] {(byte) 0xc3}));
        assertNotEquals(t, new TokenLogprob("", -1, new byte[] {(byte) 0xc3}, List.of(same)));
        assertTrue(t.toString().contains("bytes=c3"), t.toString());
        assertThrows(NullPointerException.class, () -> new TokenLogprob(null, 0, new byte[0]));
        assertThrows(NullPointerException.class, () -> new TokenLogprob("a", 0, null));
    }

    /**
     * In-process, the engine's tokens go on with the pieces that finish them (a character's tokens with the character),
     * and those of content the engine gives only in its whole reply with the rest of it; the reply has what the pieces
     * had (#683).
     */
    @Test
    void theEnginesTokensGoWithThePiecesThatFinishThem() {
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        var into = new ChatAssembly(deltas::add);
        into.engineLogprobs("[" + token("Caf", -0.1) + ",{\"token\":\"\",\"logprob\":-1,\"bytes\":[195],\"top_logprobs\":[]}]");
        into.content("Ca");
        into.content("f\u00e9");   // é's first token is given, its second only in the whole reply: both go with it
        into.engineReply("{\"message\":{\"content\":\"Caf\u00e9!\"},\"finish_reason\":\"stop\",\"logprobs\":["
                + token("Caf", -0.1) + ",{\"token\":\"\",\"logprob\":-1,\"bytes\":[195],\"top_logprobs\":[]},"
                + "{\"token\":\"\uFFFD\",\"logprob\":-0.5,\"bytes\":[169],\"top_logprobs\":[]}," + token("!", -2) + "]}");
        Reply r = into.reply();
        assertEquals(List.of(List.of(), List.of("Caf"), List.of("", "\uFFFD", "!")),
                deltas.stream().map(d -> d.logprobs().stream().map(TokenLogprob::token).toList()).toList());
        assertEquals(List.of("Caf", "", "\uFFFD", "!"), r.logprobs().stream().map(TokenLogprob::token).toList());
        assertEquals("Caf\u00e9!", r.text());
    }

    // ---- a model's load ----

    @Test
    void aDeltaIsAPieceOrALoad() {
        var piece = new ChatDelta("Hi", false);
        assertEquals(ChatDelta.Kind.TEXT, piece.kind());
        assertFalse(piece.reasoning());
        assertTrue(new ChatDelta("Hm", true).reasoning());
        assertEquals(ChatDelta.Kind.REASONING, new ChatDelta("Hm", true).kind());
        var loaded = ChatDelta.loaded(Duration.ofMillis(3214));
        assertEquals(ChatDelta.Kind.LOADED, loaded.kind());
        assertEquals("", loaded.text(), "a load joins to nothing, for a caller that only joins the text");
        assertFalse(loaded.reasoning());
        assertEquals(Duration.ZERO, ChatDelta.loading().load());
        assertEquals("a piece can't be empty",
                assertThrows(IllegalArgumentException.class, () -> new ChatDelta("", false)).getMessage());
        assertEquals("LOADING has no text", assertThrows(IllegalArgumentException.class,
                () -> new ChatDelta(ChatDelta.Kind.LOADING, "x", Duration.ZERO)).getMessage());
        assertEquals("load can't be negative",
                assertThrows(IllegalArgumentException.class, () -> ChatDelta.loaded(Duration.ofSeconds(-1))).getMessage());
        assertEquals("only LOADED has a load time", assertThrows(IllegalArgumentException.class,
                () -> new ChatDelta(ChatDelta.Kind.TEXT, "x", Duration.ofSeconds(1))).getMessage());
        assertThrows(NullPointerException.class, () -> new ChatDelta(null, "x", Duration.ZERO));
    }

    /** A load is told, and the generation is timed from its end: the load is the reply's load(), not its first token's. */
    @Test
    void aLoadIsToldAndTimedApart() throws Exception {
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        var into = new ChatAssembly(deltas::add);
        into.loading();
        Thread.sleep(50);
        into.loaded(Duration.ofMillis(40));
        into.content("a");
        Reply r = into.reply();
        assertEquals(List.of(ChatDelta.loading(), ChatDelta.loaded(Duration.ofMillis(40)), new ChatDelta("a", false)), deltas);
        assertTrue(r.load().compareTo(Duration.ofMillis(50)) >= 0, r.toString());
        assertTrue(r.firstToken().compareTo(Duration.ofMillis(50)) < 0, "from the load's end: " + r);
        assertTrue(r.load().plus(r.firstToken()).compareTo(r.elapsed()) <= 0, r.toString());

        var warm = new ChatAssembly(d -> {});
        warm.content("a");
        assertEquals(Duration.ZERO, warm.reply().load());

        var late = new ChatAssembly(d -> {});
        late.content("a");
        late.loaded(Duration.ofMillis(1));   // out of order: a first token before generating began is no time at all
        assertEquals(Duration.ZERO, late.reply().firstToken());
    }

    /**
     * The callback's exception for a load is kept, not thrown, as the load is the pool's, which would take it for the
     * model's; the work throws it. Once cancelled, no load is told.
     */
    @Test
    void aLoadsCallbackExceptionIsKeptAndNoLoadIsToldOnceCancelled() {
        var boom = new IllegalStateException("the page has gone");
        List<ChatDelta> told = new CopyOnWriteArrayList<>();
        var into = new ChatAssembly(d -> { told.add(d); throw boom; });
        assertDoesNotThrow(() -> into.loading());
        into.loaded(Duration.ofSeconds(1));   // the load goes on, but a callback that threw has stopped the reply
        assertEquals(List.of(ChatDelta.loading()), told);
        assertSame(boom, assertThrows(IllegalStateException.class, into::rethrow));
        var error = new AssertionError("a callback's Error");
        var errs = new ChatAssembly(d -> { throw error; });
        errs.loaded(Duration.ZERO);
        assertSame(error, assertThrows(AssertionError.class, errs::reply));

        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        var cancelled = new ChatAssembly(deltas::add);
        cancelled.cancel();
        cancelled.loading();
        cancelled.loaded(Duration.ofSeconds(1));
        assertEquals(List.of(), deltas);
    }

    /** A server's load comments, as it writes them and the client reads them; any other comment is no load's. */
    @Test
    void aServersLoadCommentsAreTheLoadsDeltas() {
        assertEquals("fornax loaded 3.214", ChatAssembly.loadedComment(Duration.ofMillis(3214)));
        assertEquals("fornax loaded 0.000", ChatAssembly.loadedComment(Duration.ZERO));
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        var into = new ChatAssembly(deltas::add);
        assertTrue(into.comment(ChatAssembly.LOADING_COMMENT));
        assertTrue(into.comment(ChatAssembly.loadedComment(Duration.ofMillis(3214))));
        assertTrue(into.comment("fornax loaded 12"));
        for (String other : List.of("keep-alive", "fornax loaded", "fornax loaded ", "fornax loaded soon", "fornax loaded -1",
                "fornax loaded 1e3", "fornax loaded 1.", "fornax loading now", "fornax loaded 1234567890"))
            assertFalse(into.comment(other), other);
        assertEquals(List.of(ChatDelta.loading(), ChatDelta.loaded(Duration.ofMillis(3214)), ChatDelta.loaded(Duration.ofSeconds(12))),
                deltas);
    }

    /** In a stream, before the pieces, as a Fornax4j Server sends them; a keep-alive and an unreadable one are passed over. */
    @Test
    void readsTheLoadFromAStreamsComments() throws IOException {
        var server = new RemoteServer(url, null);
        try {
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            Reply r = server.events(stream(":fornax loading\n\n: keep-alive\n\n: fornax loaded 1.500\n\n: fornax loaded soon\n\n" + STREAM),
                    new ChatAssembly(deltas::add));
            assertEquals(List.of(ChatDelta.loading(), ChatDelta.loaded(Duration.ofMillis(1500))), deltas.subList(0, 2));
            assertEquals(8, deltas.size(), "then the pieces alone: 4 of text and reasoning, 2 of the tool call");
            assertEquals("Let me look.", r.text());

            var gone = new IllegalStateException("the page has gone");
            assertSame(gone, assertThrows(IllegalStateException.class, () -> server.events(stream(": fornax loading\n\n" + STREAM),
                    new ChatAssembly(d -> { throw gone; }))), "the callback's exception for the load stops the stream");
        } finally { server.close(); }
    }

    /**
     * A load's report, as a server streams it just before its load's comment (#733): given with the LOADING delta, as
     * it writes it; one that doesn't read is no report, and a load's comment without one is a LOADING without one.
     */
    @Test
    void aServersLoadReportComesWithTheLoadingDelta() throws IOException {
        var report = new LoadReport("qwen3-4b", List.of(new LoadReport.Unloaded("ltx-2.3", 30_000_000_000L,
                Duration.ofMillis(21_250))), Duration.ofMillis(1_500));
        String comment = org.fornax4j.api.internal.LoadReports.comment(report);
        assertEquals("fornax load-report {\"model\":\"qwen3-4b\",\"expected_seconds\":1.5,\"unloaded\":[{\"id\":"
                + "\"ltx-2.3\",\"bytes\":30000000000,\"reload_seconds\":21.25,\"expected\":null}]}", comment);
        var server = new RemoteServer(url, null);
        try {
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            server.events(stream(": " + comment + "\n\n: fornax loading\n\n: fornax loaded 1.500\n\n" + STREAM),
                    new ChatAssembly(deltas::add));
            assertEquals(List.of(ChatDelta.loading(report), ChatDelta.loaded(Duration.ofMillis(1500))), deltas.subList(0, 2));

            deltas.clear();
            server.events(stream(": fornax load-report {not json\n\n: fornax loading\n\n" + STREAM),
                    new ChatAssembly(deltas::add));
            assertEquals(ChatDelta.loading(), deltas.getFirst(), "a report that doesn't read is none");
        } finally { server.close(); }
        assertThrows(IllegalArgumentException.class,
                () -> new ChatDelta(ChatDelta.Kind.LOADED, "", Duration.ZERO, null, null, report), "only LOADING");
    }

    @Test
    void toolCallIdsAreKeptUnlessAnEngineNumberedThem() {
        assertEquals("call_abc", Requests.toolCallId("call_abc"));
        assertEquals("toolu_1", Requests.toolCallId("toolu_1"));
        for (String engine : new String[] {"call_0", "call_12", "", null})
            assertTrue(Requests.toolCallId(engine).matches("call_[0-9a-f]{24}"), String.valueOf(engine));
        assertNotEquals(Requests.toolCallId(null), Requests.toolCallId(null));
    }

    // ---- against a stand-in server ----

    @Test
    void streamsAReplyFromAServer() throws Exception {
        try (Fornax fornax = remote()) {
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            Reply r = fornax.chat("talk").chat(ChatRequest.of(ASK).withTools(List.of(WEATHER)), deltas::add);
            StringBuilder text = new StringBuilder(), reasoning = new StringBuilder();
            for (ChatDelta d : deltas) (d.reasoning() ? reasoning : text).append(d.text());
            assertEquals(r.text(), text.toString());
            assertEquals(r.reasoning(), reasoning.toString());
            assertEquals("call_abc", r.toolCalls().getFirst().id());
            var body = Json.map(Json.parse(seen.get("/v1/chat/completions")));
            assertEquals("talk", body.get("model"));
            assertEquals(true, body.get("stream"));
            assertEquals("weather", Json.get(body, "tools", 0, "function", "name"));

            Reply async = fornax.chat("talk").chatAsync(ChatRequest.of(ASK), d -> {}).get(10, TimeUnit.SECONDS);
            assertEquals(r.text(), async.text());
        }
    }

    /**
     * A server's logprobs come with the pieces they belong to: each chunk's logprobs.content on its TEXT delta (a chunk's
     * tokens with no content go on with the next piece), none on the reasoning's, and the reply has them all, as the
     * deltas had them (#683).
     */
    @Test
    void streamsTheLogprobsFromAServerWithTheirPieces() {
        try (Fornax fornax = remote()) {
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            Reply r = fornax.chat("logprobs").chat(ChatRequest.of(ASK).withLogprobs(1), deltas::add);
            var body = Json.map(Json.parse(seen.get("/v1/chat/completions")));
            assertEquals(true, body.get("logprobs"));
            assertEquals(1L, body.get("top_logprobs"));
            assertEquals("Caf\u00e9!", r.text());
            assertEquals("Hmm.", r.reasoning());
            List<ChatDelta> text = deltas.stream().filter(d -> d.kind() == ChatDelta.Kind.TEXT).toList();
            assertEquals(List.of(List.of("Caf"), List.of("", "\uFFFD", "!")),
                    text.stream().map(d -> d.logprobs().stream().map(TokenLogprob::token).toList()).toList());
            assertTrue(deltas.stream().filter(d -> d.kind() != ChatDelta.Kind.TEXT).allMatch(d -> d.logprobs().isEmpty()));
            assertEquals(text.stream().flatMap(d -> d.logprobs().stream()).toList(), r.logprobs());
            var joined = new java.io.ByteArrayOutputStream();
            for (TokenLogprob t : r.logprobs()) joined.writeBytes(t.bytes());
            assertArrayEquals(r.text().getBytes(StandardCharsets.UTF_8), joined.toByteArray(), "the tokens' bytes are the text's");
            TokenLogprob caf = r.logprobs().getFirst();
            assertEquals(-0.1, caf.logprob());
            assertEquals(List.of(new TokenLogprob("?", -1.1, new byte[] {63})), caf.top());

            assertEquals(List.of(), fornax.chat("talk").chat(ChatRequest.of(ASK), d -> {}).logprobs(), "none, unless asked");
        }
    }

    /** A reply that isn't streamed has its logprobs in choices[0].logprobs.content, as OpenAI's (#683). */
    @Test
    void readsTheLogprobsOfAReplyThatIsntStreamed() {
        try (Fornax fornax = remote()) {
            Reply r = fornax.chat("logprobs-whole").chat(ASK);
            assertEquals("Hi!", r.text());
            assertEquals(List.of("Hi", "!"), r.logprobs().stream().map(TokenLogprob::token).toList());
            assertArrayEquals(new byte[] {'H', 'i'}, r.logprobs().getFirst().bytes());
            assertEquals(-2.0, r.logprobs().getLast().top().getFirst().logprob());
        }
    }

    /** A tool choice and parallel_tool_calls reach a server as OpenAI's; a named tool not among the tools never leaves (#390, #391). */
    @Test
    void sendsTheToolChoiceToAServer() {
        Tool time = new Tool("time", null, "{\"type\":\"object\"}");
        try (Fornax fornax = remote()) {
            ChatRequest r = ChatRequest.of(ASK).withTools(List.of(WEATHER, time)).withParallelToolCalls(false);
            fornax.chat("talk").chat(r.withToolChoice(ToolChoice.of("weather")), d -> {});
            var body = Json.map(Json.parse(seen.remove("/v1/chat/completions")));
            assertEquals("{\"type\":\"function\",\"function\":{\"name\":\"weather\"}}", Json.write(body.get("tool_choice")));
            assertEquals(false, body.get("parallel_tool_calls"));
            assertEquals(2, ((List<?>) body.get("tools")).size(), "every tool: the server keeps the named one alone");
            fornax.chat("talk").chat(r.withToolChoice(ToolChoice.NONE), d -> {});
            assertEquals("none", Json.get(Json.parse(seen.remove("/v1/chat/completions")), "tool_choice"));
            assertThrows(IllegalArgumentException.class, () -> fornax.chat("talk").chat(r.withToolChoice(ToolChoice.of("news")), d -> {}));
            assertNull(seen.get("/v1/chat/completions"), "refused before sending");
        }
    }

    @Test
    void cancellingAStreamedChatHangsUpAndGivesNoMorePieces() throws Exception {
        try (Fornax fornax = remote()) {
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            var answer = fornax.chat("slow").chatAsync(ChatRequest.of(ASK), deltas::add);
            assertTrue(slowArrived.await(10, TimeUnit.SECONDS));
            for (int i = 0; i < 500 && deltas.isEmpty(); i++) Thread.sleep(10);
            assertFalse(deltas.isEmpty(), "pieces came as they were written");
            assertTrue(answer.cancel(true));
            int after = deltas.size();
            assertTrue(slowAborted.await(10, TimeUnit.SECONDS), "the request went on after the future was cancelled");
            assertThrows(CancellationException.class, answer::join);
            assertTrue(deltas.size() <= after + 1, "at most the piece under way when it was cancelled");
        }
    }

    /** A callback that throws (a page that has gone) stops the reply: the request is hung up, and the call throws it. */
    @Test
    void aCallbackThatThrowsStopsTheReply() throws Exception {
        try (Fornax fornax = remote()) {
            var gone = new IllegalStateException("the page has gone");
            var e = assertThrows(IllegalStateException.class, () -> fornax.chat("slow").chat(ChatRequest.of(ASK), d -> { throw gone; }));
            assertSame(gone, e);
            assertTrue(slowAborted.await(10, TimeUnit.SECONDS), "hung up");
        }
    }

    /** An Error from the callback fails the call with it too, rather than leaving the future never done. */
    @Test
    void aCallbackThatThrowsAnErrorStopsTheReply() {
        try (Fornax fornax = remote()) {
            var error = new AssertionError("a callback's Error");
            assertSame(error, assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(AssertionError.class,
                    () -> fornax.chat("talk").chat(ChatRequest.of(ASK), d -> { throw error; }))));
        }
    }

    @Test
    void aServerThatRefusesTheKeySaysSoWithoutIt() {
        try (Fornax fornax = remote()) {
            var e = assertThrows(ServerRefusedException.class, () -> fornax.chat("locked").chat(ChatRequest.of(ASK), d -> {}));
            assertEquals(401, e.status());
            assertTrue(e.getMessage().contains("check its key"), e.getMessage());
            assertFalse(e.getMessage().contains("k1"), "never the key");
            assertFalse(e.getMessage().contains("a valid API key is required"), "nor the server's words");
            var async = assertThrows(ExecutionException.class,
                    () -> fornax.chat("locked").chatAsync(ChatRequest.of(ASK), d -> {}).get(10, TimeUnit.SECONDS));
            assertInstanceOf(ServerRefusedException.class, async.getCause());
            assertEquals(e.getMessage(), async.getCause().getMessage());
        }
    }

    @Test
    void aModelThatFailsMidStreamIsAModelFailedException() {
        try (Fornax fornax = remote()) {
            var e = assertThrows(ModelFailedException.class, () -> fornax.chat("midway").chat(ChatRequest.of(ASK), d -> {}));
            assertEquals(ModelFailedException.FAILED, e.getMessage());
        }
    }

    /**
     * A prompt longer than the context, refused with a status, is fornax-api's ContextFullException, by its code: with
     * the server's message where it gave one, else the status, as every refusal is; whether the chat was streamed or
     * not, and off the calling thread too.
     */
    @Test
    void aPromptLongerThanTheContextIsAContextFullException() throws Exception {
        try (Fornax fornax = remote()) {
            assertEquals(FULL, assertThrows(ContextFullException.class, () -> fornax.chat("full").chat(ASK)).getMessage(),
                    "not streamed");
            assertEquals(FULL, assertThrows(ContextFullException.class,
                    () -> fornax.chat("full").chat(ChatRequest.of(ASK), d -> {})).getMessage(), "streamed");
            var async = assertThrows(ExecutionException.class,
                    () -> fornax.chat("full").chatAsync(ASK).get(10, TimeUnit.SECONDS));
            assertInstanceOf(ContextFullException.class, async.getCause());
            assertEquals(FULL, async.getCause().getMessage());

            assertEquals("HTTP 400", assertThrows(ContextFullException.class,
                    () -> fornax.chat("full-unsaid").chat(ASK)).getMessage(), "no message: the code alone");
            assertEquals("HTTP 400", assertThrows(ContextFullException.class,
                    () -> fornax.chat("full-unsaid").chat(ChatRequest.of(ASK), d -> {})).getMessage());
        }
    }

    /** Once the stream has begun (a load said, here), the error event's code says it, as the status does before it. */
    @Test
    void aPromptLongerThanTheContextMidStreamIsAContextFullException() {
        try (Fornax fornax = remote()) {
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            var e = assertThrows(ContextFullException.class, () -> fornax.chat("full-midway").chat(ChatRequest.of(ASK), deltas::add));
            assertEquals(FULL, e.getMessage());
            assertEquals(List.of(ChatDelta.loading()), deltas, "the load said before it");
        }
    }

    @Test
    void anUnreachableServerIsNamed() {
        Chat chat;
        try (Fornax fornax = remote()) {
            chat = fornax.chat("talk");
            server.stop(0);
            var e = assertThrows(ServerUnreachableException.class, () -> chat.chat(ChatRequest.of(ASK), d -> {}));
            assertTrue(e.getMessage().contains(url + "/v1"), e.getMessage());
            assertEquals(url + "/v1", e.server());
        }
    }

    /** Images to a model without the trait, and a request either side refuses, never reach the server. */
    @Test
    void refusesBeforeSending() {
        try (Fornax fornax = remote()) {
            var look = ChatRequest.of(List.of(Message.user("What is this?", List.of(Image.of(FornaxTest.png(4, 4))))));
            var e = assertThrows(UnsupportedCapabilityException.class, () -> fornax.chat("talk").chatAsync(look, d -> {}));
            assertEquals(Capability.VISION, e.asked());
            assertThrows(IllegalArgumentException.class, () -> fornax.chat("talk").chatAsync(ChatRequest.of(List.of()), d -> {}));
            // a conversation alone shows the model its images too, so it is refused alike
            assertEquals(Capability.VISION, assertThrows(UnsupportedCapabilityException.class,
                    () -> fornax.chat("talk").chat(look.messages())).asked());
            assertThrows(UnsupportedCapabilityException.class, () -> fornax.chat("talk").chatAsync(look.messages()));
            assertFalse(seen.containsKey("/v1/chat/completions"));
            assertDoesNotThrow(() -> fornax.chat("seer").chat(look, d -> {}), "a vision model takes them");
            assertTrue(seen.get("/v1/chat/completions").contains("data:image/png;base64,"));
        }
    }

    @Test
    void anInterruptedStreamedChatIsCancelledAndKeepsTheInterrupt() throws Exception {
        try (Fornax fornax = remote()) {
            Chat slow = fornax.chat("slow");
            Thread.currentThread().interrupt();
            try {
                assertThrows(CancellationException.class, () -> slow.chat(ChatRequest.of(ASK), d -> {}));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally { Thread.interrupted(); }
        }
    }

    /** In-process, through a local provider: the same call, the same pieces. */
    @Test
    void streamsInProcessThroughALocalProvider() {
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            Reply r = fornax.chat("echo").chat(ChatRequest.of(List.of(Message.user("one two three"))), deltas::add);
            assertEquals("one two three", r.text());
            assertEquals(List.of("one ", "two ", "three"), deltas.stream().map(ChatDelta::text).toList());
        }
    }
}
