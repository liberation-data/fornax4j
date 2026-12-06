package org.liberationdata.fornax.server;

import org.liberationdata.fornax.hub.ModelFacts;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Embeddings;
import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.Speech;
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

    /** One served model, for {@code GET /v1/models}. Its capabilities are what this server does with it. */
    record Listed(String id, String kind, State state, ModelFacts facts, List<String> capabilities) {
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

    /** The images, as PNGs: the bytes the route sends as {@code b64_json}. */
    List<Image> images(String model, ImageJob job);

    /**
     * voice null for the model's own default; speed 0 for its own pace. Mono samples on the 16-bit grid, as a
     * {@code Speaker} gives them, which the route writes back to the 16-bit WAV they came from.
     */
    Speech speak(String model, String text, String voice, float speed);

    /** language null to detect it; prompt null for none. */
    Transcript transcribe(String model, Audio audio, String language, String prompt);

    /** The models this server would serve: those it was started with, those loaded or loading, and what is downloaded. */
    List<Listed> models();

    /** The model a request for use (chat, embeddings, images, speech or transcription) that names none gets, or null. */
    String defaultModel(Capability use);

    @Override void close();
}
