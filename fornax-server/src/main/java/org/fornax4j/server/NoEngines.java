package org.fornax4j.server;

import org.fornax4j.Audio;
import org.fornax4j.api.Capability;
import org.fornax4j.api.ContextEstimate;
import org.fornax4j.api.Embeddings;
import org.fornax4j.api.Image;
import org.fornax4j.api.Progress;
import org.fornax4j.api.Speech;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.demucs.Stems;
import org.fornax4j.internal.JsonChat;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Songs;
import org.fornax4j.internal.Stopper;
import org.fornax4j.llama.Devices;
import org.fornax4j.whisper.Transcript;

import java.util.List;
import java.util.function.Consumer;

/**
 * Engines with no models, and no engine behind them: the server's routes answer as a server with no models does (a
 * 404 for any model a request names, none listed, none a request that names none gets), and nothing is made, loaded
 * or downloaded, so no native library loads. What a server given stand-ins runs on ({@link FornaxServer.Builder#standIn}):
 * its plugins' {@code Fornax} runs on {@link #providers} instead, which it neither makes nor closes.
 */
final class NoEngines implements Engines {
    private final List<LocalProvider> providers;

    /** With {@code providers} for the plugins, which stay the caller's: {@link #close} leaves them open. */
    NoEngines(List<? extends LocalProvider> providers) { this.providers = List.copyOf(providers); }

    /** The 404 a server with no models answers for any name, as {@code GET /v1/models/{id}} words it. */
    private static ApiError none(String model) {
        return ApiError.noSuchModel("no model " + model + " here (GET /v1/models lists them)");
    }

    @Override public String chat(String model, String requestJson, boolean images, boolean tools, Consumer<String> onContent,
            Stopper stop, LoadListener loads) { throw none(model); }

    @Override public void checkChat(String model, boolean images, boolean tools) { throw none(model); }

    @Override public Embeddings embed(String model, List<String> texts) { throw none(model); }

    @Override public JsonChat.Ranking rerank(String model, String query, List<String> documents) { throw none(model); }

    @Override public String decide(String model, String requestJson, boolean images) { throw none(model); }

    @Override public List<Image> images(String model, ImageJob job, Consumer<Progress> progress,
                                        Stopper stop) { throw none(model); }

    @Override public List<Image> edit(String model, EditJob job, Consumer<Progress> progress,
                                      Stopper stop) { throw none(model); }

    @Override public void checkEdit(String model, EditJob job) { throw none(model); }

    @Override public Speech speak(String model, String text, String voice, float speed) { throw none(model); }

    @Override public Transcript transcribe(String model, Audio audio, String language, String prompt,
                                           Consumer<Progress> progress, Stopper stop) { throw none(model); }

    @Override public boolean textOnly(String model) { throw none(model); }

    @Override public Stems separate(String model, Audio audio) { throw none(model); }

    @Override public Audio song(String model, Songs.Request request) { throw none(model); }

    @Override public void checkSong(String model, Songs.Request request) { throw none(model); }

    @Override public VideoJob checkVideo(String model, org.fornax4j.api.VideoRequest request) { throw none(model); }

    @Override public Detected detect(String model, org.fornax4j.api.DetectRequest request) { throw none(model); }

    @Override public void checkDetect(String model, org.fornax4j.api.DetectRequest request) { throw none(model); }

    @Override public List<Listed> models() { return List.of(); }

    /** None: listing them would load the engine library. */
    @Override public List<Devices.Device> devices() { return List.of(); }

    @Override public Listed manage(String model, LocalProvider.Action action, int contextLength) { throw none(model); }

    @Override public List<ContextEstimate> estimate(String model, List<Integer> contextLengths) { throw none(model); }

    @Override public Download download(String model) { throw none(model); }

    @Override public Listed cancelDownload(String model) { throw none(model); }

    @Override public boolean pinned(String model) { return false; }

    @Override public boolean loaded(String model) { return false; }

    @Override public String canonical(String model) { return model; }

    @Override public String defaultModel(Capability use) { return null; }

    @Override public List<LocalProvider> providers() { return providers; }

    /** Nothing to close: no pool, and the providers are the caller's. */
    @Override public void close() {}
}
