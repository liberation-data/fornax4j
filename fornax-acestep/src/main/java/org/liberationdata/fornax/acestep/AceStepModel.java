package org.liberationdata.fornax.acestep;

import org.liberationdata.fornax.internal.Songs;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.ContextFullException;
import org.liberationdata.fornax.FailableModel;
import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.SingleModelEngine;
import org.liberationdata.fornax.hub.ModelReferences;
import org.liberationdata.fornax.hub.ModelSet;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

/**
 * ACE-Step 1.5 song generation in-process via acestep.cpp (through libfornax_acestep, a {@link SingleModelEngine}).
 * Request is acestep.cpp's JSON (caption, lyrics, bpm, duration, keyscale, seed, ...); output is 48 kHz stereo.
 * Calls run one at a time, from any thread; see {@link #generateAsync} for virtual threads.
 */
public final class AceStepModel implements FailableModel {
    /** resolvedRequestJson is the request after the LM filled in metadata, lyrics and seeds. */
    public record Result(Audio audio, String resolvedRequestJson) {}

    /**
     * The most UTF-16 units a request's {@code caption} may have. The text encoder reads the caption whole, and its
     * working memory grows with the square of its length in tokens. Byte-level BPE gives at most 3 tokens per UTF-16
     * unit, so a caption this long is at most 6144 tokens, under 7000 with the prompt around it (whose metadata lines
     * are cut at 511 bytes), and the encoder's causal mask stays under 100 MB. A song's description is a few hundred.
     */
    public static final int MAX_CAPTION = 2048;

    /**
     * The most UTF-16 units a request's {@code lyrics} may have: a long song's words several times over, as Fornax4j
     * Server takes them. The lyric encoder reads them whole, its mask growing with the square of their length in
     * tokens: about 24,600 at most here, a mask of about 1.2 GB.
     */
    public static final int MAX_LYRICS = Songs.MAX_LYRICS;

    private final SingleModelEngine engine;

    /**
     * fornax_acestep.cpp's return code for {@code lm_context_full}: the prompt, or the song written from it, is longer than the LM's
     * context. A call that gets it throws a {@link ContextFullException}.
     */
    static final int CONTEXT_FULL = 6;

    private static final ModelReferences.Engine SET = new ModelReferences.Engine("AceStepModel", "ACE-Step song models",
            Set.of(ModelSet.Kind.SONG), Set.of(), "an ACE-Step set");
    private static final ModelReferences.Engine FILE = new ModelReferences.Engine("AceStepModel",
            "one file per path here (pass a set's name alone for the whole set)", Set.of(), Set.of("gguf"), "a GGUF");

    /**
     * The catalogue set with this name, kept loaded, downloaded on first use: {@code "ace-step-turbo"} (the DiT alone,
     * with caption and lyrics), {@code "ace-step"} (turbo with the 4B lyric LM), {@code "ace-step-xl-turbo"} or
     * {@code "ace-step-xl"}.
     */
    public AceStepModel(String model) { this(model, true); }

    /** {@link #AceStepModel(String)}; keepLoaded false frees each stage's weights between generations. */
    public AceStepModel(String model, boolean keepLoaded) { this(ModelReferences.set(model, SET, "acestep.cpp"), keepLoaded); }

    private AceStepModel(Map<String, Path> files, boolean keepLoaded) {
        this(files.containsKey("lm") ? files.get("lm").toString() : null, files.get("text_encoder").toString(),
                files.get("dit").toString(), files.get("vae").toString(), keepLoaded);
    }

    /**
     * Each path may be a model reference instead ({@code Serveurperso/ACE-Step-1.5-GGUF:vae-BF16.gguf}), downloaded on
     * first use. lmPath may be null to skip the 5 Hz LM (DiT-only: caption + lyrics drive generation directly).
     */
    public AceStepModel(String lmPath, String textEncPath, String ditPath, String vaePath, boolean keepLoaded) {
        if (lmPath != null) ModelReferences.check(lmPath, FILE);   // every argument refused before any download
        for (String p : new String[]{textEncPath, ditPath, vaePath}) ModelReferences.check(Objects.requireNonNull(p, "path"), FILE);
        lmPath = lmPath == null ? null : ModelReferences.path(lmPath, FILE);
        textEncPath = ModelReferences.path(textEncPath, FILE);
        ditPath = ModelReferences.path(ditPath, FILE);
        vaePath = ModelReferences.path(vaePath, FILE);
        var config = new StringBuilder("{\"text_encoder\": ").append(Json.quote(textEncPath)).append(", \"dit\": ")
                .append(Json.quote(ditPath)).append(", \"vae\": ").append(Json.quote(vaePath)).append(", \"keep_loaded\": ")
                .append(keepLoaded);
        if (lmPath != null) config.append(", \"lm\": ").append(Json.quote(lmPath));
        engine = SingleModelEngine.open("fornax_acestep", "fornax_acestep", config.append('}').toString(), "acestep", CONTEXT_FULL);
    }

    /**
     * Stops the generation in progress, from any thread: acestep.cpp checks between LM tokens, diffusion steps and VAE
     * tiles. That call throws a {@link CancellationException}. A call that hasn't started isn't affected: cancel its
     * future instead.
     */
    public void cancel() { engine.cancel(); }

    /**
     * {@link #generate}, on this model's own platform thread. Cancelling the future stops the generation.
     *
     * @throws IllegalArgumentException as {@link #generate} does, before anything runs
     */
    public CompletableFuture<Result> generateAsync(String requestJson) {
        return engine.runAsync(checked(requestJson), null, null, AceStepModel::result);
    }

    /**
     * Generates on the calling thread (pinning a virtual thread's carrier meanwhile: see {@link #generateAsync}).
     *
     * @throws ContextFullException     for a prompt and lyrics, or a song, longer than the LM's context
     * @throws IllegalArgumentException for a request that isn't a JSON object, has a number too large for a double, or
     *                                  whose caption is longer than {@link #MAX_CAPTION} or lyrics longer than
     *                                  {@link #MAX_LYRICS}, before anything reaches the engine; or for another
     *                                  request the engine refuses
     */
    public Result generate(String requestJson) { return result(engine.run(checked(requestJson))); }

    /**
     * Refuses a caption longer than {@link #MAX_CAPTION}, for a caller that builds the request and wants it refused
     * before anything else happens (an HTTP route, before its reply starts). {@link #generate} checks it too.
     *
     * @param caption the request's {@code caption}; one that isn't a String the engine ignores, and so does this
     * @throws IllegalArgumentException naming {@code caption}
     */
    public static void checkCaption(Object caption) {
        if (caption instanceof String s && s.length() > MAX_CAPTION)
            throw new IllegalArgumentException("caption can be at most " + MAX_CAPTION + " characters, not " + s.length());
    }

    /**
     * Refuses lyrics longer than {@link #MAX_LYRICS}, as {@link #checkCaption} refuses a caption.
     *
     * @param lyrics the request's {@code lyrics}; ones that aren't a String the engine ignores, and so does this
     * @throws IllegalArgumentException naming {@code lyrics}
     */
    public static void checkLyrics(Object lyrics) {
        if (lyrics instanceof String s && s.length() > MAX_LYRICS)
            throw new IllegalArgumentException("lyrics can be at most " + MAX_LYRICS + " characters, not " + s.length());
    }

    /**
     * The request as the engine is to read it: parsed, its caption and lyrics checked, and written again, so that the
     * engine reads the ones checked here (acestep.cpp takes a key's first value, the parser here its last).
     */
    static String checked(String requestJson) {
        if (!(Json.parse(Objects.requireNonNull(requestJson, "requestJson")) instanceof Map<?, ?> request))
            throw new IllegalArgumentException("the request must be a JSON object");
        checkCaption(request.get("caption"));
        checkLyrics(request.get("lyrics"));
        finite(request);
        return org.liberationdata.fornax.api.internal.Json.write(request);
    }

    /** Refuses a number past a double's range (1e999), which acestep.cpp's parser refuses and the writer would make null. */
    private static void finite(Object v) {
        switch (v) {
            case Double d when d.isInfinite() -> throw new IllegalArgumentException("a number in the request is too large: " + d);
            case Map<?, ?> m -> m.values().forEach(AceStepModel::finite);
            case List<?> l -> l.forEach(AceStepModel::finite);
            case null, default -> {}
        }
    }

    private static Result result(SingleModelEngine.Output out) { return new Result(out.audio(), out.json()); }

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
