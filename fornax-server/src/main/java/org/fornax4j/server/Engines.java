package org.fornax4j.server;

import org.fornax4j.hub.ModelFacts;
import org.fornax4j.Audio;
import org.fornax4j.ModelPool;
import org.fornax4j.api.CallTiming;
import org.fornax4j.api.Capability;
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Detections;
import org.fornax4j.api.Embeddings;
import org.fornax4j.api.Image;
import org.fornax4j.api.Speech;
import org.fornax4j.api.Video;
import org.fornax4j.api.Progress;
import org.fornax4j.api.VideoProgress;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.api.Voice;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.demucs.Stems;
import org.fornax4j.internal.Songs;
import org.fornax4j.internal.JsonChat;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Stopper;
import org.fornax4j.whisper.Transcript;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/**
 * What the server's routes run, by model name: {@link ProviderEngines} with Fornax's engines and their in-process
 * providers (and one {@code ModelPool}); {@link NoEngines}, with no models at all (a server given stand-ins, which its
 * plugins run on: {@link FornaxServer.Builder#standIn}); or a test's stand-in. A name the engine can't serve is an
 * {@link ApiError}: a 404 for one it doesn't know, a 400 for one of the wrong kind.
 */
interface Engines extends AutoCloseable {

    /**
     * One served model, for {@code GET /v1/models}. Its capabilities are what this server does with it.
     * {@code residentBytes} is what it holds of the memory budget while loading or loaded (its pool size: its files,
     * and a language model's KV cache or a song set's working memory), else 0; {@code sizeBytes} what loading it takes
     * of that budget, loaded or not, and {@code diskBytes} its files' bytes, each -1 where not known (a model not
     * wholly on disk: {@code LocalRuntime.sizes}); {@code pinned} whether it is kept loaded until unpinned or unloaded
     * ({@link LocalProvider.Action#PIN}); {@code contextLength} the context it has, in tokens: loaded with, or that a
     * load without a size would give it ({@code LocalRuntime.contexts}), -1 where not known. Its trained window is its
     * {@code facts}'. {@code voices} a speech model's own, as its files say them without loading it
     * ({@code LocalRuntime.voices}): empty where none are known.
     */
    record Listed(String id, String kind, State state, ModelFacts facts, List<String> capabilities, long residentBytes,
                  long sizeBytes, long diskBytes, boolean pinned, int contextLength, List<Voice> voices, String runsOn) {
        public Listed {
            voices = voices == null ? List.of() : List.copyOf(voices);
        }

        /** A model of where it runs not known (not loaded): {@code runs_on} left out. The canonical constructor before it. */
        public Listed(String id, String kind, State state, ModelFacts facts, List<String> capabilities, long residentBytes,
               long sizeBytes, long diskBytes, boolean pinned, int contextLength, List<Voice> voices) {
            this(id, kind, state, facts, capabilities, residentBytes, sizeBytes, diskBytes, pinned, contextLength, voices,
                    null);
        }

        /** A model of no voices known. */
        Listed(String id, String kind, State state, ModelFacts facts, List<String> capabilities, long residentBytes,
               long sizeBytes, long diskBytes, boolean pinned, int contextLength) {
            this(id, kind, state, facts, capabilities, residentBytes, sizeBytes, diskBytes, pinned, contextLength, List.of());
        }

        /** A model of no context known. */
        Listed(String id, String kind, State state, ModelFacts facts, List<String> capabilities, long residentBytes,
               long sizeBytes, long diskBytes, boolean pinned) {
            this(id, kind, state, facts, capabilities, residentBytes, sizeBytes, diskBytes, pinned, -1);
        }

        /** {@code "loaded"} in the listing: kept for the clients that read it, as {@code state} loaded. */
        boolean loaded() { return state.status() == Status.LOADED; }

        /**
         * The same model in another state: a download's, over the pool's. One being downloaded has no sizes or voices,
         * as its files aren't all here yet, whatever its parts on disk would say.
         */
        Listed with(State s) {
            boolean downloading = s.status() == Status.DOWNLOADING;
            return new Listed(id, kind, s, facts, capabilities, residentBytes, downloading ? -1 : sizeBytes,
                    downloading ? -1 : diskBytes, pinned, downloading ? -1 : contextLength,
                    downloading ? List.of() : voices, downloading ? null : runsOn);
        }
    }

    /**
     * Whether a model is loaded now, being loaded (by any client's request, or at startup), being downloaded
     * ({@code POST /v1/models/{id}/download}), or none of these.
     */
    enum Status { LOADED, LOADING, DOWNLOADING, NOT_LOADED }

    /**
     * A model's {@link Status}, and how far its load or download has got (0 to 1) where that is known, else NaN; NaN
     * unless loading or downloading. A download's bytes so far and of all it needs, each -1 where not known (and unless
     * downloading); and why the model's last download failed ({@link Failure}), kept until its next, or until the model
     * is on disk, else null.
     */
    record State(Status status, double progress, long downloadedBytes, long totalBytes, Failure error) {
        static final State LOADED = new State(Status.LOADED, Double.NaN);
        static final State NOT_LOADED = new State(Status.NOT_LOADED, Double.NaN);

        State(Status status, double progress) { this(status, progress, -1, -1, null); }

        static State loading(double progress) { return new State(Status.LOADING, progress); }

        static State downloading(double progress, long downloadedBytes, long totalBytes) {
            return new State(Status.DOWNLOADING, progress, downloadedBytes, totalBytes, null);
        }

        /** This state, saying why the model's last download failed. */
        State failed(Failure why) { return new State(status, progress, downloadedBytes, totalBytes, why); }
    }

    /**
     * Why a download failed: the {@code code} its {@code POST} would have been refused with had it failed before it
     * started ({@link ApiError#download}: {@code insufficient_disk}, {@code checksum_mismatch}, ...), and a message
     * without local paths.
     */
    record Failure(String code, String message) {}

    /** A download asked for ({@link #download}): the model as listed after, and whether it is under way (else on disk). */
    record Download(Listed model, boolean underway) {}

    /**
     * An image request, checked. steps and cfg are null where the request leaves them to the model
     * ({@code ModelCatalog.imageSteps}, {@code imageCfg}); textEncoder where it leaves the model its own text encoder,
     * else the path or reference it names in its place ({@code text_encoder}), checked as a name, not yet looked up;
     * upsample whether the model's prompt upsampler rewrites the prompt first ({@code upsample}).
     */
    record ImageJob(String prompt, int width, int height, Integer steps, Double cfg, long seed, int n, String textEncoder,
                    boolean upsample) {
        /** Not upsampled. */
        ImageJob(String prompt, int width, int height, Integer steps, Double cfg, long seed, int n, String textEncoder) {
            this(prompt, width, height, steps, cfg, seed, n, textEncoder, false);
        }

        /** With the model's own text encoder, not upsampled. */
        ImageJob(String prompt, int width, int height, Integer steps, Double cfg, long seed, int n) {
            this(prompt, width, height, steps, cfg, seed, n, null, false);
        }
    }

    /**
     * An edit request, checked: what to make ({@code image}, its size the first image's unless the request named one),
     * the images to edit, in the order sent (at least one), and the mask, or null for none.
     */
    record EditJob(ImageJob image, List<ImageFile> images, ImageFile mask) {}

    /**
     * The engine's response JSON for {@code requestJson} ({@code LlamaModel.chatJson}'s), with the content streamed to
     * {@code onContent} (null for none) as it is generated. {@code stop} is attached to the request while it runs, and
     * stops only it. {@code loads} is told when the call loads the model, and when it is ready.
     */
    String chat(String model, String requestJson, boolean images, boolean tools, Consumer<String> onContent, Stopper stop,
                LoadListener loads);

    /**
     * Throws as {@link #chat} would for the model's name, before anything is loaded: for a stream's status. {@code images}
     * and {@code tools}: whether the request has images, and tools the model may call (a 400 for a model that can't).
     */
    void checkChat(String model, boolean images, boolean tools);

    /** One embedding per text, normalised, and the tokens they took. */
    Embeddings embed(String model, List<String> texts);

    /**
     * Each document's score against the query, in no particular order (the route sorts them), and the tokens they took
     * where the engine counts them. A model that isn't a reranker is a 400 on {@code model}.
     */
    JsonChat.Ranking rerank(String model, String query, List<String> documents);

    /**
     * The engine's reply to a decide request ({@code Decisions.engineRequest}'s JSON), the model found for chat.
     * {@code images}: whether an input has images. A model the language engine can't decide with (on jitllm, or with
     * slots) is a 400 on {@code model}, and images to a model that takes none a 400 on {@code inputs}, each before
     * anything is downloaded or loaded; a request the engine refuses (a label of more than 64 tokens, a prompt and label
     * past the context), a 400.
     */
    String decide(String model, String requestJson, boolean images);

    /** The images, as PNGs: the bytes the route sends as {@code b64_json}. */
    default List<Image> images(String model, ImageJob job) { return images(model, job, p -> {}, new Stopper()); }

    /**
     * {@link #images(String, ImageJob)}, telling {@code progress} how far it has got, as fornax-api's
     * {@code ImageMaker.generateAsync(request, progress)} tells it; {@code stop} stops the drawing at its next step (a
     * streamed reply's client that has gone), which then ends in a CancellationException.
     */
    List<Image> images(String model, ImageJob job, Consumer<Progress> progress, Stopper stop);

    /**
     * The images the model makes of the job's images, as PNGs: the bytes the route sends as {@code b64_json}. A model
     * that edits nothing is a 400 on {@code model}; more images than it takes, or a file that doesn't decode, a 400 on
     * {@code image}; a mask for a model that takes none, a 400 on {@code mask}: each before anything is loaded.
     */
    default List<Image> edit(String model, EditJob job) { return edit(model, job, p -> {}, new Stopper()); }

    /** {@link #edit(String, EditJob)}, told and stopped as {@link #images(String, ImageJob, Consumer, Stopper)} is. */
    List<Image> edit(String model, EditJob job, Consumer<Progress> progress, Stopper stop);

    /**
     * Throws as {@link #edit} would for the model's name and the job, with nothing downloaded, loaded or decoded: so
     * that an edit refused for its model, its images' count or its mask is a 400 before the route waits its turn.
     */
    void checkEdit(String model, EditJob job);

    /**
     * voice null for the model's own default; speed 0 for its own pace. Mono samples on the 16-bit grid, as a
     * {@code Speaker} gives them, which the route writes back to the 16-bit WAV they came from.
     */
    Speech speak(String model, String text, String voice, float speed);

    /**
     * language null to detect it; prompt null for none. A model that gives text alone ({@link #textOnly}) gives a
     * transcript with no segments and no language, and takes no prompt (the route refuses one); a language only for one
     * whose prompt names it (LFM3-Audio), the route refusing it for Qwen3-ASR and one LFM3-Audio doesn't know.
     */
    default Transcript transcribe(String model, Audio audio, String language, String prompt) {
        return transcribe(model, audio, language, prompt, p -> {}, new Stopper());
    }

    /**
     * {@link #transcribe(String, Audio, String, String)}, telling {@code progress} how far it has got in seconds of the
     * audio heard, as fornax-api's {@code Transcriber.transcribeAsync} tells it; {@code stop} stops the transcription
     * (a streamed reply's client that has gone): Whisper at its next computation step (whisper.cpp's abort callback),
     * Qwen3-ASR and LFM3-Audio in the piece under way, beginning no other. It then ends in a CancellationException.
     */
    Transcript transcribe(String model, Audio audio, String language, String prompt, Consumer<Progress> progress,
                          Stopper stop);

    /**
     * Whether the transcription model gives text alone, with no times (Qwen3-ASR and LFM3-Audio, through
     * llama.cpp; the server takes a language for LFM3-Audio alone), rather than Whisper's segments and words: found as {@link #transcribe} finds it, with nothing
     * downloaded or loaded, and refused as it refuses it.
     */
    boolean textOnly(String model);

    /**
     * The audio split into the model's stems, in the model's order, each stereo at the audio's rate and length. A model
     * that isn't a stem-separation model is a 400 on {@code model}.
     */
    Stems separate(String model, Audio audio);

    /**
     * The song the model makes for the request, as its engine gives it (48 kHz stereo). A model that isn't a song model
     * is a 400 on {@code model}.
     */
    Audio song(String model, Songs.Request request);

    /**
     * Throws as {@link #song} would for the model's name and the request, with nothing downloaded or loaded: so that a
     * request the song engine refuses is a 400 before the route waits its turn to sing.
     */
    void checkSong(String model, Songs.Request request);

    /**
     * A video request, checked ({@link #checkVideo}): the model's id as listed, the request with the seed it is made
     * with (one picked where it named none), the clip's size as the set's recipe makes it (twice the draft's for
     * two-stage), and how many stages the recipe has.
     */
    record VideoJob(String model, VideoRequest request, int width, int height, int stages) {}

    /**
     * Throws as {@link #video} would for the model's name and the request, with nothing downloaded or loaded, so that a
     * clip refused is refused before it is queued: a name that names nothing here a 404; one of another kind, or a cfg
     * scale the set doesn't take, a 400; no ffmpeg to write the mp4 a 400; and, where models load only when told to, a
     * model neither loaded nor loading a 409 ({@link ApiError#notLoaded}); then, where the server has an allowed-models
     * file, the model decided on as the clip's run will be, a 403 for one it doesn't list. The request's own values are the route's to
     * check first ({@code Requests.video}). None but {@link ProviderEngines} makes video.
     */
    default VideoJob checkVideo(String model, VideoRequest request) {
        throw ApiError.badRequest("this server makes no video", "model");
    }

    /** Whether a clip can be made here: a provider that makes them, and an ffmpeg to write their mp4. */
    default boolean makesVideo() { return false; }

    /**
     * What a detection found, by the model's id as listed, and where the call's time went, as the model pool measured
     * it (null where the engine measured none).
     */
    record Detected(String model, Detections detections, CallTiming timing) {}

    /**
     * What the model finds in the request's image, the request checked by the route first ({@code Requests.detect}). A
     * name that names nothing here is a 404; a model that isn't a detector, or a detection where none can run (ONNX
     * Runtime's library not here, {@code onnxruntime_unavailable}), a 400 on {@code model}, and what the model can't use
     * of the request (labels or none, a threshold, an overlap) a 400 on that field, each before anything is downloaded or
     * loaded; an image whose header reads but which doesn't decode, a 400 on {@code image}. None but
     * {@link ProviderEngines} detects.
     */
    default Detected detect(String model, DetectRequest request) {
        throw ApiError.badRequest("this server detects no objects", "model");
    }

    /**
     * {@link #detect}'s refusals of the model, and of what it can't use of the request, with nothing downloaded or
     * loaded: for the route, before it waits for another detection.
     */
    default void checkDetect(String model, DetectRequest request) {
        throw ApiError.badRequest("this server detects no objects", "model");
    }

    /** Whether a detection can run here: a provider that detects, and ONNX Runtime's library loaded for it. */
    default boolean detects() { return false; }

    /**
     * The clip of a job {@link #checkVideo} gave, on the calling thread, {@code progress} told how far it has got.
     * {@code stop} ends it while its set is downloaded for it, or between the engine's steps, after which it waits for the
     * model to be given back, so that the next clip finds it free; either way it throws a
     * {@link java.util.concurrent.CancellationException}.
     */
    default Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
        throw new IllegalStateException("this server makes no video");
    }

    /** The models this server would serve: those it was started with, those loaded or loading, and what is downloaded. */
    List<Listed> models();

    /**
     * The devices models run on, for {@code /health}: {@link org.fornax4j.llama.Devices#list}, or a test's.
     * @throws RuntimeException if they can't be listed (the engine library can't be loaded)
     */
    List<org.fornax4j.llama.Devices.Device> devices();

    /**
     * Who is told after a model loads or is unloaded ({@link org.fornax4j.ModelPool#onChange}), for {@code /health}'s
     * devices to be listed again: on the thread that loaded or unloaded it, so it must not block. Engines without a pool
     * tell nobody.
     */
    default void onLoadsChanged(Runnable listener) {}

    /**
     * Does {@code action} to the model, and gives it as {@link #models} lists it after. Nothing is downloaded. The
     * actions are fornax-api's ({@link LocalProvider.Action}), so a server's model routes and {@code Fornax.load} and
     * the rest in-process name the same four.
     *
     * @throws ApiError a 404 for a name that names nothing here, or a model not on disk (nor, to unload or unpin, in
     *                  memory); a 400 for one the server can't run
     * @throws org.fornax4j.NoRoomException for a load or pin that doesn't fit even with the idle unpinned models
     *                  unloaded, or a pin over the pin cap (a 409)
     */
    default Listed manage(String model, LocalProvider.Action action) { return manage(model, action, 0); }

    /**
     * {@link #manage(String, LocalProvider.Action)}, a load or a pin with a context of {@code contextLength} tokens, or
     * the default for 0 ({@code LocalRuntime.manage}).
     *
     * @throws ApiError as {@link #manage(String, LocalProvider.Action)} throws it; a 400 on {@code context_length} for a
     *                  size past the model's trained window or a model that takes none ({@link ApiError#contextLength});
     *                  a 409 for a size other than the one it is loaded with ({@link ApiError#contextMismatch})
     */
    Listed manage(String model, LocalProvider.Action action, int contextLength);

    /**
     * What loading the model with each context size would take, and whether each would fit now
     * ({@code LocalRuntime.estimate}), in the order asked. Nothing is loaded or downloaded.
     *
     * @throws ApiError a 404 for a name that names nothing here or a model not on disk (but a catalogue language model,
     *                  sized from the catalogue); a 400 on {@code model} for one
     *                  the server can't run or size, and on {@code context_length} for one that takes no size
     */
    List<org.fornax4j.api.ContextEstimate> estimate(String model, List<Integer> contextLengths);

    /**
     * The context, in tokens, a load of the model without a size (and without a saved pin's) would give it, as the
     * listing says a model's ({@link Listed#contextLength}): what {@link SavedPins} weighs a pinned model's against, to
     * remember a size with the pin only where one was chosen for it. -1 where not known, or for a model that has none.
     */
    default int defaultContextLength(String model) { return -1; }

    /**
     * Downloads the model to the cache in the background, or joins its download under way, and gives it as
     * {@link #models} lists it after: downloading, or, when it is on disk already, as it is (nothing is downloaded).
     * Nothing is loaded. A model downloaded so is served after, as one the server was started with is.
     *
     * @throws ApiError a 400 for a path, a URL or a model no route here runs; a 404 for a name that names no model, or
     *                  one the Hub hasn't; a 409 ({@code insufficient_disk}) when the disk hasn't room; else as
     *                  {@link ApiError#download} says
     */
    Download download(String model);

    /**
     * Stops the model's download, if one is under way, and deletes its partial files (those of a download that failed
     * too, forgetting why it failed); gives the model as {@link #models} lists it after, or, where it isn't listed (not on
     * disk), as not loaded. Nothing under way is nothing to stop: as idempotent as the route.
     *
     * @throws ApiError a 400 for a path, which no download fetches, so that no file outside the cache is read to answer;
     *                  and for a model no route here runs, as its download is, so that the answer never lists a model
     *                  {@link #models} leaves out
     */
    Listed cancelDownload(String model);

    /** An import asked for ({@link #importModel}): the model as listed after, what was found, and that in words. */
    record Imported(Listed model, org.fornax4j.api.ModelImport.Outcome outcome, String message) {}

    /**
     * Imports a model file on this machine ({@code file}, absolute, a regular file) into the cache, placed only as the
     * catalogue's bytes for the model ({@code LocalRuntime.importModel}), and gives the model as {@link #models} lists
     * it after, with what the import found. Nothing is loaded. By default, engines that import nothing: a 400.
     *
     * @throws ApiError a 400 for a name the catalogue doesn't pin ({@code model_not_importable}), a file that can't be
     *                  read ({@code invalid_path}) or whose bytes aren't the catalogue's ({@code checksum_mismatch}, on
     *                  {@code path}); a 409 ({@code insufficient_disk}) when the disk hasn't room for a copy; a 500
     *                  ({@code cache_not_writable}) for a cache that can't be written, or a folder in it that is a link
     */
    default Imported importModel(String model, java.nio.file.Path file) {
        throw new ApiError(400, "invalid_request_error", "this server's engines import no models", null, NOT_IMPORTABLE);
    }

    /** The code of an import of a name that names no file the catalogue pins, or engines that import nothing. */
    String NOT_IMPORTABLE = "model_not_importable";

    /** Whether the model is pinned now; false for a name that names nothing. For a model route's error, and the pins saved ({@link SavedPins}). */
    boolean pinned(String model);

    /**
     * Whether the pool holds the model loaded or loading now; false for a name that names nothing. A lookup in the pool
     * by the model's id and use, as {@link #pinned} is: nothing is listed or decided. For the start's
     * {@link SavedPins#pinLoaded}, which pins the saved models that are loaded without going over every model
     * {@link #models} lists.
     */
    boolean loaded(String model);

    /**
     * The id the model's name stands for, as {@link #models} and {@link #manage} give it: a catalogue alias as its id;
     * the name as it is for one that names nothing here. Nothing is downloaded. For the pins saved ({@link SavedPins}),
     * which match a route's name to a model that may not be here.
     */
    String canonical(String model);

    /**
     * The model a request for use (chat, embeddings, reranking, images, image edits, speech, transcription, stem
     * separation or video) that names none gets, or null.
     */
    String defaultModel(Capability use);

    /**
     * Work under way in the engines that no request of the server's is waiting on, or may be: a model loading, a call on
     * a loaded model (a plugin's, through {@link #providers}), a download running in the background. For a stop that
     * waits for idle ({@code POST /v1/shutdown} with {@code "when": "idle"}, #1449), which stops once the server's
     * requests and these have all ended. {@code kind} is what {@code waiting_for} calls it ({@code load},
     * {@code download}, or a call's: {@code chat}, {@code embed}, ...), {@code model} the model's id.
     */
    record Underway(String kind, String model) {}

    /** The work under way in the engines ({@link Underway}); none for engines with no pool and no downloads. */
    default List<Underway> underway() { return List.of(); }

    /**
     * The in-process providers the routes run on, over one model pool, in the order made: what a plugin's
     * {@code Fornax} runs on ({@code PluginContext.fornax()}), so that it shares the loaded models and the memory
     * budget. Empty for a stand-in with none.
     */
    default List<LocalProvider> providers() { return List.of(); }

    @Override void close();

    /**
     * {@link #close()}, but waiting at most {@code timeout} for the models' loads and calls under way
     * ({@link ModelPool#close(Duration)}): for a server whose process is about to exit. A stand-in with no pool closes
     * as {@code close()} does.
     *
     * @return the models still loading or in use when the time ran out; empty when every model was unloaded
     */
    default List<ModelPool.Entry> close(Duration timeout) {
        close();
        return List.of();
    }
}
