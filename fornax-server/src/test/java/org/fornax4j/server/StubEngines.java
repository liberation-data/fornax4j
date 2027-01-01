package org.fornax4j.server;

import org.fornax4j.hub.ModelFacts;
import org.fornax4j.Audio;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Embeddings;
import org.fornax4j.api.Image;
import org.fornax4j.api.Speech;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.demucs.Stems;
import org.fornax4j.internal.Songs;
import org.fornax4j.internal.JsonChat;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Stopper;
import org.fornax4j.sd.ImageGeneration;
import org.fornax4j.whisper.Transcript;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

/** Engines without models, for the server's routes: they reply from what each test sets, and record what they were asked. */
class StubEngines implements Engines {
    /** The chat reply's content, streamed piece by piece, and the rest of its message. */
    volatile List<String> pieces = List.of("Hel", "lo", "!");
    volatile String toolCalls;      // the message's tool_calls JSON, or null
    /** The tool calls' pieces, after the content, as llama.cpp streams them (JsonChat.TOOL_CALL_MARK), when the request asks. */
    volatile List<String> toolPieces = List.of();
    /** The reasoning, before the content: streamed marked when the request asks for it and streamsReasoning, as llama.cpp does. */
    volatile List<String> reasoning = List.of();
    volatile boolean streamsReasoning = true;
    volatile String finish = "stop";
    /**
     * A chat's work starts, after its waits and its load, as an in-process provider's call tells its request's tally
     * ({@link org.fornax4j.internal.CallTally#started}).
     */
    private void started(java.time.Duration load) {
        var tally = org.fornax4j.internal.CallTally.current();
        if (tally != null) tally.started(queuedFor, load);
    }

    /** The reply's timings, as llama's engine measures them (fornax_llama.cpp), or null for none (jitllm). */
    volatile String timings = "{\"cache_n\": 0, \"prompt_n\": 7, \"prompt_ms\": 4210.0, \"prompt_per_token_ms\": 601.4, "
            + "\"prompt_per_second\": 1.66, \"predicted_n\": 3, \"predicted_ms\": 1.5, \"predicted_per_token_ms\": 0.75, "
            + "\"predicted_per_second\": 1333.3}";

    /** How long a chat waited for its model and its GPU turn, as it tells its request's tally. */
    volatile java.time.Duration queuedFor = java.time.Duration.ZERO;
    /** The usage's prompt_tokens_details.cached_tokens, as llama's chats count them, or null for none (other engines). */
    volatile Integer cachedTokens;
    /**
     * When set, a chat keeps its prompt for the next, as llama's do, for its caller alone (#1130): cached_tokens is the
     * prompt's 7 when the chat before was the same caller's ({@link org.fornax4j.internal.CallScope#key}, bound where
     * the server calls the engine) with the same messages, else 0.
     */
    volatile boolean keepsByCaller;
    private boolean kept;                                   // guarded by this: whether a chat has left its prompt
    private org.fornax4j.internal.CallScope.Key keptFor;    // guarded by this: its caller
    private Object keptMessages;                            // guarded by this: its messages
    /** Each chat's caller, as the engine saw it bound ("none" for none). */
    final List<Object> callers = new CopyOnWriteArrayList<>();
    volatile long pieceDelayMillis;
    /** Thrown by chat after this many pieces have been sent (a model failing mid-reply), or null for none. */
    volatile RuntimeException failure;
    volatile int failAfter;
    /** What chat was asked: the engine request JSON of each call. */
    final List<String> requests = new CopyOnWriteArrayList<>();
    final List<String> models = new CopyOnWriteArrayList<>();
    /** Counted down when a generation is stopped (a stop sequence, or a client that went away). */
    final CountDownLatch stopped = new CountDownLatch(1);
    volatile boolean closed;
    /** Thrown by {@link #close}, when set: a provider whose close failed. */
    volatile RuntimeException closeFails;
    /** Transcriptions running now, the most at once, and how long each takes. */
    final java.util.concurrent.atomic.AtomicInteger transcribing = new java.util.concurrent.atomic.AtomicInteger(), mostTranscribing = new java.util.concurrent.atomic.AtomicInteger();
    volatile long transcribeMillis;
    /** Thrown by transcribe, or null for none. */
    volatile RuntimeException transcribeFailure;

    /**
     * When set, the next chat loads its model, taking this long (it sleeps), and tells its listener as a provider does;
     * then the model is loaded.
     */
    volatile java.time.Duration coldLoad;
    /** What a {@link #coldLoad} reports as it begins ({@link LoadListener#loading(java.util.function.Supplier)}), or null for none. */
    volatile org.fornax4j.api.LoadReport coldReport;
    /** Thrown by a {@link #coldLoad} once it has begun (a model that fails as it loads), or null for none. */
    volatile RuntimeException loadFailure;
    /** Counted down when a {@link #coldLoad} ends, loaded or not; {@link #generated} counts the chats that went on. */
    final CountDownLatch loadEnded = new CountDownLatch(1);
    final java.util.concurrent.atomic.AtomicInteger generated = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * A prompt read before the reply, when readSlices is set: one chat at a time (the model's), each slice taking
     * sliceMillis, a stop seen only between slices, as the engine's ubatches are.
     */
    volatile int readSlices;
    volatile long sliceMillis;
    private final java.util.concurrent.locks.ReentrantLock model = new java.util.concurrent.locks.ReentrantLock(true);
    /** Each read's start, its end and the slices it read, in the order they began (System.nanoTime). */
    record Read(long started, long ended, int slices, boolean stopped) {}
    final List<Read> reads = new CopyOnWriteArrayList<>();
    /** Counted down as each read starts. */
    volatile CountDownLatch readStarted = new CountDownLatch(1);

    /**
     * When set, each chat, once its work has started, counts down {@link #chatRunning} and waits for this to be counted
     * down: a call under way, for as long as a test needs one (a stop that waits for idle, #1449).
     */
    volatile CountDownLatch holdChats;
    /** Counted down as a chat held by {@link #holdChats} starts waiting. */
    final CountDownLatch chatRunning = new CountDownLatch(1);
    /** The work under way outside any request, as {@link Engines#underway} says it: a download, a plugin's call. */
    volatile List<Engines.Underway> underway = List.of();

    @Override public List<Engines.Underway> underway() { return underway; }

    @Override public String chat(String model, String requestJson, boolean images, boolean tools, Consumer<String> onContent,
            Stopper stop, LoadListener loads) {
        CountDownLatch hold = holdChats;
        if (hold != null) {
            chatRunning.countDown();
            try { hold.await(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        try {
            if (coldLoad == null) started(java.time.Duration.ZERO);   // a cold load starts its work once loaded
            if (readSlices > 0) {
                this.model.lock();
                try { read(stop); }
                finally { this.model.unlock(); }
                if (stop.requested()) return "{\"message\": {\"role\": \"assistant\", \"content\": \"\"}, \"finish_reason\": \"stop\"}";
            }
            return reply(model, requestJson, images, tools, onContent, stop, loads);
        } finally { gated(Capability.CHAT); }   // at the end, as a turn's figures are added once it closes
    }

    /**
     * Each chat's and image call's turn of the GPU's gate, its parks and starved steps, or null for one that took none;
     * {@link #gated} adds the next one to the request's tally, or none once they run out.
     */
    final java.util.concurrent.ConcurrentLinkedQueue<org.fornax4j.gpu.GpuGate.Job> gpuJobs =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    /**
     * Adds an engine call for {@code use} to the tally of the request it runs for, as an in-process provider's call does
     * once its turn closes: at its use's class, lowered to the one its request asked for, with the next of
     * {@link #gpuJobs}.
     */
    private void gated(Capability use) {
        var tally = org.fornax4j.internal.CallTally.current();
        if (tally != null)
            tally.add(org.fornax4j.api.Priority.forCall(org.fornax4j.GpuClasses.priority(use)), gpuJobs.poll());
    }

    private void read(Stopper stop) {
        long t0 = System.nanoTime();
        readStarted.countDown();
        int slices = 0, of = readSlices;
        try {
            for (; slices < of && !stop.requested(); slices++) Thread.sleep(sliceMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        reads.add(new Read(t0, System.nanoTime(), slices, stop.requested()));
    }

    private String reply(String model, String requestJson, boolean images, boolean tools, Consumer<String> onContent,
            Stopper stop, LoadListener loads) {
        checkChat(model, images, tools);
        requests.add(requestJson);
        models.add(model);
        var caller = org.fornax4j.internal.CallScope.key();
        callers.add(caller == null ? "none" : caller);
        Integer cached = cachedTokens;
        if (keepsByCaller) {
            Object messages = org.fornax4j.Json.get(org.fornax4j.Json.parse(requestJson), "messages");
            synchronized (this) {
                cached = kept && keptFor == caller && messages.equals(keptMessages) ? 7 : 0;
                kept = true;
                keptFor = caller;
                keptMessages = messages;
            }
        }
        java.time.Duration load = coldLoad;
        coldLoad = null;
        if (load != null) {
            try {
                if (coldReport != null) loads.loading(() -> coldReport);
                else loads.loading();
                try { Thread.sleep(load); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                if (loadFailure != null) throw loadFailure;
                loads.loaded(load);
                generated.incrementAndGet();
            } finally { loadEnded.countDown(); }
        }
        if (load != null) started(load);
        var tally = org.fornax4j.internal.CallTally.current();
        boolean[] cancelled = {false};
        stop.attach(() -> { cancelled[0] = true; stopped.countDown(); });
        StringBuilder sent = new StringBuilder();
        int done = 0;
        boolean logprobs = Boolean.TRUE.equals(org.fornax4j.Json.get(org.fornax4j.Json.parse(requestJson), "logprobs"));
        List<String> tokens = new ArrayList<>();
        boolean markReasoning = streamsReasoning && onContent != null
                && Boolean.TRUE.equals(org.fornax4j.Json.get(org.fornax4j.Json.parse(requestJson), "stream_reasoning"));
        try {
            for (String r : reasoning) {
                if (cancelled[0]) break;
                if (markReasoning) onContent.accept(JsonChat.REASONING_MARK + r);
            }
            for (String p : pieces) {
                if (cancelled[0]) break;
                if (pieceDelayMillis > 0) Thread.sleep(pieceDelayMillis);
                if (failure != null && done++ == failAfter) throw failure;
                if (cancelled[0]) break;
                if (tally != null && sent.isEmpty()) tally.firstOutput();   // its first piece, as markingFirstOutput tells it
                sent.append(p);
                if (logprobs) tokens.add(token(p, -0.25 * (tokens.size() + 1)));
                if (onContent != null && logprobs) onContent.accept(JsonChat.LOGPROBS_MARK + "[" + tokens.getLast() + "]");
                // content that would read as a mark goes marked as content, as llama.cpp's does (#687)
                if (onContent != null) onContent.accept(JsonChat.marked(org.fornax4j.Json.parse(requestJson))
                        ? JsonChat.content(p) : p);
            }
            if (onContent != null && Boolean.TRUE.equals(org.fornax4j.Json.get(
                    org.fornax4j.Json.parse(requestJson), "stream_tool_calls")))
                for (String t : toolPieces) {
                    if (cancelled[0]) break;
                    onContent.accept(JsonChat.TOOL_CALL_MARK + t);
                }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            stop.detach();
        }
        return "{\"message\": {\"role\": \"assistant\", \"content\": " + org.fornax4j.Json.quote(sent.toString())
                + (reasoning.isEmpty() ? "" : ", \"reasoning_content\": " + org.fornax4j.Json.quote(String.join("", reasoning)))
                + (toolCalls == null ? "" : ", \"tool_calls\": " + toolCalls) + "}, \"finish_reason\": \"" + finish
                + "\", \"usage\": {\"prompt_tokens\": 7, \"completion_tokens\": " + pieces.size()
                + (cached == null ? "" : ", \"prompt_tokens_details\": {\"cached_tokens\": " + cached + "}") + "}"
                + (timings == null ? "" : ", \"timings\": " + timings)
                + (logprobs ? ", \"logprobs\": [" + String.join(", ", tokens) + "]" : "") + "}";
    }

    /**
     * A piece as the engine lists a token for logprobs: its text, this logprob and its UTF-8 bytes, with one
     * alternative, a token "?" a little less likely.
     */
    static String token(String piece, double logprob) {
        StringBuilder bytes = new StringBuilder();
        for (byte b : piece.getBytes(java.nio.charset.StandardCharsets.UTF_8)) bytes.append(bytes.isEmpty() ? "" : ", ").append(b & 0xff);
        return "{\"token\": " + org.fornax4j.Json.quote(piece) + ", \"logprob\": " + logprob + ", \"bytes\": [" + bytes
                + "], \"top_logprobs\": [{\"token\": \"?\", \"logprob\": " + (logprob - 1) + ", \"bytes\": [63]}]}";
    }

    @Override public void checkChat(String model, boolean images, boolean tools) {
        if (model.equals("missing")) throw ApiError.noSuchModel("no model missing");
        if (images && !model.equals("vision")) throw ApiError.badRequest(model + " takes no images", "messages");
        if (tools && model.equals("no-tools")) throw ApiError.badRequest(model + " can't call tools", "tools");
    }

    /**
     * The class each embedding call ran at: an embedding's own (interactive), lowered to the one its request asked for,
     * as an in-process provider's call takes it ({@link org.fornax4j.api.Priority#forCall}).
     */
    final List<org.fornax4j.api.Priority> embedClasses = new CopyOnWriteArrayList<>();
    /** The thread each embedding call ran on, beside {@link #embedClasses}: for a test of a pooled thread's reuse. */
    final List<Thread> embedThreads = new CopyOnWriteArrayList<>();

    /** Each text takes its length in tokens, plus one. */
    @Override public Embeddings embed(String model, List<String> texts) {
        models.add(model);
        embedClasses.add(org.fornax4j.api.Priority.forCall(org.fornax4j.GpuClasses.priority(Capability.EMBEDDING)));
        gated(Capability.EMBEDDING);
        embedThreads.add(Thread.currentThread());
        float[][] out = new float[texts.size()][];
        int tokens = 0;
        for (int i = 0; i < out.length; i++) { out[i] = new float[]{0.6f, 0.8f, 0f, i}; tokens += texts.get(i).length() + 1; }
        return new Embeddings(out, tokens);
    }

    /** What rerank was asked: "query|document|document". */
    final List<String> reranked = new CopyOnWriteArrayList<>();
    /** Thrown by rerank, or null for none: a pool that won't load the reranker. */
    volatile RuntimeException rerankFailure;

    /**
     * Each document scores its length over 100, given in the documents' order (unsorted, as an engine may give them),
     * and the pairs take the query's and each document's length in tokens. "missing" names nothing; "qwen3-4b" is a
     * chat model, a 400 on model as the lookup refuses one.
     */
    @Override public JsonChat.Ranking rerank(String model, String query, List<String> documents) {
        if (model.equals("missing")) throw ApiError.noSuchModel("no model missing");
        if (model.equals("qwen3-4b")) throw ApiError.badRequest("qwen3-4b isn't a reranker (it is for chat)", "model");
        if (rerankFailure != null) throw rerankFailure;
        models.add(model);
        reranked.add(query + "|" + String.join("|", documents));
        List<org.fornax4j.Scored> scores = new ArrayList<>();
        int tokens = 0;
        for (int i = 0; i < documents.size(); i++) {
            scores.add(new org.fornax4j.Scored(i, documents.get(i).length() / 100f));
            tokens += query.length() + documents.get(i).length();
        }
        return new JsonChat.Ranking(scores, tokens);
    }

    /** What decide was asked: the engine request JSON of each call. */
    final List<String> decided = new CopyOnWriteArrayList<>();

    /**
     * The engine's reply to a decide request: each input's first label at a logprob of -0.1, and each other at -3 less
     * each place after it, with each input's prompt its system and user messages' characters in tokens, as the engine
     * counts them, and each label one token. "missing" names nothing; "vision" alone takes images; "slots" is a model
     * the engine can't decide with, as a provider refuses one with several slots.
     */
    @Override public String decide(String model, String requestJson, boolean images) {
        if (model.equals("missing")) throw ApiError.noSuchModel("no model missing");
        if (model.equals("slots")) throw ApiError.badRequest("slots runs with 4 slots", "model");
        if (images && !model.equals("vision")) throw ApiError.badRequest(model + " takes no images", "inputs");
        models.add(model);
        decided.add(requestJson);
        Object req = org.fornax4j.Json.parse(requestJson);
        List<?> labels = (List<?>) org.fornax4j.Json.get(req, "labels");
        StringBuilder out = new StringBuilder("{\"decisions\":[");
        int prompt = 0;
        List<?> requests = (List<?>) org.fornax4j.Json.get(req, "requests");
        for (int r = 0; r < requests.size(); r++) {
            int tokens = Json.write(org.fornax4j.Json.get(requests.get(r), "messages")).length();
            prompt += tokens;
            out.append(r == 0 ? "" : ",").append("{\"labels\":[");
            for (int i = 0; i < labels.size(); i++) out.append(i == 0 ? "" : ",").append("{\"logprob\":").append(-0.1 - 3 * i).append('}');
            out.append("],\"prompt_tokens\":").append(tokens).append('}');
        }
        return out.append("],\"usage\":{\"prompt_tokens\":").append(prompt).append(",\"label_tokens\":")
                .append(labels.size() * requests.size()).append("},\"ends_with_turn_end\":true}").toString();
    }

    /**
     * Black PNGs of the size asked for, encoded as fornax-sd's provider encodes them; an upsampled job's each with the
     * caption "upsampled: " and its prompt, as its revised prompt. Tells {@code progress} "Image i of n" once an image,
     * {@link #progressHeld} awaited after the first (a test's client hanging up meanwhile), and {@link #imageFailure}
     * thrown after it.
     */
    @Override public List<Image> images(String model, ImageJob job, Consumer<org.fornax4j.api.Progress> progress, Stopper stop) {
        try {
            models.add(model);
            requests.add(job.toString());
            tell(job, progress, stop);
            return black(job);
        } finally { gated(Capability.IMAGE); }
    }

    /** Awaited, when set, after the first progress an image call tells, until a stop: which ends the call cancelled. */
    volatile CountDownLatch progressHeld;
    /** Whether an image call was stopped. */
    volatile boolean imagesStopped;
    /** Thrown by an image call (a draw or an edit) after its first progress, or null for none. */
    volatile RuntimeException imageFailure;

    private void tell(ImageJob job, Consumer<org.fornax4j.api.Progress> progress, Stopper stop) {
        for (int i = 1; i <= job.n(); i++) {
            progress.accept(new org.fornax4j.api.Progress(i, job.n(), "Image " + i + " of " + job.n(),
                    i == 1 ? java.time.Duration.ofMillis(2500) : null));   // an estimate with the first only
            CountDownLatch held = progressHeld;
            if (i == 1 && held != null) {
                try { while (!held.await(10, java.util.concurrent.TimeUnit.MILLISECONDS) && !stop.requested()) { } }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            if (stop.requested()) {
                imagesStopped = true;
                throw new java.util.concurrent.CancellationException("stopped");
            }
            if (imageFailure != null) throw imageFailure;
        }
    }

    private static List<Image> black(ImageJob job) {
        List<Image> out = new ArrayList<>();
        for (int i = 0; i < job.n(); i++)
            out.add(new Image(ImageGeneration.png(new BufferedImage(job.width(), job.height(), BufferedImage.TYPE_INT_RGB)),
                    job.width(), job.height(), job.upsample() ? "upsampled: " + job.prompt() : null));
        return out;
    }

    /** What edit was asked: "model|job|png 64x48,jpeg 32x32|mask png 64x48" (or "|no mask"). */
    final List<String> edited = new CopyOnWriteArrayList<>();
    /** The model's and the job's refusals, as edit's (which runs this first), with nothing decoded. */
    @Override public void checkEdit(String model, EditJob job) {
        if (model.equals("missing")) throw ApiError.noSuchModel("no model missing");
        if (!model.equals("inpaint")) {
            var set = org.fornax4j.hub.ModelCatalog.require(model);
            ProviderEngines.checkField("model", () -> ImageGeneration.checkEdits(set));
            ProviderEngines.checkField("image", () -> ImageGeneration.checkRefImages(set, job.images().size()));
            if (job.mask() != null) throw ApiError.badRequest(model + " takes no mask", "mask");
        } else if (job.images().size() > 4) throw ApiError.badRequest("inpaint takes at most 4 images", "image");
    }

    /** Counted down as an edit starts; an edit waits for editHeld, when it is set, before it is done. */
    final CountDownLatch editStarted = new CountDownLatch(1);
    volatile CountDownLatch editHeld;

    /**
     * As {@link #images}, of the job's size, once each file decodes. "missing" names nothing; "inpaint", a model only
     * here, takes up to 4 images and a mask; a catalogue set is checked as fornax-sd's provider checks it, and takes no
     * mask, as the server's engines refuse one.
     */
    @Override public List<Image> edit(String model, EditJob job, Consumer<org.fornax4j.api.Progress> progress, Stopper stop) {
        checkEdit(model, job);
        for (ImageFile f : job.images()) f.decode();
        if (job.mask() != null) job.mask().decode();
        editStarted.countDown();
        CountDownLatch held = editHeld;
        if (held != null) {
            try { held.await(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        models.add(model);
        edited.add(model + "|" + job.image() + "|" + String.join(",", job.images().stream()
                .map(f -> f.format() + " " + f.width() + "x" + f.height()).toList()) + "|"
                + (job.mask() == null ? "no mask" : "mask " + job.mask().format() + " " + job.mask().width() + "x" + job.mask().height()));
        tell(job.image(), progress, stop);
        return black(job.image());
    }

    /** What speak gives: a tenth of a second of silence at Kokoro's rate unless a test sets it. */
    volatile Speech speech = new Speech(new float[2400], 24000);

    /** How long each speak takes, as a model speaking. */
    volatile long speakMillis;
    /** Thrown by speak once {@link #speakFailAfter} calls have spoken, or null for none: an exception or an Error. */
    volatile Throwable speakFailure;
    volatile int speakFailAfter;

    @Override public Speech speak(String model, String text, String voice, float speed) {
        models.add(model);
        requests.add(text + "|" + voice + "|" + speed);
        if (speakFailure != null && spoken.getAndIncrement() >= speakFailAfter) {
            if (speakFailure instanceof Error e) throw e;
            throw (RuntimeException) speakFailure;
        }
        if (speakMillis > 0) {
            try { Thread.sleep(speakMillis); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        return speech;
    }

    private final java.util.concurrent.atomic.AtomicInteger spoken = new java.util.concurrent.atomic.AtomicInteger();

    /** Awaited, when set, after the first progress a transcription tells, until a stop: which ends it cancelled. */
    volatile CountDownLatch heardHeld;
    /** Whether a transcription was stopped. */
    volatile boolean transcribeStopped;
    /** Thrown by a transcription after its first progress (a model failing part-way), or null for none. */
    volatile RuntimeException heardFailure;

    /**
     * " Hello there.", in English, as whisper says it: one segment of two words. Tells {@code progress} half the audio
     * heard, then all of it, as whisper's provider tells seconds of audio; {@link #heardHeld} awaited after the first
     * (a test's client hanging up meanwhile), and {@link #heardFailure} thrown after it.
     */
    @Override public Transcript transcribe(String model, Audio audio, String language, String prompt,
            Consumer<org.fornax4j.api.Progress> progress, Stopper stop) {
        if (transcribeFailure != null) throw transcribeFailure;
        mostTranscribing.accumulateAndGet(transcribing.incrementAndGet(), Math::max);
        try {
            Thread.sleep(transcribeMillis);
            double seconds = audio.seconds();
            progress.accept(new org.fornax4j.api.Progress(seconds / 2, seconds, "half of it"));
            CountDownLatch held = heardHeld;
            if (held != null) while (!held.await(10, java.util.concurrent.TimeUnit.MILLISECONDS) && !stop.requested()) { }
            if (stop.requested()) {
                transcribeStopped = true;
                throw new java.util.concurrent.CancellationException("stopped");
            }
            if (heardFailure != null) throw heardFailure;
            progress.accept(new org.fornax4j.api.Progress(seconds, seconds, "all of it"));
        }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        finally { transcribing.decrementAndGet(); }
        models.add(model);
        requests.add(audio.sampleRate() + "|" + language + "|" + prompt);
        var hello = new Transcript.Word(0.0, 0.4, " Hello", 0.9f);
        var there = new Transcript.Word(0.4, 0.8, " there.", 0.9f);
        return new Transcript(" Hello there.", "en", List.of(new Transcript.Segment(0.0, 0.8, " Hello there.", List.of(hello, there))));
    }

    /** As the server's: a catalogue set that gives text alone (Qwen3-ASR). */
    @Override public boolean textOnly(String model) {
        return org.fornax4j.hub.ModelCatalog.byName(model).filter(org.fornax4j.LocalModels::textOnly).isPresent();
    }

    /** What separate was asked: "model|rate|frames". */
    final List<String> separated = new CopyOnWriteArrayList<>();
    /** Thrown by separate, or null for none: a pool that won't load the model, or won't load it now. */
    volatile RuntimeException separateFailure;
    /** Separations running now, the most at once, and how long each takes. */
    final java.util.concurrent.atomic.AtomicInteger separating = new java.util.concurrent.atomic.AtomicInteger(), mostSeparating = new java.util.concurrent.atomic.AtomicInteger();
    volatile long separateMillis;
    /** The stems separate makes, in this order: HTDemucs' unless a test sets htdemucs_6s'. */
    volatile List<String> stemNames = List.of("drums", "bass", "other", "vocals");

    /**
     * Each stem is the input scaled by its index and a quarter (drums a quarter of it, vocals all of it), at the input's
     * rate and length, so a test can tell them apart by their samples. "missing" names nothing; "qwen3-4b" is a chat
     * model, a 400 on model as the lookup refuses one.
     */
    @Override public Stems separate(String model, Audio audio) {
        if (model.equals("missing")) throw ApiError.noSuchModel("no model missing");
        if (model.equals("qwen3-4b")) throw ApiError.badRequest("qwen3-4b isn't a stem-separation model (it is for chat)", "model");
        if (separateFailure != null) throw separateFailure;
        mostSeparating.accumulateAndGet(separating.incrementAndGet(), Math::max);
        try { Thread.sleep(separateMillis); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        finally { separating.decrementAndGet(); }
        models.add(model);
        separated.add(model + "|" + audio.sampleRate() + "|" + audio.left().length);
        List<Audio> stems = new ArrayList<>();
        for (int s = 0; s < stemNames.size(); s++) {
            float k = (s + 1) / 4f;
            float[] l = audio.left().clone(), r = audio.right().clone();
            for (int i = 0; i < l.length; i++) { l[i] *= k; r[i] *= k; }
            stems.add(new Audio(l, r, audio.sampleRate()));
        }
        return Stems.of(stemNames, stems);
    }

    /** What song was asked: the model and its checked request. */
    final List<String> sung = new CopyOnWriteArrayList<>();
    /** Thrown by song, or null for none: a pool that won't load the model, or won't load it now. */
    volatile RuntimeException songFailure;
    /** Songs being made now, the most at once, and how long each takes. */
    final java.util.concurrent.atomic.AtomicInteger singing = new java.util.concurrent.atomic.AtomicInteger(), mostSinging = new java.util.concurrent.atomic.AtomicInteger();
    volatile long songMillis;
    /** Counted down as a song starts being made; a song waits for songHeld, when it is set, before it is done. */
    final CountDownLatch songStarted = new CountDownLatch(1);
    volatile CountDownLatch songHeld;
    /** Thrown by checkSong, or null for none: a request the song engine refuses. */
    volatile RuntimeException songRefusal;

    /**
     * The lookup's refusals as song's (ProviderEngines.song runs this first): "missing" names nothing; "qwen3-4b" is a
     * chat model, a 400 on model as the lookup refuses one. Then songRefusal, if set.
     */
    @Override public void checkSong(String model, Songs.Request r) {
        if (model.equals("missing")) throw ApiError.noSuchModel("no model missing");
        if (model.equals("qwen3-4b")) throw ApiError.badRequest("qwen3-4b isn't a song model (it is for chat)", "model");
        if (songRefusal != null) throw songRefusal;
    }

    /**
     * A song at 48 kHz, as the engines make them, of the request's seconds: its left side ramps up and its right down,
     * so a test can tell them apart. Refused first as checkSong refuses it.
     */
    @Override public Audio song(String model, Songs.Request r) {
        checkSong(model, r);
        if (songFailure != null) throw songFailure;
        mostSinging.accumulateAndGet(singing.incrementAndGet(), Math::max);
        songStarted.countDown();
        try {
            Thread.sleep(songMillis);
            CountDownLatch held = songHeld;
            if (held != null) held.await();
        }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        finally { singing.decrementAndGet(); }
        models.add(model);
        sung.add(model + "|" + r);
        int n = r.seconds() * 48_000;
        float[] l = new float[n], right = new float[n];
        for (int i = 0; i < n; i++) { l[i] = (float) i / n; right[i] = 1 - (float) i / n; }
        return new Audio(l, right, 48_000);
    }

    /**
     * flux2-klein's state in the listing: a test sets it to show a load. Its sizes aren't known (as for a model not
     * wholly on disk), qwen3-4b's are: 2500 bytes of the budget, 2300 on disk; and it is loaded with a context of 8192
     * tokens, of the 32768 it was trained for.
     */
    volatile State kleinState = State.NOT_LOADED;

    /** What {@link #devices} gives, or null to fail as a server whose engine library can't be loaded does. */
    volatile List<org.fornax4j.llama.Devices.Device> devices = List.of(new org.fornax4j.llama.Devices.Device(
            "CPU", "Test CPU", "CPU", org.fornax4j.llama.Devices.Type.CPU, java.util.Optional.empty(), 64_000_000_000L, 32_000_000_000L));

    @Override public List<org.fornax4j.llama.Devices.Device> devices() {
        if (devices == null) throw new IllegalStateException("the engine library can't be loaded: test");
        return devices;
    }

    @Override public List<Listed> models() {
        return List.of(new Listed("qwen3-4b", "chat", State.LOADED, new ModelFacts(null, 32768, "Qwen3 4B"), List.of("chat"), 2500, 2500,
                        2300, false, 8192, List.of(), "gpu"),
                new Listed("flux2-klein", "image", kleinState, ModelFacts.NONE, List.of("image"), 0, -1, -1, false));
    }

    /** Told after each of {@link #manage}'s loads and unloads, as a pool tells its listener: the server's. */
    volatile Runnable loadsChanged = () -> {};

    @Override public void onLoadsChanged(Runnable listener) { loadsChanged = listener; }

    /** What the model routes asked: "PIN qwen3-4b", or "LOAD qwen3-4b 16384" with a context size. */
    final List<String> managed = new CopyOnWriteArrayList<>();

    /**
     * Records it; the model is listed loaded, with the size asked for if any, and pinned if it was pinned. "missing"
     * names nothing.
     */
    @Override public Listed manage(String model, LocalProvider.Action action, int contextLength) {
        if (model.equals("missing")) throw ApiError.noSuchModel("no model missing");
        managed.add(action + " " + model + (contextLength > 0 ? " " + contextLength : ""));
        loadsChanged.run();   // as a pool tells of a load or an unload
        return new Listed(model, "chat", State.LOADED, ModelFacts.NONE, List.of("chat"), 2500, 2500, 2300,
                action == LocalProvider.Action.PIN, contextLength > 0 ? contextLength : 8192);
    }

    /** What the estimate route asked: "qwen3-4b [8192, 32768]". */
    final List<String> estimated = new CopyOnWriteArrayList<>();

    /**
     * Records it; each size takes 1000 bytes a token, of a 10 MB budget whose pin cap is 5 MB, 1 MB of it pinned, the
     * trained window 32768 tokens. "missing" names nothing.
     */
    @Override public List<org.fornax4j.api.ContextEstimate> estimate(String model, List<Integer> contextLengths) {
        if (model.equals("missing")) throw ApiError.noSuchModel("no model missing");
        estimated.add(model + " " + contextLengths);
        long budget = 10_000_000;
        return contextLengths.stream().map(n -> {
            long bytes = 1000L * n;
            var why = n > 32768 ? org.fornax4j.api.ContextEstimate.Reason.CONTEXT_TOO_LARGE
                    : bytes > budget ? org.fornax4j.api.ContextEstimate.Reason.INSUFFICIENT_MEMORY : null;
            long cap = 5_000_000, pinned = 1_000_000;
            var pinWhy = why == org.fornax4j.api.ContextEstimate.Reason.CONTEXT_TOO_LARGE ? why
                    : pinned + bytes > cap ? org.fornax4j.api.ContextEstimate.Reason.PIN_CAP_EXCEEDED : why;
            return new org.fornax4j.api.ContextEstimate(n, bytes, why == null, budget, budget, why,
                    pinWhy == null, pinWhy, cap, pinned);
        }).toList();
    }

    /** What the download routes asked: "DOWNLOAD x" or "CANCEL x". */
    final List<String> downloads = new CopyOnWriteArrayList<>();
    /** What the next download throws, if anything. */
    volatile RuntimeException downloadFails;

    /**
     * Records it: "qwen3-4b", listed, is on disk (a 200); any other starts, listed as downloading 40 of 100 bytes;
     * "missing" names nothing.
     */
    @Override public Download download(String model) {
        if (model.equals("missing")) throw ApiError.noSuchModel("no model missing");
        RuntimeException fails = downloadFails;
        if (fails != null) throw fails;
        downloads.add("DOWNLOAD " + model);
        if (model.equals("qwen3-4b")) return new Download(models().getFirst(), false);
        return new Download(new Listed(model, "chat", State.downloading(0.4, 40, 100), ModelFacts.NONE, List.of("chat"), 0, -1, -1,
                false), true);
    }

    @Override public Listed cancelDownload(String model) {
        downloads.add("CANCEL " + model);
        return new Listed(model, "chat", State.NOT_LOADED, ModelFacts.NONE, List.of("chat"), 0, -1, -1, false);
    }

    /** What the import route asked: "IMPORT x /the/path". */
    final List<String> imports = new CopyOnWriteArrayList<>();
    /** What the next import finds, and what it throws, if anything. */
    volatile org.fornax4j.api.ModelImport.Outcome importFinds = org.fornax4j.api.ModelImport.Outcome.WRITTEN;
    volatile RuntimeException importFails;

    /**
     * Records it; the model is listed not loaded, with what {@link #importFinds} says. "missing" names nothing; a file
     * that isn't one is a 400 {@code invalid_path}, as the runtime's import refuses it once its gate has decided.
     */
    @Override public Imported importModel(String model, java.nio.file.Path file) {
        if (model.equals("missing")) throw new ApiError(400, "invalid_request_error", "missing isn't pinned", null, NOT_IMPORTABLE);
        try { org.fornax4j.hub.FornaxHub.requireImportable(file); }
        catch (org.fornax4j.hub.FornaxHub.ImportPathException e) {
            throw new ApiError(400, "invalid_request_error", e.getMessage(), "path", FornaxServer.INVALID_PATH);
        }
        RuntimeException fails = importFails;
        if (fails != null) throw fails;
        imports.add("IMPORT " + model + " " + file);
        return new Imported(new Listed(model, "embedding", State.NOT_LOADED, ModelFacts.NONE, List.of("embedding"), 0, 25_000_000,
                25_000_000, false), importFinds, model + ": " + importFinds.name().toLowerCase(java.util.Locale.ROOT));
    }

    @Override public boolean pinned(String model) { return false; }

    @Override public boolean loaded(String model) { return false; }

    @Override public String canonical(String model) { return model; }

    @Override public String defaultModel(Capability use) {
        return switch (use) {
            case CHAT -> "qwen3-4b";
            case EMBEDDING -> "qwen3-embedding-0.6b";
            case RERANK -> "qwen3-reranker-0.6b";
            case SPEECH -> "kokoro";
            case TRANSCRIPTION -> "whisper-base.en";
            default -> null;
        };
    }

    /** The in-process providers a plugin's Fornax runs on: none unless a test sets them. */
    volatile List<LocalProvider> providers = List.of();
    /** Told as the engines close (a plugin test's events), or null. */
    volatile List<String> closeEvents;

    @Override public List<LocalProvider> providers() { return providers; }

    @Override public void close() {
        if (closeEvents != null) closeEvents.add("engines closed");
        closed = true;
        if (closeFails != null) throw closeFails;
    }
}
