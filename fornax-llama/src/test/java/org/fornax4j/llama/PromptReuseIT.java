package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.fornax4j.HfCache;
import org.fornax4j.llama.LlamaModel.Image;
import org.fornax4j.llama.LlamaModel.Weights;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A chat keeps the start of its prompt that the request before shared, and decodes only the rest (#1043): at
 * temperature 0, its tokens and logprobs are the same to the last bit as a whole read's, the same prompt on a model
 * loaded fresh. A kept start is whole ubatches (512 tokens), so the prompts here are long. Qwen3 0.6B; the media,
 * hybrid and sliding-window cases with the models named there. Each is skipped when its model isn't in the Hugging Face
 * cache or the native library isn't built.
 */
@Models("qwen3-0.6b")
class PromptReuseIT {
    static final String REPO = BatchedLlamaIT.REPO, FILE = BatchedLlamaIT.FILE;
    static final int CONTEXT = 4096, UBATCH = 512;

    static String path(String repo, String file) {
        var p = HfCache.find(repo, file);
        assumeTrue(p.isPresent(), "model not downloaded: " + HfCache.downloadCommand(repo, file));
        return p.get().toString();
    }

    /** A system prompt of about {@code facts} times 18 tokens (Qwen3); {@code changed} (if not -1) words one fact otherwise. */
    static String facts(int facts, int changed) {
        String[] colours = {"red", "green", "blue", "amber", "violet"}, animals = {"otter", "heron", "lynx", "badger"};
        String[] cities = {"Lisbon", "Hobart", "Quito", "Tromso", "Osaka", "Nairobi"};
        StringBuilder b = new StringBuilder("Answer from these facts only.\n");
        for (int i = 0; i < facts; i++) {
            if (i == changed) b.append("Fact ").append(i).append(": nobody knows where it lives.\n");
            else b.append("Fact ").append(i).append(": the ").append(colours[i % 5]).append(' ').append(animals[i % 4])
                    .append(" number ").append(i).append(" lives in ").append(cities[i % 6]).append(".\n");
        }
        return b.toString();
    }

    static List<Map<String, Object>> messages(String system, String... turns) {
        List<Map<String, Object>> m = new ArrayList<>();
        m.add(Map.of("role", "system", "content", system));
        for (int i = 0; i < turns.length; i++) m.add(Map.of("role", i % 2 == 0 ? "user" : "assistant", "content", turns[i]));
        return m;
    }

    static String request(List<Map<String, Object>> messages) {
        return org.fornax4j.api.internal.Json.write(Map.of("messages", messages, "temperature", 0, "max_tokens", 16,
                "logprobs", true, "top_logprobs", 3, "enable_thinking", false));
    }

    /**
     * A reply: what it says and its logprobs, the usage less what was kept, without its timings (which differ from run to
     * run); and the prompt tokens it kept.
     */
    record Reply(Object answer, int cached, int prompt, String json) {
        static Reply of(String json) {
            @SuppressWarnings("unchecked")
            var r = (Map<String, Object>) Json.parse(json);
            @SuppressWarnings("unchecked")
            var usage = (Map<String, Object>) r.get("usage");
            int cached = ((Number) Json.get(usage, "prompt_tokens_details", "cached_tokens")).intValue();
            usage.remove("prompt_tokens_details");
            r.remove("timings");
            return new Reply(r, cached, ((Number) usage.get("prompt_tokens")).intValue(), json);
        }
    }

    /** The same prompt on a model loaded fresh: read whole. */
    static Reply cold(Supplier<LlamaModel> load, String request) {
        try (LlamaModel fresh = load.get()) {
            Reply r = Reply.of(fresh.chatJson(request, null));
            assertEquals(0, r.cached(), "a fresh model keeps nothing");
            return r;
        }
    }

    /** reply is the same as a whole read of its prompt, to the last bit of each logprob (Double.equals). */
    static Reply sameAsCold(Supplier<LlamaModel> load, String request, Reply reply) {
        Reply cold = cold(load, request);
        System.out.printf("[reuse] prompt %d tokens, %d kept: %s%n", reply.prompt(), reply.cached(), reply.json());
        assertEquals(cold.answer(), reply.answer(), "kept " + reply.cached() + " of " + reply.prompt()
                + " tokens:\n" + reply.json() + "\n--- read whole:\n" + cold.json());
        return reply;
    }

    static Reply chat(LlamaModel model, String request) { return Reply.of(model.chatJson(request, null)); }

    /** What a prompt of n tokens can keep of the one before when they share s: whole ubatches, short of its last token. */
    static int kept(int shared, int n) { return Math.min(shared, n - 1) / UBATCH * UBATCH; }

    @Test
    void aKeptStartGivesTheSameTokensAndLogprobsAsAWholeRead() {
        String path = path(REPO, FILE);
        Supplier<LlamaModel> load = () -> new LlamaModel(path, -1, CONTEXT);
        String system = facts(130, -1);
        String first = request(messages(system, "Where does the blue lynx number 7 live?"));
        try (LlamaModel model = load.get()) {
            Reply a = sameAsCold(load, first, chat(model, first));
            assertEquals(0, a.cached(), "nothing before it");
            assertTrue(a.prompt() > 3 * UBATCH, "prompt " + a.prompt());

            // the same again: all but the last (part) ubatch kept
            Reply again = sameAsCold(load, first, chat(model, first));
            assertEquals(kept(a.prompt(), a.prompt()), again.cached());

            // the same plus two short messages, as a tool round adds: the reply and a question
            String more = request(messages(system, "Where does the blue lynx number 7 live?", (String) Json.get(a.answer(),
                    "message", "content"), "And the red otter number 0?"));
            Reply longer = sameAsCold(load, more, chat(model, more));
            assertTrue(longer.cached() > 0 && longer.cached() % UBATCH == 0, longer.cached() + " of " + a.prompt());

            // another prompt in the same place: nothing of the last one's kept wrongly
            String other = request(messages("You are terse.", "Name a prime number."));
            Reply unrelated = sameAsCold(load, other, chat(model, other));
            assertEquals(0, unrelated.cached());
            Reply back = sameAsCold(load, first, chat(model, first));
            assertEquals(0, back.cached(), "the short prompt took the long one's place");
        }
    }

    /**
     * Prompts that part where no ubatch ends: in the system prompt about 1,300 tokens in, so that 1,024 are kept and the
     * rest's first ubatch is one a whole read decodes with what comes before it; and a prompt past the batch (2,048
     * tokens), which a whole read decodes in two batches and a kept start of 1,536 in one, in the same ubatches.
     */
    @Test
    void aStartThatEndsInsideAUbatchKeepsTheUbatchesBeforeIt() {
        String path = path(REPO, FILE);
        Supplier<LlamaModel> load = () -> new LlamaModel(path, -1, CONTEXT);
        String q = "Where does the green heron number 1 live?";
        try (LlamaModel model = load.get()) {
            String a = request(messages(facts(130, -1), q)), b = request(messages(facts(130, 72), q));
            Reply first = chat(model, a);
            Reply parted = sameAsCold(load, b, chat(model, b));
            assertEquals(1024, parted.cached(), "parts at fact 72, " + first.prompt() + " tokens");

            String c = request(messages(facts(185, -1), q)), d = request(messages(facts(185, 95), q));
            Reply past = chat(model, c);
            assertTrue(past.prompt() > 2048 + UBATCH, "prompt " + past.prompt());
            Reply two = sameAsCold(load, d, chat(model, d));
            assertEquals(1536, two.cached(), "parts at fact 95");
        }
    }

    /**
     * A raw completion or a decide in between uses the memory otherwise: the chat after either keeps nothing, and is the
     * same as a whole read; the one after that keeps its start again.
     */
    @Test
    void aCompleteOrADecideInBetweenLeavesNothingKept() {
        String path = path(REPO, FILE);
        Supplier<LlamaModel> load = () -> new LlamaModel(path, -1, CONTEXT);
        String req = request(messages(facts(130, -1), "Where does the blue lynx number 7 live?"));
        String decide = "{\"requests\":[{\"messages\":[{\"role\":\"user\",\"content\":\"Is the sky blue?\"}]}],"
                + "\"labels\":[\"yes\",\"no\"]}";
        try (LlamaModel model = load.get()) {
            Reply first = chat(model, req);
            assertEquals(kept(first.prompt(), first.prompt()), chat(model, req).cached());
            model.complete(facts(130, -1), BatchedLlamaIT.GREEDY.withMaxTokens(2), null);
            assertEquals(0, sameAsCold(load, req, chat(model, req)).cached(), "after complete");
            assertTrue(chat(model, req).cached() > 0);
            model.decideJson(decide, List.of());
            assertEquals(0, sameAsCold(load, req, chat(model, req)).cached(), "after decide");
        }
    }

    /**
     * A chat stopped at its first piece (cancel) leaves its prompt in the memory as a whole read would: the same request
     * next keeps its start, and is the same as a whole read. With slots too, where the stopped request's slot keeps it.
     */
    @Test
    void aStoppedChatLeavesItsStartKept() {
        String path = path(REPO, FILE);
        String req = request(messages(facts(130, -1), "Where does the blue lynx number 7 live?"));
        for (Supplier<LlamaModel> load : List.<Supplier<LlamaModel>>of(() -> new LlamaModel(path, -1, CONTEXT),
                () -> new LlamaModel(path, -1, CONTEXT, 2))) {
            try (LlamaModel model = load.get()) {
                assertEquals("stop", Json.get(Json.parse(model.chatJson(req, piece -> model.cancel())), "finish_reason"));
                Reply again = sameAsCold(load, req, chat(model, req));
                assertEquals(kept(again.prompt(), again.prompt()), again.cached(), "after a stopped chat");
            }
        }
    }

    /**
     * A chat stopped while it reads its prompt (#1098) stops between ubatches, at the first, a middle one and the last:
     * the ubatches read before the stop are kept, as a whole read decodes them, and the same request next keeps them
     * and is the same as a whole read on a model loaded fresh. The prompt is past the batch (2,048 tokens), so that a
     * stop also falls inside a batch. Then the same from a kept start: a stopped read of the rest keeps the start and
     * the ubatches of the rest it read.
     */
    @Test
    void aChatStoppedWhileItReadsItsPromptKeepsTheUbatchesItRead() {
        String path = path(REPO, FILE);
        Supplier<LlamaModel> load = () -> new LlamaModel(path, -1, CONTEXT);
        String q = "Where does the green heron number 1 live?";
        String req = request(messages(facts(185, -1), q));
        Reply cold = cold(load, req);
        int ubatches = (cold.prompt() + UBATCH - 1) / UBATCH;
        assertTrue(cold.prompt() > 2048 + UBATCH, "prompt " + cold.prompt());
        String other = request(messages("You are terse.", "Name a prime number."));
        try (LlamaModel model = load.get()) {
            // the stop asked for at the k-th poll, before ubatch k: k ubatches read
            for (int at : new int[] {1, ubatches / 2, ubatches - 1}) {
                chat(model, other);   // nothing of req in the memory
                stoppedAt(model, req, at);
                Reply again = chat(model, req);
                System.out.printf("[reuse] stopped after %d of %d ubatches, then kept %d%n", at, ubatches, again.cached());
                assertEquals(cold.answer(), again.answer(), "after a stop at ubatch " + at + ", kept " + again.cached()
                        + ":\n" + again.json() + "\n--- read whole:\n" + cold.json());
                assertEquals(Math.min(at * UBATCH, kept(cold.prompt(), cold.prompt())), again.cached());
            }
            // from a kept start of 1,536 tokens (the prompts part at fact 95): stopped one ubatch into the rest
            String d = request(messages(facts(185, 95), q));
            chat(model, req);
            stoppedAt(model, d, 1);
            Reply partedAgain = sameAsCold(load, d, chat(model, d));
            assertEquals(1536 + UBATCH, partedAgain.cached());
        }
    }

    /** Runs request, stopping it at the at-th poll: at ubatches of its prompt read, and nothing generated. */
    static void stoppedAt(LlamaModel model, String request, int at) {
        int[] polls = {0};
        LlamaModel.onPoll = () -> { if (++polls[0] == at) model.cancel(); };
        String json;
        try { json = model.chatJson(request, null); }
        finally { LlamaModel.onPoll = null; }
        assertEquals(at, polls[0], "stopped at its poll, and polled no more: " + json);
        assertEquals(0, ((Number) Json.get(Json.parse(json), "usage", "completion_tokens")).intValue(), json);
    }

    /**
     * A chat given up while it waits for the model (its client gone, #1054), through the provider as a server runs it,
     * never reaches the engine: no slot is taken and nothing is removed, so the start the chat before kept stays for
     * the next. Serial, where running it would have replaced that start, and with two slots.
     */
    @Test
    void aChatStoppedWhileQueuedLeavesTheKeptStartAlone() throws Exception {
        String path = path(REPO, FILE);
        String req = request(messages(facts(130, -1), "Where does the blue lynx number 7 live?"));
        String other = request(messages(facts(90, 3), "Where does the violet badger number 4 live?"));
        for (int parallel : new int[] {1, 2}) {
            var d = org.fornax4j.LocalRuntime.Settings.defaults();
            var runtime = new org.fornax4j.LocalRuntime(new org.fornax4j.LocalRuntime.Settings(d.hub(), d.budgetBytes(),
                    d.idleTimeout(), CONTEXT, parallel, List.of(), true, d.embeddings(), d.embeddingSha256(), d.wording(),
                    d.pulls(), s -> {}));
            var pool = java.util.concurrent.Executors.newCachedThreadPool();
            try (var shared = new org.fornax4j.api.internal.SharedState()) {
                shared.put(org.fornax4j.LocalRuntime.class, runtime);
                try (var provider = new LlamaProvider(shared)) {
                    var none = org.fornax4j.internal.LoadListener.NONE;
                    Reply first = Reply.of(provider.chatJson(path, req, null, new org.fornax4j.internal.Stopper(), none));
                    String key = runtime.pool().entries().getFirst().key();
                    List<org.fornax4j.ModelPool.Lease<LlamaModel>> held = new ArrayList<>();
                    for (int i = 0; i < parallel; i++)   // every slot (the serial model) in use
                        held.add(runtime.pool().acquire(key, 0, parallel, () -> { throw new AssertionError("loaded already"); }));
                    var queued = new java.util.concurrent.CountDownLatch(1);
                    var gone = new org.fornax4j.internal.Stopper();
                    var waiting = java.util.concurrent.CompletableFuture.supplyAsync(() -> provider.chatJson(path, other,
                            null, gone, new org.fornax4j.internal.LoadListener.Forwarding(none) {
                                @Override public void waiting() { queued.countDown(); }
                            }), pool);
                    assertTrue(queued.await(30, java.util.concurrent.TimeUnit.SECONDS), "it waits for the model");
                    gone.stop();
                    held.forEach(org.fornax4j.ModelPool.Lease::close);
                    var e = assertThrows(java.util.concurrent.ExecutionException.class,
                            () -> waiting.get(30, java.util.concurrent.TimeUnit.SECONDS));
                    assertInstanceOf(java.util.concurrent.CancellationException.class, e.getCause());
                    Reply again = Reply.of(provider.chatJson(path, req, null, new org.fornax4j.internal.Stopper(), none));
                    assertEquals(first.answer(), again.answer());
                    assertEquals(kept(again.prompt(), again.prompt()), again.cached(),
                            "parallel " + parallel + ": the start kept before the stopped chat");
                }
            } finally { pool.shutdownNow(); }
        }
    }

    /** Two slots, each keeping its own chat's start: requests one at a time, each alone in its steps. */
    @Test
    void eachSlotKeepsItsOwnChat() {
        String path = path(REPO, FILE);
        Supplier<LlamaModel> load = () -> new LlamaModel(path, -1, CONTEXT, 2);
        String q = "Where does the violet badger number 4 live?";
        String a = request(messages(facts(130, -1), q)), b = request(messages(facts(90, 3), q));
        try (LlamaModel model = load.get()) {
            Reply ra = sameAsCold(load, a, chat(model, a));
            Reply rb = sameAsCold(load, b, chat(model, b));
            assertEquals(0, ra.cached());
            assertEquals(0, rb.cached(), "parts at fact 3, in the first ubatch");
            // each back in its own slot: the other's chat didn't take its place
            assertEquals(kept(ra.prompt(), ra.prompt()), sameAsCold(load, a, chat(model, a)).cached());
            assertEquals(kept(rb.prompt(), rb.prompt()), sameAsCold(load, b, chat(model, b)).cached());
            String more = request(messages(facts(130, -1), q, (String) Json.get(ra.answer(), "message", "content"),
                    "And the amber otter number 5?"));
            assertTrue(sameAsCold(load, more, chat(model, more)).cached() > 0);
        }
    }

    /**
     * A kept start belongs to its caller (#1130): the same prompt for another caller is read whole, cached_tokens 0,
     * and its reply is a whole read's; for the same caller again it is kept. On the model's one sequence, and in slots,
     * where the other caller's chat is not given the slot whose start it shares.
     */
    @Test
    void aKeptStartIsItsCallersAlone() {
        String path = path(REPO, FILE);
        var ada = org.fornax4j.internal.CallScope.of("test", "ada-prompt-reuse");
        var bob = org.fornax4j.internal.CallScope.of("test", "bob-prompt-reuse");
        String r = request(messages(facts(130, -1), "Where does the blue lynx number 7 live?"));
        for (int slots : new int[]{1, 2}) {
            Supplier<LlamaModel> load = () -> new LlamaModel(path, -1, CONTEXT, slots);
            try (LlamaModel model = load.get()) {
                Reply a = org.fornax4j.internal.CallScope.call(ada, () -> chat(model, r));
                assertEquals(0, a.cached());
                Reply b = sameAsCold(load, r, org.fornax4j.internal.CallScope.call(bob, () -> chat(model, r)));
                assertEquals(0, b.cached(), slots + " slots: another caller's start is none of this one's");
                assertEquals(kept(a.prompt(), a.prompt()), sameAsCold(load, r,
                        org.fornax4j.internal.CallScope.call(slots == 1 ? bob : ada, () -> chat(model, r))).cached(),
                        slots + " slots: the same caller's kept");
                assertEquals(0, chat(model, r).cached(), slots + " slots: no caller is a caller of its own");
            }
        }
    }

    /** A chat with an image is read whole, and the text chat after it keeps nothing of it. Qwen3-VL 4B. */
    @Test
    @Models("qwen3-vl-4b")
    void aPromptWithMediaIsReadWhole() {
        Weights w = Weights.QWEN3_VL_4B;
        assumeTrue(w.downloaded(), "model not downloaded: " + w.downloadCommand());
        String system = facts(60, -1);
        String text = request(messages(system, "Where does the red otter number 0 live?"));
        List<Map<String, Object>> withImage = messages(system);
        withImage.add(Map.of("role", "user", "content", List.of(Map.of("type", "image", "index", 0),
                Map.of("type", "text", "text", "What colour is the square? Answer in one word."))));
        String image = request(withImage);
        List<Image> red = List.of(Image.of(VisionIT.redSquare()));
        try (LlamaModel model = new LlamaModel(w, -1, CONTEXT)) {
            assertEquals(0, chat(model, text).cached());
            assertTrue(chat(model, text).cached() > 0, "text alone is kept on a model with an mmproj too");
            assertEquals(0, Reply.of(model.chatJson(image, red, null)).cached());
            assertEquals(0, Reply.of(model.chatJson(image, red, null)).cached(), "an image's prompt is read whole");
            assertEquals(0, chat(model, text).cached(), "nothing kept after an image's prompt");
        }
    }

    /** The cached GGUF named, or null (said, so the test goes on with the others). */
    static String cached(String repo, String file) {
        var p = HfCache.find(repo, file);
        if (p.isEmpty()) System.out.println("[reuse] skipped, not downloaded: " + file);
        return p.map(Object::toString).orElse(null);
    }

    /** A request whose facts go in the user's turn: Gemma's templates have no system role. */
    static String userFacts(int facts, String question) {
        return request(List.of(Map.of("role", "user", "content", facts(facts, -1) + question)));
    }

    /** A memory that can't take tokens off its end, Qwen3.5's hybrid of attention and recurrent layers, reads whole. */
    @Test
    @Models("qwen3.5-4b")
    void aHybridModelReadsEveryPromptWhole() {
        String path = cached("unsloth/Qwen3.5-4B-GGUF", "Qwen3.5-4B-Q4_K_M.gguf");
        assumeTrue(path != null, "Qwen3.5 4B not downloaded");
        Supplier<LlamaModel> load = () -> new LlamaModel(path, -1, CONTEXT);
        String req = userFacts(90, "Where does the red otter number 0 live?");
        try (LlamaModel model = load.get()) {
            chat(model, req);
            Reply again = sameAsCold(load, req, chat(model, req));
            assertTrue(again.prompt() > UBATCH, "prompt " + again.prompt());
            assertEquals(0, again.cached());
        }
    }

    /**
     * Sliding-window models keep a start too, their window's cache as large as the context so that it holds every
     * position in order: Gemma 2, Gemma 4 E4B (whose later layers share an earlier layer's cache) and gpt-oss-20b.
     */
    @Test
    @Models({"bartowski/gemma-2-2b-it-GGUF/gemma-2-2b-it-Q4_K_M.gguf", "gemma4-e4b", "gpt-oss-20b"})
    void slidingWindowModelsKeepAStartToo() {
        int ran = 0;
        for (String[] m : List.of(new String[] {GenericToolsIT.REPO, GenericToolsIT.FILE},
                new String[] {"ggml-org/gemma-4-E4B-it-GGUF", "gemma-4-E4B-it-Q8_0.gguf"},
                new String[] {"ggml-org/gpt-oss-20b-GGUF", "gpt-oss-20b-MXFP4.gguf"})) {
            String path = cached(m[0], m[1]);
            if (path == null) continue;
            Supplier<LlamaModel> load = () -> new LlamaModel(path, -1, CONTEXT);
            String q = "Where does the red otter number 0 live?", req = userFacts(90, q);
            try (LlamaModel model = load.get()) {
                chat(model, req);
                Reply again = sameAsCold(load, req, chat(model, req));
                assertTrue(again.cached() > 0, m[1] + ": kept nothing of " + again.prompt());
                String more = request(List.of(Map.of("role", "user", "content", facts(90, -1) + q),
                        Map.of("role", "assistant", "content", "In Lisbon."), Map.of("role", "user", "content", "And number 4?")));
                assertTrue(sameAsCold(load, more, chat(model, more)).cached() > 0, m[1]);
            }
            ran++;
        }
        assumeTrue(ran > 0, "no sliding-window model downloaded");
    }

    /**
     * The same prompt sent again after a long reply, on a sliding-window model (#1138): the reply's cells beyond the
     * prompt are freed and the rest (the prompt's last part ubatch) fills few of them, so they are zeroed as the graphs
     * that read them come: the rest's, for those inside its n_kv (256 cells a step), and then a token's, for each
     * further 256 the reply reaches. A token's graph that zeroed cells once ran its nodes in another order on Vulkan,
     * which rounded the logits otherwise (0.19 apart on gpt-oss-20b). The reply's tokens and logprobs are the same as
     * a whole read's to the last bit, every one of its tokens.
     */
    @Test
    @Models({"bartowski/gemma-2-2b-it-GGUF/gemma-2-2b-it-Q4_K_M.gguf", "gemma4-e4b", "gpt-oss-20b"})
    void theSamePromptAgainAfterALongReplyGivesTheSameReply() {
        int ran = 0;
        for (String[] m : List.of(new String[] {GenericToolsIT.REPO, GenericToolsIT.FILE},
                new String[] {"ggml-org/gemma-4-E4B-it-GGUF", "gemma-4-E4B-it-Q8_0.gguf"},
                new String[] {"ggml-org/gpt-oss-20b-GGUF", "gpt-oss-20b-MXFP4.gguf"})) {
            String path = cached(m[0], m[1]);
            if (path == null) continue;
            Supplier<LlamaModel> load = () -> new LlamaModel(path, -1, CONTEXT);
            String req = org.fornax4j.api.internal.Json.write(Map.of("messages", List.of(Map.of("role", "user",
                    "content", facts(90, -1) + "List every fact above, one line each: its colour, animal, number and"
                            + " city.")), "temperature", 0, "max_tokens", 640, "logprobs", true, "top_logprobs", 3,
                    "enable_thinking", false));
            try (LlamaModel model = load.get()) {
                Reply first = chat(model, req);
                int replied = ((Number) Json.get(first.answer(), "usage", "completion_tokens")).intValue();
                Reply again = chat(model, req);
                assertEquals(kept(again.prompt(), again.prompt()), again.cached(), m[1]);
                // the freed cells reach past the rest's n_kv, so that a token's graph zeroes some
                int rest = again.prompt() - again.cached(), freed = again.prompt() + replied - again.cached();
                int restKv = (again.prompt() + 255) / 256 * 256;
                assertTrue(again.prompt() + replied > restKv + 1, m[1] + ": a reply of " + replied + " tokens after "
                        + again.prompt() + " ends inside the rest's n_kv (" + restKv + "), freed " + freed + ", rest " + rest);
                sameAsCold(load, req, again);   // the reply's tokens and length, every token's logprobs, the rest
            }
            ran++;
        }
        assumeTrue(ran > 0, "no sliding-window model downloaded");
    }

    /** gpt-oss-20b's request for {@code facts} facts and {@code filler} words more, at temperature 0, of at most n tokens. */
    static String gptOssRequest(int facts, int filler, int n) {
        String content = facts(facts, -1) + " x".repeat(filler) + "\nList every fact above, one line each: its colour,"
                + " animal, number and city.";
        return org.fornax4j.api.internal.Json.write(Map.of("messages", List.of(Map.of("role", "user", "content", content)),
                "temperature", 0, "max_tokens", n, "logprobs", true, "top_logprobs", 3, "enable_thinking", false));
    }

    /**
     * A kept prompt whose rest is its last token, after the last reply left 2, 16 or 63 cells beyond it (#1138), on
     * gpt-oss-20b: the rest's graph, of one token, writes one of them and zeroes the others. On Vulkan that graph once ran
     * its nodes in another order, so that an ADD and the RMS_NORM of it didn't fuse, and its logits were 0.19 from a whole
     * read's; a reply could then go another way, or repeat itself to max_tokens. Each reply's tokens and logprobs are
     * the same as a whole read's to the last bit. The prompt is made one token past a ubatch's end, so that all of it
     * but its last token is kept.
     */
    @Test
    @Models("gpt-oss-20b")
    void aKeptPromptAfterFreedCellsGivesTheSameReplyOnGptOss() {
        String path = cached("ggml-org/gpt-oss-20b-GGUF", "gpt-oss-20b-MXFP4.gguf");
        assumeTrue(path != null, "gpt-oss-20b not downloaded");
        Supplier<LlamaModel> load = () -> new LlamaModel(path, -1, CONTEXT);
        try (LlamaModel model = load.get()) {
            // filler words until the prompt is one token past a ubatch's end
            int filler = 0, prompt = chat(model, gptOssRequest(80, 0, 1)).prompt();
            for (int i = 0; i < 12 && prompt % UBATCH != 1; i++) {   // " x" is a token: one step, as a rule
                filler += Math.floorMod(1 - prompt, UBATCH);
                prompt = chat(model, gptOssRequest(80, filler, 1)).prompt();
            }
            assertEquals(1, prompt % UBATCH, "no prompt one token past a ubatch's end: " + prompt + " with " + filler);
            String other = request(messages("You are terse.", "Name a prime number."));
            for (int freed : new int[] {2, 16, 63}) {
                assertEquals(0, chat(model, other).cached(), "another prompt clears the memory");
                // a whole read, then a reply of `freed` tokens: its cells beyond the prompt hold all but its last
                Reply first = chat(model, gptOssRequest(80, filler, freed));
                assertEquals(0, first.cached());
                assertEquals(freed, ((Number) Json.get(first.answer(), "usage", "completion_tokens")).intValue(),
                        "the first reply ended early");
                // the same prompt again: all kept but its last token, which goes in the first freed cell
                String req = gptOssRequest(80, filler, 48);
                Reply again = chat(model, req);
                assertEquals(prompt - 1, again.cached(), "kept, after " + freed + " freed cells");
                sameAsCold(load, req, again);   // the reply's tokens, every token's logprobs, the rest of the response
            }
            // and the same prompt sent once more after that reply: the rest is the last token again
            String req = gptOssRequest(80, filler, 48);
            Reply once = chat(model, req);
            assertEquals(prompt - 1, once.cached());
            sameAsCold(load, req, once);
        }
    }

    /**
     * Without a full window cache (the load option), a sliding-window model reads every prompt whole, keeping nothing
     * (with slots too): the same prompt again gives the same reply as a whole read on a model loaded fresh the same way. Its cold reply
     * next to the full cache's is printed, for the record: the window cache's size changes the shape of the window
     * layers' attention, so their last bits may differ, though a whole read is a whole read either way.
     */
    @Test
    @Models({"bartowski/gemma-2-2b-it-GGUF/gemma-2-2b-it-Q4_K_M.gguf", "gemma4-e4b", "gpt-oss-20b"})
    void withoutAFullWindowCacheASlidingWindowModelReadsEveryPromptWhole() {
        int ran = 0;
        for (String[] m : List.of(new String[] {GenericToolsIT.REPO, GenericToolsIT.FILE},
                new String[] {"ggml-org/gemma-4-E4B-it-GGUF", "gemma-4-E4B-it-Q8_0.gguf"},
                new String[] {"ggml-org/gpt-oss-20b-GGUF", "gpt-oss-20b-MXFP4.gguf"})) {
            String path = cached(m[0], m[1]);
            if (path == null) continue;
            Supplier<LlamaModel> load = () -> new LlamaModel(path, null, -1, CONTEXT, 1, false);
            String req = userFacts(90, "Where does the red otter number 0 live?");
            try (LlamaModel model = load.get()) {
                Reply first = chat(model, req);
                assertEquals(0, first.cached());
                Reply again = sameAsCold(load, req, chat(model, req));
                assertTrue(again.prompt() > UBATCH, "prompt " + again.prompt());
                assertEquals(0, again.cached(), m[1] + ": kept " + again.cached() + " without a full window cache");
            }
            // each slot's window cache the window's size too: a slot keeps nothing either
            try (LlamaModel slots = new LlamaModel(path, null, -1, CONTEXT, 2, false)) {
                chat(slots, req);
                assertEquals(0, chat(slots, req).cached(), m[1] + ": a slot kept its start without a full window cache");
            }
            Reply windowCold = cold(load, req), fullCold = cold(() -> new LlamaModel(path, -1, CONTEXT), req);
            System.out.printf("[reuse] %s cold, window cache %s full: %s%n--- window: %s%n--- full:   %s%n", m[1],
                    windowCold.answer().equals(fullCold.answer()) ? "the same as" : "NOT the same as",
                    Json.get(fullCold.answer(), "message", "content"), windowCold.json(), fullCold.json());
            ran++;
        }
        assumeTrue(ran > 0, "no sliding-window model downloaded");
    }

    /** Tools as an app sends them: a few functions with their JSON schemas. */
    static List<Map<String, Object>> tools() {
        List<Map<String, Object>> tools = new ArrayList<>();
        for (String name : List.of("look_up_fact", "list_animals", "book_a_visit", "send_a_postcard"))
            tools.add(Map.of("type", "function", "function", Map.of("name", name, "description",
                    "Does what " + name.replace('_', ' ') + " says, for the facts above.", "parameters", Map.of("type", "object",
                    "properties", Map.of("animal", Map.of("type", "string", "description", "the animal, by colour and kind"),
                            "number", Map.of("type", "integer", "description", "the animal's number")),
                    "required", List.of("animal")))));
        return tools;
    }

    static String withTools(List<Map<String, Object>> messages) {
        return org.fornax4j.api.internal.Json.write(Map.of("messages", messages, "tools", tools(), "temperature", 0,
                "max_tokens", 16, "logprobs", true, "top_logprobs", 3, "enable_thinking", false));
    }

    /**
     * Separate requests that share a long system prompt and tools, and differ after them (a voice app's turns, each its
     * own HTTP request): the second keeps the shared start. Then one much shorter than what the memory holds, the first
     * request's start alone: what it keeps is cut back to fit it, short of its last token.
     */
    @Test
    void separateRequestsSharingASystemPromptAndToolsKeepIt() {
        String path = path(REPO, FILE);
        Supplier<LlamaModel> load = () -> new LlamaModel(path, -1, CONTEXT);
        String system = facts(130, -1);
        String a = withTools(messages(system, "Where does the blue lynx number 7 live?"));
        String b = withTools(messages(system, "Book me a visit to the amber otter number 15, please."));
        String longer = withTools(messages(system, "Where does the blue lynx number 7 live?", "In Hobart.",
                "And the green heron number 1? " + facts(40, -1)));
        String shortest = withTools(messages("Answer from these facts only.\nFact 0: the red otter number 0 lives in Lisbon.\n",
                "Where?"));
        try (LlamaModel model = load.get()) {
            Reply first = sameAsCold(load, a, chat(model, a));
            Reply second = sameAsCold(load, b, chat(model, b));
            assertTrue(second.cached() >= 2 * UBATCH, "kept " + second.cached() + " of " + second.prompt());
            // the long one, then its start alone: the memory holds more than the next prompt has
            Reply big = sameAsCold(load, longer, chat(model, longer));
            assertTrue(big.prompt() > first.prompt() + 4 * 18, "prompt " + big.prompt());
            Reply back = sameAsCold(load, a, chat(model, a));
            assertTrue(back.cached() >= 2 * UBATCH && back.cached() < back.prompt(), "cut back to the shorter prompt: kept "
                    + back.cached() + " of " + back.prompt() + ", after " + big.prompt());
            assertEquals(0, sameAsCold(load, shortest, chat(model, shortest)).cached());
        }
    }

    /**
     * A reply that fills its context: its generated tokens are in the memory when the next request comes, which keeps
     * only the prompt's start and has the rest of the context to itself again. A slot's context too.
     */
    @Test
    void aReplyThatFilledTheContextLeavesRoomForTheNext() {
        String path = path(REPO, FILE);
        String req = org.fornax4j.api.internal.Json.write(Map.of("messages", messages(facts(130, -1),
                "Count from 1 to 1000, one number per line."), "temperature", 0, "max_tokens", 600, "enable_thinking", false));
        for (Supplier<LlamaModel> load : List.<Supplier<LlamaModel>>of(() -> new LlamaModel(path, -1, 2560),
                () -> new LlamaModel(path, -1, 2560, 2))) {
            try (LlamaModel model = load.get()) {
                Reply full = chat(model, req);
                assertEquals("length", Json.get(full.answer(), "finish_reason"), full.json());
                Reply again = sameAsCold(load, req, chat(model, req));
                assertEquals(kept(full.prompt(), full.prompt()), again.cached());
                assertEquals("length", Json.get(again.answer(), "finish_reason"));
            }
        }
    }
}
