package org.fornax4j.server;

import org.fornax4j.Audio;
import org.fornax4j.InProcessProvider;
import org.fornax4j.LocalModels;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Capability;
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Detections;
import org.fornax4j.api.Embeddings;
import org.fornax4j.api.Image;
import org.fornax4j.api.ImageMaker;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.Model;
import org.fornax4j.api.Speaker;
import org.fornax4j.api.Speech;
import org.fornax4j.api.Video;
import org.fornax4j.api.VideoMaker;
import org.fornax4j.api.VideoProgress;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.demucs.Stems;
import org.fornax4j.demucs.internal.Separations;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.internal.JsonChat;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Songs;
import org.fornax4j.internal.Stopper;
import org.fornax4j.onnx.internal.ObjectDetections;
import org.fornax4j.sd.VideoGeneration;
import org.fornax4j.sd.internal.ImageEdits;
import org.fornax4j.whisper.Transcript;
import org.fornax4j.whisper.internal.Transcripts;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * One provider for chat, embeddings, images, speech and transcription, as fornax-llama's, fornax-sd's, fornax-tts's
 * and fornax-whisper's are four: an engine that loads nothing, and that blocks, when asked to, until close() or the
 * request's Stopper stops it. No native library.
 */
final class Fake extends InProcessProvider implements Transcripts, JsonChat, Separations, Songs, ImageEdits,
        ObjectDetections {
    static final String REPLY = "{\"message\": {\"role\": \"assistant\", \"content\": \"Hi.\"}, \"finish_reason\": \"stop\"}";
    final List<String> loaded = new CopyOnWriteArrayList<>();
    final CountDownLatch started = new CountDownLatch(1);
    volatile boolean block;
    /** Thrown by the engine, or null. */
    volatile RuntimeException failure;
    /** Thrown by check, or null. */
    volatile RuntimeException refusal;
    /** Thrown by load (once past {@link #loadGate}), or null. */
    volatile RuntimeException loadFailure;
    /** Thrown by load, as a native library's {@link UnsatisfiedLinkError} is, or null. */
    volatile Error loadError;
    /** Thrown by an engine's close, or null. */
    volatile RuntimeException closeFailure;
    /** Thrown by an engine's close, as a native library's {@link Error} is, or null. */
    volatile Error closeError;
    /** Held by load until it counts down (at most 10 seconds), with {@link #loadStarted} counted down; or null. */
    volatile CountDownLatch loadGate;
    volatile CountDownLatch loadStarted = new CountDownLatch(1);
    /** Thrown by checkTools, or null. */
    volatile RuntimeException toolsRefusal;
    /** Thrown by checkTools given the request, or null; and the request it was given last. */
    volatile RuntimeException requestRefusal;
    volatile String checkedRequest;
    /** What loading a model takes besides its files, in the pool's budget: none unless a test says. */
    volatile java.util.function.ToLongFunction<Found> extra = f -> 0;
    /**
     * What a chat model's KV cache takes besides that, for a load with a context of a known size, as llama.cpp's
     * provider counts it whatever the size came from: none unless a test says.
     */
    volatile java.util.function.ToLongBiFunction<Found, LocalRuntime.Context> kv = (f, c) -> 0;
    /** The context each load was given, by pool key, in order: "CHAT:qwen3-0.6b@4096". */
    final List<String> contexts = new CopyOnWriteArrayList<>();
    /** What a GGUF's template can do, standing in for llama.cpp's reading of it: none unless a test says. */
    volatile java.util.function.Function<Path, Set<Capability>> template = gguf -> Set.of();
    /** A speech model's voices, standing in for those its files say: none unless a test says. */
    volatile java.util.function.Function<Found, List<org.fornax4j.api.Voice>> voices = f -> List.of();

    @Override protected List<org.fornax4j.api.Voice> voices(Found f) { return voices.apply(f); }

    /** What it runs unless a test says: every use a route here runs. */
    static final Set<Capability> CAPABILITIES = Set.copyOf(EnumSet.of(Capability.CHAT, Capability.EMBEDDING,
            Capability.RERANK, Capability.IMAGE, Capability.IMAGE_EDIT, Capability.SPEECH, Capability.TRANSCRIPTION,
            Capability.STEMS, Capability.SONG, Capability.VIDEO, Capability.DETECTION));

    Fake(Shared shared) { this(shared, CAPABILITIES); }

    Fake(Shared shared, Set<Capability> capabilities) { super(shared, capabilities); }

    /** The engines loaded, in order: a test marks one failed, as an engine whose computation failed part-way is. */
    final List<Engine> engines = new CopyOnWriteArrayList<>();

    final class Engine implements org.fornax4j.FailableModel {
        volatile boolean stopped;
        /** Failed part-way: the pool lends it no more, and loads the model again. */
        volatile boolean broken;

        @Override public boolean failed() { return broken; }

        @Override public void close() {
            if (closeFailure != null) throw closeFailure;
            if (closeError != null) throw closeError;
        }
    }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    /**
     * Told of each load as it begins, with the options its engine's worker would start with ({@link #workerOptions}): a
     * test's, to do there what an engine does as it loads.
     */
    volatile java.util.function.BiConsumer<Found, org.fornax4j.Worker.Options> loading = (f, worker) -> {};

    @Override protected AutoCloseable load(Found f) {
        loading.accept(f, workerOptions());
        CountDownLatch gate = loadGate;
        if (gate != null) {
            loadStarted.countDown();
            try { gate.await(10, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (loadFailure != null) throw loadFailure;   // after the gate: a load that fails once others wait on it
        if (loadError != null) throw loadError;
        loaded.add(f.key());
        Engine engine = new Engine();
        engines.add(engine);
        return engine;
    }

    @Override protected void stop(AutoCloseable model) { ((Engine) model).stopped = true; }

    @Override protected long extraBytes(Found f) { return extra.applyAsLong(f); }

    @Override protected long extraBytes(Found f, LocalRuntime.Context c) {
        return extra.applyAsLong(f) + (f.use() == Capability.CHAT && c.size() > 0 ? kv.applyAsLong(f, c) : 0);
    }

    /** Whether a chat model takes a context size, as llama.cpp's does (and jitllm's doesn't). */
    volatile boolean chatTakesASize = true;

    /** As llama.cpp's: a chat model takes a context size of the caller's choosing, unless told otherwise. */
    @Override protected boolean takesContextSize(Found f) { return chatTakesASize && f.use() == Capability.CHAT; }

    @Override protected AutoCloseable load(Found f, LocalRuntime.Context c) {
        AutoCloseable m = load(f);
        contexts.add(f.key() + "@" + c.size());
        return m;
    }

    <T> T run(Engine e, T result) {
        started.countDown();
        while (block && !e.stopped) LockSupport.parkNanos(1_000_000);
        if (failure != null) throw failure;
        return result;
    }

    /**
     * " Hi.", in the language asked for, as Whisper says it: one segment of one word, its times ones a double holds
     * only nearly and its text with whisper's space before it, so that a server's verbose_json and its client have to
     * carry them as they are.
     */
    Transcript hi(Engine e, String language) {
        return run(e, new Transcript(" Hi.", language, List.of(
                new Transcript.Segment(0.1, 0.7, " Hi.", List.of(new Transcript.Word(0.1, 0.7, " Hi.", 0.9f))))));
    }

    /** The transcripts begun: none for a request stopped before it began. */
    final java.util.concurrent.atomic.AtomicInteger transcripts = new java.util.concurrent.atomic.AtomicInteger();

    /** {@link #hi}, off the caller's thread as fornax-whisper's provider runs it ({@link #heardAsync}). */
    @Override public CompletableFuture<Transcript> transcriptAsync(String model, Audio audio, String language,
            String prompt, Consumer<org.fornax4j.api.Progress> progress) {
        return heardAsync(model, audio.seconds(), progress, e -> hi(e, language));
    }

    /**
     * What {@code work} hears on the model, off the caller's thread as the engines' providers run a transcription:
     * {@code seconds} of audio, half of it told heard before the engine runs and the whole after, as whisper's
     * percent and Qwen3-ASR's pieces are ({@code AudioProgress}); cancelling stops the engine.
     */
    <R> CompletableFuture<R> heardAsync(String model, double seconds, Consumer<org.fornax4j.api.Progress> progress,
            java.util.function.Function<Engine, R> work) {
        var told = new org.fornax4j.internal.AudioProgress(seconds, progress);
        return callAsyncStopping(model, Capability.TRANSCRIPTION, told, (Engine e, CompletableFuture<R> out) -> {
            transcripts.incrementAndGet();
            told.heard(0.5);
            R r = work.apply(e);
            told.heardAll(out);
            return r;
        }, (r, timing) -> r);
    }

    /** Two stems, "a" the input and "b" silence, at its rate and length; empty audio refused as stems.cpp's model does. */
    @Override public Stems stems(String model, Audio audio) {
        return call(model, Capability.STEMS, (Engine e) -> {
            if (audio.left().length == 0) throw new IllegalArgumentException("no audio to separate");
            int n = audio.left().length;
            return run(e, Stems.of(List.of("a", "b"), List.of(audio, new Audio(new float[n], new float[n], audio.sampleRate()))));
        });
    }

    /** A second of silence but its first sample, the request's seed in hundredths (within a WAV's range for a small seed). */
    @Override public Audio song(String model, Songs.Request r) {
        return call(model, Capability.SONG, (Engine e) -> {
            sung.add(r);
            float[] l = new float[48000];
            l[0] = r.seed() / 100f;
            return run(e, Audio.ofMono(l, 48000));
        });
    }

    /** The video requests a clip was made for, as the engine is given them, in order. */
    final List<VideoRequest> filmed = new CopyOnWriteArrayList<>();
    /** How many clips were asked of a handle's {@code videoAsync}, before any is filmed. */
    final java.util.concurrent.atomic.AtomicInteger videoAsked = new java.util.concurrent.atomic.AtomicInteger();
    /**
     * Where set, a clip waits after its first step until this counts down, or it is stopped: for a test to catch it
     * mid-run. Counted down by nothing here.
     */
    volatile CountDownLatch videoHold;
    /** Counted down at each clip's first step. */
    volatile CountDownLatch videoStepped = new CountDownLatch(1);
    /** Counted down when a clip finds itself stopped (cancelled, or its engine stopped) between steps. */
    final CountDownLatch videoStopped = new CountDownLatch(1);
    /** Thrown by a clip after its first step, or null. */
    volatile RuntimeException videoFailure;

    /** An mp4's first box, {@code ftyp}, as fornax-api's client checks a clip for one: then the clip's seed. */
    static byte[] mp4(long seed) {
        var b = java.nio.ByteBuffer.allocate(20).putInt(12).put("ftypisom".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return b.putLong(seed).array();
    }

    /**
     * A stand-in for fornax-sd's clip: two steps a stage, in the set's recipe's stages (two for the distilled set),
     * told as {@code progress}, stopping between steps when {@code out} is cancelled or the engine stopped; then the
     * clip at the recipe's size ({@link VideoGeneration#clipSide}), its mp4 {@link #mp4} of its seed.
     */
    Video film(String model, Engine e, VideoRequest r, java.util.function.Consumer<VideoProgress> progress,
               CompletableFuture<Video> out) {
        filmed.add(r);
        boolean twoStage = VideoGeneration.defaults(ModelCatalog.require(model)).twoStage();
        int stages = twoStage ? 2 : 1, steps = 2;
        for (int stage = 1; stage <= stages; stage++)
            for (int step = 1; step <= steps; step++) {
                stopped(e, out);
                progress.accept(new VideoProgress(VideoProgress.Phase.GENERATING, 0, step, steps, stage, stages,
                        ((stage - 1) * steps + step) / (double) (stages * steps),
                        java.time.Duration.ofSeconds(10L * (stages * steps - (stage - 1) * steps - step))));
                videoStepped.countDown();
                if (videoFailure != null) throw videoFailure;
                CountDownLatch hold = videoHold;
                while (hold != null && hold.getCount() > 0) {
                    stopped(e, out);
                    LockSupport.parkNanos(1_000_000);
                }
            }
        stopped(e, out);
        progress.accept(new VideoProgress(VideoProgress.Phase.ENCODING, 0, steps, steps, stages, stages, 1));
        long seed = r.seed() != null ? r.seed() : 0;
        return new Video(mp4(seed), VideoGeneration.clipSide(r.width(), twoStage),
                VideoGeneration.clipSide(r.height(), twoStage), r.frames(), r.fps(), r.seconds(), seed, r.audio());
    }

    private void stopped(Engine e, CompletableFuture<Video> out) {
        if (e.stopped || out != null && out.isCancelled()) {
            videoStopped.countDown();
            throw new java.util.concurrent.CancellationException("the clip was stopped");
        }
    }

    /** What edit was asked: "model|the number of images|their sizes". */
    final List<String> edited = new CopyOnWriteArrayList<>();
    /** The requests edit was given, as the engine is: the size, n, steps, guidance and seed asked for. */
    final List<ImageRequest> editRequests = new CopyOnWriteArrayList<>();
    /** The requests an image handle's generate was given. */
    final List<ImageRequest> generated = new CopyOnWriteArrayList<>();
    /** What a draw or an edit throws on the engine's thread, if a test sets it: none, by default. */
    volatile RuntimeException drawFailure;
    /** The requests song was given, as the engine is. */
    final List<Songs.Request> sung = new CopyOnWriteArrayList<>();
    /** Why detection can't run, as ONNX Runtime's library missing is told: null, it can, unless a test says. */
    volatile String unavailable;
    /** What detect was asked: "model|labels". */
    final List<String> looked = new CopyOnWriteArrayList<>();

    @Override public String unavailable() { return unavailable; }

    /**
     * As fornax-onnx's, by the set's family ({@code Florence2.isFlorence2}): Grounding DINO's needs labels; Florence-2's
     * takes none, nor a threshold or an overlap; each refusal begins with its field, as the provider's do.
     */
    @Override public void check(String model, DetectRequest request) {
        var set = ModelCatalog.byName(model).orElse(null);
        if (set == null) return;
        if (org.fornax4j.onnx.vision.Florence2.isFlorence2(set)) {
            if (!request.labels().isEmpty()) throw new IllegalArgumentException("labels aren't taken by " + set.title());
            if (request.threshold() != null) throw new IllegalArgumentException("threshold isn't taken by " + set.title());
            if (request.nmsIou() != null) throw new IllegalArgumentException("nms_iou isn't taken by " + set.title());
        } else if (request.labels().isEmpty()) throw new IllegalArgumentException("labels is required by " + set.title());
    }

    /**
     * As fornax-onnx's: the request checked first, as a server checks it and then for the model; then a box of the
     * whole image for each label, the first scoring 0.9 and each after a tenth less, so best first; with no labels,
     * the model's own ({@link #NAMED}) unscored, as Florence-2 names its finds, the first {@code maxDetections}. The
     * image's size is read as the engine reads it, and refused in its words where it doesn't decode; a label with a
     * '.' is refused once the model is loaded, as Grounding DINO's tokenizer refuses it.
     */
    @Override public Detections detect(String model, DetectRequest request, LoadListener loads) {
        Requests.detect(request);
        check(model, request);
        java.awt.image.BufferedImage image;
        try { image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(request.image())); }
        catch (java.io.IOException e) { image = null; }
        if (image == null) throw new org.fornax4j.onnx.vision.Rgb.Refused("the image can't be read");
        int w = image.getWidth(), h = image.getHeight();
        return call(model, Capability.DETECTION, loads, (Engine e) -> {
            if (request.labels().stream().anyMatch(l -> l.contains(".")))
                throw new IllegalArgumentException("a label is empty or has a '.'");
            looked.add(model + "|" + String.join(",", request.labels()));
            List<Detections.Detection> found = new java.util.ArrayList<>();
            for (int i = 0; i < request.labels().size(); i++)
                found.add(new Detections.Detection(request.labels().get(i), (9 - i) / 10f, 0, 0, w, h));
            if (request.labels().isEmpty())
                NAMED.stream().limit(request.maxDetections() == null ? NAMED.size() : request.maxDetections())
                        .forEach(l -> found.add(new Detections.Detection(l, null, 0, 0, w, h)));
            return run(e, new Detections(w, h, found));
        });
    }

    /** What the fake finds with no labels, in its order: as Florence-2 names what it finds. */
    static final List<String> NAMED = List.of("car", "person");

    /** What a transcriber's handle heard: "model|samples|rate|language". */
    final List<String> heard = new CopyOnWriteArrayList<>();

    /** A 1x1 PNG: what an edit makes, a PNG as fornax-api's client reads it from a server. */
    static final byte[] PNG = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGNgAAAAAgABSK+kcQAAAABJRU5ErkJggg==");

    /** The n images asked for, each a 1x1 PNG ({@link #PNG}). */
    @Override public List<Image> edit(String model, ImageRequest request, List<java.awt.image.BufferedImage> images) {
        return call(model, Capability.IMAGE, (Engine e) -> {
            editRequests.add(request);
            if (drawFailure != null) throw drawFailure;
            edited.add(model + "|" + images.size() + "|" + String.join(",", images.stream()
                    .map(i -> i.getWidth() + "x" + i.getHeight()).toList()));
            return run(e, java.util.Collections.nCopies(request.n(), new Image(PNG, 1, 1)));
        });
    }

    /** {@link #edit(String, ImageRequest, List)}, off the calling thread, telling {@code progress} "Step 1 of 1" once drawn. */
    @Override public CompletableFuture<List<Image>> editAsync(String model, ImageRequest request,
            List<java.awt.image.BufferedImage> images, java.util.function.Consumer<org.fornax4j.api.Progress> progress) {
        return CompletableFuture.supplyAsync(() -> {
            List<Image> drawn = edit(model, request, images);
            progress.accept(new org.fornax4j.api.Progress(1, 1, "Step 1 of 1"));
            return drawn;
        });
    }

    @Override public void check(Found f, boolean images) { if (refusal != null) throw refusal; }

    @Override public void checkTools(Found f) { if (toolsRefusal != null) throw toolsRefusal; }

    @Override public void checkTools(Found f, String requestJson) {
        checkTools(f);
        checkedRequest = requestJson;
        if (requestRefusal != null) throw requestRefusal;
    }

    @Override public Set<Capability> templateTraits(Path gguf) { return template.apply(gguf); }

    /** As llama.cpp's: a catalogue chat model has what the catalogue declares. */
    @Override public boolean readsTemplates() { return true; }

    /** The chats begun: none for one given up before it was run. */
    final java.util.concurrent.atomic.AtomicInteger chats = new java.util.concurrent.atomic.AtomicInteger();
    /** The requests a chat model takes at once, its slots in the pool, as llama.cpp's with --parallel: 1 unless a test says. */
    volatile int chatSlots = 1;

    @Override protected int slots(Found f) { return f.use() == Capability.CHAT ? chatSlots : 1; }

    /** Run by a chat once its content is given, on the chat's thread, before it ends: nothing unless a test says. */
    volatile Runnable midChat = () -> {};

    /** As llama.cpp's: given up while it waits for its model or the GPU once {@code stop} is asked to stop. */
    @Override public String chatJson(String model, String requestJson, Consumer<String> onContent, Stopper stop,
            LoadListener loads) {
        return call(model, Capability.CHAT, loads, stop, (Engine e) -> stop.during(() -> e.stopped = true, () -> {
            chats.incrementAndGet();
            if (onContent != null) onContent.accept("Hi.");
            midChat.run();
            return run(e, REPLY);
        }));
    }

    @Override public Embeddings embed(String model, List<String> texts) {
        return call(model, Capability.EMBEDDING, (Engine e) -> run(e, new Embeddings(new float[texts.size()][1], 3)));
    }

    /**
     * Each document scores its index over 10, given last first; each pair takes the query's and the document's length
     * in tokens, and 5 for the template around them.
     */
    @Override public Ranking rerank(String model, String query, List<String> documents) {
        List<org.fornax4j.Scored> scores = new java.util.ArrayList<>();
        int tokens = 0;
        for (int i = documents.size() - 1; i >= 0; i--) {
            scores.add(new org.fornax4j.Scored(i, i / 10f));
            tokens += query.length() + documents.get(i).length() + 5;
        }
        int counted = tokens;
        return call(model, Capability.RERANK, (Engine e) -> run(e, new Ranking(scores, counted)));
    }

    /**
     * A model as fornax-api's interfaces, through the provider's own calls as the engines' handles go through theirs:
     * its reranking, edits, songs, stems and detections by the internal interfaces' fornax-api defaults, which the engines'
     * handles call too.
     */
    final class Handle extends InProcessProvider.Handle implements ImageMaker, Speaker,
            org.fornax4j.api.Reranker, org.fornax4j.api.ImageEditor,
            org.fornax4j.api.SongMaker, org.fornax4j.api.StemSeparator,
            org.fornax4j.api.Transcriber, VideoMaker, org.fornax4j.api.Detector {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        @Override public Detections detect(DetectRequest request) {
            need(Capability.DETECTION);
            return Fake.this.detect(id(), request);
        }

        @Override public Video video(VideoRequest request) {
            need(Capability.VIDEO);
            Requests.video(request);
            return call(id(), Capability.VIDEO, (Engine e) -> film(id(), e, request, p -> {}, null));
        }

        /** As fornax-sd's: checked first, then the clip off the caller's thread, its load told as LOADING, with its report. */
        @Override public CompletableFuture<Video> videoAsync(VideoRequest request,
                java.util.function.Consumer<VideoProgress> progress) {
            need(Capability.VIDEO);
            Requests.video(request);
            videoAsked.incrementAndGet();
            LoadListener loads = LoadListener.reporting(report -> progress.accept(new VideoProgress(
                    VideoProgress.Phase.LOADING, 0, 0, 0, 1, 1, 0, null, report)), took -> {});
            return callAsync(id(), Capability.VIDEO, loads,
                    (Engine e, CompletableFuture<Video> out) -> film(id(), e, request, progress, out));
        }

        /**
         * A Qwen3-ASR or LFM3-Audio set's "Hi.", with no language, as fornax-llama's handle gives it (the model
         * doesn't say what it heard): what it was given in {@link #heard}, the language asked for included. Any other model's is its {@link #hi} as fornax-whisper's handle
         * gives it, words and all ({@link Transcripts#transcription}).
         */
        @Override public org.fornax4j.api.Transcription transcribe(float[] samples, int sampleRate,
                String language) {
            need(Capability.TRANSCRIPTION);
            if (!ModelCatalog.byName(id()).map(LocalModels::textOnly).orElse(false))
                return Transcripts.transcription(call(id(), Capability.TRANSCRIPTION, (Engine e) -> hi(e, language)));
            return call(id(), Capability.TRANSCRIPTION, (Engine e) -> {
                heard.add(id() + "|" + samples.length + "|" + sampleRate + "|" + language);
                return run(e, new org.fornax4j.api.Transcription("Hi.", null));
            });
        }

        /**
         * {@link #transcribe}, off the caller's thread as the engines' handles run it ({@link #heardAsync}). The
         * server runs text-only sets through this.
         */
        @Override public CompletableFuture<org.fornax4j.api.Transcription> transcribeAsync(float[] samples,
                int sampleRate, String language, Consumer<org.fornax4j.api.Progress> progress) {
            need(Capability.TRANSCRIPTION);
            double seconds = (double) samples.length / sampleRate;
            if (!ModelCatalog.byName(id()).map(LocalModels::textOnly).orElse(false))
                return heardAsync(id(), seconds, progress, e -> Transcripts.transcription(hi(e, language)));
            return heardAsync(id(), seconds, progress, e -> {
                heard.add(id() + "|" + samples.length + "|" + sampleRate + "|" + language);
                return run(e, new org.fornax4j.api.Transcription("Hi.", null));
            });
        }

        @Override public org.fornax4j.api.Ranking rerank(String query, List<String> documents) {
            need(Capability.RERANK);
            return ranking(id(), query, documents);
        }

        @Override public List<Image> edit(org.fornax4j.api.ImageEditRequest request) {
            need(Capability.IMAGE_EDIT);
            return Fake.this.edit(id(), request);
        }

        @Override public CompletableFuture<List<Image>> editAsync(
                org.fornax4j.api.ImageEditRequest request,
                java.util.function.Consumer<org.fornax4j.api.Progress> progress) {
            throw new UnsupportedOperationException("the server edits through ImageEdits");
        }

        @Override public org.fornax4j.api.Song song(org.fornax4j.api.SongRequest request) {
            need(Capability.SONG);
            return Fake.this.song(id(), request);
        }

        @Override public CompletableFuture<org.fornax4j.api.Song> songAsync(
                org.fornax4j.api.SongRequest request) {
            throw new UnsupportedOperationException("the server makes songs on its own thread");
        }

        @Override public org.fornax4j.api.Stems separate(org.fornax4j.api.Track song) {
            need(Capability.STEMS);
            return stems(id(), song);
        }

        @Override public List<Image> generate(ImageRequest request) {
            need(Capability.IMAGE);
            return call(id(), Capability.IMAGE, (Engine e) -> {
                generated.add(request);
                if (drawFailure != null) throw drawFailure;
                return run(e, List.of(new Image(new byte[] {1}, 1, 1)));
            });
        }

        /**
         * {@link #generate}, off the calling thread, telling {@code progress} "Step 1 of 1" once drawn: never before
         * the lease, which refuses a model not loaded as the provider's does, before anything is told.
         */
        @Override public CompletableFuture<List<Image>> generateAsync(ImageRequest request,
                java.util.function.Consumer<org.fornax4j.api.Progress> progress) {
            return CompletableFuture.supplyAsync(() -> {
                List<Image> drawn = generate(request);
                progress.accept(new org.fornax4j.api.Progress(1, 1, "Step 1 of 1"));
                return drawn;
            });
        }

        @Override public Speech speak(String text, String voice, float speed) {
            need(Capability.SPEECH);
            return call(id(), Capability.SPEECH, (Engine e) -> {
                if ("nobody".equals(voice)) throw new IllegalArgumentException("kokoro has no voice nobody");
                return run(e, new Speech(new float[1], 24000));
            });
        }
    }
}
