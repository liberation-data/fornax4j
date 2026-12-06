package org.liberationdata.fornax.server;

import org.liberationdata.fornax.hub.ModelFacts;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Embeddings;
import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.Speech;
import org.liberationdata.fornax.demucs.Stems;
import org.liberationdata.fornax.internal.Songs;
import org.liberationdata.fornax.internal.JsonChat;
import org.liberationdata.fornax.internal.LoadListener;
import org.liberationdata.fornax.internal.Stopper;
import org.liberationdata.fornax.whisper.Transcript;

import java.util.List;
import java.util.function.Consumer;

/**
 * What the server's routes run, by model name: {@link ProviderEngines} with Fornax's engines and their in-process
 * providers (and one {@code ModelPool}), or a test's stand-in. A name the engine can't serve is an {@link ApiError}: a 404 for one it doesn't know, a 400
 * for one of the wrong kind.
 */
interface Engines extends AutoCloseable {

    /**
     * One served model, for {@code GET /v1/models}. Its capabilities are what this server does with it.
     * {@code residentBytes} is what it holds of the memory budget while loading or loaded (its pool size: its files,
     * and a language model's KV cache), else 0; {@code pinned} whether it is kept loaded until unpinned or unloaded ({@link Action#PIN}).
     */
    record Listed(String id, String kind, State state, ModelFacts facts, List<String> capabilities, long residentBytes,
                  boolean pinned) {
        /** {@code "loaded"} in the listing: kept for the clients that read it, as {@code state} loaded. */
        boolean loaded() { return state.status() == Status.LOADED; }
    }

    /** Whether a model is loaded now, being loaded (by any client's request, or at startup), or neither. */
    enum Status { LOADED, LOADING, NOT_LOADED }

    /**
     * A model's {@link Status}, and how far its load has got (0 to 1) where the engine reports it, else NaN; NaN unless
     * loading.
     */
    record State(Status status, double progress) {
        static final State LOADED = new State(Status.LOADED, Double.NaN);
        static final State NOT_LOADED = new State(Status.NOT_LOADED, Double.NaN);

        static State loading(double progress) { return new State(Status.LOADING, progress); }
    }

    /**
     * An image request, checked. steps and cfg are null where the request leaves them to the model
     * ({@code ModelCatalog.imageSteps}, {@code imageCfg}).
     */
    record ImageJob(String prompt, int width, int height, Integer steps, Double cfg, long seed, int n) {}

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

    /** The images, as PNGs: the bytes the route sends as {@code b64_json}. */
    List<Image> images(String model, ImageJob job);

    /**
     * voice null for the model's own default; speed 0 for its own pace. Mono samples on the 16-bit grid, as a
     * {@code Speaker} gives them, which the route writes back to the 16-bit WAV they came from.
     */
    Speech speak(String model, String text, String voice, float speed);

    /** language null to detect it; prompt null for none. */
    Transcript transcribe(String model, Audio audio, String language, String prompt);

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

    /** The models this server would serve: those it was started with, those loaded or loading, and what is downloaded. */
    List<Listed> models();

    /**
     * What the model routes do to a model already on disk: {@code POST /v1/models/{id}/load}, {@code /unload} and
     * {@code /pin}, and {@code DELETE /v1/models/{id}/pin}.
     */
    enum Action {
        /** Loads it unless it is loaded, with nothing unloaded to make room. */
        LOAD,
        /** Unloads it once the requests running on it are done, and unpins it. */
        UNLOAD,
        /** Loads it as {@link #LOAD} does unless it is loaded, and keeps it loaded: never unloaded to make room or idle. */
        PIN,
        /** Lets a pinned model go: it stays loaded, and is unloaded as any other is. */
        UNPIN
    }

    /**
     * Does {@code action} to the model, and gives it as {@link #models} lists it after. Nothing is downloaded.
     *
     * @throws ApiError a 404 for a name that names nothing here, or a model not on disk (nor, to unload or unpin, in
     *                  memory); a 400 for one the server can't run
     * @throws org.liberationdata.fornax.NoRoomException for a load or pin that doesn't fit as things are, or a pin over
     *                  the pin cap (a 409)
     */
    Listed manage(String model, Action action);

    /** Whether the model is pinned now; false for a name that names nothing. For a model route's error, and the pins saved ({@link SavedPins}). */
    boolean pinned(String model);

    /**
     * The id the model's name stands for, as {@link #models} and {@link #manage} give it: a catalogue alias as its id;
     * the name as it is for one that names nothing here. Nothing is downloaded. For the pins saved ({@link SavedPins}),
     * which match a route's name to a model that may not be here.
     */
    String canonical(String model);

    /**
     * The model a request for use (chat, embeddings, reranking, images, speech, transcription or stem separation) that
     * names none gets, or null.
     */
    String defaultModel(Capability use);

    @Override void close();
}
