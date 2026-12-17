package org.fornax4j.yue2;

import org.fornax4j.Audio;
import org.fornax4j.ContextFullException;
import org.fornax4j.FailableModel;
import org.fornax4j.gpu.GpuGate;
import org.fornax4j.GpuWork;
import org.fornax4j.Json;
import org.fornax4j.SingleModelEngine;
import org.fornax4j.hub.ModelReferences;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.internal.EngineRequest;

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
public final class Yue2Model implements FailableModel, GpuWork {
    /** abcScore is the ABC-notation score YuE2 writes before rendering audio, when present. */
    public record Result(Audio audio, String resolvedRequestJson, String abcScore) {}

    /**
     * The most frames a request's {@code semantic_tokens} or {@code source_tokens} may list, and the largest
     * {@code max_tokens} its {@code abc_sampling} or {@code semantic_sampling} may set: the LM's context, 24576 tokens.
     * Every stream YuE2 writes fits within it, as the prompt does too, so a song's replay request is always taken. A
     * frame is 1/25 of a second, so this is over 16 minutes of song.
     */
    public static final int MAX_FRAMES = 24576;

    /**
     * The LM's context, in tokens, with the engine's own sequence limit (a {@code maxSeq} of 0, as the catalogue set
     * loads): yue2.cpp's KV cache, which no request changes. A song's LM work shares it: the style and lyrics in its
     * template, the ABC score it writes from them (up to 4096 tokens), then the song's semantic frames, 25 a second (9000
     * by yue2.cpp's default, 360 seconds; 15000 for a 600-second song, as Yue2Provider asks for one). A call that
     * doesn't fit throws a {@link ContextFullException}, whether the LM finds it as it runs or yue2.cpp's own check
     * finds it before it runs, the prompt with no room left for a stage's budget (Fornax's patch 0030, #586).
     */
    public static final int LM_CONTEXT = MAX_FRAMES;

    /** The semantic frames a second of song holds: yue2.cpp's 25 Hz stream. */
    static final int FRAMES_PER_SECOND = 25;

    /** The most tokens of ABC score yue2.cpp's default {@code abc_sampling} writes, all of which it keeps room for. */
    static final int SCORE_TOKENS = 4096;

    /**
     * The most semantic frames yue2.cpp's default {@code semantic_sampling} writes, all of which it keeps room for: a
     * request's {@code duration} lowers it, never raises it (9000 frames: 360 seconds), so a longer song raises it
     * itself ({@code Yue2Provider.request}).
     */
    static final int SONG_FRAMES = 9000;

    /** The request's token lists and the sampling presets whose {@code max_tokens} {@link #MAX_FRAMES} bounds. */
    private static final String[] TOKEN_LISTS = {"semantic_tokens", "source_tokens"}, SAMPLINGS = {"abc_sampling", "semantic_sampling"};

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

    /**
     * {@link #generate}, on this model's own platform thread. Cancelling the future stops the generation.
     *
     * @throws IllegalArgumentException as {@link #generate} does, before anything runs
     */
    public CompletableFuture<Result> generateAsync(String requestJson) {
        return engine.runAsync(checked(requestJson), null, null, Yue2Model::result);
    }

    /**
     * Generates on the calling thread (pinning a virtual thread's carrier meanwhile: see {@link #generateAsync}).
     *
     * @throws ContextFullException     for a prompt and lyrics, or a song, longer than the LM's context
     * @throws IllegalArgumentException for a request {@link #checked} refuses, before anything reaches the engine; and
     *                                  for another request the engine refuses
     */
    public Result generate(String requestJson) { return result(engine.run(checked(requestJson))); }

    /**
     * Refuses what fornax_yue2.cpp refuses once the model is loaded, before it runs, with its messages, each value read
     * as yue2.cpp reads it (Yue2ModelTest.everyRefusalTheShimMakesIsMirrored pins the two together):
     * <ul>
     *   <li>a {@code semantic_tokens} or {@code source_tokens} of more than {@link #MAX_FRAMES} frames;</li>
     *   <li>a {@code max_tokens} of {@code abc_sampling} or {@code semantic_sampling} above {@link #MAX_FRAMES};</li>
     *   <li>a {@code duration} that, as a float, isn't finite or is over 1000000 seconds;</li>
     *   <li>a {@code cfg_scale}, {@code source_start} or {@code source_end} that, as a float, isn't finite (1e39).</li>
     * </ul>
     * Besides, a {@code max_tokens} under 1: yue2.cpp takes the low 32 bits of a larger integer, so one far below 1
     * could stand for one above the bound. A value of a type yue2.cpp ignores (a token list that isn't a string, a
     * preset that isn't an object, a number field that isn't a number) this ignores too; but a {@code max_tokens} that is
     * a number outside 1 to {@link #MAX_FRAMES} is refused even when it isn't an integer (24576.5, 1e9), which yue2.cpp
     * ignores, as an integer too large for a long is parsed here as a double too and can't be told from one.
     *
     * @param request the request, parsed (each key once: yue2.cpp reads a key's first value)
     * @throws IllegalArgumentException naming the field
     */
    private static void checkBounds(Map<?, ?> request) {
        for (String key : TOKEN_LISTS)
            if (request.get(key) instanceof String csv && frames(csv) > MAX_FRAMES)
                throw new IllegalArgumentException("semantic_tokens and source_tokens can list at most " + MAX_FRAMES + " frames");
        for (String key : SAMPLINGS)
            if (request.get(key) instanceof Map<?, ?> preset && preset.get("max_tokens") instanceof Number n) {
                if (n.doubleValue() > MAX_FRAMES)
                    throw new IllegalArgumentException("abc_sampling.max_tokens and semantic_sampling.max_tokens can be at most " + MAX_FRAMES);
                if (!(n.doubleValue() >= 1)) throw new IllegalArgumentException(key + ".max_tokens must be at least 1, not " + n);
            }
        Float duration = asFloat(request.get("duration"));
        if (duration != null && (!Float.isFinite(duration) || duration > 1e6f))
            throw new IllegalArgumentException("duration must be at most 1000000 seconds");
        for (String key : FLOATS) {
            Float f = asFloat(request.get(key));
            if (f != null && !Float.isFinite(f)) throw new IllegalArgumentException("cfg_scale, source_start and source_end must be numbers");
        }
    }

    /** The numbers besides {@code duration} that yue2.cpp reads as floats and fornax_yue2.cpp refuses unless finite. */
    private static final String[] FLOATS = {"cfg_scale", "source_start", "source_end"};

    /** A number as yue2.cpp reads it, {@code (float) yyjson_get_num}: a double, then a float (past its range, infinite). */
    private static Float asFloat(Object v) { return v instanceof Number n ? (float) n.doubleValue() : null; }

    /**
     * The frames a token list holds, as yue2.cpp's {@code pipeline_parse_tokens} reads it: each value is a run of
     * digits (strtol's, after its separators, whitespace and a sign), so a list it takes has a value for each run. One
     * it refuses (a value out of range, or something else between them) has no more values than runs.
     */
    static int frames(String csv) {
        int n = 0;
        for (int i = 0; i < csv.length(); i++)
            if (digit(csv.charAt(i)) && (i == 0 || !digit(csv.charAt(i - 1)))) n++;
        return n;
    }

    private static boolean digit(char c) { return c >= '0' && c <= '9'; }

    /**
     * The request as the engine is to read it, or an {@link IllegalArgumentException} saying why the engine mustn't
     * read it: the one check of what yue2.cpp will read. The request is parsed ({@link EngineRequest}: one that isn't a
     * JSON object, has a number too large for a double or half a surrogate pair is refused, as {@code malformed request
     * JSON} and why, the words fornax_yue2.cpp has for a request yyjson refuses), its bounds checked (a
     * {@code semantic_tokens} or {@code source_tokens} past {@link #MAX_FRAMES} frames, a {@code max_tokens} of
     * {@code abc_sampling} or {@code semantic_sampling} outside 1 to {@link #MAX_FRAMES}, a {@code duration} over
     * 1000000 seconds, or a float field a float can't hold: see {@link #checkBounds}), and written again, so that
     * the engine reads what was checked here: each key once, as yue2.cpp reads the first and the parser here the last.
     *
     * <p>{@link #generate} and {@link #generateAsync} call it on every request. A caller that would do something costly
     * first (look a model up, download or load one, start an HTTP reply) calls it before that, on the exact request it
     * will send, and sends the string this returns. Checks of single fields (fornax-core's {@code Songs}, a route's
     * own) are there only to name the field in a 400; they are never the only check, as only this one knows every way
     * yue2.cpp's reading can go wrong, and a refusal added here reaches every caller.
     *
     * @param requestJson yue2.cpp's request JSON
     * @return the request to send the engine: a JSON object, each key once, with the values checked
     * @throws IllegalArgumentException naming what is wrong, or the field past its bound
     */
    public static String checked(String requestJson) {
        Map<String, Object> request = EngineRequest.parse(requestJson);   // "malformed request JSON: " and why, fornax_yue2.cpp's words
        checkBounds(request);
        return EngineRequest.write(request);
    }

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

    /** False for a CPU build: its runs take no turn of the GPU's gate ({@link SingleModelEngine#onGpu}). */
    @Override public boolean onGpu() { return engine.onGpu(); }

    /**
     * Its runs yield to more urgent GPU work at each LM token, NAR step and VAE tile: the provider binds its call's
     * turn here, for the engine's checkpoints ({@link SingleModelEngine#bindTurn}).
     */
    @Override public void bindTurn(GpuGate.Turn turn) { engine.bindTurn(turn); }

    /**
     * Frees the model. Idempotent, and safe while a call is in flight on another thread: it cancels that call, fails
     * queued async calls with a CancellationException, waits for the call to return, then frees.
     */
    @Override public void close() { engine.close(); }
}
