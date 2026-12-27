package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.HfCache;
import org.fornax4j.WorkerCrashedException;
import org.fornax4j.llama.LlamaAsyncIT.Pieces;
import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Options;
import org.fornax4j.llama.LlamaModel.Result;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Optional;
import java.nio.file.Path;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An isolated LlamaModel, in a worker process, against Qwen3 0.6B (small enough to load quickly, and to reload after
 * the crash test): chat, chatJson, extract, streaming and cancel across the boundary, and recovery from the worker
 * being killed mid-generation. Skipped unless the model is in the Hugging Face cache (or at -Dfornax.test.smallGguf)
 * and the native library is built.
 */
@Models("qwen3-0.6b")
class LlamaIsolatedIT {
    static final String REPO = "Qwen/Qwen3-0.6B-GGUF", FILE = "Qwen3-0.6B-Q8_0.gguf";
    static final List<Message> FORNAX = List.of(Message.user("Reply with exactly the word: fornax /no_think"));
    static final List<Message> COUNT = List.of(Message.user("Count from 1 to 300, one number per line, nothing else. /no_think"));
    static final Options GREEDY = Options.DEFAULT.withTemperature(0).withSeed(1);
    static LlamaModel model;

    static Optional<Path> gguf() {
        String p = System.getProperty("fornax.test.smallGguf");
        return p != null ? Optional.of(Path.of(p)) : HfCache.find(REPO, FILE);
    }

    @BeforeAll
    static void load() {
        var path = gguf();
        assumeTrue(path.isPresent(), "model not downloaded: " + HfCache.downloadCommand(REPO, FILE));
        model = LlamaModel.isolated(path.get().toString(), null, -1, 4096);
    }

    @AfterAll
    static void close() { if (model != null) model.close(); }

    /** Longer than llama.cpp's batch of 2048 tokens. Isolated, so a prompt that aborts fails this rather than its JVM. */
    @Test
    void aPromptOfSeveralBatchesIsReadWhole() {
        try (var m = LlamaModel.isolated(gguf().orElseThrow().toString(), null, -1, 8192)) {
            for (int words : new int[] {2500, 6000}) {   // two batches and three
                String filler = "word ".repeat(words), ask = "What is the secret code? Reply with only the code. /no_think";
                for (String prompt : List.of("The secret code is 7391. " + filler + ask, filler + "The secret code is 7391. " + ask)) {
                    Result r = m.chat(List.of(Message.user(prompt)), GREEDY.withMaxTokens(32));
                    assertTrue(r.promptTokens() > words, "tokens: " + r.promptTokens());
                    assertTrue(r.text().contains("7391"), words + " words: " + r.text());
                }
            }
            // either side of one, two and three batches
            int one = m.complete("word", GREEDY.withMaxTokens(1), null).promptTokens();
            for (int batch : new int[] {2048, 4096, 6144})
                for (int n = batch - 1; n <= batch + 1; n++) {
                    Result r = m.complete("word" + " word".repeat(n - one), GREEDY.withMaxTokens(1), null);
                    assertEquals(n, r.promptTokens(), "one token a word");
                }
            // longer than the context: refused, and the model goes on
            String tooLong = "word ".repeat(9000);
            assertThrows(IllegalStateException.class, () -> m.complete(tooLong, GREEDY.withMaxTokens(1), null));
            assertThrows(IllegalStateException.class, () -> m.chat(List.of(Message.user(tooLong)), GREEDY.withMaxTokens(1)));
            assertEquals(one, m.complete("word", GREEDY.withMaxTokens(1), null).promptTokens());
        }
    }

    /** The same of a chat whose template renders nothing: this model, with that for its template. */
    @Test
    void aChatWhoseTemplateRendersNothingIsRefused(@TempDir Path dir) throws Exception {
        Path silent = Files.copy(gguf().orElseThrow(), dir.resolve("silent.gguf"));
        assertTrue(silent.toFile().setWritable(true), "a cached model may be read-only, and a copy keeps that");
        try (var f = FileChannel.open(silent, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            // A GGUF string is its length (8 bytes) and its text; before it are the key and its type (4 bytes). One of the
            // same length leaves every offset in the file as it was.
            ByteBuffer head = f.map(FileChannel.MapMode.READ_WRITE, 0, Math.min(f.size(), 64 << 20)).order(ByteOrder.LITTLE_ENDIAN);
            byte[] key = "tokenizer.chat_template".getBytes(StandardCharsets.UTF_8);
            int at = 0;
            while (!head.slice(at, key.length).equals(ByteBuffer.wrap(key))) at++;
            int length = Math.toIntExact(head.getLong(at + key.length + 4));
            byte[] template = ("{{ '' }}{#" + " ".repeat(length - 12) + "#}").getBytes(StandardCharsets.UTF_8);
            assertEquals(length, template.length);
            head.put(at + key.length + 12, template);
        }
        try (var m = LlamaModel.isolated(silent.toString(), null, -1, 4096)) {
            String first = m.complete("One two three", GREEDY.withMaxTokens(6), null).text();
            var e = assertThrows(IllegalStateException.class, () -> m.chat(FORNAX, GREEDY.withMaxTokens(6)));
            assertTrue(e.getMessage().contains("empty prompt"), e.getMessage());
            assertEquals(first, m.complete("One two three", GREEDY.withMaxTokens(6), null).text());
        }
    }

    /** Cancelled while its prompt is read, a call ends at the next batch, not after the rest of the prompt. */
    @Test
    void aLongPromptIsCancelledBetweenItsBatches() throws Exception {
        try (var m = LlamaModel.isolated(gguf().orElseThrow().toString(), null, -1, 32768)) {
            String longPrompt = "word ".repeat(30000);
            long t = System.nanoTime();
            m.complete(longPrompt, GREEDY.withMaxTokens(1), null);
            long whole = System.nanoTime() - t;
            String first = m.complete("One two three", GREEDY.withMaxTokens(6), null).text();
            var call = CompletableFuture.supplyAsync(() -> m.complete(longPrompt, GREEDY.withMaxTokens(64), null));
            Thread.sleep(Math.max(50, whole / 10_000_000));   // a tenth of the way in
            t = System.nanoTime();
            m.cancel();
            assertEquals(0, call.get(1, TimeUnit.MINUTES).generatedTokens());
            long took = System.nanoTime() - t;
            assertTrue(took < whole * 2 / 3, "cancelled in " + took / 1_000_000 + " ms, read whole in " + whole / 1_000_000);
            assertEquals(first, m.complete("One two three", GREEDY.withMaxTokens(6), null).text());
        }
    }

    /** Qwen3 adds no token of its own, so an empty prompt is nothing to decode: an earlier call's logits are still there. */
    @Test
    void anEmptyPromptIsRefusedAndDoesNotGoOnFromTheCallBefore() {
        try (var m = LlamaModel.isolated(gguf().orElseThrow().toString(), null, -1, 4096)) {
            assertThrows(IllegalStateException.class, () -> m.complete("", GREEDY.withMaxTokens(6), null));
            String first = m.complete("One two three", GREEDY.withMaxTokens(6), null).text();
            assertThrows(IllegalStateException.class, () -> m.complete("", GREEDY.withMaxTokens(6), null));
            assertEquals(first, m.complete("One two three", GREEDY.withMaxTokens(6), null).text());
        }
    }

    /** The slots already read a prompt batch by batch; a model without them must come to the same text. */
    @Test
    void aPromptOfSeveralBatchesGivesTheTextTheSlotsGive() {
        String gguf = gguf().orElseThrow().toString();
        var prompt = List.of(Message.user("One two three four five six seven. ".repeat(400) + "Continue the count from eight to twenty. /no_think"));
        Result alone, slots;
        try (var m = LlamaModel.isolated(gguf, null, -1, 8192)) { alone = m.chat(prompt, GREEDY.withMaxTokens(48)); }
        try (var m = LlamaModel.isolated(gguf, -1, 8192, 2)) { slots = m.chat(prompt, GREEDY.withMaxTokens(48)); }
        assertTrue(alone.promptTokens() > 2048, "tokens: " + alone.promptTokens());
        assertEquals(slots.promptTokens(), alone.promptTokens());
        assertEquals(slots.text(), alone.text());
    }

    @Test
    void chatsInAWorkerProcess() {
        assertTrue(model.isIsolated());
        assertNotEquals(ProcessHandle.current().pid(), model.worker().pid());
        Result r = model.chat(FORNAX, GREEDY.withMaxTokens(32));
        assertTrue(r.text().toLowerCase().contains("fornax"), r.text());
        assertTrue(r.promptTokens() > 0 && r.generatedTokens() > 0);
    }

    @Test
    void streamsPiecesToACallbackAndASubscriber() throws Exception {
        StringBuilder b = new StringBuilder();
        Result r = model.chat(FORNAX, GREEDY.withMaxTokens(32), b::append);
        assertEquals(r.text(), b.toString());

        var p = new Pieces();
        Result s = model.chatAsync(FORNAX, GREEDY.withMaxTokens(32), p).get(60, TimeUnit.SECONDS);
        p.await();
        assertTrue(p.completed);
        assertEquals(s.text(), p.text());
        assertEquals(r.text(), s.text(), "greedy, so the same reply");
    }

    @Test
    void chatJsonAndExtract() {
        StringBuilder content = new StringBuilder();
        String response = model.chatJson("""
                {"messages": [{"role": "user", "content": "Say hello. /no_think"}], "temperature": 0, "max_tokens": 32}""",
                content::append);
        Object message = Json.get(Json.parse(response), "message", "content");
        assertInstanceOf(String.class, message);
        assertFalse(content.isEmpty());

        String json = model.extract(List.of(Message.user("The answer is 42. /no_think")),
                """
                {"type": "object", "properties": {"answer": {"type": "integer"}}, "required": ["answer"]}""",
                GREEDY.withMaxTokens(64));
        assertEquals(42L, ((Number) Json.get(Json.parse(json), "answer")).longValue(), json);
    }

    @Test
    void cancelMidStreamReturnsTheTextSoFar() throws Exception {
        var p = new Pieces();
        p.onCount = n -> { if (n == 5) model.cancel(); };
        Result r = model.chatAsync(COUNT, GREEDY.withMaxTokens(600), p).get(60, TimeUnit.SECONDS);
        p.await();
        assertTrue(r.generatedTokens() < 100, "generated " + r.generatedTokens());
        assertTrue(r.text().startsWith(p.text()) || p.text().startsWith(r.text()));
    }

    @Test
    void cancellingTheFutureStopsTheGenerationInTheWorker() throws Exception {
        var p = new Pieces();
        var started = new CompletableFuture<Void>();
        p.onCount = n -> started.complete(null);
        CompletableFuture<Result> f = model.chatAsync(COUNT, GREEDY.withMaxTokens(2000), p);
        started.get(60, TimeUnit.SECONDS);
        f.cancel(true);
        assertThrows(CancellationException.class, f::join);
        long t0 = System.nanoTime();
        assertTrue(model.chat(FORNAX, GREEDY.withMaxTokens(32)).text().toLowerCase().contains("fornax"));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms < 20_000, "the next call waited " + ms + " ms: the cancelled one kept generating");
    }

    @Test
    void aThrowingConsumerSurfacesAndTheModelKeepsWorking() {
        var boom = new IllegalStateException("the consumer broke");
        var thrown = assertThrows(IllegalStateException.class, () -> model.chat(COUNT, GREEDY.withMaxTokens(64), piece -> { throw boom; }));
        assertSame(boom, thrown);
        assertTrue(model.chat(FORNAX, GREEDY.withMaxTokens(32)).text().toLowerCase().contains("fornax"));
    }

    @Test
    void aWorkerKilledMidGenerationFailsTheCallAndTheNextCallReloads() throws Exception {
        long pid = model.worker().pid();
        var p = new Pieces();
        p.onCount = n -> { if (n == 3) ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly); };
        var f = model.chatAsync(COUNT, GREEDY.withMaxTokens(2000), p);
        var e = assertThrows(ExecutionException.class, () -> f.get(60, TimeUnit.SECONDS));
        assertInstanceOf(WorkerCrashedException.class, e.getCause(), String.valueOf(e.getCause()));
        p.await();
        assertInstanceOf(WorkerCrashedException.class, p.error, "the subscriber hears of it too");

        Result r = model.chat(FORNAX, GREEDY.withMaxTokens(32));   // a new worker, the weights loaded again
        assertTrue(r.text().toLowerCase().contains("fornax"), r.text());
        assertNotEquals(pid, model.worker().pid());
    }
}
