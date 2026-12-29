package org.fornax4j.llama;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.EngineFailure;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Chat;
import org.fornax4j.api.ChatDelta;
import org.fornax4j.api.ChatRequest;
import org.fornax4j.api.Embedder;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Image;
import org.fornax4j.api.Message;
import org.fornax4j.api.Reply;
import org.fornax4j.api.Tool;
import org.fornax4j.api.ToolCall;
import org.fornax4j.api.UnsupportedCapabilityException;
import org.fornax4j.api.internal.ChatAssembly;
import org.fornax4j.api.internal.Json;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Stopper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** fornax-llama's provider without a model or the native library: what it opens, refuses and reads. */
class LlamaProviderTest {
    @TempDir Path dir;
    /** The state a Fornax would give its providers, closed after them. */
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() { shared.close(); }

    /**
     * What fornax.allowCpu was before the test. A listing reads templates and KV cache sizes through the engine library
     * where it's built, which needs no GPU, and CI's runners have none: refused by Fornax's GPU check, the library's
     * classes would fail to initialise for the rest of this JVM, and every later test that loads it (GgufHeaderIT's
     * among them) would fail with them.
     */
    private String allowCpu;

    @BeforeEach
    void allowCpu() { allowCpu = System.setProperty("fornax.allowCpu", "true"); }

    @AfterEach
    void restoreAllowCpu() {
        if (allowCpu == null) System.clearProperty("fornax.allowCpu");
        else System.setProperty("fornax.allowCpu", allowCpu);
    }

    LlamaProvider provider() {
        runtime();
        return new LlamaProvider(shared);
    }

    /** The runtime a Fornax's first provider makes, but over a hub of the test's own. */
    void runtime() {
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
    }

    /** Over templates read by a stand-in: a file named qwen3* calls tools and thinks, broken* can't be read, any other neither. */
    LlamaProvider provider(ChatTemplates templates) {
        runtime();
        return new LlamaProvider(shared, (ChatSlots.KvBytes) LlamaModel::kvCacheBytes, templates);
    }

    static final ChatTemplates STAND_IN = new ChatTemplates(gguf -> {
        String name = gguf.getFileName().toString();
        if (name.startsWith("broken")) return new ChatTemplates.Read(ChatTemplates.UNREADABLE, "it doesn't parse", true);
        return new ChatTemplates.Read(name.startsWith("qwen3") ? ChatTemplates.TOOLS_NATIVE | ChatTemplates.THINKING
                : ChatTemplates.NO_TOOL_FORMAT, null, true);
    });

    String gguf(String name, Object... header) throws Exception {
        return Files.write(dir.resolve(name), GgufHeaderTest.gguf(header)).toString();
    }

    @Test
    void isFoundThroughServiceLoader() {
        assertTrue(ServiceLoader.load(LocalProvider.Factory.class).stream().anyMatch(p -> p.type() == LlamaProvider.Factory.class));
    }

    @Test
    void fornaxChatsAndEmbedsHereAndSaysWhatToAddForTheRest() {
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            // and what its template can do (TOOLS, THINKING) where this machine has it downloaded
            var qwen = fornax.chat("qwen3-4b").capabilities();
            assertTrue(qwen.contains(Capability.CHAT) && Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING, Capability.DECIDE).containsAll(qwen),
                    qwen.toString());
            assertEquals(Set.of(Capability.EMBEDDING), fornax.embedder("qwen3-embedding-0.6b").capabilities());
            assertEquals(Set.of(Capability.EMBEDDING), fornax.embedder("bge-m3").capabilities());
            var unknown = assertThrows(IllegalArgumentException.class, () -> fornax.open("no-such-model"));
            assertEquals("no model no-such-model here (models() lists them)", unknown.getMessage());
            // Qwen3-ASR transcribes here (#553); Whisper's sets are fornax-whisper's, which isn't: it says to add it
            assertEquals(Set.of(Capability.TRANSCRIPTION), fornax.transcriber("qwen3-asr-0.6b").capabilities());
            var whisper = assertThrows(IllegalStateException.class, () -> fornax.transcriber("whisper-base.en"));
            assertTrue(whisper.getMessage().startsWith("No local provider for TRANSCRIPTION on whisper.cpp (whisper-base.en): "
                    + "add org.fornax4j:fornax-whisper"), whisper.getMessage());
            var speech = assertThrows(IllegalStateException.class, () -> fornax.speaker("kokoro"));
            assertTrue(speech.getMessage().startsWith("No local provider for SPEECH: add org.fornax4j:fornax-tts"),
                    speech.getMessage());
        }
    }

    @Test
    void aModelsTraitsAreWhatItIsFor() throws Exception {
        try (var p = provider()) {
            assertEquals(Set.of(Capability.CHAT, Capability.VISION, Capability.EMBEDDING, Capability.RERANK, Capability.DECIDE),
                    p.capabilities());
            assertEquals(Set.of(Capability.CHAT, Capability.VISION, Capability.TOOLS, Capability.DECIDE),
                    p.open("qwen3-vl-4b").capabilities(), "as the catalogue declares, before it is downloaded");
            // no template: ChatML, which has no tool-call format, so the generic format calls tools; just CHAT where the
            // engine library isn't here to read it
            var chat = p.open(gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2")).capabilities();
            assertTrue(chat.equals(Set.of(Capability.CHAT, Capability.DECIDE))
                    || chat.equals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.GENERIC_TOOLS, Capability.DECIDE)), chat.toString());
            assertEquals(Set.of(Capability.EMBEDDING),
                    p.open(gguf("bge-m3.gguf", "general.architecture", "bert", "bert.pooling_type", 2L)).capabilities());
            assertEquals(Set.of(Capability.EMBEDDING), p.open("unsloth/Qwen3-Embedding-0.6B-GGUF:Q8_0").capabilities(),
                    "a reference not downloaded: its name says embeddings");
            // a reranker is for reranking alone: never a chat model, which it was listed as before
            var reranker = p.open(gguf("scorer.gguf", "general.architecture", "qwen3", "qwen3.pooling_type", 4L));
            assertEquals(Set.of(Capability.RERANK), reranker.capabilities());
            assertThrows(UnsupportedCapabilityException.class, () -> reranker.as(Chat.class));
            assertThrows(UnsupportedCapabilityException.class, () -> reranker.as(Embedder.class));
            assertNull(p.open("whisper-base.en"));
            assertNull(p.open("kokoro"));
        }
    }

    @Test
    void refusesARequestBeforeLoadingAnything() throws Exception {
        try (var p = provider()) {
            // no native library here: a call that got as far as loading would fail with UnsatisfiedLinkError
            Chat chat = p.open(gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2")).as(Chat.class);
            assertEquals("messages can't be empty", assertThrows(IllegalArgumentException.class, () -> chat.chat(List.of())).getMessage());
            assertThrows(IllegalArgumentException.class, () -> chat.chatAsync(List.of()));
            assertThrows(UnsupportedCapabilityException.class, () -> ((Embedder) chat).embed(List.of("a brick kiln")));
            Embedder e = p.open(gguf("e5-embed.gguf", "general.architecture", "bert", "bert.pooling_type", 2L)).as(Embedder.class);
            assertThrows(IllegalArgumentException.class, () -> e.embed(List.of()));
            assertThrows(IllegalArgumentException.class, () -> e.embed(List.of("")));
            assertThrows(UnsupportedCapabilityException.class, () -> ((Chat) e).chat(List.of(Message.user("hi"))));
        }
    }

    /** fornax-api's streamed chat is refused as the plain one is, and as a server refuses it, before anything loads. */
    @Test
    void refusesAStreamedRequestBeforeLoadingAnything() throws Exception {
        try (var p = provider()) {
            Chat chat = p.open(gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2")).as(Chat.class);
            List<Message> hi = List.of(Message.user("hi"));
            assertEquals("messages can't be empty",
                    assertThrows(IllegalArgumentException.class, () -> chat.chatAsync(ChatRequest.of(List.of()), d -> {})).getMessage());
            assertEquals("temperature must be a number from 0 to 2", assertThrows(IllegalArgumentException.class,
                    () -> chat.chat(ChatRequest.of(hi).withTemperature(3), d -> {})).getMessage());
            var png = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", png);
            var look = ChatRequest.of(List.of(Message.user("What is it?", List.of(Image.of(png.toByteArray())))));
            assertEquals(Capability.VISION, assertThrows(UnsupportedCapabilityException.class, () -> chat.chatAsync(look, d -> {})).asked());
            assertEquals(Capability.VISION, assertThrows(UnsupportedCapabilityException.class, () -> chat.chat(look.messages())).asked());
            assertThrows(UnsupportedCapabilityException.class, () -> chat.chatAsync(look.messages()));
            String wide = "{\"type\":\"object\",\"properties\":{" + java.util.stream.IntStream.range(0, 300)
                    .mapToObj(i -> "\"p" + i + "\":{\"type\":\"string\"}").collect(java.util.stream.Collectors.joining(",")) + "}}";
            assertTrue(assertThrows(IllegalArgumentException.class, () -> chat.chatAsync(ChatRequest.of(hi).withResponseSchema(wide), d -> {}))
                    .getMessage().startsWith("response_format has an object with 300 optional properties"), "the server's message");
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> chat.chatAsync(ChatRequest.of(hi).withTools(List.of(new Tool("f", null, wide))), d -> {}))
                    .getMessage().startsWith("tools has an object with 300 optional properties"));
        }
    }

    @Test
    void asksTheEngineForAStreamedRequestWhatTheServerWould() {
        var r = ChatRequest.of(List.of(Message.user("hi"))).withResponseSchema("{\"type\":\"object\"}").withThinking(false).withSeed(3);
        assertEquals("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"json_schema\":{\"type\":\"object\"},\"seed\":3,"
                + "\"enable_thinking\":false,\"stream_reasoning\":true,\"stream_tool_calls\":true}", LlamaProvider.request(r));
    }

    /** The engine's marked pieces are the reasoning's, the rest the answer's; its whole reply gives the rest. */
    @Test
    void streamsTheReasoningApartFromTheAnswer() {
        List<ChatDelta> deltas = new java.util.concurrent.CopyOnWriteArrayList<>();
        Reply r = LlamaProvider.streamed(new ChatAssembly(deltas::add), false, onContent -> {
            onContent.accept("\u0001Two and ");
            onContent.accept("\u0001two.");
            onContent.accept("4");
            onContent.accept("\u0002{\"index\": 0, \"name\": \"sum\", \"arguments\": \"{\"}");   // a tool call's piece (#392)
            return "{\"message\": {\"role\": \"assistant\", \"content\": \"4\", \"reasoning_content\": \"Two and two.\", "
                    + "\"tool_calls\": [{\"id\": \"call_0\", \"type\": \"function\", \"function\": {\"name\": \"sum\", \"arguments\": \"{}\"}}]},"
                    + " \"finish_reason\": \"tool_calls\", \"usage\": {\"prompt_tokens\": 12, \"completion_tokens\": 6}}";
        });
        String id = r.toolCalls().getFirst().id();
        assertEquals(List.of(new ChatDelta("Two and ", true), new ChatDelta("two.", true), new ChatDelta("4", false),
                ChatDelta.toolCall(new ToolCall(id, "sum", "{")), ChatDelta.toolCall(new ToolCall(id, "sum", "{}"))), deltas,
                "the call's piece, then the rest of it from the whole reply");
        assertEquals("4", r.text());
        assertEquals("Two and two.", r.reasoning(), "once: it came as pieces");
        assertEquals("sum", r.toolCalls().getFirst().name());
        assertNotEquals("call_0", r.toolCalls().getFirst().id(), "an id of its own, as the server gives it");
        assertEquals("tool_calls", r.finishReason());
        assertEquals(12, r.promptTokens());
        assertEquals(6, r.completionTokens());
    }

    @Test
    void aStreamedFailureIsToldAsThePlainOnesAre() {
        var tooLong = assertThrows(IllegalArgumentException.class, () -> LlamaProvider.streamed(new ChatAssembly(d -> {}), false, onContent -> {
            throw new IllegalStateException("llama chat failed (rc=2): prompt (9000 tokens) exceeds context 8192");
        }));
        assertEquals("prompt (9000 tokens) exceeds context 8192", tooLong.getMessage());
        var engine = new IllegalStateException("llama chat failed (rc=1): out of memory");
        assertSame(engine, assertThrows(IllegalStateException.class,
                () -> LlamaProvider.streamed(new ChatAssembly(d -> {}), false, onContent -> { throw engine; })));
    }

    /**
     * The callback's exception, not what the engine made of it: a serial chat throws it back (wrapped here, as an
     * engine might), and a slot's chat ends with the text so far, which mustn't pass for a whole reply.
     */
    @Test
    void aCallbackThatThrowsFailsTheStreamedChatWithItsException() {
        var gone = new IllegalStateException("the page has gone");
        assertSame(gone, assertThrows(IllegalStateException.class, () -> LlamaProvider.streamed(new ChatAssembly(d -> { throw gone; }), false, onContent -> {
            try { onContent.accept("4"); }
            catch (RuntimeException e) { throw new IllegalStateException("llama chat failed (rc=1): cancelled", e); }
            return "{}";
        })));
        assertSame(gone, assertThrows(IllegalStateException.class, () -> LlamaProvider.streamed(new ChatAssembly(d -> { throw gone; }), false, onContent -> {
            try { onContent.accept("4"); }
            catch (RuntimeException swallowed) { /* a slot's subscription, cancelled */ }
            return "{\"message\": {\"content\": \"4\"}, \"finish_reason\": \"stop\"}";
        })));
    }

    /** A token as the engine lists one for logprobs: its text, logprob and UTF-8 bytes, with one alternative. */
    private static String token(String text, double logprob) {
        StringBuilder bytes = new StringBuilder();
        for (byte b : text.getBytes(java.nio.charset.StandardCharsets.UTF_8)) bytes.append(bytes.isEmpty() ? "" : ",").append(b & 0xff);
        return "{\"token\":" + Json.quote(text) + ",\"logprob\":" + logprob + ",\"bytes\":[" + bytes
                + "],\"top_logprobs\":[{\"token\":\"?\",\"logprob\":" + (logprob - 1) + ",\"bytes\":[63]}]}";
    }

    /**
     * withLogprobs asks the engine for them as the server does, and its marked tokens go on with the pieces of the answer
     * that finish them, by their bytes; those the reply has beyond the streamed (content given only at the end) go with
     * the rest of the content; the reply has them all, as the pieces had them (#683).
     */
    @Test
    void theEnginesTokensGoWithThePiecesThatFinishThem() {
        assertEquals("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"logprobs\":true,\"top_logprobs\":2,"
                + "\"stream_reasoning\":true,\"stream_tool_calls\":true}", LlamaProvider.request(HI.withLogprobs(2)));
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        Reply r = LlamaProvider.streamed(new ChatAssembly(deltas::add), true, onContent -> {
            onContent.accept("\u0001thinking");                      // the reasoning's tokens aren't listed
            onContent.accept("\u0003[" + token("He", -0.5) + "]");
            onContent.accept("H");                                    // half a token: none yet
            onContent.accept("e");
            onContent.accept("\u0003[" + token("llo", -0.25) + "," + token(" there", -1) + "]");
            onContent.accept("llo there");
            return "{\"message\": {\"content\": \"Hello there!\"}, \"finish_reason\": \"stop\", \"logprobs\": ["
                    + token("He", -0.5) + "," + token("llo", -0.25) + "," + token(" there", -1) + "," + token("!", -2) + "]}";
        });
        List<ChatDelta> text = deltas.stream().filter(d -> d.kind() == ChatDelta.Kind.TEXT).toList();
        assertEquals(List.of("H", "e", "llo there", "!"), text.stream().map(ChatDelta::text).toList());
        assertEquals(List.of(List.of(), List.of("He"), List.of("llo", " there"), List.of("!")),
                text.stream().map(d -> d.logprobs().stream().map(t -> t.token()).toList()).toList());
        assertEquals(text.stream().flatMap(d -> d.logprobs().stream()).toList(), r.logprobs(), "the pieces' tokens, joined");
        assertEquals(-0.5, r.logprobs().getFirst().logprob());
        assertArrayEquals("He".getBytes(java.nio.charset.StandardCharsets.UTF_8), r.logprobs().getFirst().bytes());
        assertEquals("?", r.logprobs().getFirst().top().getFirst().token());
        assertTrue(deltas.stream().filter(d -> d.kind() != ChatDelta.Kind.TEXT).allMatch(d -> d.logprobs().isEmpty()));
    }

    /** Without withLogprobs the engine sends none: a piece that starts with their mark's byte is content (#667). */
    @Test
    void withoutLogprobsTheirMarkIsContent() {
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        Reply r = LlamaProvider.streamed(new ChatAssembly(deltas::add), false, onContent -> {
            onContent.accept("\u0003a");
            return "{\"message\": {\"content\": \"\\u0003a\"}, \"finish_reason\": \"stop\"}";
        });
        assertEquals("\u0003a", r.text());
        assertEquals(List.of(), r.logprobs());
        assertFalse(LlamaProvider.request(HI).contains("logprobs"));
    }

    /** A handle's streamed chat takes the engine's tokens only for a request that asked for them (#683). */
    @Test
    void aStreamedHandleChatReadsLogprobsOnlyForARequestWithThem() throws Exception {
        for (boolean asked : new boolean[] {true, false}) {
            List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
            Reply r = LlamaProvider.streamedAsync(asked ? HI.withLogprobs(1) : HI, deltas::add, loadsThenRuns("model"),
                    (String m, Consumer<String> onContent, Stopper stop) -> {
                        onContent.accept("\u0003[" + token("a", -1) + "]");
                        onContent.accept("a");
                        return "{\"message\": {\"content\": \"a\"}, \"finish_reason\": \"stop\"}";
                    }).get(10, TimeUnit.SECONDS);
            assertEquals(asked ? List.of("a") : List.of(), r.logprobs().stream().map(t -> t.token()).toList(), "asked: " + asked);
        }
    }

    /** Cancelled while its model loaded: not started, as a serial model's cancel() reaches only a generation under way. */
    @Test
    void aStreamedChatCancelledBeforeItStartsIsntStarted() {
        var into = new ChatAssembly(d -> {});
        into.cancel();
        assertThrows(java.util.concurrent.CancellationException.class,
                () -> LlamaProvider.streamed(into, false, onContent -> fail("the engine was asked")));
    }

    /** Its callback threw for the model's load, which was kept, as the load was the pool's: not started, and thrown. */
    @Test
    void aStreamedChatWhoseCallbackThrewForTheLoadIsntStarted() {
        var gone = new IllegalStateException("the page has gone");
        var into = new ChatAssembly(d -> { throw gone; });
        into.loading();
        assertSame(gone, assertThrows(IllegalStateException.class,
                () -> LlamaProvider.streamed(into, false, onContent -> fail("the engine was asked"))));
    }

    /**
     * A handle's streamed chat on the pool's thread: the model's load told to the callback, then the pieces; cancelling
     * the future stops the run through its stopper, and nothing it gives after reaches the callback.
     */
    @Test
    void aStreamedHandleChatTellsTheLoadAndStopsWhenCancelled() throws Exception {
        List<ChatDelta> deltas = new CopyOnWriteArrayList<>();
        var started = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        var ended = new CountDownLatch(1);
        var stopped = new AtomicBoolean();
        CompletableFuture<Reply> reply = LlamaProvider.streamedAsync(HI, deltas::add, loadsThenRuns("model"),
                (String m, Consumer<String> onContent, Stopper stop) -> {
                    try {
                        return stop.during(() -> stopped.set(true), () -> {
                            onContent.accept("4");
                            started.countDown();
                            try { go.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                            onContent.accept(" and more");
                            return "{\"message\": {\"content\": \"4 and more\"}, \"finish_reason\": \"stop\"}";
                        });
                    } finally { ended.countDown(); }
                });
        assertTrue(started.await(10, TimeUnit.SECONDS));
        assertTrue(reply.cancel(true));
        assertTrue(stopped.get(), "the run's stopper stopped it");
        go.countDown();
        assertTrue(ended.await(10, TimeUnit.SECONDS));
        assertEquals(List.of(ChatDelta.loading(), ChatDelta.loaded(LOAD), new ChatDelta("4", false)), deltas,
                "nothing after the cancel");
    }

    /** The run's refusal (llama.cpp's tool check, inside it) fails the future as it is; an engine failure typed. */
    @Test
    void aStreamedHandleChatFailsAsItsRunFailed() {
        var refused = new IllegalArgumentException("tinyllama can't call tools");
        var failed = assertThrows(ExecutionException.class, () -> LlamaProvider.streamedAsync(HI, d -> {}, loadsThenRuns("model"),
                (String m, Consumer<String> onContent, Stopper stop) -> { throw refused; }).get(10, TimeUnit.SECONDS));
        assertSame(refused, failed.getCause());
        var tooLong = assertThrows(ExecutionException.class, () -> LlamaProvider.streamedAsync(HI, d -> {}, loadsThenRuns("model"),
                (String m, Consumer<String> onContent, Stopper stop) -> {
                    throw new IllegalStateException("llama chat failed (rc=2): prompt (9000 tokens) exceeds context 8192");
                }).get(10, TimeUnit.SECONDS));
        assertInstanceOf(IllegalArgumentException.class, tooLong.getCause());
        assertEquals("prompt (9000 tokens) exceeds context 8192", tooLong.getCause().getMessage());
    }

    private static final Duration LOAD = Duration.ofMillis(5);
    private static final ChatRequest HI = ChatRequest.of(List.of(Message.user("hi")));

    /** A provider's callAsync as the pool runs it, on a thread of its own: the model's load told, then the work on it. */
    private static <M> LlamaProvider.ChatCall<M> loadsThenRuns(M model) {
        return (loads, work) -> {
            CompletableFuture<Reply> out = new CompletableFuture<>();
            Thread.ofVirtual().start(() -> {
                loads.loading();
                loads.loaded(LOAD);
                try { out.complete(work.apply(model, out)); }
                catch (Throwable t) { out.completeExceptionally(t); }
            });
            return out;
        };
    }

    @Test
    void asksTheEngineWhatTheServerWould() {
        Object r = Json.parse(LlamaProvider.request(List.of(Message.system("Be brief."), Message.user("Why is the sky blue?"))));
        assertEquals(1, Json.map(r).size(), "only the messages: the engine's defaults, as on a server");
        assertEquals("system", Json.get(r, "messages", 0, "role"));
        assertEquals("Be brief.", Json.get(r, "messages", 0, "content"));
        assertEquals("user", Json.get(r, "messages", 1, "role"));
    }

    @Test
    void readsTheEnginesReplyAsTheServerDoes() {
        assertEquals(new Reply("4", "stop", 12, 2), LlamaProvider.reply(
                "{\"message\": {\"role\": \"assistant\", \"content\": \"4\"}, \"finish_reason\": \"stop\", "
                        + "\"usage\": {\"prompt_tokens\": 12, \"completion_tokens\": 2}}"));
        assertEquals(new Reply("", "length", 0, 0), LlamaProvider.reply("{\"message\": {\"content\": null}, \"finish_reason\": \"length\"}"));
    }

    /**
     * A chat's failure the request caused, as the provider throws it (EngineFailure.typed), is an
     * IllegalArgumentException with the server's message; a prompt longer than the context is fornax-api's
     * ContextFullException (fornax-core's, the engine's failure its cause), as a server's context_length_exceeded is to
     * fornax-api's client, and nothing else is.
     */
    @Test
    void aFailureTheRequestCausedIsABadRequest() {
        var engineFailure = new IllegalStateException("llama chat failed (rc=2): prompt (9000 tokens) exceeds context 8192");
        var tooLong = EngineFailure.typed(engineFailure);
        assertInstanceOf(org.fornax4j.api.ContextFullException.class, tooLong);
        assertInstanceOf(org.fornax4j.ContextFullException.class, tooLong);
        assertEquals("prompt (9000 tokens) exceeds context 8192", tooLong.getMessage());
        assertSame(engineFailure, tooLong.getCause());
        var schema = EngineFailure.typed(new IllegalStateException("llama chat failed (rc=6): bad schema"));
        assertEquals(IllegalArgumentException.class, schema.getClass(), "a bad schema isn't a context too small");
        var engine = new IllegalStateException("llama chat failed (rc=1): out of memory");
        assertSame(engine, EngineFailure.typed(engine));
    }

    /** An embedding's failure is the request's, with the message a server's 400 gives: without the engine's code. */
    @Test
    void anEmbeddingsFailureIsABadRequestWithTheServersMessage() {
        var tooLong = new IllegalStateException("llama embed failed (rc=2): input is too long for the context");
        var e = LlamaProvider.pooledError(tooLong);
        assertInstanceOf(IllegalArgumentException.class, e);
        assertEquals("input is too long for the context", e.getMessage());
        assertSame(tooLong, e.getCause());
    }

    @Test
    void aModelThatFailedIsNotABadRequest() {
        var failed = new org.fornax4j.ModelFailedException("llama embed failed (rc=-3): the GPU stopped answering");
        assertSame(failed, LlamaProvider.pooledError(failed));
        assertSame(failed, EngineFailure.typed(failed));
    }

    /**
     * A BERT model's pooled context goes no further than its own {@code bert.context_length}, the positions it has
     * embeddings for, at the default context and past it alike; so does that of any other architecture with a learnt
     * position table (GPT-2's, StarCoder's), which llama.cpp pools too when its GGUF sets a pooling type. A smaller
     * one, the model's own (0), a header without a length, a rotary architecture's and an unreadable file's are as
     * asked.
     */
    @Test
    void aBertModelsPooledContextStopsAtItsOwn() throws Exception {
        LlamaModel.Mode embed = LlamaModel.Mode.EMBED;
        String bert = gguf("bert.gguf", "general.architecture", "bert", "bert.context_length", 512L);
        assertEquals(512, LlamaModel.positionsContext(bert, 2048, embed));
        assertEquals(256, LlamaModel.positionsContext(bert, 256, embed));
        assertEquals(0, LlamaModel.positionsContext(bert, 0, embed));
        assertEquals(512, LlamaModel.positionsContext(bert, LlamaModel.defaultContext(LlamaModel.Mode.EMBED), embed));
        assertEquals(512, LlamaModel.positionsContext(bert, Integer.MAX_VALUE, embed));
        String gpt2 = gguf("gpt2.gguf", "general.architecture", "gpt2", "gpt2.context_length", 1024L,
                "gpt2.pooling_type", 1L);
        assertEquals(1024, LlamaModel.positionsContext(gpt2, 8192, embed));
        String starcoder = gguf("starcoder.gguf", "general.architecture", "starcoder", "starcoder.context_length", 8192L);
        assertEquals(8192, LlamaModel.positionsContext(starcoder, 32768, embed));
        String noLength = gguf("bert-no-length.gguf", "general.architecture", "bert");
        assertEquals(2048, LlamaModel.positionsContext(noLength, 2048, embed));
        String nomic = gguf("nomic.gguf", "general.architecture", "nomic-bert", "nomic-bert.context_length", 2048L);
        assertEquals(8192, LlamaModel.positionsContext(nomic, 8192, embed));
        assertEquals(2048, LlamaModel.positionsContext(dir.resolve("absent.gguf").toString(), 2048, embed));
    }

    /**
     * In chat, llama.cpp rounds the context up to a whole 256 tokens, so a model whose learnt positions aren't a whole
     * 256 (1000 here) gets them rounded down, the model's own (0) too; whole ones (GPT-2's 1024) and pooled ones are
     * kept.
     */
    @Test
    void aChatModelsContextStaysWithinItsPositionsOnceRounded() throws Exception {
        LlamaModel.Mode chat = LlamaModel.Mode.CHAT;
        String gpt2 = gguf("gpt2-1024.gguf", "general.architecture", "gpt2", "gpt2.context_length", 1024L);
        assertEquals(1024, LlamaModel.positionsContext(gpt2, 8192, chat));
        assertEquals(0, LlamaModel.positionsContext(gpt2, 0, chat));
        assertEquals(512, LlamaModel.positionsContext(gpt2, 512, chat));
        String odd = gguf("gpt2-1000.gguf", "general.architecture", "gpt2", "gpt2.context_length", 1000L);
        assertEquals(768, LlamaModel.positionsContext(odd, 8192, chat));
        assertEquals(768, LlamaModel.positionsContext(odd, 900, chat));
        assertEquals(768, LlamaModel.positionsContext(odd, 0, chat));
        assertEquals(512, LlamaModel.positionsContext(odd, 512, chat));
        assertEquals(1000, LlamaModel.positionsContext(odd, 8192, LlamaModel.Mode.EMBED));
        String qwen = gguf("qwen.gguf", "general.architecture", "qwen3", "qwen3.context_length", 1000L);
        assertEquals(8192, LlamaModel.positionsContext(qwen, 8192, chat));
        assertEquals(0, LlamaModel.positionsContext(qwen, 0, chat));
    }

    /**
     * The embedding models every runtime knows by name (the catalogue's embedding sets) are fornax-llama's own weights,
     * each pinned to the same commit and sha256: the two can't drift apart.
     */
    @Test
    void theRuntimesKnownEmbeddingsAreLlamasWeights() {
        // MiniLM, BGE small and nomic-embed-text added, smallest first (#745), Qwen3 Embedding still the default where
        // a caller names none
        List<String> names = List.of("all-minilm-l6-v2", "bge-small-en-v1.5", "nomic-embed-text-v1.5", "qwen3-embedding-0.6b", "bge-m3");
        var refs = new java.util.LinkedHashMap<String, String>();
        var hashes = new java.util.HashMap<String, String>();
        for (String name : names) {
            var w = LlamaModel.Weights.named(name);
            assertNotNull(w.revision, name + " is pinned to a commit");
            assertNotNull(w.sha256, name + " is pinned to a sha256");
            String ref = w.repo + "@" + w.revision + ":" + w.modelFile;
            refs.put(name, ref);
            hashes.put(ref, w.sha256);
        }
        assertEquals(refs, LocalRuntime.EMBEDDINGS);
        assertEquals(hashes, LocalRuntime.EMBEDDING_SHA256);
        assertEquals(LlamaModel.Weights.QWEN3_EMBEDDING_0_6B, LlamaModel.Weights.named("qwen3-embedding-0.6b"));
        assertEquals(LlamaModel.Weights.BGE_M3, LlamaModel.Weights.named("bge-m3"));
        // in this order every run, so lists and refusals name them the same way (Map.of's order changes run to run)
        assertEquals(names, List.copyOf(LocalRuntime.EMBEDDINGS.keySet()));
    }

    /** The rerankers every runtime knows by name (#745) are fornax-llama's own weights too, pinned alike. */
    @Test
    void theRuntimesKnownRerankersAreLlamasWeights() {
        var w = LlamaModel.Weights.named("qwen3-reranker-0.6b");
        assertEquals(LlamaModel.Weights.QWEN3_RERANKER_0_6B, w);
        String ref = w.repo + "@" + w.revision + ":" + w.modelFile;
        assertEquals(java.util.Map.of("qwen3-reranker-0.6b", ref), LocalRuntime.RERANKERS);
        assertEquals(java.util.Map.of(ref, w.sha256), LocalRuntime.RERANKER_SHA256);
    }

    /**
     * Pinned weights are their commit's file, or the blob of its sha256 under another commit, never another version at
     * that path; and their download command fetches that commit, as their failure to load says.
     */
    @Test
    void pinnedWeightsAreTheirCommitsFile() throws Exception {
        var w = LlamaModel.Weights.BGE_M3;
        assertEquals("fornax pull bge-m3", w.downloadCommand(), "the catalogue's set, at the same commit");
        Path repo = dir.resolve("models--" + w.repo.replace("/", "--"));
        Path other = Files.createDirectories(repo.resolve("snapshots/" + "0".repeat(40))).resolve(w.modelFile);
        Files.writeString(other, "another version");
        assertEquals(Optional.empty(), w.find(dir, w.modelFile), "another commit's file at that path");
        Path blob = Files.createDirectories(repo.resolve("blobs")).resolve(w.sha256);
        Files.writeString(blob, "gguf");
        Files.delete(other);
        Files.createSymbolicLink(other, other.getParent().relativize(blob));
        assertEquals(Optional.of(other), w.find(dir, w.modelFile), "another commit's link to its blob");
        Path pinned = Files.createDirectories(repo.resolve("snapshots/" + w.revision)).resolve(w.modelFile);
        Files.writeString(pinned, "gguf");
        assertEquals(Optional.of(pinned), w.find(dir, w.modelFile), "its commit's own first");
        assumeFalse(w.downloaded(), "downloaded here, so model() doesn't fail");
        var e = assertThrows(IllegalStateException.class, w::model);
        assertTrue(e.getMessage().endsWith("fetch it with: " + w.downloadCommand()), e.getMessage());
    }

    /**
     * Weights in the catalogue are fetched by its name, as their failure to load says; weights outside it, or files of a
     * catalogue repo at another commit, with hf.
     */
    @Test
    void catalogueWeightsAreFetchedByTheirCatalogueName() {
        var w = LlamaModel.Weights.DEEPSEEK_R1_32B;
        assertEquals("fornax pull deepseek-r1-32b", w.downloadCommand());
        assertEquals("fornax pull gemma4-e4b", LlamaModel.Weights.GEMMA4_E4B.downloadCommand(), "its model and mmproj");
        var e = LlamaModel.Weights.QWEN3_RERANKER_4B;
        assertEquals("hf download " + e.repo + " " + e.modelFile, e.downloadCommand(), "not in the catalogue");
        assertEquals("fornax pull qwen3-reranker-0.6b", LlamaModel.Weights.QWEN3_RERANKER_0_6B.downloadCommand(),
                "in the catalogue since #745");
        assertEquals("fornax pull qwen3-embedding-0.6b", LlamaModel.Weights.QWEN3_EMBEDDING_0_6B.downloadCommand(),
                "in the catalogue since #671");
        String pin = org.fornax4j.hub.ModelCatalog.source(w.repo, w.modelFile).orElseThrow().revision();
        assertEquals("fornax pull deepseek-r1-32b", LlamaModel.Weights.downloadCommand(w.repo, w.modelFile, null, pin));
        assertEquals("hf download " + w.repo + " " + w.modelFile + " --revision " + "a".repeat(40),
                LlamaModel.Weights.downloadCommand(w.repo, w.modelFile, null, "a".repeat(40)));
        // their failure to load, for catalogue weights not downloaded here, so it runs on a machine with models too
        var missing = java.util.Arrays.stream(LlamaModel.Weights.values())
                .filter(m -> m.mmprojFile == null && !m.downloaded() && m.downloadCommand().startsWith("fornax pull "))
                .findFirst();
        assumeTrue(missing.isPresent(), "every catalogue model is downloaded here");
        var failure = assertThrows(IllegalStateException.class, missing.get()::model);
        assertTrue(failure.getMessage().endsWith("fetch it with: " + missing.get().downloadCommand()), failure.getMessage());
        assertTrue(failure.getMessage().contains("fetch it with: fornax pull "), failure.getMessage());
    }

    /** Weights' download command in each shape: pinned or not, with an mmproj or without, both files at the pin. */
    @Test
    void theDownloadCommandFetchesEveryFileAtThePin() {
        String commit = "a".repeat(40);
        assertEquals("hf download org/X-GGUF x.gguf --revision " + commit,
                LlamaModel.Weights.downloadCommand("org/X-GGUF", "x.gguf", null, commit));
        assertEquals("hf download org/X-GGUF x.gguf mmproj.gguf --revision " + commit,
                LlamaModel.Weights.downloadCommand("org/X-GGUF", "x.gguf", "mmproj.gguf", commit));
        assertEquals("hf download org/X-GGUF x.gguf",
                LlamaModel.Weights.downloadCommand("org/X-GGUF", "x.gguf", null, null));
        assertEquals("hf download org/X-GGUF x.gguf mmproj.gguf",
                LlamaModel.Weights.downloadCommand("org/X-GGUF", "x.gguf", "mmproj.gguf", null));
        // a split model: every part, then the mmproj
        assertEquals("hf download org/X-GGUF x-00001-of-00002.gguf x-00002-of-00002.gguf mmproj.gguf --revision " + commit,
                LlamaModel.Weights.downloadCommand("org/X-GGUF", "x-00001-of-00002.gguf", "mmproj.gguf", commit));
        assertEquals("hf download org/X-GGUF x-00001-of-00002.gguf x-00002-of-00002.gguf",
                LlamaModel.Weights.downloadCommand("org/X-GGUF", "x-00001-of-00002.gguf", null, null));
    }

    /** A runtime with this context and parallel, over the test's hub, put where a server puts its own. */
    LlamaProvider provider(int contextSize, int parallel, java.util.List<String> kvAsked) {
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        var d = LocalRuntime.Settings.defaults(hub);
        shared.put(LocalRuntime.class, new LocalRuntime(new LocalRuntime.Settings(hub, d.budgetBytes(), d.idleTimeout(),
                contextSize, parallel, List.of(), true, d.embeddings(), d.embeddingSha256(), d.wording(), d.pulls(), d.log())));
        return new LlamaProvider(shared, (gguf, tokens) -> {
            kvAsked.add(gguf + "@" + tokens);
            return 1000L * tokens;
        });
    }

    /**
     * Without a full window cache in the runtime's settings ({@code fornax server --no-full-window-cache}), a chat
     * model's KV cache is asked for with it off, and its slots: what the model is loaded with (#1043).
     */
    @Test
    void theRuntimesWindowCacheSettingSizesTheKvCache() throws Exception {
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        var d = LocalRuntime.Settings.defaults(hub);
        shared.put(LocalRuntime.class, new LocalRuntime(new LocalRuntime.Settings(hub, d.budgetBytes(), d.pinCapBytes(),
                d.idleTimeout(), 2048, 2, false, List.of(), true, d.loading(), d.embeddings(), d.embeddingSha256(), d.wording(),
                d.pulls(), d.log())));
        var asked = new java.util.concurrent.CopyOnWriteArrayList<String>();
        try (var p = new LlamaProvider(shared, (gguf, tokens, sequences, full) -> {
            asked.add(tokens + "/" + sequences + (full ? " full" : " window"));
            return 1000L * tokens;
        }, STAND_IN)) {
            String chat = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
            var f = LocalRuntime.in(shared).models().find(chat, Capability.CHAT, false);
            assertEquals(1000L * 2048 * 2, p.extraBytes(f));
            assertEquals(List.of(2048 * 2 + "/2 window"), asked);
        }
    }

    /**
     * With the runtime's parallel, a chat model has that many slots and their KV cache counted (each slot the
     * runtime's context), as the server counts them; a vision model one slot (its KV cache counted as any chat
     * model's, {@link #theKvCacheIsCountedOnOneSlotAndOnlyAChatModelTakesASize}), and an embedding model one slot and
     * nothing extra.
     */
    @Test
    void aChatModelsSlotsAndKvCacheAreTheRuntimes() throws Exception {
        var asked = new java.util.concurrent.CopyOnWriteArrayList<String>();
        try (var p = provider(2048, 4, asked)) {
            var models = LocalRuntime.in(shared).models();
            String chat = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
            var f = models.find(chat, Capability.CHAT, false);
            assertEquals(4, p.slots(f));
            assertEquals(1000L * 2048 * 4, p.extraBytes(f));
            assertEquals(1000L * 2048 * 4, p.extraBytes(f));
            assertEquals(List.of(chat + "@" + 2048 * 4), asked, "read from its header once");
            var vision = models.find("qwen3-vl-4b", Capability.CHAT, false);
            assertEquals(1, p.slots(vision), "a model with slots takes no images");
            String embedding = gguf("e5-embed.gguf", "general.architecture", "bert", "bert.pooling_type", 2L);
            var e = models.find(embedding, Capability.EMBEDDING, false);
            assertEquals(1, p.slots(e));
            assertEquals(0, p.extraBytes(e));
            assertEquals(1, asked.size());
        }
    }

    /**
     * Under a gate, a decision's call is decided on first: refused, it is the gate's refusal of the call, before its
     * model is looked at (its slots, its header), with nothing else decided on.
     */
    @Test
    void aDecisionUnderAGateIsDecidedOnFirst() throws Exception {
        try (var p = provider(2048, 4, new java.util.concurrent.CopyOnWriteArrayList<>())) {
            String chat = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
            List<org.fornax4j.Gate.Kind> kinds = new java.util.concurrent.CopyOnWriteArrayList<>();
            LocalRuntime.in(shared).gate((model, kind) -> {
                kinds.add(kind);
                throw new org.fornax4j.GateRefusedException(model, kind, "no");
            });
            var e = assertThrows(org.fornax4j.GateRefusedException.class, () -> p.decideJson(chat, "{}"));
            assertEquals(org.fornax4j.Gate.Kind.RUN, e.kind());
            assertEquals(List.of(org.fornax4j.Gate.Kind.RUN), kinds);
        }
    }

    /**
     * A chat model with slots can't decide yet: refused before it loads, by the server's check and the handle's alike;
     * a vision model, which has one slot, passes.
     */
    @Test
    void aChatModelWithSlotsCantDecide() throws Exception {
        try (var p = provider(2048, 4, new java.util.concurrent.CopyOnWriteArrayList<>())) {
            var models = LocalRuntime.in(shared).models();
            String chat = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
            var refused = assertThrows(IllegalStateException.class, () -> p.checkDecide(models.find(chat, Capability.CHAT, false)));
            assertTrue(refused.getMessage().contains("4 slots") && refused.getMessage().contains("parallel 1"), refused.getMessage());
            p.checkDecide(models.find("qwen3-vl-4b", Capability.CHAT, false));
            var request = org.fornax4j.api.DecideRequest.of("Kind?", "It crashes", List.of("bug", "feature"));
            assertEquals(refused.getMessage(), assertThrows(IllegalStateException.class,
                    () -> p.open(chat).as(org.fornax4j.api.Decider.class).decide(request)).getMessage(), "in-process too");
        }
    }

    /**
     * A context past the model's trained window, the runtime's or a saved pin's, is capped at the window: the load is
     * given the window, and its slots' KV cache is counted for the window, not the larger size. A saved pin's size
     * within the window is its own.
     */
    @Test
    void aContextPastTheWindowIsCappedAtIt() throws Exception {
        var asked = new java.util.concurrent.CopyOnWriteArrayList<String>();
        try (var p = provider(65536, 4, asked)) {
            var runtime = LocalRuntime.in(shared);
            String chat = gguf("chat.gguf", "general.architecture", "qwen3", "qwen3.context_length", 32768, "tokenizer.ggml.model", "gpt2");
            var f = runtime.models().find(chat, Capability.CHAT, false);
            assertEquals(new LocalRuntime.Context(32768), runtime.context(f, 0), "the runtime's, capped");
            assertEquals(1000L * 32768 * 4, p.extraBytes(f), "counted for the window");
            runtime.savedPins(id -> true, id -> 100_000);
            assertEquals(new LocalRuntime.Context(32768), runtime.context(f, 0), "a saved pin's, capped");
            runtime.savedPins(id -> true, id -> 4096);
            assertEquals(new LocalRuntime.Context(4096), runtime.context(f, 0), "a saved pin's within it");
            assertEquals(new LocalRuntime.Context(32768), runtime.defaultContext(f), "the default, saved pins aside");
            assertEquals(1000L * 4096 * 4, p.extraBytes(f));
            assertEquals(new LocalRuntime.Contexts(4096, 32768), runtime.contexts(chat, Capability.CHAT), "as listed");
        }
    }

    /**
     * Fornax.open()'s runtime has one slot, whose KV cache for the default context (8192 tokens, the header giving no
     * window) is counted as a size asked for would be: what a model takes depends on its size alone.
     */
    @Test
    void byDefaultAChatModelHasOneSlotWithItsKvCacheCounted() throws Exception {
        var asked = new java.util.concurrent.CopyOnWriteArrayList<String>();
        shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(
                FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build())));
        try (var p = new LlamaProvider(shared, (gguf, tokens) -> { asked.add(gguf + "@" + tokens); return 1; })) {
            String chat = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
            var f = LocalRuntime.in(shared).models().find(chat, Capability.CHAT, false);
            assertEquals(1, p.slots(f));
            assertEquals(1, p.extraBytes(f));
            assertEquals(List.of(chat + "@" + LocalRuntime.Settings.DEFAULT_CONTEXT), asked);
        }
    }

    /**
     * A chat model takes a context size, and its KV cache is counted on one slot for whatever size it has, the default
     * or one asked for alike; an embedding model takes none, and has nothing extra.
     */
    @Test
    void theKvCacheIsCountedOnOneSlotAndOnlyAChatModelTakesASize() throws Exception {
        var asked = new java.util.concurrent.CopyOnWriteArrayList<String>();
        runtime();
        try (var p = new LlamaProvider(shared, (gguf, tokens) -> { asked.add(gguf + "@" + tokens); return 1000L * tokens; })) {
            var models = LocalRuntime.in(shared).models();
            String chat = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
            var f = models.find(chat, Capability.CHAT, false);
            assertTrue(p.takesContextSize(f));
            assertEquals(1000L * 4096, p.extraBytes(f, new LocalRuntime.Context(4096)));
            assertEquals(1000L * 8192, p.extraBytes(f, new LocalRuntime.Context(8192)));
            assertEquals(List.of(chat + "@4096", chat + "@8192"), asked);
            String embedding = gguf("e5-embed.gguf", "general.architecture", "bert", "bert.pooling_type", 2L);
            var e = models.find(embedding, Capability.EMBEDDING, false);
            assertFalse(p.takesContextSize(e));
            assertEquals(0, p.extraBytes(e, new LocalRuntime.Context(4096)));
        }
    }

    /**
     * An estimate of a size past the window, so large that its slots together hold more tokens than an engine takes, says
     * it is too large, for a load and a pin alike, as a load of it is refused, rather than refusing the model as one that
     * can't be sized.
     */
    @Test
    void anEstimateOfASizeTooLargeToSizeSaysItIsTooLarge() throws Exception {
        var asked = new java.util.concurrent.CopyOnWriteArrayList<String>();
        try (var p = provider(2048, 4, asked)) {
            String chat = gguf("chat.gguf", "general.architecture", "qwen3", "qwen3.context_length", 32768, "tokenizer.ggml.model", "gpt2");
            var e = p.estimate(chat, List.of(4096, Integer.MAX_VALUE));
            assertEquals(new org.fornax4j.api.ContextEstimate(Integer.MAX_VALUE, -1, false,
                    e.get(1).budgetBytes(), e.get(1).availableBytes(),
                    org.fornax4j.api.ContextEstimate.Reason.CONTEXT_TOO_LARGE, false,
                    org.fornax4j.api.ContextEstimate.Reason.CONTEXT_TOO_LARGE, e.get(1).pinCapBytes(),
                    e.get(1).pinnedBytes(), org.fornax4j.api.ContextEstimate.Sizing.FILES, 0,
                    e.get(1).diskFreeBytes(), true), e.get(1));
            assertTrue(e.get(0).fits(), e.toString());
            assertEquals(32768, assertThrows(org.fornax4j.api.ContextLengthException.class,
                    () -> p.manage(chat, org.fornax4j.api.spi.LocalProvider.Action.LOAD, Integer.MAX_VALUE))
                    .maxContextLength(), "as a load of it is refused");
        }
    }

    /** A chat model's traits say what its template can do; an embedding model's don't, whatever its file holds. */
    @Test void aChatModelsTraitsSayWhatItsTemplateCanDo() throws Exception {
        try (var p = provider(STAND_IN)) {
            assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.THINKING, Capability.DECIDE),
                    p.open(gguf("qwen3-0.6b.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2")).capabilities());
            assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.GENERIC_TOOLS, Capability.DECIDE),
                    p.open(gguf("tinyllama.gguf", "general.architecture", "llama", "tokenizer.ggml.model", "gpt2")).capabilities(), "no tool-call format: generic");
            assertEquals(Set.of(Capability.CHAT, Capability.DECIDE), p.open(gguf("broken.gguf", "general.architecture", "llama", "tokenizer.ggml.model", "gpt2")).capabilities());
            assertEquals(Set.of(Capability.EMBEDDING),
                    p.open(gguf("qwen3-embed.gguf", "general.architecture", "qwen3", "qwen3.pooling_type", 1L)).capabilities());
            assertEquals(Set.of(Capability.TOOLS, Capability.THINKING), p.templateTraits(dir.resolve("qwen3-0.6b.gguf")));
        }
    }

    /**
     * Tools on a model whose template can't be read are refused before anything loads, with the server's message,
     * rather than dropped. One whose template has no tool-call format calls them through the generic format, which
     * refuses a response schema with them, before anything loads too. Without tools neither is asked.
     */
    @Test void toolsAreRefusedForAModelThatCantCallThem() throws Exception {
        try (var p = provider(STAND_IN)) {
            var tool = List.of(new Tool("weather", "The weather in a city", "{\"type\":\"object\"}"));
            var ask = ChatRequest.of(List.of(Message.user("Weather in Brisbane?"))).withTools(tool);
            String broken = gguf("broken.gguf", "general.architecture", "llama", "tokenizer.ggml.model", "gpt2");
            Chat chat = p.open(broken).as(Chat.class);
            var x = assertThrows(IllegalArgumentException.class, () -> chat.chatAsync(ask, d -> {}));
            assertTrue(x.getMessage().startsWith(broken + " can't call tools: its chat template can't be read (it doesn't parse)"),
                    x.getMessage());
            assertThrows(IllegalArgumentException.class, () -> chat.chat(ask, d -> {}));
            String plain = gguf("tinyllama.gguf", "general.architecture", "llama", "tokenizer.ggml.model", "gpt2");
            p.checkTools(plain);   // no tool-call format: the generic format calls them
            var schema = assertThrows(IllegalArgumentException.class,
                    () -> p.open(plain).as(Chat.class).chatAsync(ask.withResponseSchema("{\"type\":\"object\"}"), d -> {}));
            assertEquals(plain + " can't take tools and a response schema together: its chat template has no tool-call "
                    + "format, so its tools are called through a response schema of their own", schema.getMessage());
            p.checkTools(gguf("qwen3-0.6b.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"));   // one that can
            p.checkTools("qwen3-4b");   // not downloaded: checked once it is
            var models = LocalRuntime.in(shared).models();
            assertEquals(x.getMessage(), assertThrows(IllegalArgumentException.class,
                    () -> p.checkTools(models.find(broken, Capability.CHAT, false))).getMessage(), "the server's check says the same");
            String withSchema = LlamaProvider.request(ask.withResponseSchema("{\"type\":\"object\"}"));
            assertEquals(schema.getMessage(), assertThrows(IllegalArgumentException.class,
                    () -> p.checkTools(models.find(plain, Capability.CHAT, false), withSchema)).getMessage(),
                    "and given the request, as a server's chat is");
        }
    }

    /**
     * A catalogue model not downloaded yet whose template has no tool-call format, as the catalogue declares
     * ({@code GENERIC_TOOLS}: Hy-MT3), is refused a response schema with its tools before it downloads, with the message
     * it would get once it had, in-process and by the server's check alike. One with a format of its own (Qwen3 4B) and
     * one without the schema pass, and nothing is downloaded.
     */
    @Test void aCatalogueModelIsRefusedWhatTheGenericFormatCantTakeBeforeItDownloads() throws Exception {
        try (var p = provider(STAND_IN)) {
            var tool = List.of(new Tool("weather", "The weather in a city", "{\"type\":\"object\"}"));
            var ask = ChatRequest.of(List.of(Message.user("Weather in Brisbane?"))).withTools(tool);
            String withSchema = LlamaProvider.request(ask.withResponseSchema("{\"type\":\"object\"}"));
            var models = LocalRuntime.in(shared).models();
            var x = assertThrows(IllegalArgumentException.class,
                    () -> p.checkTools(models.find("hy-mt3-1.8b", Capability.CHAT, false), withSchema));
            assertEquals("hy-mt3-1.8b can't take tools and a response schema together: its chat template has no tool-call "
                    + "format, so its tools are called through a response schema of their own", x.getMessage());
            assertEquals(x.getMessage(), assertThrows(IllegalArgumentException.class,
                    () -> p.open("hy-mt3-1.8b").as(Chat.class).chatAsync(ask.withResponseSchema("{\"type\":\"object\"}"), d -> {}))
                    .getMessage(), "in-process too");
            p.checkTools(models.find("hy-mt3-1.8b", Capability.CHAT, false), LlamaProvider.request(ask));   // no schema
            p.checkTools(models.find("qwen3-4b", Capability.CHAT, false), withSchema);   // a format of its own
            assertEquals(Set.of(Capability.CHAT, Capability.TOOLS, Capability.GENERIC_TOOLS, Capability.TRANSLATION, Capability.DECIDE),
                    p.open("hy-mt3-1.8b").capabilities(), "listed as the catalogue declares, before it downloads");
            assertTrue(models.gguf("hy-mt3-1.8b", Capability.CHAT).isEmpty(), "nothing downloaded");
        }
    }

    /**
     * Tools to a model whose template has no tool-call format are sent through the generic format: the request the
     * engine gets has a schema in their place. A model with a format of its own, one not downloaded, and a request that
     * calls no tools are sent as they are.
     */
    @Test void toolsToATemplateWithNoToolCallFormatGoThroughTheGenericFormat() throws Exception {
        try (var p = provider(STAND_IN)) {
            var tool = List.of(new Tool("weather", "The weather in a city", "{\"type\":\"object\"}"));
            String request = LlamaProvider.request(ChatRequest.of(List.of(Message.user("Weather in Brisbane?"))).withTools(tool));
            String plain = gguf("tinyllama.gguf", "general.architecture", "llama", "tokenizer.ggml.model", "gpt2");
            Object generic = Json.parse(p.genericRequest(plain, request));
            assertNull(Json.get(generic, "tools"));
            assertEquals("weather", Json.get(generic, "json_schema", "oneOf", 0, "properties", "tool_call", "properties", "name", "const"));
            assertNull(p.genericRequest(gguf("qwen3-0.6b.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"), request), "a format of its own");
            assertNull(p.genericRequest("qwen3-4b", request), "not downloaded");
            assertNull(p.genericRequest(plain, LlamaProvider.request(List.of(Message.user("Hi")))), "no tools");
            var called = List.of(Message.user("Weather in Brisbane?"),
                    Message.assistant("", List.of(new ToolCall("a", "weather", "{}"))), Message.tool("a", "24C"));
            Object after = Json.parse(p.genericRequest(plain, LlamaProvider.request(called)));
            assertEquals("Tool result: 24C", Json.get(after, "messages", 2, "content"),
                    "no tools now, but earlier calls and results: written as text all the same");
            assertNull(Json.get(after, "json_schema"));
            assertNull(p.genericRequest(gguf("qwen3-0.6b.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"), LlamaProvider.request(called)),
                    "a format of its own renders them itself");
            assertEquals(after, Json.parse(p.withHistory(plain, LlamaProvider.request(called))),
                    "chat(messages) sends them as text too");
            String hi = LlamaProvider.request(List.of(Message.user("Hi")));
            assertEquals(hi, p.withHistory(plain, hi), "and anything else as it is");
        }
    }

    /**
     * A catalogue model that never thinks is sent {@code "thinks": false}, so a grammar of its request has no thinking
     * block to run free in (#618); one that thinks, and one outside the catalogue, which may think with no switch in its
     * template, are sent as they are. chat(messages) sends it too.
     */
    @Test void aModelThatNeverThinksIsSentThatItDoesnt() throws Exception {
        String request = LlamaProvider.request(ChatRequest.of(List.of(Message.user("Weather in Oslo?")))
                .withResponseSchema("{\"type\":\"object\"}"));
        assertEquals(false, Json.get(Json.parse(LlamaProvider.thinking("qwen3-4b", request)), "thinks"));
        assertEquals("Weather in Oslo?", Json.get(Json.parse(LlamaProvider.thinking("qwen3-4b", request)), "messages", 0, "content"));
        assertEquals(request, LlamaProvider.thinking("qwen3-0.6b", request), "a model that thinks");
        assertEquals(request, LlamaProvider.thinking("/models/someones.gguf", request), "outside the catalogue");
        try (var p = provider(STAND_IN)) {
            assertEquals(false, Json.get(Json.parse(p.withHistory("qwen3-4b", request)), "thinks"));
        }
    }

    /**
     * MedGemma's catalogue default, a frequency penalty of 0.3 (#835), reaches a request for free text that sets none,
     * on the server's path (chatJson) and chat(messages)'s alike; not one with a schema or tools to call, and never over
     * an explicit value, 0 meaning off. A model with none, and a GGUF outside the catalogue, are sent the request as it is.
     */
    @Test void medgemmaIsSentItsFrequencyPenaltyForFreeTextAlone() throws Exception {
        var free = ChatRequest.of(List.of(Message.user("Describe this X-ray.")));
        String plain = LlamaProvider.request(free);
        assertEquals(ModelCatalog.MEDGEMMA_FREQUENCY_PENALTY,
                Json.get(Json.parse(LlamaProvider.forCatalogue("medgemma-4b", plain)), "frequency_penalty"));
        assertEquals(ModelCatalog.MEDGEMMA_FREQUENCY_PENALTY,
                Json.get(Json.parse(LlamaProvider.forCatalogue("vision:medgemma-4b", plain)), "frequency_penalty"), "by its alias");
        assertEquals("Describe this X-ray.",
                Json.get(Json.parse(LlamaProvider.forCatalogue("medgemma-4b", plain)), "messages", 0, "content"));
        String schema = LlamaProvider.request(free.withResponseSchema("{\"type\":\"object\"}"));
        assertNull(Json.get(Json.parse(LlamaProvider.forCatalogue("medgemma-4b", schema)), "frequency_penalty"), "a schema");
        String tools = LlamaProvider.request(free.withTools(List.of(new Tool("weather", "The weather.", "{\"type\":\"object\"}"))));
        assertNull(Json.get(Json.parse(LlamaProvider.forCatalogue("medgemma-4b", tools)), "frequency_penalty"), "tools");
        for (double asked : new double[] {0, 0.5}) {
            String explicit = LlamaProvider.request(free.withFrequencyPenalty(asked));
            assertEquals(asked, ((Number) Json.get(Json.parse(LlamaProvider.forCatalogue("medgemma-4b", explicit)),
                    "frequency_penalty")).doubleValue(), "explicit " + asked);
        }
        assertEquals(plain, LlamaProvider.forCatalogue("qwen3-0.6b", plain), "a model with no default");
        assertNull(Json.get(Json.parse(LlamaProvider.forCatalogue("qwen3-vl-4b", plain)), "frequency_penalty"),
                "nor one sent thinks: false");
        assertEquals(plain, LlamaProvider.forCatalogue("/models/medgemma-1.5-4b-it-Q4_K_M.gguf", plain), "outside the catalogue");
        try (var p = provider(STAND_IN)) {
            assertEquals(ModelCatalog.MEDGEMMA_FREQUENCY_PENALTY,
                    Json.get(Json.parse(p.withHistory("medgemma-4b", plain)), "frequency_penalty"), "chat(messages)");
        }
    }

    /**
     * A generic reply cut off before its call or answer is complete fails in-process with an IllegalArgumentException
     * that says so, as a server's 400 does, rather than giving the JSON written so far as the answer.
     */
    @Test void aGenericReplyCutOffIsTheRequestsFault() {
        String cut = "{\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"answer\\\": \\\"Par\"},\"finish_reason\":\"length\"}";
        List<ChatDelta> deltas = new java.util.concurrent.CopyOnWriteArrayList<>();
        var x = assertThrows(IllegalArgumentException.class,
                () -> LlamaProvider.streamed(new ChatAssembly(deltas::add), false, onContent -> GenericTools.reply(cut, onContent, false)));
        assertEquals("the reply was cut off at max_tokens (finish_reason \"length\") before its tool call or answer was "
                + "complete: raise max_tokens", x.getMessage());
        assertTrue(deltas.stream().noneMatch(d -> d.kind() == ChatDelta.Kind.TEXT), deltas.toString());
    }

    /**
     * A generic reply that ended before its call or answer was complete for another reason than max_tokens is the
     * model's failure (#1059): in-process the engine's IllegalStateException, never the request's IllegalArgumentException.
     */
    @Test void aGenericReplyThatEndsIncompleteIsTheModelsFailure() {
        String stopped = "{\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"answ\"},\"finish_reason\":\"stop\"}";
        var x = assertThrows(IllegalStateException.class,
                () -> LlamaProvider.streamed(new ChatAssembly(d -> {}), false, onContent -> GenericTools.reply(stopped, onContent, false)));
        assertTrue(EngineFailure.replyUnreadable(x), x.getMessage());
    }

    /** Images only to a vision model, refused before anything is loaded, as the server's 400 on messages words it. */
    @Test void aChatWithImagesNeedsAVisionModel() throws Exception {
        try (var p = provider()) {
            var models = LocalRuntime.in(shared).models();
            var chat = models.find(gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"), Capability.CHAT, false);
            p.check(chat, false);
            var x = assertThrows(IllegalArgumentException.class, () -> p.check(chat, true));
            assertFalse(x instanceof org.fornax4j.ModelRefusedException, "the request's images, not the model");
            assertEquals(chat.id() + " takes no images; use a vision model ("
                    + org.fornax4j.LocalModels.ids(org.fornax4j.hub.ModelSet.Kind.VISION) + ")", x.getMessage());
            var vision = models.find("qwen3-vl-4b", Capability.CHAT, false);
            p.check(vision, true);
            p.check(vision, false);
        }
    }

    /**
     * The server's calls find the model for their use whatever its name or header says, as the server always has: an
     * embedding GGUF named for chat is looked up (and loaded) for chat, which a handle from open() would refuse.
     */
    @Test void theServersCallsFindTheModelForTheirUse() throws Exception {
        try (var p = provider()) {
            String embedding = gguf("e5-embed.gguf", "general.architecture", "bert", "bert.pooling_type", 2L);
            assertEquals(Set.of(Capability.EMBEDDING), p.open(embedding).capabilities());
            try { p.chatJson(embedding, "{}", null, new Stopper(), LoadListener.NONE); }
            catch (RuntimeException | LinkageError notAModel) { /* a header alone doesn't load */ }
            assertTrue(LocalRuntime.in(shared).models().found(Capability.CHAT, embedding).isPresent(), "found for chat");
            String chat = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
            try { p.embed(chat, List.of("a brick kiln")); }
            catch (RuntimeException | LinkageError notAModel) { /* a header alone doesn't load */ }
            assertTrue(LocalRuntime.in(shared).models().found(Capability.EMBEDDING, chat).isPresent(), "found for embeddings");
        }
    }

    /**
     * The server's rerank finds the model for reranking, and refuses a chat model (or a reranker for chat) by its header
     * before anything loads.
     */
    @Test void theServersRerankFindsARerankerAndRefusesAnyOtherModel() throws Exception {
        try (var p = provider()) {
            String reranker = gguf("scorer.gguf", "general.architecture", "qwen3", "qwen3.pooling_type", 4L);
            try { p.rerank(reranker, "a kiln", List.of("a furnace")); }
            catch (RuntimeException | LinkageError notAModel) { /* a header alone doesn't load */ }
            assertTrue(LocalRuntime.in(shared).models().found(Capability.RERANK, reranker).isPresent(), "found for reranking");
            String chat = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
            assertThrows(org.fornax4j.ModelRefusedException.class, () -> p.rerank(chat, "a kiln", List.of("a furnace")));
            assertThrows(org.fornax4j.ModelRefusedException.class,
                    () -> p.chatJson(reranker, "{}", null, new Stopper(), LoadListener.NONE));
        }
    }

    /** A name that names nothing, and any call once it is closed, fail before anything is loaded. */
    @Test void theServersCallsFailAsTheProvidersDoBeforeLoading() {
        var p = provider();
        assertThrows(org.fornax4j.UnknownModelException.class, () -> p.chatJson("no-such-model", "{}", null, new Stopper(), LoadListener.NONE));
        assertThrows(org.fornax4j.ModelRefusedException.class, () -> p.chatJson("flux2-klein", "{}", null, new Stopper(), LoadListener.NONE));
        p.close();
        assertEquals("this Fornax is closed",
                assertThrows(IllegalStateException.class, () -> p.chatJson("qwen3-4b", "{}", null, new Stopper(), LoadListener.NONE)).getMessage());
        assertEquals("this Fornax is closed",
                assertThrows(IllegalStateException.class, () -> p.embed("qwen3-embedding-0.6b", List.of("a"))).getMessage());
    }

    /** It registers chat, embeddings and reranking with its runtime, for warm(): vision is a trait of chat, not a use. */
    @Test
    void registersItsUsesForWarming() {
        try (var p = provider(2048, 1, new java.util.ArrayList<>())) {
            assertEquals(Set.of(Capability.CHAT, Capability.EMBEDDING, Capability.RERANK), LocalRuntime.in(shared).leasable(), p.toString());
        }
    }

    /**
     * Each model it loads in a worker ({@code fornax.isolation=process}), a chat model, an embedding model, a reranker,
     * and a chat model with slots, has the worker started with the options the provider hands it, which carry the
     * runtime's environment ({@code LocalRuntime.workerEnvironment}, #1273). The runtime's edit stops each start there,
     * after its environment is made and before any process, so no engine or model is needed.
     */
    @Test
    void itsWorkersAreGivenTheRuntimesEnvironment() throws Exception {
        assertEquals(List.of("the runtime's", "the runtime's", "the runtime's"),
                workersGiven(1, Capability.CHAT, Capability.EMBEDDING, Capability.RERANK));
    }

    @Test
    void aModelWithSlotsWorkerIsGivenTheRuntimesEnvironment() throws Exception {
        assertEquals(List.of("the runtime's"), workersGiven(2, Capability.CHAT));
    }

    /** What the runtime's edit was given, a load in a worker for each use, on a runtime of {@code parallel}. */
    private List<String> workersGiven(int parallel, Capability... uses) throws Exception {
        String isolation = System.setProperty("fornax.isolation", "process");
        try (var p = provider(2048, parallel, new CopyOnWriteArrayList<>())) {
            var runtime = LocalRuntime.in(shared);
            var given = new CopyOnWriteArrayList<String>();
            runtime.workerEnvironment(env -> {
                given.add("the runtime's");
                throw new IllegalStateException(STOPPED);
            });
            String gguf = gguf("chat.gguf", "general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");
            for (Capability use : uses) {
                var f = new org.fornax4j.LocalModels.Found(use + ":" + gguf, gguf, use, java.util.Map.of("gguf",
                        Path.of(gguf)), null);
                if (use == Capability.CHAT) assertEquals(parallel, p.slots(f));
                stoppedAtTheWorker(() -> p.load(f, new LocalRuntime.Context(512)));
            }
            return given;
        } finally {
            if (isolation == null) System.clearProperty("fornax.isolation");
            else System.setProperty("fornax.isolation", isolation);
        }
    }

    /** What the runtime's edit stops a worker's start with, in these tests. */
    static final String STOPPED = "stopped as the worker starts (#1273)";

    /** That {@code load} failed with {@link #STOPPED}, as the runtime's edit stops a worker's start. */
    static void stoppedAtTheWorker(org.junit.jupiter.api.function.Executable load) {
        Throwable t = assertThrows(Throwable.class, load);
        for (Throwable c = t; c != null; c = c.getCause()) if (STOPPED.equals(c.getMessage())) return;
        fail(t);
    }
}
