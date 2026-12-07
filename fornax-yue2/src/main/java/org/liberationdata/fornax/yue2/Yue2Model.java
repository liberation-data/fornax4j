package org.liberationdata.fornax.yue2;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.ContextFullException;
import org.liberationdata.fornax.FailableModel;
import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.SingleModelEngine;
import org.liberationdata.fornax.hub.ModelReferences;
import org.liberationdata.fornax.hub.ModelSet;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

/**
 * YuE2 song generation in-process via yue2.cpp (through libfornax_yue2, a {@link SingleModelEngine}).
 * Request is yue2.cpp's JSON (style, lyrics, duration, cot, seed, lm_seed, steps, ...); output is 48 kHz stereo.
 * YuE2 weights are CC BY-NC 4.0 (no commercial use). Calls run one at a time, from any thread; see
 * {@link #generateAsync} for virtual threads.
 */
public final class Yue2Model implements FailableModel {
    /** abcScore is the ABC-notation score YuE2 writes before rendering audio, when present. */
    public record Result(Audio audio, String resolvedRequestJson, String abcScore) {}

    private final SingleModelEngine engine;

    /**
     * fornax_yue2.cpp's return code for {@code lm_context_full}: the prompt, or the song written from it, is longer than the LM's
     * context. A call that gets it throws a {@link ContextFullException}.
     */
    static final int CONTEXT_FULL = 6;

    private static final ModelReferences.Engine SET = new ModelReferences.Engine("Yue2Model", "YuE2 song models",
            Set.of(ModelSet.Kind.SONG), Set.of(), "a YuE2 set");
    private static final ModelReferences.Engine FILE = new ModelReferences.Engine("Yue2Model",
            "one file per path here (pass a set's name alone for the whole set)", Set.of(), Set.of("gguf"), "a GGUF");

    /** The catalogue set with this name ({@code "yue2"}), kept loaded with the engine's own sequence limit, downloaded on first use. */
    public Yue2Model(String model) { this(model, true, 0); }

    /** {@link #Yue2Model(String)} with the loading options of {@link #Yue2Model(String, String, boolean, int)}. */
    public Yue2Model(String model, boolean keepLoaded, int maxSeq) { this(ModelReferences.set(model, SET, "yue2.cpp"), keepLoaded, maxSeq); }

    private Yue2Model(Map<String, Path> files, boolean keepLoaded, int maxSeq) {
        this(files.get("model").toString(), files.get("vae").toString(), keepLoaded, maxSeq);
    }

    /**
     * Either path may be a model reference instead ({@code Serveurperso/YuE2-GGUF:YuE2-Vae-F32.gguf}), downloaded on
     * first use.
     *
     * @param keepLoaded keep every stage's weights loaded between generations
     * @param maxSeq the LM's sequence limit, or 0 for the engine's own
     */
    public Yue2Model(String modelPath, String vaePath, boolean keepLoaded, int maxSeq) {
        ModelReferences.check(Objects.requireNonNull(modelPath, "modelPath"), FILE);   // both refused before any download
        ModelReferences.check(Objects.requireNonNull(vaePath, "vaePath"), FILE);
        modelPath = ModelReferences.path(modelPath, FILE);
        vaePath = ModelReferences.path(vaePath, FILE);
        String config = "{\"model\": " + Json.quote(modelPath) + ", \"vae\": " + Json.quote(vaePath) + ", \"keep_loaded\": "
                + keepLoaded + ", \"max_seq\": " + maxSeq + "}";
        engine = SingleModelEngine.open("fornax_yue2", "fornax_yue2", config, "yue2", CONTEXT_FULL);
    }

    /**
     * Stops the generation in progress, from any thread: yue2.cpp checks between LM tokens, diffusion steps and VAE
     * tiles. That call throws a {@link CancellationException}. A call that hasn't started isn't affected: cancel its
     * future instead.
     */
    public void cancel() { engine.cancel(); }

    /** {@link #generate}, on this model's own platform thread. Cancelling the future stops the generation. */
    public CompletableFuture<Result> generateAsync(String requestJson) { return engine.runAsync(requestJson, null, null, Yue2Model::result); }

    /**
     * Generates on the calling thread (pinning a virtual thread's carrier meanwhile: see {@link #generateAsync}).
     *
     * @throws ContextFullException     for a prompt and lyrics, or a song, longer than the LM's context
     * @throws IllegalArgumentException for another request the engine refuses
     */
    public Result generate(String requestJson) { return result(engine.run(requestJson)); }

    /** The result from fornax_yue2_run's output: its json is {"request": the replay request as a string, "score": ...}. */
    static Result result(SingleModelEngine.Output out) {
        Object json = Json.parse(out.json());
        Object request = Json.get(json, "request"), score = Json.get(json, "score");
        return new Result(out.audio(), request instanceof String r ? r : null, score instanceof String s ? s : null);
    }

    /** Whether a computation in this model failed part-way, so that every call throws ModelFailedException. */
    @Override public boolean failed() { return engine.failed(); }

    @Override public String failure() { return engine.failure(); }

    @Override public boolean keepsMemory() { return engine.keepsMemory(); }

    /**
     * Frees the model. Idempotent, and safe while a call is in flight on another thread: it cancels that call, fails
     * queued async calls with a CancellationException, waits for the call to return, then frees.
     */
    @Override public void close() { engine.close(); }
}
