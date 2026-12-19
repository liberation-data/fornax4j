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
import java.time.InstantSource;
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
 * {@code chat}) are one decision, as the context keeps what was decided. The server's own work runs in a context of its
 * own ({@link CallContext#server}), decided as {@link Access#SERVER}; work with no context at all is refused
 * ({@link Access#decideHere}).
 *
 * <p>The providers ({@link #providers}), which an embedding app's {@code FornaxServer.fornax()} runs on, come with the
 * rules in front too ({@link GatedProviders}): decided as the caller of the request a call is made in, or, outside
 * one, as the server's own, each call recorded. The rest (listing, estimating) passes through: it runs, changes and
 * deletes nothing.
 */
final class AccessEngines implements Engines {
    private final Engines engines;
    private final Access access;
    /** The engines' providers, with the rules in front ({@link #providers}). */
    private final List<LocalProvider> providers;

    /**
     * @param clock what the records of the server's own calls through {@link #providers} are timed by
     */
    AccessEngines(Engines engines, Access access, InstantSource clock) {
        this.engines = engines;
        this.access = access;
        this.providers = GatedProviders.over(engines.providers(),
                new GatedProviders.Gate(access, engines, Access.SERVER, null, clock));
    }

    /** The rules: for tests. */
    Access access() { return access; }

    /** The engines behind the rules. */
    Engines engines() { return engines; }

    /**
     * Decides {@code kind} on {@code model} for this thread's context: a refusal is thrown, as it is for no context
     * ({@link Access#decideHere}). A null model (none named, and no default) is the engines' to refuse. Gives the name
     * to run it by: a path's real path as decided, so the engines load the file decided; else {@code model}.
     */
    private String gate(String kind, String model) {
        return model == null ? null : access.decideHere(kind, engines, model);
    }

    /**
     * {@code job} with the text encoder it names in its model's own's place, if any, decided as {@code kind} too, as
     * its file runs: by the name to run it by ({@link #gate}), so a path's is the real path decided.
     */
    private ImageJob encoder(String kind, ImageJob job) {
        String e = gate(kind, job.textEncoder());
        return e == null || e.equals(job.textEncoder()) ? job : new ImageJob(job.prompt(), job.width(), job.height(),
                job.steps(), job.cfg(), job.seed(), job.n(), e, job.upsample());
    }

    // ---- decided ----

    @Override public String chat(String model, String requestJson, boolean images, boolean tools, Consumer<String> onContent,
                                 Stopper stop, LoadListener loads) {
        String m = gate(Action.CHAT, model);
        return engines.chat(m, requestJson, images, tools, onContent, stop, loads);
    }

    @Override public void checkChat(String model, boolean images, boolean tools) {
        String m = gate(Action.CHAT, model);
        engines.checkChat(m, images, tools);
    }

    @Override public Embeddings embed(String model, List<String> texts) {
        String m = gate(Action.EMBED, model);
        return engines.embed(m, texts);
    }

    @Override public JsonChat.Ranking rerank(String model, String query, List<String> documents) {
        String m = gate(Action.RERANK, model);
        return engines.rerank(m, query, documents);
    }

    @Override public String decide(String model, String requestJson, boolean images) {
        String m = gate(Action.DECIDE, model);
        return engines.decide(m, requestJson, images);
    }

    @Override public List<Image> images(String model, ImageJob job, Consumer<Progress> progress, Stopper stop) {
        String m = gate(Action.IMAGES, model);
        return engines.images(m, encoder(Action.IMAGES, job), progress, stop);
    }

    @Override public List<Image> edit(String model, EditJob job, Consumer<Progress> progress, Stopper stop) {
        String m = gate(Action.EDIT, model);
        return engines.edit(m, new EditJob(encoder(Action.EDIT, job.image()), job.images(), job.mask()), progress, stop);
    }

    @Override public void checkEdit(String model, EditJob job) {
        String m = gate(Action.EDIT, model);
        engines.checkEdit(m, new EditJob(encoder(Action.EDIT, job.image()), job.images(), job.mask()));
    }

    @Override public Speech speak(String model, String text, String voice, float speed) {
        String m = gate(Action.SPEAK, model);
        return engines.speak(m, text, voice, speed);
    }

    @Override public Transcript transcribe(String model, Audio audio, String language, String prompt,
                                           Consumer<Progress> progress, Stopper stop) {
        String m = gate(Action.TRANSCRIBE, model);
        return engines.transcribe(m, audio, language, prompt, progress, stop);
    }

    @Override public boolean textOnly(String model) {
        String m = gate(Action.TRANSCRIBE, model);
        return engines.textOnly(m);
    }

    @Override public Stems separate(String model, Audio audio) {
        String m = gate(Action.STEMS, model);
        return engines.separate(m, audio);
    }

    @Override public Audio song(String model, Songs.Request request) {
        String m = gate(Action.SONG, model);
        return engines.song(m, request);
    }

    @Override public void checkSong(String model, Songs.Request request) {
        String m = gate(Action.SONG, model);
        engines.checkSong(m, request);
    }

    @Override public VideoJob checkVideo(String model, VideoRequest request) {
        String m = gate(Action.VIDEO, model);
        return engines.checkVideo(m, request);
    }

    @Override public Video video(VideoJob job, Consumer<VideoProgress> progress, Stopper stop) {
        String m = gate(Action.VIDEO, job.model());
        return engines.video(m.equals(job.model()) ? job
                : new VideoJob(m, job.request(), job.width(), job.height(), job.stages()), progress, stop);
    }

    @Override public Detected detect(String model, DetectRequest request) {
        String m = gate(Action.DETECT, model);
        return engines.detect(m, request);
    }

    @Override public void checkDetect(String model, DetectRequest request) {
        String m = gate(Action.DETECT, model);
        engines.checkDetect(m, request);
    }

    @Override public Listed manage(String model, LocalProvider.Action action, int contextLength) {
        String m = gate(GatedProviders.kind(action), model);
        return engines.manage(m, action, contextLength);
    }

    @Override public Download download(String model) {
        String m = gate(Action.DOWNLOAD, model);
        return engines.download(m);
    }

    /** Decided as the download it stops is: one refused leaves the download running and its files in place. */
    @Override public Listed cancelDownload(String model) {
        String m = gate(Action.DOWNLOAD, model);
        return engines.cancelDownload(m);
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

    @Override public java.nio.file.Path file(String id) { return engines.file(id); }

    @Override public String defaultModel(Capability use) { return engines.defaultModel(use); }

    /** The engines' providers with the rules in front ({@link GatedProviders}): what runs on them is decided there. */
    @Override public List<LocalProvider> providers() { return providers; }

    @Override public void close() { engines.close(); }

    @Override public List<ModelPool.Entry> close(Duration timeout) { return engines.close(timeout); }
}
