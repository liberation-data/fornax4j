package org.fornax4j.server;

import org.fornax4j.Audio;
import org.fornax4j.ModelPool;
import org.fornax4j.api.Capability;
import org.fornax4j.api.ContextEstimate;
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Embeddings;
import org.fornax4j.api.Image;
import org.fornax4j.api.Progress;
import org.fornax4j.api.Speech;
import org.fornax4j.api.Video;
import org.fornax4j.api.VideoProgress;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.api.plugin.Action;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.demucs.Stems;
import org.fornax4j.internal.JsonChat;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.Songs;
import org.fornax4j.internal.Stopper;
import org.fornax4j.llama.Devices;
import org.fornax4j.whisper.Transcript;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/**
 * The server's engines with its access rules in front ({@link Access#decide}): every method that runs, loads, unloads,
 * pins, unpins or downloads a model first decides its action on the model's id, as {@link Engines#canonical} resolves the name (a path
 * by its real path, {@link Access#id}), for
 * the caller of the request it runs for ({@link CallContext}), and only then calls the engines, so nothing is loaded
 * or downloaded for an action refused. Cancelling a download, which deletes its partial files, is decided as the
 * download ({@link Action#DOWNLOAD}), so a caller refused a model can't stop another's download of it. A request that names no model gets the default model before it comes here
 * ({@link Engines#defaultModel}), so that is decided too; an image request that names a text encoder in place of its
 * model's own ({@code text_encoder}) has its action decided on that model as well, as its file runs too. A request's checks and its run ({@code checkChat} then
 * {@code chat}) are one decision, as the context keeps what was decided. Work with no context is the server's own (its
 * start, its saved pins), and isn't decided.
 *
 * <p>The rest (listing, estimating) passes through: it runs, changes and deletes nothing.
 */
final class AccessEngines implements Engines {
    private final Engines engines;
    private final Access access;

    AccessEngines(Engines engines, Access access) {
        this.engines = engines;
        this.access = access;
    }

    /** The engines behind the rules. */
    Engines engines() { return engines; }

    /**
     * Decides {@code kind} on {@code model} for this thread's context, if it has one: a refusal is thrown. A null model
     * (none named, and no default) is the engines' to refuse.
     */
    private void gate(String kind, String model) {
        CallContext context = CallContext.current();
        if (context == null || model == null) return;
        access.decide(context, kind, engines, model);
    }

    // ---- decided ----

    @Override public String chat(String model, String requestJson, boolean images, boolean tools, Consumer<String> onContent,
                                 Stopper stop, LoadListener loads) {
        gate(Action.CHAT, model);
        return engines.chat(model, requestJson, images, tools, onContent, stop, loads);
    }

    @Override public void checkChat(String model, boolean images, boolean tools) {
        gate(Action.CHAT, model);
        engines.checkChat(model, images, tools);
    }

    @Override public Embeddings embed(String model, List<String> texts) {
        gate(Action.EMBED, model);
        return engines.embed(model, texts);
    }

    @Override public JsonChat.Ranking rerank(String model, String query, List<String> documents) {
        gate(Action.RERANK, model);
        return engines.rerank(model, query, documents);
    }

    @Override public String decide(String model, String requestJson, boolean images) {
        gate(Action.DECIDE, model);
        return engines.decide(model, requestJson, images);
    }

    @Override public List<Image> images(String model, ImageJob job, Consumer<Progress> progress, Stopper stop) {
        gate(Action.IMAGES, model);
        gate(Action.IMAGES, job.textEncoder());   // a text encoder it names in the model's own's place runs too
        return engines.images(model, job, progress, stop);
    }

    @Override public List<Image> edit(String model, EditJob job, Consumer<Progress> progress, Stopper stop) {
        gate(Action.EDIT, model);
        gate(Action.EDIT, job.image().textEncoder());
        return engines.edit(model, job, progress, stop);
    }

    @Override public void checkEdit(String model, EditJob job) {
        gate(Action.EDIT, model);
        gate(Action.EDIT, job.image().textEncoder());
        engines.checkEdit(model, job);
    }

    @Override public Speech speak(String model, String text, String voice, float speed) {
        gate(Action.SPEAK, model);
        return engines.speak(model, text, voice, speed);
    }

    @Override public Transcript transcribe(String model, Audio audio, String language, String prompt,
                                           Consumer<Progress> progress, Stopper stop) {
        gate(Action.TRANSCRIBE, model);
        return engines.transcribe(model, audio, language, prompt, progress, stop);
    }

    @Override public boolean textOnly(String model) {
        gate(Action.TRANSCRIBE, model);
        return engines.textOnly(model);
    }

    @Override public Stems separate(String model, Audio audio) {
        gate(Action.STEMS, model);
        return engines.separate(model, audio);
    }

    @Override public Audio song(String model, Songs.Request request) {
        gate(Action.SONG, model);
        return engines.song(model, request);
    }

    @Override public void checkSong(String model, Songs.Request request) {
        gate(Action.SONG, model);
        engines.checkSong(model, request);
    }

    @Override public VideoJob checkVideo(String model, VideoRequest request) {
        gate(Action.VIDEO, model);
        return engines.checkVideo(model, request);
    }

    @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
        gate(Action.VIDEO, job.model());
        return engines.video(job, progress, stop);
    }

    @Override public Detected detect(String model, DetectRequest request) {
        gate(Action.DETECT, model);
        return engines.detect(model, request);
    }

    @Override public void checkDetect(String model, DetectRequest request) {
        gate(Action.DETECT, model);
        engines.checkDetect(model, request);
    }

    @Override public Listed manage(String model, LocalProvider.Action action, int contextLength) {
        gate(GatedProviders.kind(action), model);
        return engines.manage(model, action, contextLength);
    }

    @Override public Download download(String model) {
        gate(Action.DOWNLOAD, model);
        return engines.download(model);
    }

    /** Decided as the download it stops is: one refused leaves the download running and its files in place. */
    @Override public Listed cancelDownload(String model) {
        gate(Action.DOWNLOAD, model);
        return engines.cancelDownload(model);
    }

    // ---- passed through: nothing runs ----

    @Override public boolean makesVideo() { return engines.makesVideo(); }

    @Override public boolean detects() { return engines.detects(); }

    @Override public List<Listed> models() { return engines.models(); }

    @Override public List<Devices.Device> devices() { return engines.devices(); }

    @Override public List<ContextEstimate> estimate(String model, List<Integer> contextLengths) {
        return engines.estimate(model, contextLengths);
    }

    @Override public int defaultContextLength(String model) { return engines.defaultContextLength(model); }

    @Override public boolean pinned(String model) { return engines.pinned(model); }

    @Override public String canonical(String model) { return engines.canonical(model); }

    @Override public String digest(String id) { return engines.digest(id); }

    @Override public String defaultModel(Capability use) { return engines.defaultModel(use); }

    @Override public List<LocalProvider> providers() { return engines.providers(); }

    @Override public void close() { engines.close(); }

    @Override public List<ModelPool.Entry> close(Duration timeout) { return engines.close(timeout); }
}
