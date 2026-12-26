package org.fornax4j.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.Chat;
import org.fornax4j.api.ChatDelta;
import org.fornax4j.api.ChatRequest;
import org.fornax4j.api.ContextFullException;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Image;
import org.fornax4j.api.Message;
import org.fornax4j.api.Reply;
import org.fornax4j.api.ServerFailedException;
import org.fornax4j.api.ServerRefusedException;
import org.fornax4j.api.Tool;
import org.fornax4j.api.TokenLogprob;
import org.fornax4j.api.ToolCall;
import org.fornax4j.hub.ModelFacts;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.fornax4j.Json.get;

/**
 * fornax-api's streamed, tools-capable chat against this server, its engines stand-ins: what the client sends is what
 * the server's routes take, and what they stream is what the client puts together. The same calls against real
 * models, in-process and remote alike, are the {@code fornax} module's contract suite (ChatContract).
 */
class ApiChatTest {
    private final StubEngines engines = new StubEngines() {
        @Override public List<Listed> models() {
            List<Listed> out = new ArrayList<>(super.models());
            out.add(new Listed("vision", "vision", Engines.State.LOADED, ModelFacts.NONE, List.of("chat", "vision"), 0, -1,
                    -1, false));
            return out;
        }
    };
    private FornaxServer server;
    private Fornax fornax;

    @BeforeEach void start() throws Exception {
        server = FornaxServer.builder().port(0).engines(engines).log(s -> {}).build().start();
        fornax = client(server, null);
    }

    @AfterEach void stop() {
        fornax.close();
        server.close();
    }

    private static Fornax client(FornaxServer server, String key) {
        return Fornax.open(FornaxConfig.builder().server(URI.create("http://127.0.0.1:" + server.port()), key).build());
    }

    static final List<Message> ASK = List.of(Message.user("Hi"));

    private Object engineRequest(int i) { return org.fornax4j.Json.parse(engines.requests.get(i)); }

    @Test void theReasoningAndTheAnswerStreamAsTheyComeAndJoinToTheReply() {
        engines.reasoning = List.of("Greet ", "back.");
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        Reply r = fornax.chat("qwen3-4b").chat(ChatRequest.of(ASK), deltas::add);
        assertEquals(List.of(new ChatDelta("Greet ", true), new ChatDelta("back.", true), new ChatDelta("Hel", false),
                new ChatDelta("lo", false), new ChatDelta("!", false)), deltas);
        assertEquals("Hello!", r.text());
        assertEquals("Greet back.", r.reasoning());
        assertEquals("stop", r.finishReason());
        assertEquals(7, r.promptTokens());
        assertEquals(3, r.completionTokens());
        assertTrue(r.elapsed().compareTo(r.firstToken()) >= 0 && !r.firstToken().isZero(), r.toString());
    }

    /**
     * The server's load comments are the client's load deltas, before any piece, with the server's load time; the reply
     * times the generation from them, apart from the load. A model loaded already gives neither, and no load time.
     */
    @Test void aLoadOnTheServerIsTheLoadsDeltasAndTimedApart() {
        engines.coldLoad = Duration.ofMillis(300);
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        Reply cold = fornax.chat("qwen3-4b").chat(ChatRequest.of(ASK), deltas::add);
        assertEquals(List.of(ChatDelta.loading(), ChatDelta.loaded(Duration.ofMillis(300)), new ChatDelta("Hel", false),
                new ChatDelta("lo", false), new ChatDelta("!", false)), deltas);
        assertEquals("Hello!", cold.text());
        assertTrue(cold.load().compareTo(Duration.ofMillis(300)) >= 0, cold.toString());
        assertTrue(cold.firstToken().compareTo(Duration.ofMillis(300)) < 0, "from the load's end: " + cold);
        assertTrue(cold.load().plus(cold.firstToken()).compareTo(cold.elapsed()) <= 0, cold.toString());

        deltas.clear();
        Reply warm = fornax.chat("qwen3-4b").chat(ChatRequest.of(ASK), deltas::add);
        assertEquals(List.of(new ChatDelta("Hel", false), new ChatDelta("lo", false), new ChatDelta("!", false)), deltas);
        assertEquals(Duration.ZERO, warm.load());
    }

    /** A callback that throws for the load stops the reply, as one that throws for a piece does, and the call throws it. */
    @Test void aCallbackThatThrowsForTheLoadStopsTheReply() {
        engines.coldLoad = Duration.ofMillis(1);
        var gone = new IllegalStateException("the page has gone");
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        assertSame(gone, assertThrows(IllegalStateException.class, () -> fornax.chat("qwen3-4b").chat(ChatRequest.of(ASK), d -> {
            deltas.add(d);
            if (d.kind() == ChatDelta.Kind.LOADING) throw gone;
        })));
        assertEquals(List.of(ChatDelta.loading()), deltas, "nothing after it");
    }

    /**
     * fornax-api's withLogprobs reaches the engine through the server, and its tokens come back with the pieces that
     * finish them, joined as the reply's, their bytes the text's; the reasoning's pieces have none (#683).
     */
    @Test void logprobsComeBackWithTheirPieces() {
        engines.reasoning = List.of("Greet.");
        engines.pieces = List.of("Caf", "\u00e9 ", "\uD83E\uDD8A");   // an emoji: four bytes, one token here
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        Reply r = fornax.chat("qwen3-4b").chat(ChatRequest.of(ASK).withLogprobs(1), deltas::add);
        assertEquals(true, get(engineRequest(0), "logprobs"));
        assertEquals(1L, get(engineRequest(0), "top_logprobs"));
        List<ChatDelta> text = deltas.stream().filter(d -> d.kind() == ChatDelta.Kind.TEXT).toList();
        assertEquals(List.of(List.of("Caf"), List.of("\u00e9 "), List.of("\uD83E\uDD8A")),
                text.stream().map(d -> d.logprobs().stream().map(TokenLogprob::token).toList()).toList());
        assertEquals(text.stream().flatMap(d -> d.logprobs().stream()).toList(), r.logprobs());
        var bytes = new java.io.ByteArrayOutputStream();
        r.logprobs().forEach(t -> bytes.writeBytes(t.bytes()));
        assertArrayEquals(r.text().getBytes(java.nio.charset.StandardCharsets.UTF_8), bytes.toByteArray());
        assertEquals(-0.25, r.logprobs().getFirst().logprob());
        assertEquals(List.of(new TokenLogprob("?", -1.25, new byte[] {63})), r.logprobs().getFirst().top());
        assertTrue(deltas.stream().filter(d -> d.kind() != ChatDelta.Kind.TEXT).allMatch(d -> d.logprobs().isEmpty()));

        Reply none = fornax.chat("qwen3-4b").chat(ChatRequest.of(ASK), d -> {});
        assertEquals(List.of(), none.logprobs());
        assertNull(get(engineRequest(1), "logprobs"));
    }

    @Test void sendsWhatTheEngineTakes() {
        fornax.chat("qwen3-4b").chat(ChatRequest.of(ASK).withResponseSchema("{\"type\":\"object\"}").withThinking(false)
                .withTemperature(0.2).withTopP(0.9).withMinP(0.05).withMaxTokens(30).withSeed(7), d -> {});
        Object req = engineRequest(0);
        assertEquals(java.util.Map.of("type", "object"), get(req, "json_schema"));
        assertEquals(false, get(req, "enable_thinking"));
        assertEquals(0.2, get(req, "temperature"));
        assertEquals(0.9, get(req, "top_p"));
        assertEquals(0.05, get(req, "min_p"));
        assertEquals(30L, get(req, "max_tokens"));
        assertEquals(7L, get(req, "seed"));
        assertEquals(true, get(req, "stream_reasoning"));
    }

    /** The model calls a tool; the caller runs it and hands back its answer; the model answers in words. */
    @Test void aToolCallRoundTrip() {
        Chat chat = fornax.chat("qwen3-4b");
        var weather = new Tool("weather", "The weather in a city", "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}");
        engines.pieces = List.of();
        engines.finish = "tool_calls";
        engines.toolCalls = "[{\"id\": \"call_0\", \"type\": \"function\", \"function\": {\"name\": \"weather\", \"arguments\": \"{\\\"city\\\":\\\"Oslo\\\"}\"}}]";
        List<Message> conversation = new ArrayList<>(List.of(Message.user("Weather in Oslo?")));
        var request = ChatRequest.of(conversation).withTools(List.of(weather));
        Reply first = chat.chat(request, d -> {});
        assertEquals("tool_calls", first.finishReason());
        ToolCall call = first.toolCalls().getFirst();
        assertEquals("weather", call.name());
        assertEquals("{\"city\":\"Oslo\"}", call.arguments());
        assertTrue(call.id().matches("call_[0-9a-f]{24}"), call.id());

        conversation.add(first.message());
        conversation.add(Message.tool(call.id(), "sunny, 21 C"));
        engines.pieces = List.of("Sunny", ".");
        engines.finish = "stop";
        engines.toolCalls = null;
        Reply second = chat.chat(request.withMessages(conversation), d -> {});
        assertEquals("Sunny.", second.text());
        assertEquals(List.of(), second.toolCalls());
        Object req = engineRequest(1);
        assertEquals(call.id(), get(req, "messages", 1, "tool_calls", 0, "id"));
        assertEquals("weather", get(req, "messages", 1, "tool_calls", 0, "function", "name"));
        assertEquals("tool", get(req, "messages", 2, "role"));
        assertEquals(call.id(), get(req, "messages", 2, "tool_call_id"));
        assertEquals("sunny, 21 C", get(req, "messages", 2, "content"));
        assertEquals("weather", get(req, "tools", 0, "function", "name"));
    }

    @Test void cancellingTheFutureStopsTheGeneration() throws Exception {
        engines.pieces = Collections.nCopies(400, "word ");
        engines.pieceDelayMillis = 10;
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        var reply = fornax.chat("qwen3-4b").chatAsync(ChatRequest.of(ASK), deltas::add);
        for (int i = 0; i < 500 && deltas.isEmpty(); i++) Thread.sleep(10);
        assertFalse(deltas.isEmpty(), "under way");
        assertTrue(reply.cancel(true));
        assertThrows(CancellationException.class, reply::join);
        assertTrue(engines.stopped.await(5, TimeUnit.SECONDS), "the server stopped the generation");
    }

    @Test void imagesGoToAVisionModelAsTheServerTakesThem() throws Exception {
        var picture = new BufferedImage(8, 4, BufferedImage.TYPE_INT_RGB);
        var png = new ByteArrayOutputStream();
        ImageIO.write(picture, "png", png);
        var look = ChatRequest.of(List.of(Message.user("What is this?", List.of(Image.of(png.toByteArray())))));
        assertEquals("Hello!", fornax.chat("vision").chat(look, d -> {}).text());
        assertEquals("vision", engines.models.getLast());
        assertEquals("image_url", get(engineRequest(0), "messages", 0, "content", 0, "type"));
    }

    @Test void aServerWithAKeyRefusesAWrongOneAndTakesItsOwn() throws Exception {
        try (var locked = FornaxServer.builder().port(0).engines(engines).apiKey("the-key").log(s -> {}).build().start()) {
            try (Fornax wrong = client(locked, "not-the-key")) {
                var e = assertThrows(ServerRefusedException.class, () -> wrong.chat("qwen3-4b"));
                assertEquals(401, e.status());
                assertTrue(e.getMessage().contains("check its key"), e.getMessage());
                assertFalse(e.getMessage().contains("not-the-key") || e.getMessage().contains("the-key"), "no key in it");
            }
            try (Fornax right = client(locked, "the-key")) {
                assertEquals("Hello!", right.chat("qwen3-4b").chat(ChatRequest.of(ASK), d -> {}).text());
            }
        }
    }

    /**
     * A prompt longer than the context, as the engines refuse one (ProviderEngines.engineError's 400,
     * context_length_exceeded), is the client's ContextFullException with the server's message: as an error status, not
     * streamed and streamed, and as an error event once the stream has begun, after a load's comment or a piece.
     */
    @Test void aPromptLongerThanTheContextIsAContextFullException() {
        String said = "the prompt is 9000 tokens, longer than the context of 8192";
        engines.failure = ApiError.contextLengthExceeded(said, "messages");
        engines.failAfter = 0;
        Chat chat = fornax.chat("qwen3-4b");
        assertEquals(said, assertThrows(ContextFullException.class, () -> chat.chat(ASK)).getMessage(), "not streamed");
        assertEquals(said, assertThrows(ContextFullException.class, () -> chat.chat(ChatRequest.of(ASK), d -> {})).getMessage(),
                "streamed, refused before it began: a status");

        engines.coldLoad = Duration.ofMillis(1);
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        assertEquals(said, assertThrows(ContextFullException.class, () -> chat.chat(ChatRequest.of(ASK), deltas::add)).getMessage(),
                "after the load's comments: an error event");
        assertEquals(ChatDelta.Kind.LOADING, deltas.getFirst().kind());

        engines.failAfter = 1;
        deltas.clear();
        assertEquals(said, assertThrows(ContextFullException.class, () -> chat.chat(ChatRequest.of(ASK), deltas::add)).getMessage(),
                "after a piece: an error event");
        assertEquals(List.of(new ChatDelta("Hel", false)), deltas);
    }

    /**
     * A reply the model wrote in a form the engine can't read (ProviderEngines.engineError's 500,
     * model_reply_unreadable) is the server's failure, not the client's (#1059): a ServerFailedException with its status
     * and code, never a ServerInvalidRequestException, as an error status, not streamed and streamed, and as an error
     * event once the stream has begun.
     */
    @Test void aReplyTheEngineCantReadIsTheServersFailure() {
        String said = "chat: the model's reply couldn't be read in its chat format (unparsed)";
        engines.failure = ApiError.replyUnreadable(said);
        engines.failAfter = 0;
        Chat chat = fornax.chat("qwen3-4b");
        var plain = assertThrows(ServerFailedException.class, () -> chat.chat(ASK));
        assertEquals(500, plain.status());
        assertEquals("model_reply_unreadable", plain.code());
        assertEquals(said, plain.serverMessage());
        var streamed = assertThrows(ServerFailedException.class, () -> chat.chat(ChatRequest.of(ASK), d -> {}));
        assertEquals(500, streamed.status(), "refused before it began: a status");
        assertEquals("model_reply_unreadable", streamed.code());

        engines.failAfter = 1;
        var event = assertThrows(ServerFailedException.class, () -> chat.chat(ChatRequest.of(ASK), d -> {}));
        assertEquals(ServerFailedException.IN_STREAM, event.status(), "after a piece: an error event");
        assertEquals("model_reply_unreadable", event.code());
        assertEquals(said, event.serverMessage());
    }

    /**
     * What only the engine's grammar knows to refuse, the server refuses with a 400, the client's IllegalArgumentException
     * with the server's message: the one fornax-llama's in-process chat gives (its LlamaProviderTest).
     */
    @Test void aSchemaTheGrammarCantTakeIsABadRequest() {
        String wide = "{\"type\":\"object\",\"properties\":{" + java.util.stream.IntStream.range(0, 300)
                .mapToObj(i -> "\"p" + i + "\":{\"type\":\"string\"}").collect(java.util.stream.Collectors.joining(",")) + "}}";
        var e = assertThrows(IllegalArgumentException.class,
                () -> fornax.chat("qwen3-4b").chat(ChatRequest.of(ASK).withResponseSchema(wide), d -> {}));
        assertTrue(e.getMessage().startsWith("response_format has an object with 300 optional properties"), e.getMessage());
        assertTrue(engines.requests.isEmpty(), "no engine was asked");
    }
}
